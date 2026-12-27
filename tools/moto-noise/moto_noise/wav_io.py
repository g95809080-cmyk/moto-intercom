from __future__ import annotations

import hashlib
import wave
from pathlib import Path

import numpy as np

DEFAULT_RNNOISE_SAMPLE_RATE = 48_000
MAX_PCM16_FLOAT = 32767.0 / 32768.0


def sha256_file(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as stream:
        for chunk in iter(lambda: stream.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def sha256_bytes(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def read_pcm16(path: Path) -> tuple[int, np.ndarray]:
    """Read an uncompressed PCM16 WAV and return (sample_rate, mono float64 samples)."""
    with wave.open(str(path), "rb") as wav:
        if wav.getsampwidth() != 2 or wav.getcomptype() != "NONE":
            raise ValueError(f"{path}: only uncompressed PCM16 WAV is supported")
        channels = wav.getnchannels()
        if channels < 1:
            raise ValueError(f"{path}: invalid channel count {channels}")
        sample_rate = wav.getframerate()
        if sample_rate <= 0:
            raise ValueError(f"{path}: invalid sample rate {sample_rate}")
        frames = wav.getnframes()
        raw = wav.readframes(frames)
    samples = np.frombuffer(raw, dtype="<i2").astype(np.float64) / 32768.0
    if channels > 1:
        samples = samples.reshape(-1, channels).mean(axis=1)
    return sample_rate, samples


def float_to_pcm16_bytes(samples: np.ndarray) -> bytes:
    clipped = np.clip(np.asarray(samples, dtype=np.float64), -1.0, MAX_PCM16_FLOAT)
    pcm = np.rint(clipped * 32768.0).astype("<i2")
    return pcm.tobytes()


def write_pcm16(path: Path, sample_rate: int, samples: np.ndarray) -> None:
    """Write mono float64 samples as a deterministic PCM16 WAV."""
    path.parent.mkdir(parents=True, exist_ok=True)
    raw = float_to_pcm16_bytes(samples)
    with wave.open(str(path), "wb") as wav:
        wav.setnchannels(1)
        wav.setsampwidth(2)
        wav.setframerate(sample_rate)
        wav.writeframes(raw)


def write_raw_pcm16(path: Path, samples: np.ndarray) -> int:
    """Write mono float64 samples as raw signed 16-bit little-endian PCM (RNNoise format)."""
    path.parent.mkdir(parents=True, exist_ok=True)
    raw = float_to_pcm16_bytes(samples)
    path.write_bytes(raw)
    return len(raw)


def resample_linear(samples: np.ndarray, src_rate: int, dst_rate: int) -> np.ndarray:
    """Deterministically resample 1D float64 audio via linear interpolation."""
    if src_rate <= 0 or dst_rate <= 0:
        raise ValueError(f"invalid sample rates: src={src_rate}, dst={dst_rate}")
    data = np.asarray(samples, dtype=np.float64)
    if src_rate == dst_rate or data.size == 0:
        return data.copy()
    dst_size = max(1, int(round(data.size * dst_rate / src_rate)))
    if data.size == 1:
        return np.full(dst_size, float(data[0]), dtype=np.float64)
    src_positions = np.linspace(0.0, float(data.size - 1), num=dst_size, dtype=np.float64)
    indices = np.arange(data.size, dtype=np.float64)
    return np.interp(src_positions, indices, data).astype(np.float64)


def rms(samples: np.ndarray) -> float:
    data = np.asarray(samples, dtype=np.float64)
    if data.size == 0:
        return 0.0
    return float(np.sqrt(np.mean(np.square(data))))
