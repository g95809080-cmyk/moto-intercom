from __future__ import annotations

import json
from pathlib import Path

import numpy as np

from .wav_io import read_pcm16

EPSILON = 1e-12
BANDS_HZ = (
    ("0_120", 0, 120),
    ("120_300", 120, 300),
    ("300_1000", 300, 1_000),
    ("1000_4000", 1_000, 4_000),
    ("4000_nyquist", 4_000, None),
)


def _rms(samples: np.ndarray) -> float:
    return float(np.sqrt(np.mean(np.square(samples)))) if samples.size else 0.0


def _db(ratio: float) -> float:
    return float(20.0 * np.log10(max(ratio, EPSILON)))


def _band_rms(samples: np.ndarray, sample_rate: int, low_hz: float, high_hz: float | None) -> float:
    if samples.size == 0:
        return 0.0
    spectrum = np.fft.rfft(samples)
    freqs = np.fft.rfftfreq(samples.size, d=1.0 / sample_rate)
    upper = sample_rate / 2.0 if high_hz is None else min(high_hz, sample_rate / 2.0)
    mask = (freqs >= low_hz) & (freqs <= upper if high_hz is None else freqs < upper)
    filtered = np.zeros_like(spectrum)
    filtered[mask] = spectrum[mask]
    band_signal = np.fft.irfft(filtered, n=samples.size)
    return _rms(band_signal)


def _vox(samples: np.ndarray, sample_rate: int, threshold_dbfs: float, frame_ms: float) -> dict[str, object]:
    frame_size = max(1, int(round(sample_rate * frame_ms / 1000.0)))
    frame_count = samples.size // frame_size
    triggered = 0
    for index in range(frame_count):
        frame = samples[index * frame_size : (index + 1) * frame_size]
        if _db(_rms(frame)) >= threshold_dbfs:
            triggered += 1
    return {
        "frame_ms": frame_ms,
        "threshold_dbfs": threshold_dbfs,
        "total_frames": frame_count,
        "triggered_frames": triggered,
        "trigger_ratio": triggered / frame_count if frame_count else 0.0,
    }


def _speech_band_lsd(reference: np.ndarray, candidate: np.ndarray, sample_rate: int) -> float:
    freqs = np.fft.rfftfreq(reference.size, d=1.0 / sample_rate)
    ref_spec = np.abs(np.fft.rfft(reference))
    cand_spec = np.abs(np.fft.rfft(candidate))
    speech_mask = (freqs >= 300.0) & (freqs <= min(3_400.0, sample_rate / 2.0))
    ref_speech = ref_spec[speech_mask]
    cand_speech = cand_spec[speech_mask]
    ref_norm = ref_speech / max(float(np.linalg.norm(ref_speech)), EPSILON)
    cand_norm = cand_speech / max(float(np.linalg.norm(cand_speech)), EPSILON)
    log_delta = 20.0 * np.log10(np.maximum(cand_norm, EPSILON)) - 20.0 * np.log10(
        np.maximum(ref_norm, EPSILON)
    )
    return float(np.sqrt(np.mean(np.square(log_delta)))) if log_delta.size else 0.0


def compute_snr_db(clean: np.ndarray, degraded: np.ndarray) -> float:
    noise_err = degraded - clean
    return _db(_rms(clean) / max(_rms(noise_err), EPSILON))


def compute_si_sdr_db(clean: np.ndarray, estimate: np.ndarray) -> float:
    ref = clean - np.mean(clean)
    est = estimate - np.mean(estimate)
    ref_energy = float(np.dot(ref, ref))
    if ref_energy <= EPSILON:
        return 0.0
    scale = float(np.dot(est, ref)) / ref_energy
    target = scale * ref
    distortion = est - target
    return _db(float(np.linalg.norm(target)) / max(float(np.linalg.norm(distortion)), EPSILON))


def evaluate_clip_arrays(
    noisy: np.ndarray,
    denoised: np.ndarray,
    sample_rate: int,
    *,
    clean: np.ndarray | None = None,
    noise_only: bool = False,
    vox_threshold_dbfs: float = -40.0,
    vox_frame_ms: float = 20.0,
) -> dict[str, object]:
    """Evaluate a single denoised clip with audio-bench parity + clean-reference metrics."""
    if noisy.shape != denoised.shape:
        raise ValueError(f"sample count mismatch: noisy={noisy.size}, denoised={denoised.size}")
    if clean is not None and clean.shape != noisy.shape:
        raise ValueError(f"sample count mismatch: noisy={noisy.size}, clean={clean.size}")

    noisy_rms = _rms(noisy)
    denoised_rms = _rms(denoised)
    ratio = denoised_rms / max(noisy_rms, EPSILON)

    bands: dict[str, dict[str, float]] = {}
    for label, low_hz, high_hz in BANDS_HZ:
        in_band = _band_rms(noisy, sample_rate, low_hz, high_hz)
        out_band = _band_rms(denoised, sample_rate, low_hz, high_hz)
        band_ratio = out_band / max(in_band, EPSILON)
        bands[label] = {
            "input_rms": in_band,
            "output_rms": out_band,
            "retention_ratio": band_ratio,
            "attenuation_db": -_db(band_ratio),
        }

    noisy_vox = _vox(noisy, sample_rate, vox_threshold_dbfs, vox_frame_ms)
    denoised_vox = _vox(denoised, sample_rate, vox_threshold_dbfs, vox_frame_ms)

    report: dict[str, object] = {
        "sample_rate_hz": sample_rate,
        "sample_count": int(noisy.size),
        "duration_seconds": noisy.size / sample_rate,
        "rms": {
            "input": noisy_rms,
            "output": denoised_rms,
            "input_dbfs": _db(noisy_rms),
            "output_dbfs": _db(denoised_rms),
            "retention_ratio": ratio,
            "attenuation_db": -_db(ratio),
        },
        "bands_hz": bands,
        "speech_band_retention_ratio": _band_rms(denoised, sample_rate, 300, 3_400)
        / max(_band_rms(noisy, sample_rate, 300, 3_400), EPSILON),
        "speech_band_log_spectral_distortion_db": _speech_band_lsd(noisy, denoised, sample_rate),
        "vox": {
            "input": noisy_vox,
            "output": denoised_vox,
            "noise_only": noise_only,
            "false_trigger_frames": denoised_vox["triggered_frames"] if noise_only else None,
        },
    }

    if clean is not None and not noise_only:
        in_snr = compute_snr_db(clean, noisy)
        out_snr = compute_snr_db(clean, denoised)
        in_sisdr = compute_si_sdr_db(clean, noisy)
        out_sisdr = compute_si_sdr_db(clean, denoised)
        clean_speech_rms = _band_rms(clean, sample_rate, 300, 3_400)
        denoised_speech_rms = _band_rms(denoised, sample_rate, 300, 3_400)
        report["reference_metrics"] = {
            "input_snr_db": round(in_snr, 4),
            "output_snr_db": round(out_snr, 4),
            "snr_improvement_db": round(out_snr - in_snr, 4),
            "input_si_sdr_db": round(in_sisdr, 4),
            "output_si_sdr_db": round(out_sisdr, 4),
            "si_sdr_improvement_db": round(out_sisdr - in_sisdr, 4),
            "speech_band_retention_vs_clean": round(
                denoised_speech_rms / max(clean_speech_rms, EPSILON), 6
            ),
            "speech_band_lsd_vs_clean_db": round(
                _speech_band_lsd(clean, denoised, sample_rate), 4
            ),
        }
    else:
        report["reference_metrics"] = None

    return report


def _resolve_denoised_path(denoised_dir: Path, split: str, clip_id: str) -> Path:
    direct = denoised_dir / f"{clip_id}.wav"
    if direct.is_file():
        return direct
    nested = denoised_dir / split / f"{clip_id}.wav"
    if nested.is_file():
        return nested
    noisy_nested = denoised_dir / "noisy" / split / f"{clip_id}.wav"
    if noisy_nested.is_file():
        return noisy_nested
    raise FileNotFoundError(
        f"denoised WAV not found for clip '{clip_id}' under {denoised_dir}"
    )


def _mean(values: list[float]) -> float | None:
    return round(float(np.mean(values)), 4) if values else None


def _summarize_group(items: list[dict[str, object]]) -> dict[str, object]:
    speech_items = [item for item in items if not item["is_noise_only"]]
    noise_items = [item for item in items if item["is_noise_only"]]
    return {
        "clip_count": len(items),
        "speech_plus_noise_count": len(speech_items),
        "noise_only_count": len(noise_items),
        "mean_snr_improvement_db": _mean(
            [float(item["metrics"]["reference_metrics"]["snr_improvement_db"]) for item in speech_items]
        ),
        "mean_si_sdr_improvement_db": _mean(
            [float(item["metrics"]["reference_metrics"]["si_sdr_improvement_db"]) for item in speech_items]
        ),
        "mean_speech_band_lsd_vs_clean_db": _mean(
            [float(item["metrics"]["reference_metrics"]["speech_band_lsd_vs_clean_db"]) for item in speech_items]
        ),
        "mean_lowband_0_120_attenuation_db": _mean(
            [float(item["metrics"]["bands_hz"]["0_120"]["attenuation_db"]) for item in items]
        ),
        "mean_noise_only_attenuation_db": _mean(
            [float(item["metrics"]["rms"]["attenuation_db"]) for item in noise_items]
        ),
        "total_noise_only_false_trigger_frames": sum(
            int(item["metrics"]["vox"]["false_trigger_frames"] or 0) for item in noise_items
        ),
    }


def evaluate_dataset_split(
    manifest_path: Path,
    denoised_dir: Path,
    *,
    split: str = "test",
    vox_threshold_dbfs: float = -40.0,
    vox_frame_ms: float = 20.0,
) -> dict[str, object]:
    """Evaluate a directory of denoised WAVs against a prepared dataset manifest split."""
    manifest = json.loads(manifest_path.read_text(encoding="utf-8"))
    dataset_dir = manifest_path.parent
    selected = [entry for entry in manifest.get("entries", []) if entry.get("split") == split]
    if not selected:
        raise ValueError(f"no entries found for split '{split}' in {manifest_path}")

    clip_results: list[dict[str, object]] = []
    for entry in selected:
        clip_id = str(entry["clip_id"])
        is_noise_only = bool(entry.get("is_noise_only", False))
        noisy_rate, noisy = read_pcm16(dataset_dir / str(entry["files"]["noisy"]))
        clean_rate, clean = read_pcm16(dataset_dir / str(entry["files"]["clean"]))
        denoised_path = _resolve_denoised_path(denoised_dir, split, clip_id)
        denoised_rate, denoised = read_pcm16(denoised_path)

        if noisy_rate != denoised_rate or noisy_rate != clean_rate:
            raise ValueError(
                f"{clip_id}: sample rate mismatch noisy={noisy_rate}, clean={clean_rate}, denoised={denoised_rate}"
            )

        metrics = evaluate_clip_arrays(
            noisy,
            denoised,
            noisy_rate,
            clean=None if is_noise_only else clean,
            noise_only=is_noise_only,
            vox_threshold_dbfs=vox_threshold_dbfs,
            vox_frame_ms=vox_frame_ms,
        )
        clip_results.append(
            {
                "clip_id": clip_id,
                "split": split,
                "condition": entry["condition"],
                "target_snr_db": entry.get("target_snr_db"),
                "is_noise_only": is_noise_only,
                "metrics": metrics,
            }
        )

    by_condition: dict[str, list[dict[str, object]]] = {}
    by_snr: dict[str, list[dict[str, object]]] = {}
    for item in clip_results:
        by_condition.setdefault(str(item["condition"]), []).append(item)
        snr_key = "noise_only" if item["is_noise_only"] else f"{item['target_snr_db']}dB"
        by_snr.setdefault(snr_key, []).append(item)

    return {
        "schema_version": "moto-noise.eval.v1",
        "manifest": str(manifest_path.resolve()),
        "denoised_dir": str(denoised_dir.resolve()),
        "split": split,
        "overall": _summarize_group(clip_results),
        "by_condition": {
            key: _summarize_group(group) for key, group in sorted(by_condition.items())
        },
        "by_snr": {
            key: _summarize_group(group) for key, group in sorted(by_snr.items())
        },
        "clips": clip_results,
    }


def render_markdown_summary(report: dict[str, object]) -> str:
    split_name = report["split"]
    lines = [
        f"# MotoNoise 离线评测汇总（split: {split_name}）",
        "",
        "| 分组 | 样本数 | ΔSNR (dB) | ΔSI-SDR (dB) | 语音频带 LSD vs Clean (dB) | 0-120 Hz 衰减 (dB) | 纯噪声衰减 (dB) | 纯噪声 VOX 误触发帧 |",
        "| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |",
    ]

    def _fmt(val: object) -> str:
        return "-" if val is None else str(val)

    def _row(label: str, stats: dict[str, object]) -> str:
        return (
            f"| {label} | {stats['clip_count']} | "
            f"{_fmt(stats['mean_snr_improvement_db'])} | "
            f"{_fmt(stats['mean_si_sdr_improvement_db'])} | "
            f"{_fmt(stats['mean_speech_band_lsd_vs_clean_db'])} | "
            f"{_fmt(stats['mean_lowband_0_120_attenuation_db'])} | "
            f"{_fmt(stats['mean_noise_only_attenuation_db'])} | "
            f"{stats['total_noise_only_false_trigger_frames']} |"
        )

    lines.append(_row("overall", report["overall"]))
    for cond, stats in report["by_condition"].items():
        lines.append(_row(f"cond:{cond}", stats))
    for snr, stats in report["by_snr"].items():
        lines.append(_row(f"snr:{snr}", stats))
    return "\n".join(lines) + "\n"
