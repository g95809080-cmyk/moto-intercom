from __future__ import annotations

import json
import re
import zipfile
from dataclasses import asdict, dataclass
from pathlib import Path

import numpy as np

from .wav_io import read_pcm16, rms, sha256_file

ROLES = ("speech", "noise")
RIDING_CONDITIONS = (
    "stationary",
    "idle",
    "city",
    "highway",
    "gust",
    "helmet_mic",
    "unspecified",
)
AUDIO_BENCH_SPEECH_CASES = {
    "male_low_110hz",
    "speech_mixed_190_380hz",
    "speech_wideband",
}
AUDIO_BENCH_NOISE_CONDITIONS = {
    "rumble_70hz": "idle",
    "gust_normal": "city",
    "gust_strong": "gust",
}
RWTH_DEFAULT_LICENSE = "RWTH-IKS-Wind-Noise-Database-Academic-Review-Required"


@dataclass(frozen=True)
class AudioAsset:
    asset_id: str
    role: str
    path: str
    sha256: str
    sample_rate_hz: int
    sample_count: int
    duration_seconds: float
    rms_dbfs: float
    source: str
    license: str
    consent_confirmed: bool
    condition: str
    group_id: str
    helmet_mic_profile: str = "unspecified"
    notes: str = ""

    def to_dict(self) -> dict[str, object]:
        return asdict(self)


def _rms_dbfs(value: float) -> float:
    return float(20.0 * np.log10(max(value, 1e-12)))


def _slug(text: str) -> str:
    cleaned = re.sub(r"[^a-zA-Z0-9._-]+", "_", text.strip())
    return cleaned.strip("_") or "item"


def _validate_real_data_consent(
    *,
    license_name: str,
    accept_license: bool,
    source: str,
) -> None:
    if not accept_license:
        raise ValueError(
            f"importing real audio from '{source}' requires explicit --accept-license confirmation"
        )
    if not license_name or not license_name.strip():
        raise ValueError(f"importing real audio from '{source}' requires non-empty --license metadata")


def _infer_condition_from_name(name: str, default: str = "unspecified") -> str:
    lower = name.lower()
    if "gust" in lower or "strong" in lower or "varying" in lower:
        return "gust"
    if "highway" in lower or "fast" in lower or "highspeed" in lower:
        return "highway"
    if "city" in lower or "urban" in lower or "normal" in lower:
        return "city"
    if "idle" in lower or "rumble" in lower or "engine" in lower:
        return "idle"
    if "stationary" in lower or "static" in lower or "constant" in lower:
        return "stationary"
    if "helmet" in lower or "mic_" in lower or "2cm" in lower or "10cm" in lower:
        return "helmet_mic"
    return default


def _infer_rwth_helmet_profile(rel_posix: str) -> str:
    lower = rel_posix.lower()
    if "2cm" in lower:
        return "rwth_booth_mic_2cm"
    if "10cm" in lower:
        return "rwth_booth_mic_10cm"
    if "outdoors" in lower:
        return "rwth_outdoors_freefield"
    return "rwth_unspecified"


def _inspect_wav(
    wav_path: Path,
    *,
    role: str,
    source: str,
    license_name: str,
    consent_confirmed: bool,
    condition: str,
    group_id: str,
    helmet_mic_profile: str = "unspecified",
    asset_id: str | None = None,
    notes: str = "",
) -> AudioAsset:
    if role not in ROLES:
        raise ValueError(f"invalid role: {role}")
    if condition not in RIDING_CONDITIONS:
        raise ValueError(f"invalid condition: {condition}")
    resolved = wav_path.resolve()
    sample_rate, samples = read_pcm16(resolved)
    digest = sha256_file(resolved)
    computed_id = asset_id or f"{role}_{_slug(resolved.stem)}_{digest[:8]}"
    return AudioAsset(
        asset_id=computed_id,
        role=role,
        path=str(resolved),
        sha256=digest,
        sample_rate_hz=sample_rate,
        sample_count=int(samples.size),
        duration_seconds=float(samples.size / sample_rate),
        rms_dbfs=_rms_dbfs(rms(samples)),
        source=source,
        license=license_name,
        consent_confirmed=consent_confirmed,
        condition=condition,
        group_id=group_id,
        helmet_mic_profile=helmet_mic_profile,
        notes=notes,
    )


def scan_wav_directory(
    directory: Path,
    *,
    role: str,
    source: str,
    license_name: str,
    accept_license: bool,
    default_condition: str = "unspecified",
    helmet_mic_profile: str = "unspecified",
) -> list[AudioAsset]:
    """Scan a local directory of PCM16 WAV files into an asset list."""
    _validate_real_data_consent(
        license_name=license_name,
        accept_license=accept_license,
        source=source,
    )
    if not directory.is_dir():
        raise FileNotFoundError(f"WAV directory not found: {directory}")

    wav_files = sorted(
        (p for p in directory.rglob("*") if p.is_file() and p.suffix.lower() == ".wav"),
        key=lambda p: p.relative_to(directory).as_posix(),
    )
    assets: list[AudioAsset] = []
    for wav_path in wav_files:
        rel = wav_path.relative_to(directory)
        rel_posix = rel.as_posix()
        group_part = rel.parts[0] if len(rel.parts) > 1 else wav_path.stem
        condition = (
            _infer_condition_from_name(rel_posix, default_condition)
            if role == "noise"
            else "unspecified"
        )
        assets.append(
            _inspect_wav(
                wav_path,
                role=role,
                source=source,
                license_name=license_name,
                consent_confirmed=True,
                condition=condition,
                group_id=f"{_slug(source)}:{_slug(group_part)}",
                helmet_mic_profile=helmet_mic_profile,
                asset_id=f"{role}_{_slug(source)}_{_slug(rel.with_suffix('').as_posix())}",
            )
        )
    return assets


def _safe_extract_rwth_wavs(archive_path: Path, cache_dir: Path) -> list[tuple[str, Path]]:
    """Safely extract only .wav files from a local RWTH zip archive into cache_dir."""
    extract_root = (cache_dir / "rwth_extracted").resolve()
    extract_root.mkdir(parents=True, exist_ok=True)
    extracted: list[tuple[str, Path]] = []

    with zipfile.ZipFile(archive_path, "r") as zf:
        for info in sorted(zf.infolist(), key=lambda item: item.filename):
            if info.is_dir():
                continue
            member_path = Path(info.filename)
            if member_path.is_absolute() or ".." in member_path.parts:
                raise ValueError(f"unsafe archive member path: {info.filename}")
            if member_path.suffix.lower() != ".wav":
                continue
            target = (extract_root / member_path).resolve()
            try:
                target.relative_to(extract_root)
            except ValueError as exc:
                raise ValueError(f"archive member escapes cache root: {info.filename}") from exc
            target.parent.mkdir(parents=True, exist_ok=True)
            with zf.open(info, "r") as src, target.open("wb") as dst:
                dst.write(src.read())
            extracted.append((member_path.as_posix(), target))
    return extracted


def import_rwth_archive(
    archive_path: Path,
    *,
    cache_dir: Path,
    accept_license: bool,
    expected_sha256: str | None = None,
    license_name: str = RWTH_DEFAULT_LICENSE,
) -> tuple[dict[str, object], list[AudioAsset]]:
    """Import WAV files from a local RWTH wind_noise_database.zip archive."""
    _validate_real_data_consent(
        license_name=license_name,
        accept_license=accept_license,
        source="rwth_wind_noise_database",
    )
    if not archive_path.is_file():
        raise FileNotFoundError(f"RWTH archive not found: {archive_path}")

    actual_sha = sha256_file(archive_path)
    if expected_sha256 is not None:
        expected = expected_sha256.lower().strip()
        if len(expected) != 64 or any(ch not in "0123456789abcdef" for ch in expected):
            raise ValueError("expected_sha256 must be exactly 64 hexadecimal characters")
        if actual_sha != expected:
            raise ValueError(
                f"RWTH archive SHA-256 mismatch: expected {expected}, got {actual_sha}"
            )

    extracted = _safe_extract_rwth_wavs(archive_path, cache_dir)
    assets: list[AudioAsset] = []
    for rel_posix, wav_path in extracted:
        condition = _infer_condition_from_name(rel_posix, "gust")
        helmet_profile = _infer_rwth_helmet_profile(rel_posix)
        group_key = Path(rel_posix).parent.as_posix() or Path(rel_posix).stem
        assets.append(
            _inspect_wav(
                wav_path,
                role="noise",
                source="rwth_wind_noise_database",
                license_name=license_name,
                consent_confirmed=True,
                condition=condition,
                group_id=f"rwth:{_slug(group_key)}",
                helmet_mic_profile=helmet_profile,
                asset_id=f"noise_rwth_{_slug(Path(rel_posix).with_suffix('').as_posix())}",
                notes=f"extracted_from={archive_path.name}; member={rel_posix}; native_16khz_bw_limit_8khz",
            )
        )

    archive_meta = {
        "source": "rwth_wind_noise_database",
        "archive_name": archive_path.name,
        "archive_sha256": actual_sha,
        "license": license_name,
        "consent_confirmed": True,
        "extracted_wav_count": len(assets),
    }
    return archive_meta, assets


def import_audio_bench_corpus(
    corpus_dir: Path,
    *,
    sample_rate_filter: int | None = None,
) -> list[AudioAsset]:
    """Import synthetic WAVs generated by tools/audio-bench for offline smoke runs."""
    manifest_path = corpus_dir / "manifest.json"
    if not manifest_path.is_file():
        raise FileNotFoundError(
            f"audio-bench manifest.json not found in {corpus_dir}; run audio_bench.cli generate first"
        )
    data = json.loads(manifest_path.read_text(encoding="utf-8"))
    entries = data.get("entries", [])
    assets: list[AudioAsset] = []
    for entry in entries:
        case = str(entry["case"])
        rate = int(entry["sample_rate_hz"])
        if sample_rate_filter is not None and rate != sample_rate_filter:
            continue
        rel_file = entry.get("path") or entry.get("file")
        if not rel_file:
            raise ValueError(f"audio-bench manifest entry missing path: {entry}")
        wav_path = corpus_dir / str(rel_file)
        if case in AUDIO_BENCH_SPEECH_CASES:
            assets.append(
                _inspect_wav(
                    wav_path,
                    role="speech",
                    source="audio_bench_synthetic",
                    license_name="synthetic-internal-test-only",
                    consent_confirmed=True,
                    condition="unspecified",
                    group_id=f"synthetic_speech:{case}",
                    helmet_mic_profile="synthetic",
                    asset_id=f"speech_synth_{case}_{rate}hz",
                    notes="synthetic_corpus_not_for_production_training",
                )
            )
        elif case in AUDIO_BENCH_NOISE_CONDITIONS:
            condition = AUDIO_BENCH_NOISE_CONDITIONS[case]
            assets.append(
                _inspect_wav(
                    wav_path,
                    role="noise",
                    source="audio_bench_synthetic",
                    license_name="synthetic-internal-test-only",
                    consent_confirmed=True,
                    condition=condition,
                    group_id=f"synthetic_noise:{case}",
                    helmet_mic_profile="synthetic",
                    asset_id=f"noise_synth_{case}_{rate}hz",
                    notes="synthetic_corpus_not_for_production_training",
                )
            )
    return assets


def load_catalog(path: Path) -> dict[str, object]:
    return json.loads(path.read_text(encoding="utf-8"))


def save_catalog(
    path: Path,
    assets: list[AudioAsset],
    *,
    archives: list[dict[str, object]] | None = None,
) -> dict[str, object]:
    payload: dict[str, object] = {
        "schema_version": "moto-noise.catalog.v1",
        "summary": {
            "total_assets": len(assets),
            "speech_assets": sum(1 for item in assets if item.role == "speech"),
            "noise_assets": sum(1 for item in assets if item.role == "noise"),
            "total_duration_seconds": round(sum(item.duration_seconds for item in assets), 3),
        },
        "archives": archives or [],
        "assets": [item.to_dict() for item in assets],
    }
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps(payload, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    return payload
