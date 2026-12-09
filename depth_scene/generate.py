"""Generate a local photo scene or one framed PPS1 response for the relay."""

import argparse
import fcntl
import hashlib
import io
import json
import os
from pathlib import Path
import shutil
import struct
import sys
import tempfile

import numpy as np
from PIL import Image, ImageCms, ImageOps

from model_files import verify_local
from surface import MAX_SPLATS, build_scene


MAX_INPUT = 32 * 1024 * 1024
MAX_PIXELS = 64_000_000


def read_photo(data):
    with Image.open(io.BytesIO(data), formats=("JPEG", "PNG", "WEBP")) as source:
        if max(source.size) > 32_768 or source.width * source.height > MAX_PIXELS:
            raise ValueError("The photo exceeds 64 megapixels or 32768 pixels on one edge.")
        if getattr(source, "n_frames", 1) > 1:
            source.seek(0)
        frame = ImageOps.exif_transpose(source)
        rgba = frame.convert("RGBA")
        profile = source.info.get("icc_profile")
        if profile:
            # Color bytes in a .splat are sRGB, including wide-gamut phone photos.
            try:
                tagged = frame if frame.mode in ("RGB", "L", "CMYK") else rgba.convert("RGB")
                converted = ImageCms.profileToProfile(
                    tagged, ImageCms.ImageCmsProfile(io.BytesIO(profile)),
                    ImageCms.createProfile("sRGB"), outputMode="RGB",
                )
                converted.putalpha(rgba.getchannel("A"))
                if "exif" in frame.info:
                    converted.info["exif"] = frame.info["exif"]
                rgba = converted
            except (OSError, ValueError, ImageCms.PyCMSError):
                pass  # Treat unreadable embedded profiles like untagged sRGB.
        return rgba


def infer(image, *, return_guide=False):
    directory = verify_local()
    import torch
    from transformers import DepthAnythingForDepthEstimation, DPTImageProcessor

    # Four CPU workers keep one independent reconstruction bounded. Offline
    # loading is explicit on both calls, including during a missing-file error.
    torch.set_num_threads(min(4, os.cpu_count() or 1))
    model = DepthAnythingForDepthEstimation.from_pretrained(directory, local_files_only=True).eval()
    processor = DPTImageProcessor.from_pretrained(directory, local_files_only=True)
    scale = min(518 / min(image.size), 784 / max(image.size))
    net_size = tuple(14 * max(4, round(size * scale / 14)) for size in image.size)
    photo = image.resize(net_size, Image.Resampling.BICUBIC)
    canvas = Image.new("RGB", net_size, (127, 127, 127))
    canvas.paste(photo, (0, 0), photo.getchannel("A"))
    pixels = processor(images=canvas, do_resize=False, return_tensors="pt").pixel_values
    with torch.inference_mode():
        predicted = model(pixel_values=pixels).predicted_depth[0]
    disparity = predicted.float().cpu().numpy()
    return (disparity, photo) if return_guide else disparity


def write_directory(directory, metadata, splats):
    directory.mkdir(parents=True, exist_ok=True)
    fd = os.open(directory, os.O_RDONLY)
    try:
        # Writers finish both files before replacing either one. The manifest is
        # the commit marker and includes the body hash for readers that race one.
        fcntl.flock(fd, fcntl.LOCK_EX)
        with tempfile.TemporaryDirectory(prefix=".scene-", dir=directory) as work:
            staging = Path(work)
            (staging / "scene.splat").write_bytes(splats)
            (staging / "scene.json").write_bytes(metadata)
            body, manifest = directory / "scene.splat", directory / "scene.json"
            previous = staging / "previous.splat"
            if os.path.lexists(body):
                try:
                    os.link(body, previous, follow_symlinks=False)
                except OSError:
                    shutil.copy2(body, previous, follow_symlinks=False)
            os.replace(staging / "scene.splat", body)
            try:
                os.replace(staging / "scene.json", manifest)
            except BaseException:
                if os.path.lexists(previous):
                    os.replace(previous, body)
                else:
                    body.unlink()
                raise
    finally:
        os.close(fd)


def main():
    parser = argparse.ArgumentParser(description="Generate anisotropic photo Gaussians using local Depth Anything V2 Small.")
    parser.add_argument("--input", required=True, metavar="IMAGE|-")
    parser.add_argument("--output", required=True, metavar="DIRECTORY|-")
    parser.add_argument("--max-splats", type=int, default=MAX_SPLATS, metavar="N",
                        help="total budget including occlusion support (256..320000)")
    args = parser.parse_args()
    if not 256 <= args.max_splats <= 320_000:
        parser.error("--max-splats must be between 256 and 320000.")
    if args.input == "-":
        data = sys.stdin.buffer.read(MAX_INPUT + 1)
    else:
        with open(args.input, "rb") as source:
            data = source.read(MAX_INPUT + 1)
    if len(data) > MAX_INPUT:
        raise ValueError("The photo exceeds 32 MiB.")
    image = read_photo(data)
    disparity, guide = infer(image, return_guide=True)
    metadata, splats = build_scene(image, disparity, hashlib.sha256(data).hexdigest(), args.max_splats, guide=guide)
    encoded = json.dumps(metadata, separators=(",", ":"), allow_nan=False).encode()
    if args.output == "-":
        out = sys.stdout.buffer
        out.write(b"PPS1" + struct.pack("<I", len(encoded)))
        out.write(encoded)
        out.write(splats)
    else:
        write_directory(Path(args.output), encoded, splats)


if __name__ == "__main__":
    try:
        main()
    except (ValueError, OSError, RuntimeError, Image.DecompressionBombError) as exc:
        sys.exit(f"depth_scene: {exc}")
