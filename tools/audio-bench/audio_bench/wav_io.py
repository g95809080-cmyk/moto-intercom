from __future__ import annotations

import wave
from pathlib import Path

import numpy as np


def read_pcm16(path: Path) -> tuple[int, np.ndarray]:
    """Read a PCM16 WAV and return (sample_rate, mono float64 samples)."""
    with wave.open(str(path), "rb") as wav:
        if wav.getsampwidth() != 2 or wav.getcomptype() != "NONE":
            raise ValueError(f"{path}: only uncompressed PCM16 WAV is supported")
        channels = wav.getnchannels()
        if channels < 1:
            raise ValueError(f"{path}: invalid channel count {channels}")
        sample_rate = wav.getframerate()
        frames = wav.getnframes()
        raw = wav.readframes(frames)
    samples = np.frombuffer(raw, dtype="<i2").astype(np.float64) / 32768.0
    if channels > 1:
        samples = samples.reshape(-1, channels).mean(axis=1)
    return sample_rate, samples


def write_pcm16(path: Path, sample_rate: int, samples: np.ndarray) -> None:
    """Write mono samples as a deterministic PCM16 WAV."""
    path.parent.mkdir(parents=True, exist_ok=True)
    clipped = np.clip(np.asarray(samples, dtype=np.float64), -1.0, 32767.0 / 32768.0)
    pcm = np.rint(clipped * 32768.0).astype("<i2")
    with wave.open(str(path), "wb") as wav:
        wav.setnchannels(1)
        wav.setsampwidth(2)
        wav.setframerate(sample_rate)
        wav.writeframes(pcm.tobytes())
