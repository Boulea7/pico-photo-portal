import hashlib
import io
import json
import math
import os
from pathlib import Path
import struct
import subprocess
import sys
import tempfile
import unittest

import numpy as np
from PIL import ExifTags, Image

HERE = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(HERE))
from generate import read_photo, write_directory
from model_files import FILES, model_directory
from surface import ROW, background_support, build_scene, grid_dimensions, observed_splats, photo_focal_length


class SurfaceTests(unittest.TestCase):
    def test_sloping_surface_has_rotated_thin_axis(self):
        y, x = np.mgrid[:11, :15]
        z = (2 + 0.018*x + 0.013*y).astype(np.float32)
        rgba = np.full((*z.shape, 4), 255, dtype=np.uint8)
        camera = dict(width=15, height=11, fx=40, fy=40, cx=7, cy=5)
        records, _ = observed_splats(z, rgba, camera)
        point = records[5, 7]
        np.testing.assert_allclose(point["position"], [0, 0, z[5, 7]], atol=1e-6)
        q = point["rotation"].astype(float) - 128
        w, x, y, zq = q / np.linalg.norm(q)
        normal = np.array([2*(x*zq+w*y), 2*(y*zq-w*x), 1-2*(x*x+y*y)])
        spacing = point["position"][2] / 40
        expected = np.cross([spacing, 0, 0.018], [0, spacing, 0.013])
        self.assertGreater(normal @ (expected / np.linalg.norm(expected)), 0.999)
        self.assertGreater(point["scale"][1], 4 * point["scale"][2])

    def test_depth_steps_do_not_stretch_foreground_into_background(self):
        z = np.full((24, 40), 1.5, dtype=np.float32)
        z[:, 20:] = 6
        rgba = np.full((*z.shape, 4), [255, 0, 0, 255], dtype=np.uint8)
        rgba[:, 20:] = [0, 0, 255, 255]
        camera = dict(width=40, height=24, fx=40, fy=40, cx=19.5, cy=11.5)
        grid, rays = observed_splats(z, rgba, camera)
        self.assertLess(grid["scale"][:, 19].max(), 0.04)
        support, available = background_support(grid, rays, 800)
        self.assertGreater(available, 0)
        self.assertTrue((support["position"][:, 2] == 6).all())
        self.assertTrue((support["position"][:, 0] < 0).all())
        self.assertTrue((support["rgba"][:, :3] == [0, 0, 255]).all())

    def test_thin_images_and_transparency_respect_budget(self):
        for size in [(32768, 1), (1, 32768), (1, 1), (2048, 3), (3, 2048)]:
            gw, gh = grid_dimensions(*size, 256)
            self.assertLessEqual(gw * gh, 256)
            self.assertGreaterEqual(min(gw, gh), 1)
            meta, body = build_scene(Image.new("RGBA", size, "navy"), np.ones((4, 8), np.float32), "abc", 256)
            self.assertEqual(len(body), meta["count"] * ROW.itemsize)
            rows = np.frombuffer(body, ROW)
            self.assertTrue(np.isfinite(rows["position"]).all())
            self.assertTrue((rows["scale"] > 0).all())
        with self.assertRaisesRegex(ValueError, "visible"):
            build_scene(Image.new("RGBA", (8, 8)), np.ones((4, 4), np.float32), "abc")

    def test_applies_exif_orientation_and_equivalent_focal_length(self):
        raw = io.BytesIO()
        exif = Image.Exif()
        exif[274] = 6
        exif[ExifTags.IFD.Exif] = {ExifTags.Base.FocalLengthIn35mmFilm: 50}
        Image.new("RGB", (15, 7)).save(raw, format="JPEG", exif=exif)
        image = read_photo(raw.getvalue())
        self.assertEqual(image.size, (7, 15))
        meta, _ = build_scene(image, np.ones((4, 4), np.float32), "abc")
        self.assertAlmostEqual(meta["camera"]["fx"], 50 * math.hypot(7, 15) / math.hypot(36, 24))
        self.assertEqual(meta["provenance"]["cameraIntrinsics"], "exif-35mm-equivalent")
        self.assertEqual(photo_focal_length(Image.new("RGBA", (7, 15)))[1], "assumed-64-degree-long-axis")

    def test_failed_manifest_publication_restores_previous_body(self):
        with tempfile.TemporaryDirectory() as output:
            directory = Path(output)
            (directory / "scene.splat").write_bytes(b"previous")
            (directory / "scene.json").mkdir()
            with self.assertRaises(OSError):
                write_directory(directory, b"{}", b"replacement")
            self.assertEqual((directory / "scene.splat").read_bytes(), b"previous")

    @unittest.skipUnless(all((model_directory()/name).is_file() for name in FILES), "run depth_scene/setup")
    def test_local_model_file_and_stream_agree(self):
        source = HERE.parent / "assets" / "waterfall.jpg"
        data = source.read_bytes()
        command = [str(HERE / "generate"), "--max-splats", "2048"]
        # An unavailable proxy ensures this normal entry point can work offline.
        env = {**os.environ, "http_proxy": "http://127.0.0.1:1", "https_proxy": "http://127.0.0.1:1"}
        with tempfile.TemporaryDirectory() as output:
            subprocess.run(command + ["--input", str(source), "--output", output], env=env, check=True)
            result = subprocess.run(command + ["--input", "-", "--output", "-"], input=data, env=env,
                                    capture_output=True, check=True).stdout
            self.assertEqual(result[:4], b"PPS1")
            end = 8 + struct.unpack_from("<I", result, 4)[0]
            self.assertEqual(result[8:end], (Path(output)/"scene.json").read_bytes())
            self.assertEqual(result[end:], (Path(output)/"scene.splat").read_bytes())
            meta = json.loads(result[8:end])
            self.assertEqual(meta["sourceSha256"], hashlib.sha256(data).hexdigest())
            self.assertEqual(meta["splatSha256"], hashlib.sha256(result[end:]).hexdigest())
            self.assertEqual(len(result) - end, 32 * meta["count"])
            self.assertLess(meta["depth"]["p05"], meta["depth"]["p95"])


if __name__ == "__main__":
    unittest.main()
