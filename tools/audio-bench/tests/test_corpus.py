from __future__ import annotations

import tempfile
import unittest
from pathlib import Path

from audio_bench.corpus import CASES, SAMPLE_RATES, generate_corpus
from audio_bench.wav_io import read_pcm16


class CorpusTest(unittest.TestCase):
    def test_generation_is_deterministic_and_complete(self) -> None:
        with tempfile.TemporaryDirectory() as first_dir, tempfile.TemporaryDirectory() as second_dir:
            first = generate_corpus(Path(first_dir), duration=0.1)
            second = generate_corpus(Path(second_dir), duration=0.1)
            self.assertEqual(len(first["entries"]), len(CASES) * len(SAMPLE_RATES))
            self.assertEqual(
                [entry["sha256"] for entry in first["entries"]],
                [entry["sha256"] for entry in second["entries"]],
            )
            for entry in first["entries"]:
                rate, samples = read_pcm16(Path(first_dir) / entry["path"])
                self.assertEqual(rate, entry["sample_rate_hz"])
                self.assertEqual(samples.size, round(rate * 0.1))
                self.assertLessEqual(abs(samples).max(initial=0.0), 1.0)
