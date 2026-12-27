from __future__ import annotations

import tempfile
import unittest
from pathlib import Path

import numpy as np

from moto_noise.inventory import scan_wav_directory
from moto_noise.mixer import assign_group_splits, build_dataset, mix_at_snr, verify_manifest
from moto_noise.wav_io import read_pcm16, write_pcm16


def _tone(rate: int, freq: float, seconds: float = 0.6, amp: float = 0.25) -> np.ndarray:
    t = np.arange(int(rate * seconds), dtype=np.float64) / rate
    return amp * np.sin(2.0 * np.pi * freq * t)


class MixerTests(unittest.TestCase):
    def test_mix_at_snr_matches_target_and_prevents_clipping(self) -> None:
        rate = 16_000
        speech = _tone(rate, 440.0, seconds=0.5, amp=0.6)
        noise = _tone(rate, 85.0, seconds=0.5, amp=0.5)

        noisy, clean, scaled_noise, stats = mix_at_snr(
            speech, noise, -5.0, sample_rate=rate, gust_modulation=True
        )
        self.assertAlmostEqual(stats["actual_snr_db"], -5.0, places=2)
        self.assertLessEqual(float(np.max(np.abs(noisy))), 0.9501)
        self.assertTrue(np.allclose(noisy, clean + scaled_noise, atol=1e-9))

    def test_assign_group_splits_avoids_leakage_for_multiple_groups(self) -> None:
        assets = [
            {"asset_id": f"a{idx}", "group_id": f"grp_{idx // 2}"}
            for idx in range(10)
        ]
        splits, fallback = assign_group_splits(assets, role="speech", seed=42)
        self.assertFalse(fallback)
        train_groups = {item["group_id"] for item in splits["train"]}
        val_groups = {item["group_id"] for item in splits["val"]}
        test_groups = {item["group_id"] for item in splits["test"]}
        self.assertTrue(train_groups and val_groups and test_groups)
        self.assertFalse(train_groups & val_groups)
        self.assertFalse(train_groups & test_groups)
        self.assertFalse(val_groups & test_groups)

    def test_build_dataset_is_deterministic_and_verifiable(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            tmp_path = Path(tmp)
            sp_dir = tmp_path / "speech"
            ns_dir = tmp_path / "noise"
            for idx in range(3):
                write_pcm16(sp_dir / f"spk{idx}" / "s.wav", 16_000, _tone(16_000, 260.0 + idx * 40.0))
                write_pcm16(ns_dir / f"env{idx}" / "highway_wind.wav", 16_000, _tone(16_000, 70.0 + idx * 10.0))

            speech_assets = scan_wav_directory(
                sp_dir, role="speech", source="test_sp", license_name="CC0-1.0", accept_license=True
            )
            noise_assets = scan_wav_directory(
                ns_dir, role="noise", source="test_ns", license_name="CC0-1.0", accept_license=True
            )
            catalog = {"assets": [a.to_dict() for a in speech_assets + noise_assets], "archives": []}

            out1 = tmp_path / "ds1"
            out2 = tmp_path / "ds2"
            m1 = build_dataset(
                catalog,
                out1,
                seed=1234,
                target_sample_rate=48_000,
                clip_seconds=0.5,
                snr_overrides_db=(-5.0, 5.0),
                export_rnnoise_pcm=True,
            )
            m2 = build_dataset(
                catalog,
                out2,
                seed=1234,
                target_sample_rate=48_000,
                clip_seconds=0.5,
                snr_overrides_db=(-5.0, 5.0),
                export_rnnoise_pcm=True,
            )

            self.assertEqual(m1["entries"], m2["entries"])
            self.assertEqual(m1["rnnoise_pcm_exports"], m2["rnnoise_pcm_exports"])
            self.assertFalse(m1["warnings"]["speech_group_leakage_fallback"])
            self.assertFalse(m1["warnings"]["noise_group_leakage_fallback"])

            check = verify_manifest(out1 / "manifest.json")
            self.assertTrue(check["valid"], check)

            first_wav = out1 / m1["entries"][0]["files"]["noisy"]
            rate, samples = read_pcm16(first_wav)
            self.assertEqual(rate, 48_000)
            self.assertEqual(samples.size, 24_000)

            # Tamper a file and verify checksum failure is detected.
            first_wav.write_bytes(b"corrupted")
            bad_check = verify_manifest(out1 / "manifest.json")
            self.assertFalse(bad_check["valid"])
            self.assertGreaterEqual(bad_check["error_count"], 1)


if __name__ == "__main__":
    unittest.main()
