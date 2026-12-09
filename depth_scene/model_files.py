"""Pinned Apache-2.0 checkpoint published by the Depth Anything authors."""

import hashlib
import os
from pathlib import Path
import tempfile
import time
from urllib.request import urlopen


REPO = "depth-anything/Depth-Anything-V2-Small-hf"
REVISION = "5426e4f0f36572d16453bbda7a8389317b1bef99"
FILES = {
    "config.json": "c56698d3643dde1f83ea2212759e6b31a22b8f827246a36dd007ee8a22b3ff75",
    "preprocessor_config.json": "d41175c0d889477ca8fc67191e540faef14baf6275157b3fdecf78469e6bbf84",
    "model.safetensors": "3152477ce0d8d6978d76b995120de97cb5b928701fd0f817769f59e249a16b70",
}


def model_directory():
    cache = Path(os.environ.get("XDG_CACHE_HOME", Path.home() / ".cache"))
    return cache / "pico-photo-portal" / "depth-anything-v2-small" / REVISION


def verify_local():
    directory = model_directory()
    for name, expected in FILES.items():
        path = directory / name
        if not path.is_file():
            raise ValueError("Missing depth model. Run depth_scene/setup first.")
        with path.open("rb") as f:
            if hashlib.file_digest(f, "sha256").hexdigest() != expected:
                raise ValueError(f"Checksum mismatch for {name}. Run depth_scene/setup to repair.")
    return directory


def install(source_directory=None):
    directory = model_directory()
    directory.mkdir(parents=True, exist_ok=True)
    for name, expected in FILES.items():
        path = directory / name
        if path.is_file():
            with path.open("rb") as f:
                if hashlib.file_digest(f, "sha256").hexdigest() == expected:
                    continue
        url = f"https://huggingface.co/{REPO}/resolve/{REVISION}/{name}?download=true"
        # A reader only sees a complete, verified checkpoint, even during a retry.
        with tempfile.NamedTemporaryFile(dir=directory, delete=False) as out:
            temporary = Path(out.name)
        try:
            for attempt in range(3):
                digest = hashlib.sha256()
                try:
                    source = (source_directory / name).open("rb") if source_directory else urlopen(url, timeout=90)
                    with source, temporary.open("wb") as out:
                        while chunk := source.read(1024 * 1024):
                            digest.update(chunk)
                            out.write(chunk)
                    if digest.hexdigest() != expected:
                        raise ValueError(f"Checkpoint checksum differs for {name}")
                    break
                except (OSError, ValueError):
                    if source_directory or attempt == 2:
                        raise
                    time.sleep(1 + attempt)
            os.replace(temporary, path)
        finally:
            temporary.unlink(missing_ok=True)
    verify_local()
    print(f"Verified {REPO} @ {REVISION}")


if __name__ == "__main__":
    import argparse
    parser = argparse.ArgumentParser(description="Fetch or copy the verified local depth checkpoint.")
    parser.add_argument("source_directory", nargs="?", type=Path, help="existing copy of the three pinned files")
    install(parser.parse_args().source_directory)
