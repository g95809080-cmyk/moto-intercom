from __future__ import annotations

import hashlib
import shutil
import tempfile
import urllib.request
from pathlib import Path

RWTH_PAGE = "https://www.iks.rwth-aachen.de/en/research/tools-downloads/databases/wind-noise-database/"
RWTH_ARCHIVE_URL = (
    "https://www.iks.rwth-aachen.de/fileadmin/user_upload/downloads/"
    "forschung/tools-downloads/wind_noise_database.zip"
)


def sha256_file(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as stream:
        for chunk in iter(lambda: stream.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def download_rwth(
    cache_dir: Path,
    expected_sha256: str,
    *,
    accept_license: bool,
    url: str = RWTH_ARCHIVE_URL,
) -> Path:
    """Download into cache and atomically publish only after checksum verification."""
    if not accept_license:
        raise ValueError("license acceptance is required; review the RWTH page and archive first")
    expected = expected_sha256.lower()
    if len(expected) != 64 or any(character not in "0123456789abcdef" for character in expected):
        raise ValueError("expected SHA-256 must be exactly 64 hexadecimal characters")
    cache_dir.mkdir(parents=True, exist_ok=True)
    destination = cache_dir / "wind_noise_database.zip"
    if destination.exists():
        actual = sha256_file(destination)
        if actual == expected:
            return destination
        raise ValueError(f"cached archive checksum mismatch: expected {expected}, got {actual}")

    temporary: Path | None = None
    try:
        with tempfile.NamedTemporaryFile(dir=cache_dir, prefix="rwth-", suffix=".part", delete=False) as stream:
            temporary = Path(stream.name)
            with urllib.request.urlopen(url, timeout=60) as response:
                shutil.copyfileobj(response, stream)
        actual = sha256_file(temporary)
        if actual != expected:
            raise ValueError(f"download checksum mismatch: expected {expected}, got {actual}")
        temporary.replace(destination)
        return destination
    finally:
        if temporary is not None:
            temporary.unlink(missing_ok=True)
