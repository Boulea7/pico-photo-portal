"""Lift a single observed RGB surface and its local footprint into camera space."""

import hashlib
import math

import numpy as np
from PIL import ExifTags, Image

from model_files import FILES, REPO, REVISION


ROW = np.dtype([
    ("position", "<f4", (3,)), ("scale", "<f4", (3,)),
    ("rgba", "u1", (4,)), ("rotation", "u1", (4,)),
])
assert ROW.itemsize == 32
ENGINE = "depth-anything-v2-small"
MAX_SPLATS = 180_000
NEAR, FAR = 1.25, 7.0


def grid_dimensions(width, height, budget):
    # Reserve the rest of the budget for disocclusions. Very wide panoramas
    # stay bounded even when one dimension amounts to a single sample.
    scale = min(1.0, math.sqrt(0.90 * budget / (width * height)), 1024 / max(width, height))
    gw, gh = max(1, int(width * scale)), max(1, int(height * scale))
    # A one-pixel short side rounds up, so enforce the product once more.
    front_budget = max(1, int(0.90 * budget))
    if gw >= gh:
        gw = min(gw, front_budget // gh)
    else:
        gh = min(gh, front_budget // gw)
    return gw, gh


def neighbors(image, distance=1):
    h, w = image.shape[:2]
    pads = [(distance, distance), (distance, distance)] + [(0, 0)] * (image.ndim - 2)
    padded = np.pad(image, pads, mode="edge")
    s = distance
    return (padded[s:s+h, :w], padded[s:s+h, 2*s:2*s+w],
            padded[:h, s:s+w], padded[2*s:2*s+h, s:s+w])


def sample_axis(source, target):
    coord = (np.arange(target, dtype=np.float32) + 0.5) * (source / target) - 0.5
    np.clip(coord, 0, source - 1, out=coord)
    first = coord.astype(np.intp)
    return first, np.minimum(first + 1, source - 1), coord - first.astype(np.float32)


def color_crossings(rgba):
    rgb = rgba[..., :3].astype(np.int16)
    crossings = []
    for axis in (0, 1):
        colors = np.moveaxis(rgb, axis, 0)
        change = np.max(np.abs(colors[1:] - colors[:-1]), axis=-1) > 36
        edge = np.pad(change, ((2, 2), (0, 0)))
        # Any appearance boundary inside the five-sample depth filter footprint.
        crossing = edge[:-3] | edge[1:-2] | edge[2:-1] | edge[3:]
        crossings.append(np.moveaxis(crossing, 0, axis))
    return crossings


def guided_disparity(disparity, rgba, image, crossings):
    height, width = rgba.shape[:2]
    if not np.isfinite(disparity).all():
        raise ValueError("Depth inference returned a non-finite value.")
    if disparity.shape == (height, width):
        return disparity
    # Pillow's downsampling kernel integrates over the destination footprint. Point
    # interpolation alone aliases high-frequency model noise into the surface normals.
    raw = np.array(Image.fromarray(disparity).resize((width, height), Image.Resampling.BILINEAR))
    # For severe reductions, prefilter samples that cannot be resolved by the output grid.
    dh, dw = disparity.shape
    sw, sh = min(dw, 2 * width), min(dh, 2 * height)
    if (dw, dh) != (sw, sh):
        disparity = np.asarray(Image.fromarray(disparity).resize((sw, sh), Image.Resampling.BILINEAR))
    y0, y1, wy = sample_axis(sh, height)
    x0, x1, wx = sample_axis(sw, width)
    a, b = disparity[y0[:, None], x0], disparity[y0[:, None], x1]
    c, d = disparity[y1[:, None], x0], disparity[y1[:, None], x1]

    # Use RGB only where the predicted footprint spans different depths. Texture on a
    # smooth surface should not move the geometry or pay the cost of a range filter.
    high = np.maximum(np.maximum(a, b), np.maximum(c, d))
    low = np.minimum(np.minimum(a, b), np.minimum(c, d))
    span = np.maximum(high, raw) - np.minimum(low, raw)
    strong_gap = .04 * np.ptp(disparity)
    weak_gap = .2 * strong_gap
    # A modest step can be real where the photo has a corresponding contour.
    # A linear depth ramp has no curvature, including on a highly textured wall.
    bends = np.zeros(disparity.shape, dtype=bool)
    bends[:, 1:-1] = np.abs(2 * disparity[:, 1:-1] - disparity[:, :-2] - disparity[:, 2:]) > weak_gap
    bends[1:-1] |= np.abs(2 * disparity[1:-1] - disparity[:-2] - disparity[2:]) > weak_gap
    bent = bends[y0[:, None], x0] | bends[y0[:, None], x1] | bends[y1[:, None], x0] | bends[y1[:, None], x1]
    separated = (span > strong_gap) | ((span > weak_gap) & bent & (crossings[0] | crossings[1]))
    iy, ix = np.nonzero(separated & (rgba[..., 3] > 0))
    if not len(iy):
        return raw
    if image is None:
        image = Image.fromarray(rgba)
    if image.size != (sw, sh):
        image = image.resize((sw, sh), Image.Resampling.BICUBIC)
    guide = np.asarray(image)

    def on_gray(pixels):
        # Match the neutral background used for alpha by the network preprocessor.
        values = pixels.astype(np.float32)
        return 127 + (values[:, :3] - 127) * (values[:, 3:4] / 255)

    target = on_gray(rgba[iy, ix])
    fx, fy = wx[ix], wy[iy]
    total = np.zeros_like(fx)
    mass = np.zeros_like(fx)
    for yy, w_y in ((y0[iy], 1 - fy), (y1[iy], fy)):
        for xx, w_x in ((x0[ix], 1 - fx), (x1[ix], fx)):
            delta = on_gray(guide[yy, xx]) - target
            scale = 1 + np.einsum("ij,ij->i", delta, delta) / 2400
            weight = (w_y * w_x) / (scale * scale)
            total += weight * disparity[yy, xx]
            mass += weight
    raw[iy, ix] = total / mass
    return raw


def surface_depth(disparity, rgba, image=None):
    visible = rgba[:, :, 3] > 0
    if not visible.any():
        raise ValueError("The image contains no visible pixels.")
    crossings = color_crossings(rgba)
    raw = guided_disparity(disparity, rgba, image, crossings)
    lo, hi = np.percentile(raw[visible], [0.5, 99.5])
    if hi - lo < max(1e-5, abs(hi) * 1e-4):
        return np.full(raw.shape, 3.0, dtype=np.float32)
    inverse = np.clip((raw - float(lo)) / float(hi - lo), 0, 1).astype(np.float32)
    # Model noise on a flat surface becomes large angular noise after differentiating depth.
    # A separable triangular filter averages within each layer; a crossing or alpha boundary
    # disables just the affected axis. Its symmetric weights retain a linear ramp.
    filtered = np.where(visible, inverse, -1)
    for axis in (1, 0):
        lines = np.moveaxis(filtered, axis, 0)
        padded = np.pad(lines, ((2, 2), (0, 0)), mode="edge")
        a, b, c, d, e = padded[:-4], padded[1:-3], padded[2:-2], padded[3:-1], padded[4:]
        low = np.minimum(np.minimum(a, b), np.minimum(d, e))
        high = np.maximum(np.maximum(a, b), np.maximum(d, e))
        span = np.maximum(c, high) - np.minimum(c, low)
        same_layer = (span < .045) & ((span < .012) | ~np.moveaxis(crossings[axis], axis, 0))
        smoothed = ((a + e) + 2 * (b + d) + 3 * c) / 9
        filtered = np.moveaxis(np.where(same_layer, smoothed, c), 0, axis)
    inverse = np.where(visible, filtered, inverse)
    return 1 / (1 / FAR + inverse * (1 / NEAR - 1 / FAR))


def limited_slope(center, before, after, pixel_footprint):
    a, b = center - before, after - center
    jump_a = np.abs(a) > center * 0.045
    jump_b = np.abs(b) > center * 0.045
    # At an occlusion use the tangent from the visible side. For smooth
    # neighbors minmod limits noise at peaks and never bridges opposite slopes.
    smooth = np.where(a * b > 0, np.sign(a) * np.minimum(np.abs(a), np.abs(b)), 0.0)
    slope = np.where(jump_a, np.where(jump_b, 0, b), np.where(jump_b, a, smooth))
    return np.clip(slope, -2.8 * pixel_footprint, 2.8 * pixel_footprint), jump_a | jump_b


def dot(a, b):
    return np.einsum("...i,...i->...", a, b)


def quaternion_bytes(axis_x, axis_y, axis_z):
    # Select the largest quaternion component before dividing. A grazing
    # surface can have small w, where the usual trace-only formula is unstable.
    r00, r10, r20 = np.moveaxis(axis_x, -1, 0)
    r01, r11, r21 = np.moveaxis(axis_y, -1, 0)
    r02, r12, r22 = np.moveaxis(axis_z, -1, 0)
    candidates = (
        (1 + r00 + r11 + r22, r21 - r12, r02 - r20, r10 - r01),
        (r21 - r12, 1 + r00 - r11 - r22, r01 + r10, r02 + r20),
        (r02 - r20, r01 + r10, 1 - r00 + r11 - r22, r12 + r21),
        (r10 - r01, r02 + r20, r12 + r21, 1 - r00 - r11 + r22),
    )
    diagonal = np.stack([row[idx] for idx, row in enumerate(candidates)], axis=-1)
    largest = np.argmax(diagonal, axis=-1)
    quat = np.empty_like(diagonal)
    for idx, row in enumerate(candidates):
        mask = largest == idx
        for col, component in enumerate(row):
            np.copyto(quat[..., col], component, where=mask)
    quat /= np.sqrt(dot(quat, quat))[..., None]
    np.negative(quat, out=quat, where=quat[..., :1] < 0)
    return np.clip(np.rint(128 + 128 * quat), 0, 255).astype(np.uint8)


def observed_splats(z, rgba, camera):
    gh, gw = z.shape
    step_x, step_y = camera["width"] / gw, camera["height"] / gh
    # A resized grid cell is centered between its two pixel edges. Image
    # intrinsics use the first pixel center as (0,0).
    u = (np.arange(gw, dtype=np.float32) + 0.5) * step_x - 0.5
    v = (np.arange(gh, dtype=np.float32) + 0.5) * step_y - 0.5
    ray_x, ray_y = np.meshgrid((u - camera["cx"]) / camera["fx"], (v - camera["cy"]) / camera["fy"])
    rays = np.stack((ray_x, ray_y, np.ones_like(z)), axis=-1)
    footprint_x, footprint_y = z * (step_x / camera["fx"]), z * (step_y / camera["fy"])
    # A transparent sample has no observed tangent to contribute at an alpha boundary.
    left, right, up, down = neighbors(np.where(rgba[..., 3] > 0, z, 0))
    dz_x, edge_x = limited_slope(z, left, right, footprint_x)
    dz_y, edge_y = limited_slope(z, up, down, footprint_y)
    tx, ty = rays * dz_x[..., None], rays * dz_y[..., None]
    tx[..., 0] += footprint_x
    ty[..., 1] += footprint_y
    tx *= np.where(edge_x, 0.77, 1)[..., None]
    ty *= np.where(edge_y, 0.77, 1)[..., None]

    # The two vectors are the camera-space Jacobian of the depth surface.
    # Diagonalizing its 2x2 Gram matrix gives the two principal standard
    # deviations, including foreshortening and off-axis perspective shear.
    aa, bb, ab = dot(tx, tx), dot(ty, ty), dot(tx, ty)
    angle = 0.5 * np.arctan2(2 * ab, aa - bb)
    sine, cosine = np.sin(angle)[..., None], np.cos(angle)[..., None]
    principal_x, principal_y = cosine * tx + sine * ty, -sine * tx + cosine * ty
    sx = np.sqrt(dot(principal_x, principal_x))
    sy = np.sqrt(dot(principal_y, principal_y))
    axis_x, axis_y = principal_x / sx[..., None], principal_y / sy[..., None]
    normal = np.cross(axis_x, axis_y)

    records = np.empty((gh, gw), dtype=ROW)
    records["position"] = rays * z[..., None]
    records["scale"] = 0.78 * np.stack((sx, sy, 0.19 * sy), axis=-1)
    records["rotation"] = quaternion_bytes(axis_x, axis_y, normal)
    records["rgba"] = rgba
    return records, rays


def background_support(records, rays, budget):
    z, rgba = records["position"][..., 2], records["rgba"]
    h, w = z.shape
    reach = min(10, max(1, round(min(h, w) * 0.024)))
    nearest = np.full(z.shape, reach + 1, dtype=np.uint8)
    donor = np.full(z.shape, -1, dtype=np.int32)
    # A narrow band behind a foreground edge can reuse the *observed* far
    # side. Never average foreground and background colors or expand beyond
    # the photo. A long camera translation can still reveal missing areas.
    for dy, dx in ((0, 1), (0, -1), (1, 0), (-1, 0)):
        adjacent = np.roll(z, (-dy, -dx), axis=(0, 1))
        edge = (z > adjacent * 1.10) & (rgba[..., 3] >= 224)
        if dy:
            edge[-1 if dy > 0 else 0, :] = False
        if dx:
            edge[:, -1 if dx > 0 else 0] = False
        yy, xx = np.nonzero(edge)
        if not len(yy):
            continue
        # Pick one pixel further inside the far surface if it remains compatible.
        off_y, off_x = np.clip(yy - dy, 0, h - 1), np.clip(xx - dx, 0, w - 1)
        farther = z[off_y, off_x]
        stable = (np.abs(farther - z[yy, xx]) <= 0.07 * z[yy, xx]) & (rgba[off_y, off_x, 3] >= 224)
        src_y, src_x = np.where(stable, off_y, yy), np.where(stable, off_x, xx)
        src_z = z[src_y, src_x]
        active = np.ones(len(yy), dtype=bool)
        for distance in range(1, reach + 1):
            y, x = yy + distance * dy, xx + distance * dx
            # Stop at the first end of the occluded band along each ray.
            active &= (y >= 0) & (y < h) & (x >= 0) & (x < w)
            y, x = np.clip(y, 0, h - 1), np.clip(x, 0, w - 1)
            active &= (src_z > 1.075 * z[y, x]) & (rgba[y, x, 3] >= 224)
            keep = active & (distance < nearest[y, x])
            nearest[y[keep], x[keep]] = distance
            donor[y[keep], x[keep]] = src_y[keep] * w + src_x[keep]

    targets = np.flatnonzero(donor >= 0)
    available = len(targets)
    if len(targets) > budget:
        # Keep coverage evenly distributed along silhouettes with a hard cap.
        targets = targets[np.linspace(0, len(targets) - 1, budget, dtype=int)]
    support = records.ravel()[donor.flat[targets]].copy()
    support["position"] = rays.reshape(-1, 3)[targets] * support["position"][:, 2:3]
    support["rgba"][:, 3] = 216
    return support, available


def photo_focal_length(image):
    # The 35mm-equivalent diagonal is invariant under EXIF orientation and pixel resizing.
    exif = image.getexif()
    tag = ExifTags.Base.FocalLengthIn35mmFilm
    equivalent = exif.get(tag)
    if equivalent is None and ExifTags.IFD.Exif in exif:
        equivalent = exif.get_ifd(ExifTags.IFD.Exif).get(tag)
    try:
        mm = float(equivalent)
    except (TypeError, ValueError, ZeroDivisionError, OverflowError):
        mm = 0
    if 4 <= mm <= 4000:
        return mm * math.hypot(*image.size) / math.hypot(36, 24), "exif-35mm-equivalent"
    return max(image.size) / (2 * math.tan(math.radians(32))), "assumed-64-degree-long-axis"


def build_scene(image, disparity, source_hash, budget=MAX_SPLATS, *, guide=None):
    width, height = image.size
    gw, gh = grid_dimensions(width, height, budget)
    rgba = np.array(image.resize((gw, gh), Image.Resampling.LANCZOS))
    z = surface_depth(disparity, rgba, image if guide is None else guide)
    focal, focal_source = photo_focal_length(image)
    camera = dict(width=width, height=height, fx=focal, fy=focal, cx=(width-1)/2, cy=(height-1)/2)
    grid, rays = observed_splats(z, rgba, camera)
    visible = rgba[..., 3] > 0
    observed = grid.ravel() if visible.all() else grid[visible]
    support, candidates = background_support(grid, rays, budget - len(observed))
    records = np.concatenate((observed, support))
    records = records[np.argsort(-records["position"][:, 2], kind="stable")]
    xyz = records["position"]
    p05, p50, p95 = np.percentile(xyz[:, 2], [5, 50, 95]).tolist()
    payload = records.tobytes()
    metadata = {
        "version": 1, "format": "splat32", "stride": 32, "count": len(records),
        "sourceCount": len(observed) + candidates, "sourceSha256": source_hash,
        "splatSha256": hashlib.sha256(payload).hexdigest(), "engine": ENGINE,
        "coordinateSystem": "opencv", "units": "relative", "colorSpace": "sRGB",
        "camera": camera, "bounds": {"min": [float(axis.min()) for axis in xyz.T],
                                     "max": [float(axis.max()) for axis in xyz.T]},
        "depth": {"p05": p05, "p50": p50, "p95": p95},
        "provenance": {
            "model": REPO, "revision": REVISION, "license": "Apache-2.0",
            "weightsSha256": FILES["model.safetensors"],
            "method": "monocular inverse depth and image-surface covariance", "cameraIntrinsics": focal_source,
            "grid": [gw, gh], "observedCount": len(observed), "backgroundSupportCount": len(support),
        },
        "limits": {
            "scale": "Single-view relative depth with unknown absolute scale.",
            "visibility": "Only the original view is observed. Narrow occlusion strips reuse nearby background colors.",
        },
    }
    return metadata, payload
