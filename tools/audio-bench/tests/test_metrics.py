from __future__ import annotations

import math
import tempfile
import unittest
from pathlib import Path

import numpy as np

from audio_bench.metrics import evaluate_arrays, evaluate_wavs
from audio_bench.wav_io import write_pcm16


class MetricsTest(unittest.TestCase):
    def test_half_gain_reports_six_db_attenuation_and_vox(self) -> None:
        sample_rate = 16_000
        t = np.arange(sample_rate, dtype=np.float64) / sample_rate
        original = 0.4 * np.sin(2.0 * np.pi * 1_000.0 * t)
        report = evaluate_arrays(original, original * 0.5, sample_rate, noise_only=True)
        self.assertAlmostEqual(report["rms"]["retention_ratio"], 0.5, places=6)
        self.assertAlmostEqual(report["rms"]["attenuation_db"], 6.0206, places=3)
        self.assertAlmostEqual(report["speech_band_retention_ratio"], 0.5, places=6)
        self.assertEqual(report["vox"]["false_trigger_frames"], 50)

    def test_wav_validation_rejects_rate_mismatch(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            write_pcm16(root / "input.wav", 8_000, np.zeros(800))
            write_pcm16(root / "output.wav", 16_000, np.zeros(1_600))
            with self.assertRaisesRegex(ValueError, "sample rate mismatch"):
                evaluate_wavs(root / "input.wav", root / "output.wav")

    def test_silence_is_finite(self) -> None:
        report = evaluate_arrays(np.zeros(160), np.zeros(160), 8_000)
        self.assertTrue(math.isfinite(report["rms"]["attenuation_db"]))
        self.assertEqual(report["vox"]["output"]["triggered_frames"], 0)
