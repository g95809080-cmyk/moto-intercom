from __future__ import annotations

import math
from pathlib import Path

import numpy as np

from .wav_io import read_pcm16

EPSILON = 1e-12
BANDS_HZ = ((0, 120), (120, 300), (300, 1_000), (1_000, 4_000), (4_000, 24_000))


def _rms(samples: np.ndarray) -> float:
    return float(np.sqrt(np.mean(np.square(samples)))) if samples.size else 0.0


def _db(value: float) -> float:
    return 20.0 * math.log10(max(value, EPSILON))


def _spectrum(samples: np.ndarray) -> np.ndarray:
    if samples.size == 0:
        return np.zeros(1, dtype=np.float64)
    window = np.hanning(samples.size)
    return np.abs(np.fft.rfft(samples * window))


def _band_rms(samples: np.ndarray, sample_rate: int, low: float, high: float) -> float:
    if samples.size == 0 or low >= sample_rate / 2.0:
        return 0.0
    spectrum = _spectrum(samples)
    frequencies = np.fft.rfftfreq(samples.size, 1.0 / sample_rate)
    mask = (frequencies >= low) & (frequencies < min(high, sample_rate / 2.0 + 1.0))
    if not np.any(mask):
        return 0.0
    return float(np.sqrt(np.mean(np.square(spectrum[mask]))))


def _vox(samples: np.ndarray, sample_rate: int, threshold_dbfs: float, frame_ms: float) -> dict[str, float | int]:
    frame_size = max(1, int(round(sample_rate * frame_ms / 1000.0)))
    total = int(math.ceil(samples.size / frame_size)) if samples.size else 0
    triggered = 0
    for start in range(0, samples.size, frame_size):
        if _db(_rms(samples[start : start + frame_size])) >= threshold_dbfs:
            triggered += 1
    return {
        "frame_ms": frame_ms,
        "threshold_dbfs": threshold_dbfs,
        "total_frames": total,
        "triggered_frames": triggered,
        "trigger_rate": triggered / total if total else 0.0,
    }


def evaluate_arrays(
    input_samples: np.ndarray,
    output_samples: np.ndarray,
    sample_rate: int,
    *,
    vox_threshold_dbfs: float = -40.0,
    vox_frame_ms: float = 20.0,
    noise_only: bool = False,
) -> dict[str, object]:
    if input_samples.shape != output_samples.shape:
        raise ValueError("input and output must have the same number of mono samples")
    input_rms = _rms(input_samples)
    output_rms = _rms(output_samples)
    ratio = output_rms / max(input_rms, EPSILON)
    bands: dict[str, object] = {}
    for low, high in BANDS_HZ:
        if low >= sample_rate / 2.0:
            continue
        input_band = _band_rms(input_samples, sample_rate, low, high)
        output_band = _band_rms(output_samples, sample_rate, low, high)
        band_ratio = output_band / max(input_band, EPSILON)
        bands[f"{low}-{min(high, sample_rate // 2)}"] = {
            "input_rms": input_band,
            "output_rms": output_band,
            "retention_ratio": band_ratio,
            "attenuation_db": -_db(band_ratio),
        }

    input_spectrum = _spectrum(input_samples)
    output_spectrum = _spectrum(output_samples)
    frequencies = np.fft.rfftfreq(input_samples.size, 1.0 / sample_rate)
    speech_mask = (frequencies >= 300.0) & (frequencies <= min(3_400.0, sample_rate / 2.0))
    input_speech = input_spectrum[speech_mask]
    output_speech = output_spectrum[speech_mask]
    input_norm = input_speech / max(float(np.linalg.norm(input_speech)), EPSILON)
    output_norm = output_speech / max(float(np.linalg.norm(output_speech)), EPSILON)
    log_delta = 20.0 * np.log10(np.maximum(output_norm, EPSILON)) - 20.0 * np.log10(
        np.maximum(input_norm, EPSILON)
    )
    spectral_distortion = float(np.sqrt(np.mean(np.square(log_delta)))) if log_delta.size else 0.0

    input_vox = _vox(input_samples, sample_rate, vox_threshold_dbfs, vox_frame_ms)
    output_vox = _vox(output_samples, sample_rate, vox_threshold_dbfs, vox_frame_ms)
    return {
        "sample_rate_hz": sample_rate,
        "sample_count": int(input_samples.size),
        "duration_seconds": input_samples.size / sample_rate,
        "rms": {
            "input": input_rms,
            "output": output_rms,
            "input_dbfs": _db(input_rms),
            "output_dbfs": _db(output_rms),
            "retention_ratio": ratio,
            "attenuation_db": -_db(ratio),
        },
        "bands_hz": bands,
        "speech_band_retention_ratio": _band_rms(output_samples, sample_rate, 300, 3_400)
        / max(_band_rms(input_samples, sample_rate, 300, 3_400), EPSILON),
        "speech_band_log_spectral_distortion_db": spectral_distortion,
        "vox": {
            "input": input_vox,
            "output": output_vox,
            "noise_only": noise_only,
            "false_trigger_frames": output_vox["triggered_frames"] if noise_only else None,
        },
    }


def evaluate_wavs(
    input_path: Path,
    output_path: Path,
    **kwargs: object,
) -> dict[str, object]:
    input_rate, input_samples = read_pcm16(input_path)
    output_rate, output_samples = read_pcm16(output_path)
    if input_rate != output_rate:
        raise ValueError(f"sample rate mismatch: input={input_rate}, output={output_rate}")
    return evaluate_arrays(input_samples, output_samples, input_rate, **kwargs)
