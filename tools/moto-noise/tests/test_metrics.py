from __future__ import annotations

import json
import shutil
import tempfile
import unittest
from pathlib import Path

import numpy as np

from moto_noise.cli import main
from moto_noise.metrics import evaluate_clip_arrays, evaluate_dataset_split, render_markdown_summary
from moto_noise.wav_io import read_pcm16, write_pcm16


def _signal(rate: int, freq: float, seconds: float = 0.5, amp: float = 0.25) -> np.ndarray:
    t = np.arange(int(rate * seconds), dtype=np.float64) / rate
    return amp * np.sin(2.0 * np.pi * freq * t)


class MetricsAndCliTests(unittest.TestCase):
    def test_evaluate_clip_arrays_reports_snr_and_band_improvement(self) -> None:
        rate = 48_000
        clean = _signal(rate, 600.0, amp=0.25)
        low_noise = _signal(rate, 80.0, amp=0.25)
        noisy = clean + low_noise
        denoised = clean + 0.1 * low_noise

        report = evaluate_clip_arrays(noisy, denoised, rate, clean=clean, noise_only=False)
        ref = report["reference_metrics"]
        self.assertIsNotNone(ref)
        self.assertGreater(ref["snr_improvement_db"], 15.0)
        self.assertGreater(ref["si_sdr_improvement_db"], 15.0)
        self.assertGreater(report["bands_hz"]["0_120"]["attenuation_db"], 15.0)
        self.assertLess(ref["speech_band_lsd_vs_clean_db"], 1.0)

    def test_cli_end_to_end_offline(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            tmp_path = Path(tmp)
            sp_dir = tmp_path / "speech"
            ns_dir = tmp_path / "noise"
            for idx in range(3):
                write_pcm16(sp_dir / f"spk{idx}" / "utt.wav", 48_000, _signal(48_000, 400.0 + idx * 50.0))
                write_pcm16(ns_dir / f"env{idx}" / "gust_wind.wav", 48_000, _signal(48_000, 75.0 + idx * 5.0))

            catalog_path = tmp_path / "catalog.json"
            rc = main(
                [
                    "catalog",
                    "--output",
                    str(catalog_path),
                    "--speech-dir",
                    str(sp_dir),
                    "--speech-license",
                    "CC0-1.0",
                    "--noise-dir",
                    str(ns_dir),
                    "--noise-license",
                    "CC0-1.0",
                    "--accept-license",
                ]
            )
            self.assertEqual(rc, 0)

            ds_dir = tmp_path / "dataset"
            rc = main(
                [
                    "build",
                    "--catalog",
                    str(catalog_path),
                    "--output",
                    str(ds_dir),
                    "--clip-seconds",
                    "0.4",
                    "--snr-db",
                    "-5,5",
                    "--export-rnnoise-pcm",
                ]
            )
            self.assertEqual(rc, 0)

            manifest_path = ds_dir / "manifest.json"
            self.assertEqual(main(["verify", "--manifest", str(manifest_path)]), 0)

            # Simulate an ideal denoiser on test split by copying clean references.
            manifest = json.loads(manifest_path.read_text(encoding="utf-8"))
            denoised_dir = tmp_path / "denoised_test"
            denoised_dir.mkdir(parents=True, exist_ok=True)
            for entry in manifest["entries"]:
                if entry["split"] != "test":
                    continue
                clip_id = entry["clip_id"]
                clean_src = ds_dir / entry["files"]["clean"]
                shutil.copyfile(clean_src, denoised_dir / f"{clip_id}.wav")

            report_path = tmp_path / "eval.json"
            md_path = tmp_path / "eval.md"
            rc = main(
                [
                    "evaluate",
                    "--manifest",
                    str(manifest_path),
                    "--denoised-dir",
                    str(denoised_dir),
                    "--split",
                    "test",
                    "--report",
                    str(report_path),
                    "--markdown",
                    str(md_path),
                ]
            )
            self.assertEqual(rc, 0)
            report = json.loads(report_path.read_text(encoding="utf-8"))
            self.assertGreater(report["overall"]["mean_snr_improvement_db"], 50.0)
            self.assertEqual(report["overall"]["total_noise_only_false_trigger_frames"], 0)
            self.assertIn("MotoNoise 离线评测汇总", md_path.read_text(encoding="utf-8"))

            # Verify Passthrough (noisy copied as denoised) yields ~0 dB improvement.
            passthrough_dir = tmp_path / "passthrough_test"
            passthrough_dir.mkdir(parents=True, exist_ok=True)
            for entry in manifest["entries"]:
                if entry["split"] != "test":
                    continue
                shutil.copyfile(ds_dir / entry["files"]["noisy"], passthrough_dir / f"{entry['clip_id']}.wav")
            pt_report = evaluate_dataset_split(manifest_path, passthrough_dir, split="test")
            self.assertAlmostEqual(pt_report["overall"]["mean_snr_improvement_db"], 0.0, places=3)
            self.assertIn("overall", render_markdown_summary(pt_report))


if __name__ == "__main__":
    unittest.main()
