# Local photo reconstruction

The desktop relay turns one JPEG, PNG or WebP into camera-aligned 3D Gaussians. It matches incoming photo bytes against the sample catalog by SHA-256. Bundled photos open with their precomputed geometry. For other photos, the worker runs Depth Anything V2 Small on the host CPU and builds a thin anisotropic surface from the estimated inverse depth and original colors. [Sample catalog](../assets/catalog.json)

## Install and run

Run from the repository root on macOS or Linux. Setup uses `uv` when installed, or a Python 3.11–3.13 virtual environment. It obtains dependencies and the three pinned checkpoint files. Weights occupy about 99 MB in `$XDG_CACHE_HOME/pico-photo-portal/` (default `~/.cache/pico-photo-portal/`). Setup can also copy checkpoint files from an existing directory using `depth_scene/setup /path/to/checkpoint`. Every inference verifies the pinned file hashes and loads from disk.

```sh
depth_scene/setup
depth_scene/generate --input photo.jpg --output /tmp/photo-scene
depth_scene/generate --input - --output - < photo.jpg > /tmp/photo.pps
depth_scene/.venv/bin/python -m unittest discover -s depth_scene/tests -v
```

The directory form writes `scene.json` and `scene.splat`. The stream form returns four ASCII bytes `PPS1`, the little-endian uint32 UTF-8 JSON byte length, the JSON and the splat body. Source image bytes are the entire stdin. Diagnostics go to stderr. The generator supports an optional `--max-splats N` from 256 to 320000 and defaults to a total budget of 180000. The bound includes local occlusion support.

## Scene and camera

Each 32-byte record consists of the following fields. Float values are little endian.

| Byte offset | Type | Meaning |
| --- | --- | --- |
| 0 | 3 × float32 | OpenCV camera-space center, +X right, +Y down, +Z forward |
| 12 | 3 × float32 | Principal standard deviations in scene units |
| 24 | 4 × uint8 | Straight sRGB red, green, blue and opacity |
| 28 | 4 × uint8 | W, X, Y, Z quaternion. Subtract 128 from each component and normalize |

`camera.width` and `camera.height` describe the EXIF-oriented original image. Pixel-center indices start at zero. Project a center using `u = fx*x/z + cx` and `v = fy*y/z + cy`. A valid 35 mm-equivalent focal length in EXIF supplies the focal estimate. Otherwise the worker assumes a 64° field of view on the long image axis. The metadata records which estimate was used in `provenance.cameraIntrinsics`.

The front grid samples pixel-area colors after sRGB conversion. Where the predicted depth changes sharply, photo colors help weight nearby depth samples. Within a layer, the worker smooths small variations before estimating surface orientation. The two tangent axes come from the 3D derivatives of the observed surface. A limited one-sided derivative at a depth jump prevents a single elongated Gaussian from crossing the silhouette. A narrow strip behind an occluding edge reuses visible far-side colors. Records are ordered from far to near for the original camera. [Reprojection checks](tests/test_edges.py)

`sourceSha256` hashes the exact input file bytes. `splatSha256` hashes the binary body. `count` is the emitted record count, and `sourceCount` includes eligible occlusion samples before the budget cap. Bounds enclose splat centers. The three depth percentiles cover all emitted records. Provenance includes the weights digest and the observed and extrapolated record counts.

Depth is relative. The nominal 1.25–7 depth range makes small viewpoint shifts visible. Physical distances and hidden surfaces must be estimated from the single view. An image with constant predicted depth yields a plane. Large head translations or rotations can reveal holes, particularly in fine silhouettes, reflections and translucent water. A missing or corrupt checkpoint returns an error to the relay. The viewer can still display the source photo.

## Model attribution

Lihe Yang, Bingyi Kang, Zilong Huang, Zhen Zhao, Xiaogang Xu, Jiashi Feng and Hengshuang Zhao published Depth Anything V2. This worker uses their Small checkpoint in the Transformers format, published under Apache-2.0. The project distributes the generated sample scenes and its own geometry code. Setup fetches unchanged checkpoint files from revision `5426e4f0f36572d16453bbda7a8389317b1bef99`. [Official pinned checkpoint](https://huggingface.co/depth-anything/Depth-Anything-V2-Small-hf/tree/5426e4f0f36572d16453bbda7a8389317b1bef99) · [Upstream license statement](https://github.com/DepthAnything/Depth-Anything-V2/blob/a561b849ebae10a6f5ef49e26c83cbbcd36c71bf/README.md#license) · [Apache-2.0 text](./Depth-Anything-V2-Apache-2.0.txt)
