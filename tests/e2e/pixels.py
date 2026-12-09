# /// script
# requires-python = ">=3.11,<3.15"
# dependencies = ["numpy>=1.26", "opencv-python-headless>=4.9", "Pillow>=10"]
# ///
"""Check actual compositor pixels against spatial geometry and export at captured wall time."""
import json
import subprocess
import sys
from pathlib import Path

import cv2
import numpy as np
from PIL import Image


def read(path):
    image = cv2.imread(str(path), cv2.IMREAD_COLOR)
    if image is None:
        raise ValueError(f"Unreadable image {path.name}")
    return image


def encode(folder, frames, interval, destination, expected_size, audio=None, audio_offset=0):
    start, end = interval
    preceding = [f for f in frames if f["t"] <= start]
    selected = [dict(preceding[-1] if preceding else frames[0], t=start)]
    selected.extend(f for f in frames if start < f["t"] < end)
    lines = ["ffconcat version 1.0"]
    for index, frame in enumerate(selected):
        with Image.open(folder / frame["file"]) as picture:
            assert picture.size == expected_size, f"Viewport changed in {folder.name}"
        stop = selected[index + 1]["t"] if index + 1 < len(selected) else end
        lines.extend([f"file '{frame['file']}'", "option framerate 1000", f"duration {stop-frame['t']:.6f}"])
    lines.extend([f"file '{selected[-1]['file']}'", "option framerate 1000"])
    listing = folder / "timed.ffconcat"
    listing.write_text("\n".join(lines) + "\n")
    command = ["ffmpeg", "-hide_banner", "-loglevel", "error", "-y", "-f", "concat", "-safe", "0", "-i", str(listing)]
    if audio:
        command += ["-ss", f"{audio_offset:.6f}", "-i", str(audio), "-map", "0:v:0", "-map", "1:a:0",
                    "-c:a", "aac", "-b:a", "160k", "-af", "apad"]
    else:
        command += ["-an"]
    subprocess.run([*command, "-vf", "fps=30,setsar=1", "-t", f"{end-start:.6f}",
                    "-map_metadata", "-1", "-c:v", "libx264", "-preset", "fast", "-crf", "17",
                    "-pix_fmt", "yuv420p", "-movflags", "+faststart", str(destination)], check=True)
    deltas = np.diff([f["t"] for f in selected])
    return {"sourceFrames": len(selected), "sourceMedianIntervalMs": round(float(np.median(deltas)) * 1000, 2),
            "durationSeconds": round(end-start, 3), "width": expected_size[0], "height": expected_size[1]}


def audio_checks(audio, assets, marks, audio_start):
    rate = 24000

    def decode(path):
        data = subprocess.check_output(["ffmpeg", "-hide_banner", "-loglevel", "error", "-i", str(path),
                                        "-map", "0:a:0", "-ac", "1", "-ar", str(rate), "-f", "f32le", "pipe:1"])
        return np.frombuffer(data, dtype="<f4")

    mixed = decode(audio)
    start = lambda value: max(0, int((value-audio_start)*rate))
    levels = {}
    for name, a, b in (("waterfall", marks["released"]+.4, marks["side"]), ("snow", marks["touchRelease"]+.3, marks["end"])):
        clip = mixed[start(a):start(b)]
        rms = np.sqrt(np.mean(clip**2))
        assert rms > .001, f"Page mix is silent in {name}"
        levels[name + "RmsDbfs"] = round(float(20*np.log10(rms)), 2)
    for cue, a, b in (("grab", marks["staged"], marks["lifted"]+.35),
                      ("release", marks["released"]-.4, marks["released"]+.55)):
        reference = decode(assets / (cue + ".m4a"))
        waveform = mixed[start(a):start(b)+len(reference)].copy()
        correlation = cv2.matchTemplate(waveform.reshape(1, -1), reference.reshape(1, -1), cv2.TM_CCOEFF_NORMED)[0]
        index = int(np.argmax(correlation))
        score = float(correlation[index])
        assert score > .40, f"The recorded mix lacks the {cue} cue (correlation {score:.3f})"
        levels[cue + "WaveformCorrelation"] = round(score, 4)
        levels[cue + "PeakSeconds"] = round(a - marks["start"] + index/rate, 3)
    return levels


def geometry(scene):
    meta = json.loads((scene / "scene.json").read_text())
    cam = meta["camera"]
    # Standard .splat records hold float32 centres in their first 12 of 32 bytes.
    points = np.fromfile(scene / "scene.splat", dtype="<f4").reshape(-1, 8)[:, :3]
    assert len(points) == meta["count"]
    x, y, z = points.T
    u = (cam["fx"] * x / z + cam["cx"] + 0.5) / cam["width"]
    v = (cam["fy"] * y / z + cam["cy"] + 0.5) / cam["height"]
    uv = np.stack([u, v], axis=1)
    mask = np.isfinite(uv).all(axis=1) & (uv > 0.09).all(axis=1) & (uv < 0.91).all(axis=1) & (z > 0)
    return uv[mask], z[mask], cam["width"] / cam["height"]


def rect(box, aspect):
    x, y, width, height = box
    w, h = min(width, height * aspect) * 0.92, min(height, width / aspect) * 0.92
    return np.array([x + (width-w)/2, y + (height-h)/2]), np.array([w, h])


def project(uv, box, aspect, shape):
    start, size = rect(box, aspect)
    xy = np.rint(start + uv * size).astype(int)
    return np.clip(xy[:, 1], 0, shape[0]-1), np.clip(xy[:, 0], 0, shape[1]-1)


def reveal(folder, frames, marks, uv, z, aspect, front, background, box):
    # Each source point receives its depth label from the actual reconstruction.
    # Foreground appearance is measured solely from full browser output frames.
    py, px = project(uv, box, aspect, front.shape)
    target = front[py, px].astype(float)
    near, far = z <= np.quantile(z, .27), z >= np.quantile(z, .73)
    centre_distance = np.linalg.norm((uv - .5) * np.array([aspect, 1]), axis=1)
    reliable = (centre_distance > .14) & (py < front.shape[0] * .78)
    measurements = []
    t0 = marks["released"]
    for frame in frames:
        elapsed = frame["t"] - t0
        if not .30 <= elapsed <= 1.58 or frame.get("phase") != "placed":
            continue
        frame_image = read(folder / frame["file"])
        cy, cx = project(uv, frame["box"], aspect, frame_image.shape)
        baseline = background[cy, cx].astype(float)
        delta = target - baseline
        energy = np.sum(delta * delta, axis=1)
        useful = reliable & (energy > 45**2)
        assert min((near & useful).sum(), (far & useful).sum()) > 100, "Missing depth-labelled pixel samples"
        sample = frame_image[cy, cx].astype(float) - baseline
        alpha = np.clip(np.sum(sample * delta, axis=1) / np.maximum(energy, 1), 0, 1)
        measurements.append({"elapsed": round(elapsed, 4), "file": frame["file"],
                             "near": round(float(np.median(alpha[near & useful])), 4),
                             "far": round(float(np.median(alpha[far & useful])), 4)})
    early = [m for m in measurements if .55 <= m["elapsed"] <= 1.00]
    assert len(early) >= 3, "Need multiple independent compositor frames in the reveal interval"
    gap = float(np.median([m["near"] - m["far"] for m in early]))
    assert gap > .20, f"Near and far pixels appeared together (median early separation {gap:.3f})"
    chosen = min(early, key=lambda m: abs(m["elapsed"] - .87))
    return {"nearFarMedianGap": round(gap, 4), "samples": measurements, "chosen": chosen}


def disparity(uv, z, aspect, box, front, side, background):
    gray = lambda image: cv2.cvtColor(image, cv2.COLOR_BGR2GRAY)
    origin, extent = rect(box, aspect)
    changed = np.linalg.norm(front.astype(float) - background.astype(float), axis=2) > 45
    mask = (changed * 255).astype(np.uint8)
    sift = cv2.SIFT_create(nfeatures=7500, contrastThreshold=.016)
    front_points, des1 = sift.detectAndCompute(gray(front), mask)
    side_points, des2 = sift.detectAndCompute(gray(side), None)
    matches = cv2.BFMatcher(cv2.NORM_L2).knnMatch(des1, des2, k=2)
    pairs = [a for a, b in matches if a.distance < .71 * b.distance]
    p = np.array([front_points[m.queryIdx].pt for m in pairs])
    q = np.array([side_points[m.trainIdx].pt for m in pairs])
    p_uv = (p - origin) / extent
    valid = (p_uv > .11).all(axis=1) & (p_uv < .89).all(axis=1) & (np.abs(p[:, 1] - q[:, 1]) < extent[1] * .16)
    p, q, p_uv = p[valid], q[valid], p_uv[valid]
    # Lookup the source depth at each matched *pixel feature*. No target-view
    # coordinates from the renderer participate in correspondence estimation.
    xy = np.rint(uv * 255).astype(np.int32)
    table = np.full((256, 256), np.inf, np.float32)
    np.minimum.at(table, (xy[:, 1], xy[:, 0]), z)
    table = cv2.erode(table, np.ones((5, 5), np.uint8))
    lookup = np.rint(p_uv * 255).astype(np.int32)
    depth = table[lookup[:, 1], lookup[:, 0]]
    near = np.isfinite(depth) & (depth <= np.quantile(z, .38))
    far = np.isfinite(depth) & (depth >= np.quantile(z, .62))
    assert min(near.sum(), far.sum()) >= 8, f"Insufficient matched features, near={near.sum()} far={far.sum()}"
    dx = q[:, 0] - p[:, 0]
    near_dx, far_dx = float(np.median(dx[near])), float(np.median(dx[far]))
    # A single flat card seen from two cameras admits one homography. Fit to
    # half of the distant features and measure both held-out groups.
    far_indices = np.flatnonzero(far)
    train, held_out = far_indices[::2], far_indices[1::2]
    model, _ = cv2.findHomography(p[train], q[train], cv2.RANSAC, 2.0)
    assert model is not None
    predicted = cv2.perspectiveTransform(p.reshape(-1, 1, 2), model).reshape(-1, 2)
    residual = np.linalg.norm(q-predicted, axis=1)
    near_err, far_err = float(np.median(residual[near])), float(np.median(residual[held_out]))
    assert abs(near_dx - far_dx) > 4.0, f"No differential horizontal motion ({near_dx:.1f}, {far_dx:.1f})"
    assert near_err > far_err + 2.0, f"One flat plane explains both depths ({near_err:.1f}, {far_err:.1f})"
    return {"nearMatchedFeatures": int(near.sum()), "farMatchedFeatures": int(far.sum()),
            "nearMedianDxPx": round(near_dx, 2), "farMedianDxPx": round(far_dx, 2),
            "nearHomographyErrorPx": round(near_err, 2), "heldOutFarHomographyErrorPx": round(far_err, 2)}


def main(run, share, repository):
    report = json.loads((run / "result.json").read_text())
    result, marks = report["result"], report["marks"]
    streams = {role: json.loads((run / role / "frames.json").read_text()) for role in ("desktop", "phone")}
    uv, depth, aspect = geometry(repository / "assets/scenes/waterfall")
    front, side, background = (read(run / (key + ".png")) for key in ("front", "side", "lifted"))
    p = result["projection"]
    box = [p[k] for k in ("x", "y", "width", "height")]
    near = reveal(run / "desktop", streams["desktop"], marks, uv, depth, aspect, front, background, box)
    motion = disparity(uv, depth, aspect, box, front, side, background)
    (run / "pixel-oracle.json").write_text(json.dumps({"reveal": near, "parallax": motion}, indent=2))
    output = share
    # Native browser screenshots retain their pixels. The mid-reveal still is
    # one real compositor frame, losslessly transcribed from its capture JPEG.
    for name, image in (("01-photo", read(run / "staged-phone.png")),
                        ("02-near-first", read(run / "desktop" / near["chosen"]["file"])),
                        ("03-parallax", side)):
        assert cv2.imwrite(str(output / (name + ".png")), image)
    interval = (marks["start"], marks["end"])
    audio = run / "page-mix.wav"
    timing = {"source": "Two independent headless Ego browser compositors at their original wall-clock speed.",
              "eventsSeconds": {key: round(t-marks["start"], 3) for key, t in marks.items()}}
    audio_offset = 0
    if audio.is_file():
        audio_offset = marks["start"] - result["audioStartedAt"]
        assert 0 <= audio_offset < 2, "Unexpected audio and video start-clock difference"
        timing["audio"] = {"source": "Viewer's live Web Audio master; phone video is silent.",
                           "trimmedLeadSeconds": round(audio_offset, 4),
                           **audio_checks(audio, repository / "assets/audio", marks, result["audioStartedAt"])}
    for role, size in (("desktop", (1280, 720)), ("phone", (390, 844))):
        timing[role] = encode(run / role, streams[role], interval, share / (role + ".mp4"), size,
                              audio if role == "desktop" and audio.is_file() else None, audio_offset)
    (share / "timing.json").write_text(json.dumps(timing, indent=2))


if __name__ == "__main__":
    main(*(Path(s).resolve() for s in sys.argv[1:]))
