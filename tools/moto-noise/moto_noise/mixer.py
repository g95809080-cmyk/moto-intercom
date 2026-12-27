from __future__ import annotations

import hashlib
import json
from dataclasses import dataclass
from pathlib import Path

import numpy as np

from .wav_io import (
    DEFAULT_RNNOISE_SAMPLE_RATE,
    read_pcm16,
    resample_linear,
    rms,
    sha256_file,
    write_pcm16,
    write_raw_pcm16,
)

DEFAULT_SEED = 0x4D4F544F
DEFAULT_SPLIT_RATIOS = (0.8, 0.1, 0.1)
HEADROOM_PEAK = 0.95
EPSILON = 1e-12


@dataclass(frozen=True)
class ConditionProfile:
    name: str
    default_snrs_db: tuple[float, ...]
    gust_modulation: bool = False


CONDITION_PROFILES: dict[str, ConditionProfile] = {
    "stationary": ConditionProfile("stationary", (15.0, 20.0), gust_modulation=False),
    "idle": ConditionProfile("idle", (10.0, 15.0), gust_modulation=False),
    "city": ConditionProfile("city", (0.0, 5.0, 10.0), gust_modulation=False),
    "highway": ConditionProfile("highway", (-5.0, 0.0, 5.0), gust_modulation=False),
    "gust": ConditionProfile("gust", (-10.0, -5.0, 0.0), gust_modulation=True),
    "helmet_mic": ConditionProfile("helmet_mic", (-5.0, 0.0, 5.0), gust_modulation=False),
    "unspecified": ConditionProfile("unspecified", (0.0, 5.0, 10.0), gust_modulation=False),
}


def _stable_uint64(*parts: object) -> int:
    joined = "|".join(str(part) for part in parts).encode("utf-8")
    digest = hashlib.sha256(joined).digest()
    return int.from_bytes(digest[:8], "big")


def _fade_envelope(size: int, sample_rate: int) -> np.ndarray:
    envelope = np.ones(size, dtype=np.float64)
    fade = min(size // 4, max(1, sample_rate // 100))
    ramp = np.sin(np.linspace(0.0, np.pi / 2.0, fade, endpoint=True)) ** 2
    envelope[:fade] = ramp
    envelope[-fade:] = ramp[::-1]
    return envelope


def _fit_length(
    samples: np.ndarray,
    target_samples: int,
    rng: np.random.Generator,
) -> tuple[np.ndarray, int]:
    """Deterministically slice or tile audio to target_samples."""
    data = np.asarray(samples, dtype=np.float64)
    if data.size == 0:
        return np.zeros(target_samples, dtype=np.float64), 0
    if data.size >= target_samples:
        max_offset = data.size - target_samples
        offset = int(rng.integers(0, max_offset + 1)) if max_offset > 0 else 0
        return data[offset : offset + target_samples].copy(), offset
    repeats = (target_samples + data.size - 1) // data.size
    tiled = np.tile(data, repeats)[:target_samples]
    return tiled.astype(np.float64), 0


def _apply_gust_envelope(
    noise: np.ndarray,
    sample_rate: int,
    rng: np.random.Generator,
) -> np.ndarray:
    """Apply deterministic gust swell modulation while preserving overall RMS."""
    size = noise.size
    if size == 0:
        return noise
    t = np.arange(size, dtype=np.float64) / sample_rate
    rate_hz = float(rng.uniform(0.35, 0.85))
    phase = float(rng.uniform(0.0, 2.0 * np.pi))
    envelope = 0.45 + 0.55 * np.square(np.sin(np.pi * rate_hz * t + phase))
    modulated = noise * envelope
    before = rms(noise)
    after = rms(modulated)
    if after > EPSILON:
        modulated = modulated * (before / after)
    return modulated


def mix_at_snr(
    speech: np.ndarray,
    noise: np.ndarray,
    snr_db: float,
    *,
    sample_rate: int,
    gust_modulation: bool = False,
    rng: np.random.Generator | None = None,
) -> tuple[np.ndarray, np.ndarray, np.ndarray, dict[str, float]]:
    """Mix clean speech and noise at target SNR (dB) with peak-safe headroom."""
    clean = np.asarray(speech, dtype=np.float64).copy()
    bg = np.asarray(noise, dtype=np.float64).copy()
    if clean.shape != bg.shape:
        raise ValueError(f"length mismatch: speech={clean.shape}, noise={bg.shape}")

    fade = _fade_envelope(clean.size, sample_rate)
    clean *= fade
    bg *= fade
    if gust_modulation:
        local_rng = rng if rng is not None else np.random.default_rng(DEFAULT_SEED)
        bg = _apply_gust_envelope(bg, sample_rate, local_rng)

    speech_rms = rms(clean)
    noise_rms = rms(bg)
    if speech_rms <= EPSILON:
        raise ValueError("speech clip is silent; cannot mix at target SNR")
    if noise_rms <= EPSILON:
        raise ValueError("noise clip is silent; cannot mix at target SNR")

    scale = speech_rms / (noise_rms * (10.0 ** (snr_db / 20.0)))
    scaled_noise = bg * scale
    noisy = clean + scaled_noise

    peak = float(np.max(np.abs(noisy))) if noisy.size else 0.0
    headroom_gain = 1.0
    if peak > HEADROOM_PEAK:
        headroom_gain = HEADROOM_PEAK / peak
        clean *= headroom_gain
        scaled_noise *= headroom_gain
        noisy *= headroom_gain

    actual_snr_db = float(20.0 * np.log10(max(rms(clean), EPSILON) / max(rms(scaled_noise), EPSILON)))
    return noisy, clean, scaled_noise, {
        "target_snr_db": float(snr_db),
        "actual_snr_db": round(actual_snr_db, 4),
        "headroom_gain": round(headroom_gain, 6),
    }


def assign_group_splits(
    assets: list[dict[str, object]],
    *,
    role: str,
    seed: int = DEFAULT_SEED,
    split_ratios: tuple[float, float, float] = DEFAULT_SPLIT_RATIOS,
) -> tuple[dict[str, list[dict[str, object]]], bool]:
    """Deterministically assign assets to train/val/test without group leakage when possible."""
    train_ratio, val_ratio, test_ratio = split_ratios
    total = train_ratio + val_ratio + test_ratio
    if total <= 0 or min(split_ratios) < 0:
        raise ValueError(f"invalid split_ratios: {split_ratios}")
    train_ratio /= total
    val_ratio /= total
    test_ratio /= total

    grouped: dict[str, list[dict[str, object]]] = {}
    for asset in assets:
        group_id = str(asset.get("group_id") or asset["asset_id"])
        grouped.setdefault(group_id, []).append(asset)

    ordered_groups = sorted(
        grouped.keys(),
        key=lambda gid: (_stable_uint64(seed, role, gid), gid),
    )

    splits: dict[str, list[dict[str, object]]] = {"train": [], "val": [], "test": []}
    small_dataset_fallback = False

    if len(ordered_groups) >= 3:
        n_groups = len(ordered_groups)
        n_val = max(1, int(round(n_groups * val_ratio))) if val_ratio > 0 else 0
        n_test = max(1, int(round(n_groups * test_ratio))) if test_ratio > 0 else 0
        if n_val + n_test >= n_groups:
            n_val = 1 if val_ratio > 0 else 0
            n_test = 1 if test_ratio > 0 else 0
        n_train = n_groups - n_val - n_test

        for idx, gid in enumerate(ordered_groups):
            if idx < n_train:
                splits["train"].extend(grouped[gid])
            elif idx < n_train + n_val:
                splits["val"].extend(grouped[gid])
            else:
                splits["test"].extend(grouped[gid])
    elif len(ordered_groups) > 0:
        small_dataset_fallback = True
        all_items = [item for gid in ordered_groups for item in grouped[gid]]
        splits["train"] = list(all_items)
        if val_ratio > 0:
            splits["val"] = list(all_items)
        if test_ratio > 0:
            splits["test"] = list(all_items)

    return splits, small_dataset_fallback


def build_dataset(
    catalog: dict[str, object],
    output_dir: Path,
    *,
    seed: int = DEFAULT_SEED,
    target_sample_rate: int = DEFAULT_RNNOISE_SAMPLE_RATE,
    clip_seconds: float = 2.0,
    split_ratios: tuple[float, float, float] = DEFAULT_SPLIT_RATIOS,
    snr_overrides_db: tuple[float, ...] | None = None,
    max_clips_per_split: int | None = None,
    include_noise_only: bool = True,
    export_rnnoise_pcm: bool = False,
) -> dict[str, object]:
    """Build deterministic riding-condition mixtures, train/val/test splits, and manifest.json."""
    if clip_seconds <= 0:
        raise ValueError(f"clip_seconds must be positive: {clip_seconds}")
    if target_sample_rate <= 0:
        raise ValueError(f"target_sample_rate must be positive: {target_sample_rate}")

    assets = list(catalog.get("assets", []))
    speech_assets = [item for item in assets if item.get("role") == "speech"]
    noise_assets = [item for item in assets if item.get("role") == "noise"]
    if not speech_assets:
        raise ValueError("catalog contains no speech assets")
    if not noise_assets:
        raise ValueError("catalog contains no noise assets")

    for item in speech_assets + noise_assets:
        if not item.get("consent_confirmed", False):
            raise ValueError(f"asset {item.get('asset_id')} lacks consent_confirmed=true")
        if not str(item.get("license", "")).strip():
            raise ValueError(f"asset {item.get('asset_id')} lacks license metadata")

    speech_splits, speech_leakage = assign_group_splits(
        speech_assets, role="speech", seed=seed, split_ratios=split_ratios
    )
    noise_splits, noise_leakage = assign_group_splits(
        noise_assets, role="noise", seed=seed, split_ratios=split_ratios
    )

    clip_samples = int(round(clip_seconds * target_sample_rate))
    output_dir.mkdir(parents=True, exist_ok=True)

    audio_cache: dict[str, tuple[int, np.ndarray]] = {}

    def _load_resampled(asset: dict[str, object]) -> tuple[np.ndarray, bool]:
        key = str(asset["path"])
        if key not in audio_cache:
            rate, samples = read_pcm16(Path(key))
            audio_cache[key] = (rate, samples)
        src_rate, raw_samples = audio_cache[key]
        resampled = src_rate != target_sample_rate
        if resampled:
            return resample_linear(raw_samples, src_rate, target_sample_rate), True
        return raw_samples, False

    entries: list[dict[str, object]] = []
    rnnoise_pcm_exports: dict[str, dict[str, object]] = {}

    for split_name in ("train", "val", "test"):
        sp_list = speech_splits.get(split_name, [])
        ns_list = noise_splits.get(split_name, [])
        if not sp_list or not ns_list:
            continue

        split_speech_chunks: list[np.ndarray] = []
        split_noise_chunks: list[np.ndarray] = []
        clip_index = 0

        for sp_asset in sp_list:
            sp_samples_full, sp_resampled = _load_resampled(sp_asset)
            for ns_asset in ns_list:
                ns_samples_full, ns_resampled = _load_resampled(ns_asset)
                condition = str(ns_asset.get("condition", "unspecified"))
                profile = CONDITION_PROFILES.get(condition, CONDITION_PROFILES["unspecified"])
                snr_grid = snr_overrides_db if snr_overrides_db is not None else profile.default_snrs_db

                for snr_db in snr_grid:
                    if max_clips_per_split is not None and clip_index >= max_clips_per_split:
                        break
                    clip_index += 1
                    clip_id = (
                        f"{split_name}_{clip_index:04d}_{condition}_"
                        f"snr{int(round(snr_db)):+d}db".replace("+", "p").replace("-", "m")
                    )
                    rng = np.random.default_rng(_stable_uint64(seed, split_name, clip_id))
                    sp_seg, sp_offset = _fit_length(sp_samples_full, clip_samples, rng)
                    ns_seg, ns_offset = _fit_length(ns_samples_full, clip_samples, rng)

                    noisy, clean, scaled_noise, mix_stats = mix_at_snr(
                        sp_seg,
                        ns_seg,
                        float(snr_db),
                        sample_rate=target_sample_rate,
                        gust_modulation=profile.gust_modulation,
                        rng=rng,
                    )

                    noisy_rel = Path("noisy") / split_name / f"{clip_id}.wav"
                    clean_rel = Path("clean") / split_name / f"{clip_id}.wav"
                    noise_rel = Path("noise") / split_name / f"{clip_id}.wav"

                    write_pcm16(output_dir / noisy_rel, target_sample_rate, noisy)
                    write_pcm16(output_dir / clean_rel, target_sample_rate, clean)
                    write_pcm16(output_dir / noise_rel, target_sample_rate, scaled_noise)

                    if export_rnnoise_pcm:
                        split_speech_chunks.append(clean)
                        split_noise_chunks.append(scaled_noise)

                    entries.append(
                        {
                            "clip_id": clip_id,
                            "split": split_name,
                            "is_noise_only": False,
                            "condition": condition,
                            "helmet_mic_profile": str(ns_asset.get("helmet_mic_profile", "unspecified")),
                            "sample_rate_hz": target_sample_rate,
                            "sample_count": clip_samples,
                            "duration_seconds": round(clip_samples / target_sample_rate, 6),
                            "target_snr_db": mix_stats["target_snr_db"],
                            "actual_snr_db": mix_stats["actual_snr_db"],
                            "headroom_gain": mix_stats["headroom_gain"],
                            "gust_modulation": profile.gust_modulation,
                            "files": {
                                "noisy": noisy_rel.as_posix(),
                                "clean": clean_rel.as_posix(),
                                "noise": noise_rel.as_posix(),
                            },
                            "sha256": {
                                "noisy": sha256_file(output_dir / noisy_rel),
                                "clean": sha256_file(output_dir / clean_rel),
                                "noise": sha256_file(output_dir / noise_rel),
                            },
                            "provenance": {
                                "speech_asset_id": sp_asset["asset_id"],
                                "speech_group_id": sp_asset["group_id"],
                                "speech_source": sp_asset["source"],
                                "speech_license": sp_asset["license"],
                                "speech_resampled": sp_resampled,
                                "speech_offset_samples": sp_offset,
                                "noise_asset_id": ns_asset["asset_id"],
                                "noise_group_id": ns_asset["group_id"],
                                "noise_source": ns_asset["source"],
                                "noise_license": ns_asset["license"],
                                "noise_resampled": ns_resampled,
                                "noise_offset_samples": ns_offset,
                                "consent_confirmed": True,
                            },
                        }
                    )
                if max_clips_per_split is not None and clip_index >= max_clips_per_split:
                    break
            if max_clips_per_split is not None and clip_index >= max_clips_per_split:
                break

        if include_noise_only and split_name in ("val", "test"):
            for ns_idx, ns_asset in enumerate(ns_list, start=1):
                if max_clips_per_split is not None and ns_idx > max(1, max_clips_per_split // 2):
                    break
                ns_samples_full, ns_resampled = _load_resampled(ns_asset)
                condition = str(ns_asset.get("condition", "unspecified"))
                profile = CONDITION_PROFILES.get(condition, CONDITION_PROFILES["unspecified"])
                clip_id = f"{split_name}_noiseonly_{ns_idx:03d}_{condition}"
                rng = np.random.default_rng(_stable_uint64(seed, split_name, clip_id))
                ns_seg, ns_offset = _fit_length(ns_samples_full, clip_samples, rng)
                ns_seg = ns_seg * _fade_envelope(clip_samples, target_sample_rate)
                if profile.gust_modulation:
                    ns_seg = _apply_gust_envelope(ns_seg, target_sample_rate, rng)
                peak = float(np.max(np.abs(ns_seg))) if ns_seg.size else 0.0
                headroom_gain = HEADROOM_PEAK / peak if peak > HEADROOM_PEAK else 1.0
                ns_seg = ns_seg * headroom_gain
                zeros = np.zeros(clip_samples, dtype=np.float64)

                noisy_rel = Path("noisy") / split_name / f"{clip_id}.wav"
                clean_rel = Path("clean") / split_name / f"{clip_id}.wav"
                noise_rel = Path("noise") / split_name / f"{clip_id}.wav"

                write_pcm16(output_dir / noisy_rel, target_sample_rate, ns_seg)
                write_pcm16(output_dir / clean_rel, target_sample_rate, zeros)
                write_pcm16(output_dir / noise_rel, target_sample_rate, ns_seg)

                entries.append(
                    {
                        "clip_id": clip_id,
                        "split": split_name,
                        "is_noise_only": True,
                        "condition": condition,
                        "helmet_mic_profile": str(ns_asset.get("helmet_mic_profile", "unspecified")),
                        "sample_rate_hz": target_sample_rate,
                        "sample_count": clip_samples,
                        "duration_seconds": round(clip_samples / target_sample_rate, 6),
                        "target_snr_db": None,
                        "actual_snr_db": None,
                        "headroom_gain": round(headroom_gain, 6),
                        "gust_modulation": profile.gust_modulation,
                        "files": {
                            "noisy": noisy_rel.as_posix(),
                            "clean": clean_rel.as_posix(),
                            "noise": noise_rel.as_posix(),
                        },
                        "sha256": {
                            "noisy": sha256_file(output_dir / noisy_rel),
                            "clean": sha256_file(output_dir / clean_rel),
                            "noise": sha256_file(output_dir / noise_rel),
                        },
                        "provenance": {
                            "speech_asset_id": None,
                            "speech_group_id": None,
                            "speech_source": None,
                            "speech_license": None,
                            "speech_resampled": False,
                            "speech_offset_samples": 0,
                            "noise_asset_id": ns_asset["asset_id"],
                            "noise_group_id": ns_asset["group_id"],
                            "noise_source": ns_asset["source"],
                            "noise_license": ns_asset["license"],
                            "noise_resampled": ns_resampled,
                            "noise_offset_samples": ns_offset,
                            "consent_confirmed": True,
                        },
                    }
                )

        if export_rnnoise_pcm and split_speech_chunks:
            speech_pcm_rel = Path("rnnoise_pcm") / split_name / "speech.pcm"
            noise_pcm_rel = Path("rnnoise_pcm") / split_name / "noise.pcm"
            speech_concat = np.concatenate(split_speech_chunks)
            noise_concat = np.concatenate(split_noise_chunks)
            speech_bytes = write_raw_pcm16(output_dir / speech_pcm_rel, speech_concat)
            noise_bytes = write_raw_pcm16(output_dir / noise_pcm_rel, noise_concat)
            rnnoise_pcm_exports[split_name] = {
                "format": "s16le_mono_raw_pcm",
                "sample_rate_hz": target_sample_rate,
                "frame_size_samples": 480 if target_sample_rate == 48_000 else int(round(target_sample_rate * 0.01)),
                "speech_pcm": speech_pcm_rel.as_posix(),
                "speech_bytes": speech_bytes,
                "speech_sha256": sha256_file(output_dir / speech_pcm_rel),
                "noise_pcm": noise_pcm_rel.as_posix(),
                "noise_bytes": noise_bytes,
                "noise_sha256": sha256_file(output_dir / noise_pcm_rel),
            }

    licenses = sorted(
        {
            str(item["license"])
            for item in speech_assets + noise_assets
            if str(item.get("license", "")).strip()
        }
    )
    sources = sorted({str(item["source"]) for item in speech_assets + noise_assets})

    split_counts = {
        split: sum(1 for entry in entries if entry["split"] == split)
        for split in ("train", "val", "test")
    }
    condition_counts: dict[str, int] = {}
    for entry in entries:
        cond = str(entry["condition"])
        condition_counts[cond] = condition_counts.get(cond, 0) + 1

    manifest: dict[str, object] = {
        "schema_version": "moto-noise.dataset.v1",
        "seed": seed,
        "target_sample_rate_hz": target_sample_rate,
        "clip_seconds": clip_seconds,
        "split_ratios": {
            "train": split_ratios[0],
            "val": split_ratios[1],
            "test": split_ratios[2],
        },
        "warnings": {
            "speech_group_leakage_fallback": speech_leakage,
            "noise_group_leakage_fallback": noise_leakage,
        },
        "licenses": licenses,
        "sources": sources,
        "archives": catalog.get("archives", []),
        "summary": {
            "total_clips": len(entries),
            "speech_plus_noise_clips": sum(1 for e in entries if not e["is_noise_only"]),
            "noise_only_clips": sum(1 for e in entries if e["is_noise_only"]),
            "splits": split_counts,
            "conditions": condition_counts,
        },
        "rnnoise_pcm_exports": rnnoise_pcm_exports,
        "entries": entries,
    }
    manifest_path = output_dir / "manifest.json"
    manifest_path.write_text(json.dumps(manifest, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    return manifest


def verify_manifest(manifest_path: Path) -> dict[str, object]:
    """Verify every WAV/PCM SHA-256 checksum and license metadata in manifest.json."""
    manifest = json.loads(manifest_path.read_text(encoding="utf-8"))
    dataset_dir = manifest_path.parent
    errors: list[str] = []
    checked_files = 0

    for entry in manifest.get("entries", []):
        clip_id = entry.get("clip_id", "<unknown>")
        prov = entry.get("provenance", {})
        if not prov.get("consent_confirmed", False):
            errors.append(f"{clip_id}: consent_confirmed is not true")
        if not prov.get("noise_license"):
            errors.append(f"{clip_id}: missing noise_license")
        if not entry.get("is_noise_only") and not prov.get("speech_license"):
            errors.append(f"{clip_id}: missing speech_license")

        files = entry.get("files", {})
        hashes = entry.get("sha256", {})
        for key in ("noisy", "clean", "noise"):
            rel = files.get(key)
            expected = hashes.get(key)
            if not rel or not expected:
                errors.append(f"{clip_id}: missing {key} path or sha256")
                continue
            target = dataset_dir / rel
            if not target.is_file():
                errors.append(f"{clip_id}: missing file {rel}")
                continue
            actual = sha256_file(target)
            checked_files += 1
            if actual != expected:
                errors.append(f"{clip_id}: sha256 mismatch for {rel}")

    for split_name, export in manifest.get("rnnoise_pcm_exports", {}).items():
        for key, sha_key in (("speech_pcm", "speech_sha256"), ("noise_pcm", "noise_sha256")):
            rel = export.get(key)
            expected = export.get(sha_key)
            target = dataset_dir / rel
            if not target.is_file():
                errors.append(f"rnnoise_pcm[{split_name}]: missing {rel}")
                continue
            actual = sha256_file(target)
            checked_files += 1
            if actual != expected:
                errors.append(f"rnnoise_pcm[{split_name}]: sha256 mismatch for {rel}")

    return {
        "valid": len(errors) == 0,
        "checked_files": checked_files,
        "error_count": len(errors),
        "errors": errors,
    }
