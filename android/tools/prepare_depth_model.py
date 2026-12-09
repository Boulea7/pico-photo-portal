#!/usr/bin/env python3
# Adapted from Boulea7/openstereo-xr, MIT, Copyright (c) 2026 Boulea7.
"""Verify and stage the offline APK's MiDaS weights. Pass --source for an offline build."""

import argparse
import hashlib
import os
from pathlib import Path
import tempfile
from urllib.request import urlopen


NAME = "midas_small_256_fp16.tflite"
SIZE = 33_507_904
SHA256 = "bec9bce704789e504ec306196fcb0aabe90fd25c2b9d7db382339741950890ca"
REVISION = "60029dd423757afaed8f7a38fb4042b105ca1f6e"
URL = f"https://huggingface.co/litert-community/MiDaS-small/resolve/{REVISION}/{NAME}"
DEFAULT_DIR = Path(__file__).resolve().parents[1] / "app/build/generated/depth-assets"


def check(path):
    if not path.is_file() or path.stat().st_size != SIZE:
        return False
    digest = hashlib.sha256()
    with path.open("rb") as source:
        for block in iter(lambda: source.read(1024 * 1024), b""):
            digest.update(block)
    return digest.hexdigest() == SHA256


def prepare(folder, local):
    folder = folder.resolve()
    folder.mkdir(parents=True, exist_ok=True)
    target = folder / NAME
    if check(target):
        return
    if local and not check(local):
        raise ValueError("Local model does not match the pinned MiDaS release.")

    # A killed download can leave a partial file. Gradle collects only the target directory.
    temporary = tempfile.NamedTemporaryFile(dir=folder.parent, prefix=".midas-", suffix=".part", delete=False)
    staging = Path(temporary.name)
    try:
        with temporary, (local.open("rb") if local else urlopen(URL, timeout=60)) as source:
            remaining = SIZE
            while remaining:
                block = source.read(min(remaining, 1024 * 1024))
                if not block:
                    raise ValueError("Incomplete MiDaS model.")
                temporary.write(block)
                remaining -= len(block)
            if source.read(1):
                raise ValueError("MiDaS model exceeds the pinned length.")
        if not check(staging):
            raise ValueError("MiDaS model checksum differs from the pinned release.")
        os.replace(staging, target)
    except BaseException:
        staging.unlink(missing_ok=True)
        raise


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--source", type=Path, help="Use a previously verified local model.")
    parser.add_argument("--out-dir", type=Path, default=DEFAULT_DIR)
    args = parser.parse_args()
    prepare(args.out_dir, args.source)
    print(f"MiDaS asset verified  {NAME}  {SHA256}")
