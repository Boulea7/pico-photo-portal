"""Run the optional, offline research adapter on one locally supplied photograph."""

import argparse
from contextlib import contextmanager
import hashlib
import io
import math
import os
from pathlib import Path
import sys
import tempfile


MAX_IMAGE_BYTES = 64 * 1024 * 1024
MAX_PIXELS = 96_000_000


class AdapterError(Exception):
    """An error safe to display without exposing a private path or image metadata."""


@contextmanager
def quiet_libraries():
    # Third-party modules can write directly to fd 1 and corrupt a binary response.
    # Keep their diagnostic output, which may identify a private input, out of both streams.
    with open(os.devnull, "wb") as sink:
        streams = (sys.stdout, sys.stderr)
        for stream in streams:
            stream.flush()
        saved = [os.dup(stream.fileno()) for stream in streams]
        try:
            for stream in streams:
                os.dup2(sink.fileno(), stream.fileno())
            yield
        finally:
            for stream, fd in zip(streams, saved):
                stream.flush()
                os.dup2(fd, stream.fileno())
                os.close(fd)


def read_photo(stream):
    import numpy as np
    from PIL import Image, ImageCms, ImageOps
    import pillow_heif
    from sharp.utils.io import convert_focallength, extract_exif

    data = stream.read(MAX_IMAGE_BYTES + 1)
    if not data or len(data) > MAX_IMAGE_BYTES:
        raise AdapterError("The input must contain one image of at most 64 MiB.")
    pillow_heif.register_heif_opener()
    with Image.open(io.BytesIO(data)) as opened:
        if opened.width * opened.height > MAX_PIXELS:
            raise AdapterError("The input exceeds the 96-megapixel image limit.")
        exif = extract_exif(opened)
        image = ImageOps.exif_transpose(opened)
        profile = image.info.get("icc_profile")
        if profile:
            try:
                image = ImageCms.profileToProfile(image, io.BytesIO(profile),
                                                  ImageCms.createProfile("sRGB"), outputMode="RGB")
            except (ImageCms.PyCMSError, OSError, ValueError):
                pass
        image = image.convert("RGB")
        focal = exif.get("FocalLengthIn35mmFilm") or exif.get("FocalLenIn35mmFilm")
        if not focal or focal < 1:
            focal = exif.get("FocalLength") or 30.0
            if 0 < focal < 10:
                focal = 8.4 * focal
        if not math.isfinite(float(focal)) or focal <= 0:
            focal = 30.0
        focal_px = float(convert_focallength(image.width, image.height, float(focal)))
        return np.array(image), focal_px, hashlib.sha256(data).hexdigest()


def predict(photo, focal_px, checkpoint, requested):
    import torch
    from sharp.cli.predict import predict_image
    from sharp.models import PredictorParams, create_predictor

    devices = {"cuda": torch.cuda.is_available(), "mps": torch.backends.mps.is_available(), "cpu": True}
    device = next(name for name, ready in devices.items() if ready) if requested == "auto" else requested
    if not devices[device]:
        raise AdapterError("The requested PyTorch device is unavailable on this host.")
    torch.set_num_threads(min(8, os.cpu_count() or 1))
    weights = torch.load(checkpoint, map_location="cpu", weights_only=True)
    model = create_predictor(PredictorParams())
    model.load_state_dict(weights, strict=True)
    del weights
    model.eval().to(device)
    with torch.inference_mode():
        return predict_image(model, photo, focal_px, torch.device(device)).to(torch.device("cpu")), device


def save_directory(target, gaussians, records, metadata):
    from scene_format import json_bytes
    from sharp.utils.gaussians import save_ply

    target.parent.mkdir(mode=0o700, parents=True, exist_ok=True)
    camera = metadata["camera"]
    # Rename the complete scene on the same filesystem so failed jobs expose no partial files.
    with tempfile.TemporaryDirectory(prefix=".sharp-", dir=target.parent) as temp:
        stage = Path(temp)
        save_ply(gaussians, camera["fx"], (camera["height"], camera["width"]), stage / "scene.ply")
        (stage / "scene.splat").write_bytes(memoryview(records).cast("B"))
        (stage / "scene.json").write_bytes(json_bytes(metadata) + b"\n")
        stage.replace(target)


def main():
    parser = argparse.ArgumentParser(description="Optional SHARP research adapter. Supply a local research checkpoint.")
    parser.add_argument("--checkpoint", type=Path, required=True, help="Researcher's local SHARP checkpoint")
    parser.add_argument("--input", required=True, help="Single photo path or - for stdin")
    parser.add_argument("--output", required=True, help="New or empty scene directory, or - for a PPS1 stdout frame")
    parser.add_argument("--device", choices=("auto", "mps", "cpu", "cuda"), default="auto")
    parser.add_argument("--max-splats", type=int, default=180_000)
    args = parser.parse_args()
    os.umask(0o077)
    sys.path.insert(0, str(Path(__file__).resolve().parent))
    stage = "Validating the request"
    try:
        if not args.checkpoint.is_file() or not os.access(args.checkpoint, os.R_OK):
            raise AdapterError("Supply a readable local SHARP research checkpoint.")
        if args.max_splats < 1:
            raise AdapterError("The compact scene budget must be positive.")
        target = None if args.output == "-" else Path(args.output)
        if target is not None and (target.is_symlink() or (target.exists() and (
                not target.is_dir() or any(target.iterdir())))):
            raise AdapterError("The output must be a new or empty directory.")
        with quiet_libraries():
            from scene_format import json_bytes, pack_scene, write_frame

            stage = "Decoding the photograph"
            if args.input == "-":
                photo, focal, digest = read_photo(sys.stdin.buffer)
            else:
                with Path(args.input).open("rb") as stream:
                    photo, focal, digest = read_photo(stream)
            stage = "Loading the supplied checkpoint and predicting the scene"
            gaussians, device = predict(photo, focal, args.checkpoint, args.device)
            stage = "Encoding the compact scene"
            height, width = photo.shape[:2]
            records, meta = pack_scene(gaussians, width, height, focal, digest, args.max_splats)
            meta["device"] = device
            if target is not None:
                stage = "Writing the scene directory"
                save_directory(target, gaussians, records, meta)
        if target is None:
            write_frame(sys.stdout.buffer, records, meta)
        else:
            sys.stdout.buffer.write(json_bytes(meta) + b"\n")
        return 0
    except AdapterError as exc:
        print(str(exc), file=sys.stderr)
    except Exception as exc:
        print(f"{stage} failed ({type(exc).__name__}).", file=sys.stderr)
    return 1


if __name__ == "__main__":
    sys.exit(main())
