import hashlib
import io
import json
import math
from pathlib import Path
import struct
import subprocess
import sys
import tempfile
import textwrap
import unittest

import numpy as np
from PIL import Image
from plyfile import PlyData
from sharp.utils.gaussians import Gaussians3D
import torch


ADAPTER = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ADAPTER))
from generate import read_photo, save_directory
from scene_format import _sample_layer, pack_scene, write_frame


def fixture(side=4):
    # Two manually constructed layers. None of the tests creates a predictor or loads weights.
    y, x = torch.meshgrid(torch.arange(side), torch.arange(side), indexing="ij")
    xy = torch.stack([x.flatten(), y.flatten()], dim=1).float()
    count = side * side
    near = torch.column_stack((xy, torch.ones(count)))
    far = torch.column_stack((xy * 2, torch.full((count,), 2.0)))
    return Gaussians3D(
        mean_vectors=torch.cat([near, far])[None],
        singular_values=torch.tensor([0.3, 0.2, 0.01]).repeat(1, 2 * count, 1),
        quaternions=torch.tensor([1.0, 0.0, 0.0, 0.0]).repeat(1, 2 * count, 1),
        colors=torch.tensor([0.2158605, 0.0, 1.0]).repeat(1, 2 * count, 1),
        opacities=torch.full((1, 2 * count), 0.5),
    )


class ResearchAdapterTests(unittest.TestCase):
    def setUp(self):
        self.gaussians = fixture()
        self.digest = "a" * 64

    def pack(self, budget=100):
        return pack_scene(self.gaussians, 80, 48, 61.5, self.digest, budget)

    def test_record_layout_and_camera(self):
        records, meta = self.pack()
        position_scale_rgba_wxyz = struct.unpack("<6f8B", records[0].tobytes())
        np.testing.assert_allclose(position_scale_rgba_wxyz[:6], [0, 0, 1, 0.3, 0.2, 0.01])
        self.assertEqual(position_scale_rgba_wxyz[6:], (128, 0, 255, 128, 255, 128, 128, 128))
        self.assertEqual(meta["camera"], {"width": 80, "height": 48, "fx": 61.5, "fy": 61.5,
                                          "cx": 40.0, "cy": 24.0})
        self.assertEqual(meta["depth"], {"p05": 1.0, "p50": 1.5, "p95": 2.0})
        self.assertEqual(meta["bounds"], {"min": [0, 0, 1], "max": [6, 6, 2]})
        self.assertEqual(meta["sourceSha256"], self.digest)

    def test_frame_can_be_split_without_a_filesystem(self):
        records, meta = self.pack()
        output = io.BytesIO()
        write_frame(output, records, meta)
        data = output.getvalue()
        magic, size = struct.unpack("<4sI", data[:8])
        decoded = json.loads(data[8:8 + size])
        self.assertEqual(magic, b"PPS1")
        self.assertEqual(decoded, meta)
        self.assertEqual(data[8 + size:], records.tobytes())
        self.assertEqual(len(data) - 8 - size, decoded["count"] * 32)
        self.assertEqual(decoded["splatSha256"], hashlib.sha256(data[8 + size:]).hexdigest())

    def test_cli_stdin_stdout_preserves_the_frame_when_libraries_print(self):
        # Replace only the neural network call. Exercise the real decoder, encoder and CLI pipes.
        runner = textwrap.dedent("""
            import os, sys
            from pathlib import Path
            adapter = Path(sys.argv.pop(1))
            sys.path[:0] = [str(adapter), str(adapter / 'tests')]
            import generate
            from test_adapter import fixture
            def fixture_prediction(*args):
                os.write(1, b'library diagnostic')
                os.write(2, b'private-token-in-location')
                return fixture(), 'cpu'
            generate.predict = fixture_prediction
            sys.exit(generate.main())
        """)
        image = io.BytesIO()
        Image.new("RGB", (12, 8), "red").save(image, format="PNG")
        with tempfile.TemporaryDirectory() as job:
            marker = Path(job) / "synthetic-only"
            marker.touch()
            result = subprocess.run([sys.executable, "-IB", "-c", runner, str(ADAPTER),
                "--input", "-", "--output", "-", "--checkpoint", str(marker)],
                input=image.getvalue(), capture_output=True, check=True)
            self.assertEqual(list(Path(job).iterdir()), [marker])
        self.assertEqual(result.stderr, b"")
        magic, size = struct.unpack("<4sI", result.stdout[:8])
        self.assertEqual(magic, b"PPS1")
        meta = json.loads(result.stdout[8:8 + size])
        self.assertEqual(meta["sourceSha256"], hashlib.sha256(image.getvalue()).hexdigest())
        self.assertEqual(len(result.stdout), 8 + size + meta["count"] * 32)

    def test_rotated_ellipsoid_wxyz_fields_survive_quantization(self):
        # A positive quarter turn about y maps local +x toward camera -z.
        self.gaussians.quaternions[0, 0] = torch.tensor([math.sqrt(0.5), 0, math.sqrt(0.5), 0])
        records, _ = self.pack()
        quat = (records["quaternion"][0].astype(float) - 128) / 128
        quat /= np.linalg.norm(quat)
        w, x, y, z = quat
        rotated_x = [1-2*(y*y+z*z), 2*(x*y+w*z), 2*(x*z-w*y)]
        np.testing.assert_allclose(rotated_x, [0, 0, -1], atol=0.01)

    def test_sampling_covers_both_layers_and_preserves_thin_axis(self):
        records, meta = self.pack(8)
        self.assertEqual(meta["sourceCount"], 32)
        self.assertEqual(meta["count"], 8)
        self.assertEqual(sorted(records["position"][:, 2]), [1.0] * 4 + [2.0] * 4)
        np.testing.assert_allclose(records["scale"][:, 0], 0.6)
        np.testing.assert_allclose(records["scale"][:, 2], 0.01)

    def test_sparse_cells_keep_the_first_equal_priority_sample(self):
        indices = np.arange(64)
        occupied = indices[(indices % 8 < 4) | (indices // 8 >= 4)]
        chosen, widening = _sample_layer(occupied, np.ones(64, dtype=np.float32), 8, 4)
        np.testing.assert_array_equal(chosen, [9, 41, 45])
        self.assertEqual(widening, 4)

    def test_removes_invalid_or_transparent_rows(self):
        self.gaussians.mean_vectors[0, 0, 2] = -1
        self.gaussians.singular_values[0, 1, 0] = float("nan")
        self.gaussians.opacities[0, 2] = 0.0
        self.gaussians.quaternions[0, 3] = 0.0
        records, meta = self.pack()
        self.assertEqual((len(records), meta["sourceCount"]), (28, 32))
        self.assertTrue(np.isfinite(records["position"]).all())

    def test_official_ply_contains_full_model_fields_and_intrinsics(self):
        records, meta = self.pack(8)
        with tempfile.TemporaryDirectory() as root:
            target = Path(root) / "output"
            target.mkdir()
            save_directory(target, self.gaussians, records, meta)
            ply = PlyData.read(target / "scene.ply")
            self.assertEqual(len(ply["vertex"]), 32)
            np.testing.assert_allclose(ply["vertex"]["scale_0"], math.log(0.3), rtol=1e-5)
            np.testing.assert_allclose(ply["vertex"]["opacity"], 0.0)
            np.testing.assert_allclose(ply["vertex"]["f_dc_0"] * math.sqrt(1 / (4 * math.pi)) + 0.5,
                                       128 / 255, rtol=1e-5)
            np.testing.assert_allclose(ply["intrinsic"]["intrinsic"], [61.5, 0, 40, 0, 61.5, 24, 0, 0, 1])
            np.testing.assert_equal(ply["image_size"]["image_size"], [80, 48])
            self.assertEqual((target / "scene.splat").read_bytes(), records.tobytes())
            self.assertEqual(json.loads((target / "scene.json").read_bytes()), meta)

    def test_jpeg_orientation_focal_fallback_and_original_digest(self):
        photo = io.BytesIO()
        exif = Image.Exif()
        exif[274] = 6
        Image.new("RGB", (12, 8), "red").save(photo, format="JPEG", exif=exif)
        source = photo.getvalue()
        decoded, focal, digest = read_photo(io.BytesIO(source))
        self.assertEqual(decoded.shape, (12, 8, 3))
        self.assertAlmostEqual(focal, 30 * math.hypot(8, 12) / math.hypot(36, 24))
        self.assertEqual(digest, hashlib.sha256(source).hexdigest())

    def test_cli_rejects_missing_checkpoint_without_echoing_private_paths(self):
        result = subprocess.run([sys.executable, "-IB", str(ADAPTER / "generate.py"),
            "--input", "private-token-in-location", "--output", "-", "--checkpoint",
            str(ADAPTER / "unavailable-private-token")], capture_output=True)
        self.assertNotEqual(result.returncode, 0)
        self.assertEqual(result.stdout, b"")
        self.assertIn(b"local SHARP research checkpoint", result.stderr)
        self.assertNotIn(b"private-token", result.stderr)


if __name__ == "__main__":
    unittest.main()
