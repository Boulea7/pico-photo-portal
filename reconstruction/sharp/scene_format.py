"""Portable scene encoding for the research adapter. Coordinates remain in SHARP camera space."""

import hashlib
import json
import math
import struct

import numpy as np


RECORD = np.dtype([
    ("position", "<f4", (3,)), ("scale", "<f4", (3,)),
    ("rgba", "u1", (4,)), ("quaternion", "u1", (4,)),
])


def _sample_layer(indices, alpha, side, budget):
    """Pick one visible Gaussian near each cell center on SHARP's source-image grid."""
    if len(indices) <= budget:
        return indices, 1.0
    if budget == 0:
        return indices[:0], 1.0

    rows = math.isqrt(budget)
    base_cols, extra = divmod(budget, rows)
    local = indices % (side * side)
    v = ((local // side) + 0.5) * rows / side
    row = v.astype(np.intp)
    cols = base_cols + (row < extra)
    u = ((local % side) + 0.5) * cols / side
    col = u.astype(np.intp)
    cell = row * base_cols + np.minimum(row, extra) + col
    distance2 = (v - row - 0.5) ** 2 + (u - col - 0.5) ** 2
    priority = alpha[indices] / (1.0 + distance2)
    # Each cell needs one maximum. Keep source order for exact ties, as in a stable sort.
    best = np.full(budget, -np.inf)
    np.maximum.at(best, cell, priority)
    tied = priority == best[cell]
    winners = np.full(budget, len(alpha), dtype=np.intp)
    np.minimum.at(winners, cell[tied], indices[tied])
    return winners[winners < len(alpha)], side / math.sqrt(budget)


def _selection(valid, alpha, budget):
    indices = np.flatnonzero(valid)
    if len(indices) <= budget:
        return indices, np.ones((len(indices), 1), dtype=np.float32)

    # The pinned predictor flattens two square image grids in layer, row, column order.
    side = math.isqrt(len(valid) // 2)
    if 2 * side * side != len(valid):
        raise ValueError("Unexpected SHARP layer dimensions.")
    split = indices.searchsorted(side * side)
    front, back = indices[:split], indices[split:]
    front_mass = np.sqrt(alpha[front]).sum(dtype=np.float64)
    back_mass = np.sqrt(alpha[back]).sum(dtype=np.float64)
    share = round(budget * front_mass / (front_mass + back_mass))
    front_budget = min(len(front), max(budget - len(back), share))
    front, front_scale = _sample_layer(front, alpha, side, front_budget)
    back, back_scale = _sample_layer(back, alpha, side, budget - front_budget)
    widening = np.r_[np.full(len(front), front_scale), np.full(len(back), back_scale)]
    return np.r_[front, back], widening.astype(np.float32)[:, None]


def pack_scene(gaussians, width, height, focal_px, source_hash, budget):
    """Encode activated SHARP tensors rather than reinterpreting the logarithms in a PLY."""
    if budget < 1:
        raise ValueError("The compact scene budget must be positive.")

    def array(tensor, channels):
        return tensor.detach().cpu().numpy().reshape(-1, channels)

    xyz = array(gaussians.mean_vectors, 3)
    scale = array(gaussians.singular_values, 3)
    color = array(gaussians.colors, 3)
    quat = array(gaussians.quaternions, 4)
    alpha = array(gaussians.opacities, 1).ravel()
    norm = np.linalg.norm(quat, axis=1)
    valid = (np.isfinite(xyz).all(axis=1) & (xyz[:, 2] > 0) &
             np.isfinite(scale).all(axis=1) & (scale > 0).all(axis=1) &
             np.isfinite(color).all(axis=1) & np.isfinite(norm) & (norm > 1e-8) &
             np.isfinite(alpha) & (alpha > 0.5 / 255))
    if not valid.any():
        raise ValueError("The prediction contained no visible finite Gaussians.")

    keep, widening = _selection(valid, alpha, budget)
    records = np.empty(len(keep), dtype=RECORD)
    records["position"] = xyz[keep]
    records["scale"] = scale[keep]
    # Unprojection returns the SVD axes largest first. Widen the surface footprint
    # to cover decimated samples and preserve thickness along the shortest axis.
    records["scale"][:, :2] *= widening
    linear = np.clip(color[keep], 0, 1)
    srgb = np.where(linear <= 0.0031308, 12.92 * linear, 1.055 * linear ** (1 / 2.4) - 0.055)
    records["rgba"][:, :3] = np.rint(srgb * 255).astype(np.uint8)
    records["rgba"][:, 3] = np.rint(np.clip(alpha[keep], 0, 1) * 255).astype(np.uint8)
    rotation = quat[keep] / norm[keep, None]
    records["quaternion"] = np.clip(np.rint(128 + 128 * rotation), 0, 255).astype(np.uint8)

    positions = records["position"]
    p05, p50, p95 = np.quantile(positions[:, 2], [0.05, 0.50, 0.95]).tolist()
    metadata = {
        "version": 1, "engine": "apple-sharp", "format": "splat32", "stride": RECORD.itemsize,
        "count": len(keep), "sourceCount": len(xyz), "sourceSha256": source_hash,
        "splatSha256": hashlib.sha256(memoryview(records).cast("B")).hexdigest(),
        "coordinateSystem": "opencv", "units": "meters", "colorSpace": "sRGB",
        "camera": {"width": width, "height": height, "fx": focal_px, "fy": focal_px,
                   "cx": width / 2, "cy": height / 2},
        "bounds": {"min": positions.min(axis=0).tolist(), "max": positions.max(axis=0).tolist()},
        "depth": {"p05": p05, "p50": p50, "p95": p95},
        "provenance": {"codeRepository": "https://github.com/apple-aiml-research/ml-sharp",
                       "codeRevision": "aed6527499ef91cba3b54c18d49a870f25947190",
                       "checkpoint": "researcher-supplied",
                       "modelLicense": "Apple Machine Learning Research Model License Agreement"},
    }
    return records, metadata


def json_bytes(metadata):
    return json.dumps(metadata, separators=(",", ":"), allow_nan=False).encode("utf-8")


def write_frame(stream, records, metadata):
    header = json_bytes(metadata)
    stream.write(struct.pack("<4sI", b"PPS1", len(header)))
    stream.write(header)
    stream.write(memoryview(records).cast("B"))
