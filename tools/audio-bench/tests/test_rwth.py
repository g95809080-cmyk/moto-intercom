from __future__ import annotations

import hashlib
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

from audio_bench.rwth import download_rwth


class _Response:
    def __init__(self, payload: bytes):
        self.payload = payload
        self.offset = 0

    def __enter__(self):
        return self

    def __exit__(self, *_args):
        return None

    def read(self, size: int = -1) -> bytes:
        if self.offset >= len(self.payload):
            return b""
        if size < 0:
            size = len(self.payload) - self.offset
        result = self.payload[self.offset : self.offset + size]
        self.offset += len(result)
        return result


class RwthDownloadTest(unittest.TestCase):
    def test_download_requires_explicit_license_acceptance(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            with self.assertRaisesRegex(ValueError, "license acceptance"):
                download_rwth(Path(directory), "0" * 64, accept_license=False)

    def test_download_is_checksum_verified_without_network(self) -> None:
        payload = b"offline fixture archive"
        expected = hashlib.sha256(payload).hexdigest()
        with tempfile.TemporaryDirectory() as directory:
            with patch("urllib.request.urlopen", return_value=_Response(payload)) as mocked:
                path = download_rwth(Path(directory), expected, accept_license=True)
                self.assertEqual(path.read_bytes(), payload)
                self.assertEqual(download_rwth(Path(directory), expected, accept_license=True), path)
                self.assertEqual(mocked.call_count, 1)

    def test_bad_checksum_does_not_publish_archive(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            with patch("urllib.request.urlopen", return_value=_Response(b"wrong")):
                with self.assertRaisesRegex(ValueError, "checksum mismatch"):
                    download_rwth(Path(directory), "0" * 64, accept_license=True)
            self.assertFalse((Path(directory) / "wind_noise_database.zip").exists())
