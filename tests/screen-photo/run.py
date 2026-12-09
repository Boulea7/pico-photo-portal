#!/usr/bin/env python3
"""Run the native camera-screen detector on generated rooms with optional openly licensed sample photos."""

import argparse
import os
from pathlib import Path
import subprocess
import tempfile


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--synthetic-only", action="store_true", help="use only the procedural photo and room fixtures")
    parser.add_argument("--sanitize", action="store_true", help="enable address and undefined-behavior sanitizers")
    args = parser.parse_args()
    here = Path(__file__).resolve().parent
    root = here.parents[1]
    native = root / "android/app/src/main/cpp"
    with tempfile.TemporaryDirectory(prefix="portal-screen-photo-") as work:
        directory = Path(work)
        binary = directory / "verify"
        flags = ["-O2", "-Wall", "-Wextra", "-Werror"]
        if args.sanitize:
            flags += ["-g", "-fsanitize=address,undefined", "-fno-omit-frame-pointer"]
        subprocess.run([os.environ.get("CXX", "c++"), "-std=c++17", *flags, "-I", native,
                        here / "verify.cpp", native / "screen_photo.cpp", "-o", binary], check=True)
        photos = []
        if not args.synthetic_only:
            from PIL import Image
            for name in ("autumn", "georgia", "snow", "waterfall"):
                path = directory / (name + ".ppm")
                with Image.open(root / "assets" / (name + ".jpg")) as source:
                    image = source.convert("RGB")
                    image.thumbnail((512, 512))
                    image.save(path)
                photos.append(path)
        subprocess.run([binary, *photos], check=True)


if __name__ == "__main__":
    main()
