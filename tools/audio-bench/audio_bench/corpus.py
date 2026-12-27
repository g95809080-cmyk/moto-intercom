from __future__ import annotations

import hashlib
import json
from pathlib import Path

import numpy as np

from .wav_io import write_pcm16

SAMPLE_RATES = (8_000, 16_000, 44_100, 48_000)
CASES = (
    "rumble_70hz",
    "gust_normal",
    "gust_strong",
    "male_low_110hz",
    "speech_mixed_190_380hz",
    "speech_wideband",
    "silence",
)
SEED = 0x4D4F544F


def _fade_envelope(size: int, sample_rate: int) -> np.ndarray:
    envelope = np.ones(size, dtype=np.float64)
    fade = min(size // 2, max(1, sample_rate // 50))
    ramp = np.sin(np.linspace(0.0, np.pi / 2.0, fade, endpoint=True)) ** 2
    envelope[:fade] = ramp
    envelope[-fade:] = ramp[::-1]
    return envelope


def _voiced(sample_rate: int, size: int, fundamental: float, harmonics: int) -> np.ndarray:
    t = np.arange(size, dtype=np.float64) / sample_rate
    phase = 2.0 * np.pi * fundamental * t
    signal = np.zeros(size, dtype=np.float64)
    for harmonic in range(1, harmonics + 1):
        frequency = fundamental * harmonic
        if frequency >= sample_rate / 2.0:
            break
        # A deterministic harmonic stack approximates voiced speech without recordings.
        signal += np.sin(harmonic * phase + harmonic * 0.17) / harmonic
    peak = float(np.max(np.abs(signal)))
    return signal / peak if peak else signal


def _lowpass_noise(rng: np.random.Generator, size: int, sample_rate: int) -> np.ndarray:
    white = rng.standard_normal(size)
    # Two causal one-pole passes emphasize turbulent low-frequency energy.
    alpha = float(np.exp(-2.0 * np.pi * 180.0 / sample_rate))
    first = np.empty(size, dtype=np.float64)
    second = np.empty(size, dtype=np.float64)
    state = 0.0
    for index, value in enumerate(white):
        state = alpha * state + (1.0 - alpha) * value
        first[index] = state
    state = 0.0
    for index, value in enumerate(first):
        state = alpha * state + (1.0 - alpha) * value
        second[index] = state
    rms = float(np.sqrt(np.mean(np.square(second))))
    return second / rms if rms else second


def synthesize(case: str, sample_rate: int, duration: float = 2.0) -> np.ndarray:
    if case not in CASES:
        raise ValueError(f"unknown corpus case: {case}")
    if sample_rate not in SAMPLE_RATES:
        raise ValueError(f"unsupported sample rate: {sample_rate}")
    size = int(round(sample_rate * duration))
    t = np.arange(size, dtype=np.float64) / sample_rate
    fade = _fade_envelope(size, sample_rate)

    if case == "silence":
        return np.zeros(size, dtype=np.float64)
    if case == "rumble_70hz":
        return 0.45 * np.sin(2.0 * np.pi * 70.0 * t) * fade
    if case == "male_low_110hz":
        syllables = 0.35 + 0.65 * np.square(np.sin(2.0 * np.pi * 2.2 * t))
        return 0.42 * _voiced(sample_rate, size, 110.0, 24) * syllables * fade
    if case == "speech_mixed_190_380hz":
        syllables = 0.25 + 0.75 * np.square(np.sin(2.0 * np.pi * 2.8 * t + 0.3))
        signal = np.sin(2.0 * np.pi * 190.0 * t) + 0.7 * np.sin(2.0 * np.pi * 380.0 * t + 0.2)
        return 0.25 * signal * syllables * fade
    if case == "speech_wideband":
        voiced = _voiced(sample_rate, size, 145.0, 40)
        rng = np.random.default_rng(SEED + sample_rate + 71)
        breath = rng.standard_normal(size)
        breath /= max(float(np.max(np.abs(breath))), 1.0)
        syllables = 0.2 + 0.8 * np.square(np.sin(2.0 * np.pi * 3.1 * t))
        return (0.36 * voiced + 0.035 * breath) * syllables * fade

    rng = np.random.default_rng(SEED + sample_rate + (1 if case == "gust_normal" else 2))
    turbulence = _lowpass_noise(rng, size, sample_rate)
    if case == "gust_normal":
        modulation = 0.10 + 0.90 * np.square(np.sin(2.0 * np.pi * 0.75 * t + 0.2))
        gain = 0.16
    else:
        modulation = 0.35 + 0.65 * np.square(np.sin(2.0 * np.pi * 1.15 * t + 0.5))
        gain = 0.29
    return np.clip(gain * turbulence * modulation * fade, -0.95, 0.95)


def generate_corpus(output_dir: Path, duration: float = 2.0) -> dict[str, object]:
    if duration <= 0.0:
        raise ValueError("duration must be positive")
    output_dir.mkdir(parents=True, exist_ok=True)
    entries: list[dict[str, object]] = []
    for sample_rate in SAMPLE_RATES:
        for case in CASES:
            filename = f"{case}_{sample_rate}hz.wav"
            path = output_dir / filename
            write_pcm16(path, sample_rate, synthesize(case, sample_rate, duration))
            entries.append(
                {
                    "case": case,
                    "sample_rate_hz": sample_rate,
                    "duration_seconds": duration,
                    "noise_only": case in {"rumble_70hz", "gust_normal", "gust_strong", "silence"},
                    "path": filename,
                    "sha256": hashlib.sha256(path.read_bytes()).hexdigest(),
                }
            )
    manifest: dict[str, object] = {
        "format": "PCM16 mono WAV",
        "generator_seed": SEED,
        "entries": entries,
    }
    (output_dir / "manifest.json").write_text(
        json.dumps(manifest, ensure_ascii=False, indent=2) + "\n", encoding="utf-8"
    )
    return manifest
