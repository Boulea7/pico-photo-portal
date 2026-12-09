"""Exercise a calibrated two-layer fixture and optionally benchmark a prior surface.py."""

import argparse
import importlib.util
from pathlib import Path
import statistics
import sys
import time
import unittest

import numpy as np
from PIL import Image

HERE = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(HERE))
import surface
from generate import infer, read_photo


def pickets():
    width, height = 400, 300
    y, x = np.mgrid[:height, :width]
    mask = ((x + 0.5) + 0.19 * (y + 0.5)) % 31 < 4
    rgba = np.where(mask[..., None], [180, 119, 91, 255], [85, 109, 150, 255]).astype(np.uint8)
    y, x = np.mgrid[:256, :256]
    disparity = (((x + 0.5) * width / 256 + 0.19 * (y + 0.5) * height / 256) % 31 < 4).astype(np.float32)
    return Image.fromarray(rgba), disparity, mask


def edge_parallax(meta, payload, mask):
    records = np.frombuffer(payload, surface.ROW)
    # Only original observations have full opacity. The inferred strips behind them are separate.
    xyz = records["position"][records["rgba"][:, 3] == 255]
    cam = meta["camera"]
    u = np.rint(xyz[:, 0] / xyz[:, 2] * cam["fx"] + cam["cx"]).astype(int)
    v = np.rint(xyz[:, 1] / xyz[:, 2] * cam["fy"] + cam["cy"]).astype(int)
    depth = np.full(mask.shape, np.nan)
    depth[v, u] = xyz[:, 2]
    if not np.isfinite(depth).all():
        raise ValueError("Missing an observed pixel in the calibrated source view.")
    center = mask[1:-1, 1:-1]
    boundary = ((center != mask[1:-1, :-2]) | (center != mask[1:-1, 2:]) |
                (center != mask[:-2, 1:-1]) | (center != mask[2:, 1:-1]))
    truth = np.where(mask, 1.25, 7.0)
    error = cam["fx"] * 0.05 * np.abs(1 / depth - 1 / truth)
    return float(error[1:-1, 1:-1][boundary].mean())


def noisy_plane(version):
    dh, dw, height, width = 280, 380, 198, 268
    x = np.arange(dw)
    center = (x > dw * .18) & (x < dw * .82)
    noise = np.random.default_rng(12).normal(0, .009, (dh, dw)).astype(np.float32)
    disparity = np.where(x <= dw * .18, 0, np.where(x >= dw * .82, 1, .5)).astype(np.float32) + noise * center
    rgba = np.full((height, width, 4), [120, 130, 140, 255], dtype=np.uint8)
    camera = dict(width=width, height=height, fx=320, fy=320, cx=(width-1)/2, cy=(height-1)/2)
    depth = version.surface_depth(disparity, rgba)
    records, _ = version.observed_splats(depth, rgba, camera)
    region = (np.linspace(0, 1, width) > .25) & (np.linspace(0, 1, width) < .75)
    q = records["rotation"][:, region].astype(np.float64) - 128
    q /= np.linalg.norm(q, axis=-1, keepdims=True)
    normal_z = 1 - 2 * (q[..., 1]**2 + q[..., 2]**2)
    tilt = np.degrees(np.arccos(np.clip(np.abs(normal_z), 0, 1)))
    error = 320 * .05 * np.abs(1 / depth[:, region] - (.5 / 1.25 + .5 / 7))
    return float(error.mean()), float(np.percentile(tilt, 90))


def shallow_pickets(version, model_width=256, model_height=256):
    width, height = 400, 300

    def layers(w, h):
        y, x = np.mgrid[:h, :w]
        u, v = (x + .5) * width / w, (y + .5) * height / h
        bar = (u + .19 * v) % 31 < 4
        inverse = np.where(u < .18 * width, 0, np.where(u > .82 * width, 1, np.where(bar, .535, .5)))
        return inverse.astype(np.float32), bar

    truth, mask = layers(width, height)
    prediction, _ = layers(model_width, model_height)
    rgba = np.where(mask[..., None], [180, 119, 91, 255], [85, 109, 150, 255]).astype(np.uint8)
    depth = version.surface_depth(prediction, rgba)
    roi = mask & (np.arange(width) > .25 * width) & (np.arange(width) < .75 * width)
    target = 1 / 7 + truth[roi] * (1 / 1.25 - 1 / 7)
    return float(320 * .05 * np.abs(1 / depth[roi] - target).mean())


class EdgeTests(unittest.TestCase):
    def test_thin_foreground_reprojection_with_lateral_camera_motion(self):
        image, disparity, mask = pickets()
        meta, payload = surface.build_scene(image, disparity, "fixture")
        self.assertEqual(meta["provenance"]["observedCount"], mask.size)
        self.assertLessEqual(meta["count"], surface.MAX_SPLATS)
        self.assertLess(edge_parallax(meta, payload, mask), 1.0)

    def test_texture_does_not_change_a_smooth_inverse_depth_ramp(self):
        width = 91
        ramp = np.tile(np.arange(64, dtype=np.float32), (32, 1))
        rng = np.random.default_rng(3)
        rgba = rng.integers(0, 256, (47, width, 4), dtype=np.uint8)
        rgba[..., 3] = 255
        result = surface.guided_disparity(ramp, rgba, None, surface.color_crossings(rgba))
        expected = np.clip((np.arange(width) + .5) * 64 / width - .5, 0, 63)
        np.testing.assert_allclose(result, np.broadcast_to(expected, result.shape), atol=1e-5)

    def test_subpixel_noise_does_not_turn_a_flat_surface_into_steep_gaussians(self):
        parallax_mae, normal_p90 = noisy_plane(surface)
        self.assertLess(parallax_mae, .016)
        self.assertLess(normal_p90, 34)

    def test_a_shallow_depth_step_keeps_its_colored_silhouette(self):
        self.assertLess(shallow_pickets(surface), .025)
        self.assertLess(shallow_pickets(surface, 400, 300), .002)


def benchmark(baseline_path, rounds):
    spec = importlib.util.spec_from_file_location("baseline_surface", baseline_path)
    baseline = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(baseline)
    image, disparity, mask = pickets()
    versions = (("baseline", baseline), ("current", surface))
    for label, version in versions:
        meta, payload = version.build_scene(image, disparity, "fixture")
        print(f"{label} pickets: edge_mae_px={edge_parallax(meta, payload, mask):.5f} "
              f"observed={meta['provenance']['observedCount']} total={meta['count']}")
        parallax_mae, normal_p90 = noisy_plane(version)
        print(f"{label} noisy plane: parallax_mae_px={parallax_mae:.5f} normal_p90_degrees={normal_p90:.3f}")
        print(f"{label} shallow pickets: parallax_mae_px={shallow_pickets(version):.5f}")
    for path in sorted((HERE.parent / "assets").glob("*.jpg")):
        image = read_photo(path.read_bytes())
        disparity, guide = infer(image, return_guide=True)
        times = {label: [] for label, _ in versions}
        counts = {}
        for i in range(rounds + 1):
            for label, version in (versions if i % 2 == 0 else reversed(versions)):
                kwargs = {"guide": guide} if version is surface else {}
                start = time.perf_counter()
                meta, _ = version.build_scene(image, disparity, "fixture", **kwargs)
                elapsed = (time.perf_counter() - start) * 1000
                if i:
                    times[label].append(elapsed)
                counts[label] = meta["count"]
        for label, _ in versions:
            print(f"{label} {path.stem}: count={counts[label]} median_ms={statistics.median(times[label]):.3f}")


if __name__ == "__main__":
    if "--baseline" in sys.argv:
        parser = argparse.ArgumentParser(description="Compare CPU scene construction using the same prediction per photo.")
        parser.add_argument("--baseline", type=Path, required=True, help="previous depth_scene/surface.py")
        parser.add_argument("--rounds", type=int, default=7)
        args = parser.parse_args()
        if args.rounds < 1:
            parser.error("--rounds must be positive")
        benchmark(args.baseline, args.rounds)
    else:
        unittest.main()
