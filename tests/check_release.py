"""Verify that the demo, its scene geometry and an optional APK use the same assets."""

import argparse
import hashlib
import json
import math
from pathlib import Path
import struct
from zipfile import ZipFile


ROOT = Path(__file__).resolve().parents[1]
ASSETS = ROOT / "assets"
SPLAT = struct.Struct("<6f8B")


def require(condition, message):
    if not condition:
        raise ValueError(message)


def check_scene(photo):
    slug = photo["id"]
    source = ASSETS / f"{slug}.jpg"
    folder = ASSETS / "scenes" / slug
    metadata = folder / "scene.json"
    geometry = folder / "scene.splat"
    info = json.loads(metadata.read_text())
    digest = hashlib.sha256(source.read_bytes()).hexdigest()
    require(photo["url"] == f"/assets/{source.name}", f"{slug} URL mismatch")
    require(digest == photo["sha256"] == info["sourceSha256"], f"{slug} source mismatch")
    data = geometry.read_bytes()
    require(hashlib.sha256(data).hexdigest() == info["splatSha256"], f"{slug} geometry digest mismatch")
    require(info["format"] == "splat32" and info["coordinateSystem"] == "opencv", f"{slug} unsupported scene")
    require(info["stride"] == SPLAT.size and info["count"] * SPLAT.size == len(data),
            f"{slug} record count/stride mismatch")
    require(info["camera"]["fx"] > 0 and info["camera"]["fy"] > 0, f"{slug} invalid camera")

    depths = []
    directional = 0
    for x, y, z, sx, sy, sz, red, green, blue, alpha, qw, qx, qy, qz in SPLAT.iter_unpack(data):
        require(all(map(math.isfinite, (x, y, z, sx, sy, sz))) and min(z, sx, sy, sz) > 0,
                f"{slug} invalid position or extent")
        norm = math.sqrt(sum(((q - 128) / 128) ** 2 for q in (qw, qx, qy, qz)))
        require(0.96 < norm < 1.04, f"{slug} invalid rotation")
        if alpha:
            depths.append(z)
            directional += max(sx, sy, sz) > min(sx, sy, sz) * 1.2
    require(len(depths) >= 1000 and directional > 0, f"{slug} has no usable surface")
    depths.sort()
    near = depths[len(depths) * 5 // 100]
    far = depths[len(depths) * 95 // 100]
    # With parallel cameras lateral disparity scales with inverse depth.
    # A coplanar photo card would have the same disparity at both quantiles.
    require(far > near * 1.05, f"{slug} has no meaningful depth separation")
    print(f"{slug:<10} {info['count']:>7,} Gaussians   near/far disparity ratio {far/near:.2f}")
    return [source, metadata, geometry]


def check_package(apk_path, files):
    content = {f"assets/{f.relative_to(ASSETS)}": f for f in files}
    content.update({f"assets/phone/{f.name}": f for f in (ROOT / "web" / "phone").iterdir()
                    if f.is_file() and f.suffix in {".html", ".js", ".css"} and ".test." not in f.name})
    with ZipFile(apk_path) as apk:
        entries = set(apk.namelist())
        for name, local in content.items():
            require(name in entries and apk.read(name) == local.read_bytes(), f"APK differs at {name}")
        required = {"lib/arm64-v8a/libphotoportal.so", "lib/arm64-v8a/libopenxr_loader.so"}
        require(required <= entries, f"APK missing libraries {required - entries}")
        require(any(name.endswith(".tflite") for name in entries), "APK missing the local depth model")
    print(f"APK matches {len(content)} source assets and contains the native XR libraries and depth model.")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--apk", type=Path)
    args = parser.parse_args()
    catalog = ASSETS / "catalog.json"
    photos = json.loads(catalog.read_text())["photos"]
    require([photo["id"] for photo in photos] == ["waterfall", "autumn", "snow", "georgia"],
            "Reference scene sequence changed")
    files = [catalog]
    for photo in photos:
        files.extend(check_scene(photo))
    if args.apk:
        files.extend((ASSETS / "audio").glob("*.m4a"))
        check_package(args.apk, files)


if __name__ == "__main__":
    main()
