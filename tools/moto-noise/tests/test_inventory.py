from __future__ import annotations

import json
import tempfile
import unittest
import zipfile
from pathlib import Path

import numpy as np

from moto_noise.inventory import (
    import_audio_bench_corpus,
    import_rwth_archive,
    scan_wav_directory,
)
from moto_noise.wav_io import sha256_file, write_pcm16


def _sine(rate: int, freq: float, duration: float = 0.5, amp: float = 0.3) -> np.ndarray:
    t = np.arange(int(rate * duration), dtype=np.float64) / rate
    return amp * np.sin(2.0 * np.pi * freq * t)


class InventoryTests(unittest.TestCase):
    def test_scan_wav_directory_requires_license_and_consent(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            wav_dir = Path(tmp) / "speech"
            write_pcm16(wav_dir / "spk1" / "utt1.wav", 16_000, _sine(16_000, 220.0))

            with self.assertRaises(ValueError):
                scan_wav_directory(
                    wav_dir,
                    role="speech",
                    source="local",
                    license_name="CC-BY-4.0",
                    accept_license=False,
                )

            with self.assertRaises(ValueError):
                scan_wav_directory(
                    wav_dir,
                    role="speech",
                    source="local",
                    license_name="",
                    accept_license=True,
                )

            assets = scan_wav_directory(
                wav_dir,
                role="speech",
                source="local_speech",
                license_name="CC-BY-4.0",
                accept_license=True,
            )
            self.assertEqual(len(assets), 1)
            self.assertEqual(assets[0].group_id, "local_speech:spk1")
            self.assertEqual(assets[0].license, "CC-BY-4.0")
            self.assertTrue(assets[0].consent_confirmed)
            self.assertEqual(len(assets[0].sha256), 64)

    def test_import_rwth_archive_verifies_checksum_and_blocks_zip_slip(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            tmp_path = Path(tmp)
            wav_src = tmp_path / "src.wav"
            write_pcm16(wav_src, 16_000, _sine(16_000, 90.0))

            good_zip = tmp_path / "wind_noise_database.zip"
            with zipfile.ZipFile(good_zip, "w") as zf:
                zf.write(wav_src, "outdoors/wind_strong.wav")
                zf.write(wav_src, "audio_booth/constant_wind/mic_dist_2cm/mic1_2cm.wav")
                zf.writestr("license.txt", "academic test license")

            good_sha = sha256_file(good_zip)
            meta, assets = import_rwth_archive(
                good_zip,
                cache_dir=tmp_path / "cache",
                accept_license=True,
                expected_sha256=good_sha,
            )
            self.assertEqual(meta["extracted_wav_count"], 2)
            self.assertEqual(len(assets), 2)
            conditions = {item.condition for item in assets}
            self.assertIn("gust", conditions)
            self.assertIn("stationary", conditions)

            with self.assertRaises(ValueError):
                import_rwth_archive(
                    good_zip,
                    cache_dir=tmp_path / "cache2",
                    accept_license=True,
                    expected_sha256="0" * 64,
                )

            evil_zip = tmp_path / "evil.zip"
            with zipfile.ZipFile(evil_zip, "w") as zf:
                zf.write(wav_src, "../escape.wav")

            with self.assertRaises(ValueError):
                import_rwth_archive(
                    evil_zip,
                    cache_dir=tmp_path / "cache3",
                    accept_license=True,
                )

    def test_import_audio_bench_corpus_classifies_speech_and_noise(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            corpus_dir = Path(tmp) / "generated"
            write_pcm16(corpus_dir / "male_low_110hz_48000hz.wav", 48_000, _sine(48_000, 110.0))
            write_pcm16(corpus_dir / "gust_strong_48000hz.wav", 48_000, _sine(48_000, 80.0))
            write_pcm16(corpus_dir / "silence_48000hz.wav", 48_000, np.zeros(24_000))
            manifest = {
                "entries": [
                    {"case": "male_low_110hz", "sample_rate_hz": 48_000, "path": "male_low_110hz_48000hz.wav"},
                    {"case": "gust_strong", "sample_rate_hz": 48_000, "path": "gust_strong_48000hz.wav"},
                    {"case": "silence", "sample_rate_hz": 48_000, "path": "silence_48000hz.wav"},
                ]
            }
            (corpus_dir / "manifest.json").write_text(json.dumps(manifest), encoding="utf-8")

            assets = import_audio_bench_corpus(corpus_dir, sample_rate_filter=48_000)
            self.assertEqual(len(assets), 2)
            roles = {item.role for item in assets}
            self.assertEqual(roles, {"speech", "noise"})


if __name__ == "__main__":
    unittest.main()
