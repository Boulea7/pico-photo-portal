#!/usr/bin/env python3
"""Replay synthetic poses through the app's GLES renderer and measure its eye buffers.

Requires Python 3, Pillow, NumPy, a C++17 compiler, GLES3/EGL and ffmpeg (video).
On Linux use EGL_PLATFORM=surfaceless; on macOS pass --angle to the host EGL/GLES
dylibs and --ndk to an installed NDK for Khronos headers.
"""

import argparse
from datetime import datetime, timezone
import hashlib
import json
import math
import os
from pathlib import Path
import platform
import struct
import subprocess
import sys
from tempfile import TemporaryDirectory

import numpy as np
from PIL import Image, ImageDraw, ImageFont


HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[1]
NATIVE = ROOT / 'android/app/src/main/cpp'
W, H = 640, 512
FOCAL = W * 1.08 / 2
IPD = .064
EYE_OFFSET = .013
PHONE = (-.14, -.18, -.46)
PICKUP = (-.025, -.18, -.45)
HELD_A = (-.075, -.036, -.54)
HELD_B = (.040, -.018, -.56)
RELEASE = 4.2
BUILD_INPUTS = ('scene_renderer.cpp', 'scene_renderer.h', 'scene_shaders.h', 'scene_cloud.h',
                'scene_math.h', 'phone_alignment.h', 'phone_alignment.cpp')


def sha(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def build(work, args):
    env = os.environ.copy()
    flags = []
    if sys.platform == 'darwin':
        ndk = args.ndk or Path(env.get('ANDROID_NDK_HOME', ''))
        headers = list(ndk.glob('toolchains/llvm/prebuilt/*/sysroot/usr/include'))
        if not headers or not args.angle or not (args.angle / 'libEGL.dylib').is_file():
            raise RuntimeError('macOS requires --ndk and --angle with host ANGLE EGL/Metal')
        for package in ('GLES3', 'EGL', 'KHR'):
            (work / package).symlink_to(headers[0] / package, target_is_directory=True)
        flags += ['-I', str(work), '-L', str(args.angle)]
        env['DYLD_LIBRARY_PATH'] = str(args.angle)
    else:
        env.setdefault('EGL_PLATFORM', 'surfaceless')
    binary = work / 'offscreen'
    subprocess.run([env.get('CXX', 'c++'), '-std=c++17', '-O2', '-pthread', *flags,
                    '-I', str(NATIVE), str(HERE / 'offscreen.cpp'), str(NATIVE / 'scene_renderer.cpp'),
                    str(NATIVE / 'phone_alignment.cpp'), '-lEGL', '-lGLESv2', '-o', str(binary)], check=True)
    return binary, env


def synthetic_fixture(folder):
    photo = Image.new('RGBA', (64, 48), (155, 155, 155, 255))
    camera = dict(width=640, height=480, fx=600, fy=600, cx=320, cy=240)
    records = bytearray()
    # Two textured analytical targets in OpenCV coordinates, at known unequal
    # depths. Distinct channels allow correspondences without trusting model internals.
    for depth, center, rgb in ((.8, -.17, (247, 40, 25)), (1.6, .18, (25, 232, 246))):
        for row in range(-6, 7):
            for col in range(-8, 9):
                size = .011 * depth
                rgbv = tuple(round(c * (.76 if (col + row) % 4 == 0 else 1)) for c in rgb)
                records.extend(struct.pack('<6f8B', (center + .012*col)*depth, .012*row*depth, depth,
                                           size, size, .003*depth, *rgbv, 254, 255, 128, 128, 128))
    (folder / 'scene.splat').write_bytes(records)
    return photo, camera, {'engine': 'synthetic two-depth control', 'count': len(records)//32}


def real_sample(folder, name, depth_tags):
    image = ROOT / 'assets' / (name + '.jpg')
    model = ROOT / 'assets/scenes' / name
    meta = json.loads((model / 'scene.json').read_text())
    if meta['format'] != 'splat32' or meta['sourceSha256'] != sha(image):
        raise RuntimeError(f'{name} image/scene hash or format mismatch')
    splat = model / 'scene.splat'
    if splat.stat().st_size != 32 * meta['count'] or ('splatSha256' in meta and meta['splatSha256'] != sha(splat)):
        raise RuntimeError(f'{name} truncated splat asset')
    sample_info = {'engine': meta['engine'], 'count': meta['count'],
                   'source_sha256': sha(image), 'splat_sha256': sha(splat)}
    if depth_tags:
        records = np.fromfile(splat, dtype='uint8').reshape(-1, 32)
        depth = records[:,8:12].copy().view('<f4').ravel()
        low, high = np.percentile(depth, [15, 85])
        records[:,24:27] = [60, 60, 60]
        records[depth <= low,24:27] = [249, 23, 23]
        records[depth >= high,24:27] = [18, 235, 249]
        records.tofile(folder / 'scene.splat')
        sample_info['recolored_depth_percentiles'] = [float(low), float(high)]
    else:
        (folder / 'scene.splat').symlink_to(splat.resolve())
    with Image.open(image) as source:
        photo = source.convert('RGBA')
    return photo, meta['camera'], sample_info


class Replay:
    def __init__(self, binary, env, folder, name, depth_tags=False):
        self.folder = folder
        photo, camera, self.asset = (synthetic_fixture(folder) if name == 'control'
                                     else real_sample(folder, name, depth_tags))
        (folder / 'photo.rgba').write_bytes(photo.tobytes())
        dimensions = [*photo.size, *(camera[k] for k in ('width', 'height', 'fx', 'fy', 'cx', 'cy'))]
        (folder / 'dimensions.txt').write_text(' '.join(map(str, dimensions)))
        self.process = subprocess.Popen([str(binary), str(folder)], env=env, text=True,
                                        stdin=subprocess.PIPE, stdout=subprocess.PIPE)
        self.gpu = self.process.stdout.readline().strip()
        if not self.gpu.startswith('ready '):
            self.process.wait()
            raise RuntimeError('Failed to initialize production shaders / GLES, see renderer stderr')
        self.gpu = self.gpu.removeprefix('ready ')

    def command(self, *parts, prefix='ok'):
        p = self.process
        p.stdin.write(' '.join(map(str, parts)) + '\n')
        p.stdin.flush()
        response = p.stdout.readline().strip()
        if not response.startswith(prefix):
            raise RuntimeError(f'Native renderer failed during {parts[0]}: {response}')
        return response

    def frame(self, t, *, head=0, grab=None, hand=None, pinch=False, passthrough=True, aim=False):
        self.command('frame', round(t, 6), head, int(passthrough), int(grab is not None),
                     *(grab or (0, 0, 0)), int(hand is not None), *(hand or (0, 0, 0)), int(pinch), int(aim))

    def optical(self, t, point, *, pinch=False, **kwargs):
        palm = (point[0]+.017, point[1]-.076, point[2]+.011)
        self.frame(t, grab=point, hand=palm, pinch=pinch, **kwargs)

    def eye(self, head=0, side=0):
        self.command('eye', head + side*IPD/2, side*EYE_OFFSET)
        buf = np.fromfile(self.folder / 'eye.rgba', dtype=np.uint8)
        return buf.reshape(H, W, 4)[::-1].copy()

    def events(self):
        return self.command('events', prefix='events').split()[1:]

    def close(self):
        self.process.stdin.close()
        self.process.stdout.close()
        if self.process.wait():
            raise RuntimeError('Native renderer exited with an error')


def calibrate(r):
    r.command('phase', 0, 0)
    r.frame(.01)
    if r.events():
        raise AssertionError('Unexpected gesture on startup')
    x, y, z = PHONE
    corners = [(x-.04, y+.025, z), (x+.04, y+.025, z), (x+.04, y-.025, z)]
    for i, corner in enumerate(corners):
        t = .10 + i*.45
        r.optical(t, corner)
        for delta in (.03, .16, .30):
            r.optical(t+delta, corner, pinch=True)
        r.optical(t+.36, corner)
    if r.events():
        raise AssertionError('A calibration pinch started a scene')


def srgb_to_linear(rgb):
    return np.where(rgb <= .04045, rgb/12.92, ((rgb+.055)/1.055)**2.4)


def linear_to_srgb(rgb):
    return np.where(rgb <= .0031308, rgb*12.92, 1.055*np.maximum(rgb, 0)**(1/2.4)-.055)


# Plain matte for visibility in JPEG/MP4. PNGs preserve the native framebuffer.
def composite(rgba):
    pixels = rgba.astype(np.float32) / 255
    matte = srgb_to_linear(np.array([.135, .151, .166], dtype=np.float32))
    linear = srgb_to_linear(pixels[:,:,:3]) + (1 - pixels[:,:,3:4]) * matte
    return Image.fromarray(np.rint(np.clip(linear_to_srgb(linear), 0, 1) * 255).astype('uint8'))


def label_font(size):
    try:
        return ImageFont.truetype('DejaVuSans.ttf', size)
    except OSError:
        return ImageFont.load_default(size=size)


def panel(eyes, labels):
    canvas = Image.new('RGB', (W*len(eyes), H+34), (22, 24, 27))
    draw = ImageDraw.Draw(canvas)
    for i, (rgba, label) in enumerate(zip(eyes, labels)):
        canvas.paste(composite(rgba), (i*W, 0))
        draw.text((i*W+12, H+7), label, font=label_font(16), fill=(232, 234, 237))
    return canvas


def save_raw(folder, name, rgba):
    Image.fromarray(rgba).save(folder / (name + '.png'))


def eye_pair(r, folder, stem, head=0):
    left, right = r.eye(head, -1), r.eye(head, 1)
    save_raw(folder, stem+'-left', left)
    save_raw(folder, stem+'-right', right)
    panel([left, right], ['L  /  native offscreen GLES', 'R  /  native offscreen GLES']).save(
        folder / (stem + '-stereo.jpg'), quality=94)
    return left, right


def visible(a):
    return a[:,:,3] > 24


def colored(a, near):
    red, green, blue = np.moveaxis(a[:,:,:3].astype('int16'), 2, 0)
    return (visible(a) & ((red > 2*green) & (red > 2*blue) if near else
                          (blue > 2*red) & (green > 2*red)))


def center(mask):
    y, x = np.nonzero(mask)
    if not x.size:
        raise AssertionError('No visible pixels for a required target')
    return np.array([x.mean(), y.mean()])


def grab_sequence(r, folder):
    r.optical(1.60, PICKUP, aim=True)
    r.optical(1.65, PICKUP, pinch=True, aim=True)
    lift = r.events()
    if lift != ['lift,1,701']:
        raise AssertionError(f'Calibrated side-of-photo pickup: {lift}')
    times = (.04, .42, .90)
    pull = []
    for delta in times:
        r.optical(1.65+delta, PICKUP, pinch=True, aim=True)
        image = r.eye()
        save_raw(folder, f'lift-{delta:.2f}', image)
        mask = visible(image)
        ys, xs = np.nonzero(mask)
        stats = dict(offset_s=delta, colored_pixels=int(mask.sum()), center_xy_px=center(mask).tolist(),
                     alpha_sum=int(image[:,:,3].sum()),
                     x_span_px=[int(xs.min()), int(xs.max())], y_span_px=[int(ys.min()), int(ys.max())])
        pull.append(stats)
    held = []
    for t, point, name in ((2.90, HELD_A, 'held-A'), (3.40, HELD_B, 'held-B')):
        r.optical(t, point, pinch=True)
        image = r.eye()
        save_raw(folder, name, image)
        held.append(center(visible(image)))
    # Return to exactly the +0.90 s pinch pose. Reading the raw framebuffer
    # here also catches a remnant buried entirely inside the tracked finger.
    r.optical(3.50, PICKUP, pinch=True, aim=True)
    image = r.eye()
    save_raw(folder, 'held-1.85', image)
    ys, xs = np.nonzero(visible(image))
    late_hold = dict(offset_s=1.85, width_px=int(np.ptp(xs))+1 if len(xs) else 0,
                     height_px=int(np.ptp(ys))+1 if len(ys) else 0, alpha_sum=int(image[:,:,3].sum()))
    r.optical(3.75, HELD_B, pinch=True)
    r.optical(RELEASE, HELD_B)
    placed = r.events()
    if not placed or placed[-1] != 'place,2,701' or set(placed[:-1]) != {'move,1,701'}:
        raise AssertionError(f'Open-hand release: {placed}')
    return {'pickup': lift, 'release': placed, 'lift': pull, 'late_hold': late_hold,
            'held_centers_xy_px': [p.tolist() for p in held],
            'held_dx_px': float(held[1][0] - held[0][0])}


def control_measurements(early, before, left, right, shifted):
    depths = {}
    for key, near in (('near', True), ('far', False)):
        coords = [center(colored(a, near)).tolist() for a in (left, right, before, shifted)]
        disparity = coords[0][0] - coords[1][0] - W*EYE_OFFSET
        motion = coords[2][0] - coords[3][0]
        depths[key] = dict(left_right_center_shifted_xy_px=coords, disparity_px=disparity,
                           uncorrected_disparity_px=coords[0][0]-coords[1][0],
                           x_motion_12cm_px=motion, inferred_distance_m=FOCAL*IPD/disparity,
                           early_colored_pixels=int(colored(early, near).sum()),
                           full_colored_pixels=int(colored(before, near).sum()))
    return depths


def photo_correspondences(before, left, right, shifted):
    """Track real image patches independently along the known horizontal epipolar lines."""
    def luminance(rgba):
        return rgba[:,:,:3].astype('float32') @ np.array([.299, .587, .114], dtype='float32')

    def best(target, patch, x, y, low, high):
        radius = 5
        start, stop = max(radius, x+low), min(W-radius, x+high+1)
        if stop-start < 5:
            return None
        strip = target[y-radius:y+radius+1, start-radius:stop+radius].T
        windows = np.lib.stride_tricks.sliding_window_view(strip, 2*radius+1, axis=0)
        windows = windows - windows.mean(axis=(1, 2), keepdims=True)
        denom = np.sqrt((windows*windows).sum(axis=(1, 2)) * (patch*patch).sum())
        scores = (windows*patch).sum(axis=(1, 2)) / np.maximum(denom, 1.e-6)
        k = int(scores.argmax())
        if scores[k] < .93 or k in (0, len(scores)-1):
            return None
        other = np.ones(len(scores), dtype=bool)
        other[max(0,k-2):k+3] = False
        if other.any() and scores[k] - scores[other].max() < .018:
            return None
        return k + start

    base, luma_l, luma_r, translated = map(luminance, (before, left, right, shifted))
    tracks = []
    for y in range(14, H-14, 13):
        for x in range(14, W-14, 13):
            if before[y-5:y+6, x-5:x+6, 3].min() < 160:
                continue
            patch = base[y-5:y+6, x-5:x+6]
            if patch.std() < 10:
                continue
            patch = patch - patch.mean()
            xl = best(luma_l, patch, x, y, 0, 90)
            xr = best(luma_r, patch, x, y, -90, 0)
            xh = best(translated, patch, x, y, -190, -2)
            if None in (xl, xr, xh):
                continue
            disparity = xl - xr - W*EYE_OFFSET
            if disparity <= 2 or abs((xl+xr)/2 - x) > 2:
                continue
            if abs((x - xh) - disparity*.12/IPD) > 2.7:
                continue
            tracks.append(dict(center_xy_px=[x, y], left_x_px=xl, right_x_px=xr, translated_x_px=xh,
                               disparity_px=round(disparity, 3), motion_px=x-xh))
    tracks.sort(key=lambda p: p['disparity_px'])
    if len(tracks) < 5:
        return {'count': len(tracks)}
    return {'count': len(tracks), 'far_p10': tracks[len(tracks)//10],
            'near_p90': tracks[(len(tracks)-1)*9//10]}


def mark_photo_matches(folder, left, right, matches):
    if 'near_p90' not in matches:
        return
    ys, xs = np.nonzero((left[:,:,3] > 16) | (right[:,:,3] > 16))
    crop = (max(0, xs.min()-15), max(0, ys.min()-15), min(W, xs.max()+16), min(H, ys.max()+16))
    pair = []
    for image, eye in ((left,'left'), (right,'right')):
        picture = composite(image)
        draw = ImageDraw.Draw(picture)
        for key, short, ink in (('near_p90','N','#ffb83d'), ('far_p10','F','#6feae6')):
            track = matches[key]
            x, y = track[eye+'_x_px'], track['center_xy_px'][1]
            draw.ellipse((x-5,y-5,x+5,y+5), outline='black', width=3)
            draw.ellipse((x-5,y-5,x+5,y+5), outline=ink, width=1)
            draw.text((x+6, y-10), short, font=label_font(13), fill=ink, stroke_width=1, stroke_fill='black')
        picture = picture.crop(crop)
        pair.append(picture.resize((480, round(480*picture.height/picture.width)), Image.Resampling.LANCZOS))
    sheet = Image.new('RGB', (960, pair[0].height+37), (22,24,27))
    sheet.paste(pair[0], (0,0))
    sheet.paste(pair[1], (480,0))
    caption = (f'Left and right eye  /  matched crop  |  '
               f'N: {matches["near_p90"]["disparity_px"]:.2f} px     F: {matches["far_p10"]["disparity_px"]:.2f} px'
               '  (original eye pixels)')
    ImageDraw.Draw(sheet).text((12,pair[0].height+8), caption, fill='white', font=label_font(15))
    sheet.save(folder / 'measured-disparity.jpg', quality=95)


def occlusion(r, folder, baseline, left, right, target):
    results = {}
    images = [baseline]
    paths = ('front', 'behind')
    for i, (name, d) in enumerate(zip(paths, (.38, 4.0))):
        # Put the same palm center on the exact target ray at both distances.
        pos = ((target[0]+.5-W/2)*d/FOCAL, -(target[1]+.5-H/2)*d/FOCAL, -d)
        r.frame(7.0+i*.1, grab=pos, hand=pos)
        im = r.eye()
        lost = (baseline[:,:,3] > 100) & (im[:,:,3] <= 4)
        results[name] = {'palm_m': pos, 'opaque_to_clear_pixels': int(lost.sum()),
                         'changed_rgba_pixels': int(np.any(im != baseline, axis=2).sum())}
        save_raw(folder, name+'-hand-center', im)
        images_lr = eye_pair(r, folder, name+'-hand')
        for eye_name, no_hand, with_hand in zip(('left','right'), (left,right), images_lr):
            results[name][eye_name] = {
                'opaque_to_clear_pixels': int(((no_hand[:,:,3] > 100) & (with_hand[:,:,3] <= 4)).sum()),
                'changed_rgba_pixels': int(np.any(no_hand != with_hand, axis=2).sum())}
        images.append(im)
    panel(images, ['Baseline  /  center eye', 'Synthetic 26-joint hand  /  0.38 m',
                   'Synthetic 26-joint hand  /  4.0 m']).resize((1200, 341), Image.Resampling.LANCZOS).save(
        folder / 'hand-depth-comparison.jpg', quality=94)
    return results


def measure(r, folder, control):
    calibrate(r)
    stats = grab_sequence(r, folder)
    release_frames = []
    for dt in (.05, .25, .62, .80, 1.22, 1.90):
        r.frame(RELEASE+dt)
        frame = r.eye()
        save_raw(folder, f'release-{dt:.2f}', frame)
        release_frames.append(frame)
    early, before = release_frames[2], release_frames[-1]
    stats['release'] = {'local_event': stats['release'],
                        'visible_pixels': [int(visible(a).sum()) for a in release_frames],
                        'offsets_s': [.05, .25, .62, .80, 1.22, 1.90]}
    left, right = eye_pair(r, folder, 'placed')
    r.frame(6.25, head=.12)
    shifted = r.eye(.12)
    save_raw(folder, 'translated-12cm-center', shifted)
    r.frame(6.4, grab=(.7, -.28, -.35), hand=(.7, -.28, -.35))
    fixed = r.eye()
    stats['stationary_changed_pixels_after_hand_and_head_return'] = int(np.any(before != fixed, axis=2).sum())
    stats['translated_changed_pixels'] = int(np.any(before != shifted, axis=2).sum())
    alpha = before[:,:,3]
    stats['placed_alpha_pixels'] = {
        'transparent': int((alpha == 0).sum()), 'partial': int(((alpha > 0) & (alpha < 255)).sum()),
        'opaque': int((alpha == 255).sum())}
    if control:
        stats['layers'] = control_measurements(early, before, left, right, shifted)
        target = center(colored(before, True))
    else:
        stats['real_photo_patch_matches'] = photo_correspondences(before, left, right, shifted)
        mark_photo_matches(folder, left, right, stats['real_photo_patch_matches'])
        y, x = np.nonzero(before[:,:,3] > 175)
        if not len(x):
            raise AssertionError('No opaque real reconstruction in framebuffer')
        closest = np.argmin((x-W/2)**2 + (y-H/2)**2)
        target = (float(x[closest]), float(y[closest]))
    stats['occlusion'] = occlusion(r, folder, before, left, right, target)
    peel = stats['lift']
    x = [stage['center_xy_px'][0] for stage in peel]
    extent = [stage['x_span_px'][1]-stage['x_span_px'][0] for stage in peel]
    late_hold = stats['late_hold']
    expected_dx = FOCAL * (HELD_B[0]/-HELD_B[2] - HELD_A[0]/-HELD_A[2])
    checks = {
        'photo_peels_and_converges_at_pinch': x[0]+12 < x[1] < x[2]-15 and extent[1] > max(extent[0], extent[2])+12,
        'sustained_pinch_leaves_a_faint_visible_remnant': (
            0 < late_hold['width_px'] <= .35*(extent[-1]+1) and
            0 < late_hold['alpha_sum'] < .15*peel[-1]['alpha_sum']),
        'hand_carried_seed': abs(stats['held_dx_px'] - expected_dx) < 5,
        'anchored_after_hand_move_and_head_return': stats['stationary_changed_pixels_after_hand_and_head_return'] == 0,
        'head_translation_changes_scene': stats['translated_changed_pixels'] > 1000,
        'front_hand_uncovers_passthrough': stats['occlusion']['front']['opaque_to_clear_pixels'] > 140,
        'behind_hand_preserves_scene': stats['occlusion']['behind']['changed_rgba_pixels'] == 0,
        'both_eyes_respect_hand_depth': all(
            stats['occlusion']['front'][eye]['opaque_to_clear_pixels'] > 140 and
            stats['occlusion']['behind'][eye]['changed_rgba_pixels'] == 0 for eye in ('left','right')),
        'left_eye_differs_from_right_eye': np.any(left != right).item(),
    }
    if control:
        n, f = stats['layers']['near'], stats['layers']['far']
        checks.update(
            near_first=n['early_colored_pixels'] > 100 and f['early_colored_pixels'] == 0 and f['full_colored_pixels'] > 100,
            depth_dependent_stereo=n['disparity_px'] > f['disparity_px'] + 2 and f['disparity_px'] > 5,
            depth_dependent_translation=n['x_motion_12cm_px'] > f['x_motion_12cm_px'] + 5,
            motion_matches_stereo=all(abs(d['x_motion_12cm_px'] - d['disparity_px']*.12/IPD) < 1.3 for d in (n, f)),
        )
    else:
        matches = stats['real_photo_patch_matches']
        checks['real_photo_depth_dependent_stereo_and_motion'] = (
            matches['count'] >= 5 and matches['near_p90']['disparity_px'] > matches['far_p10']['disparity_px'] + 2
            and matches['near_p90']['motion_px'] > matches['far_p10']['motion_px'])
    stats['checks'] = checks
    stats['asset'] = r.asset
    stats['gl'] = r.gpu
    return stats


def tagged_reveal(r, folder):
    # Recolor *only* RGB in a temporary copy. All real positions, opacities,
    # scales, orientations and draw order remain those of the measured asset.
    calibrate(r)
    r.optical(1.60, PICKUP, aim=True)
    r.optical(1.65, PICKUP, pinch=True, aim=True)
    r.optical(3.4, HELD_B, pinch=True)
    r.optical(RELEASE, HELD_B)
    if r.events() != ['lift,1,701', 'move,1,701', 'place,2,701']:
        raise AssertionError('Depth-tagged input did not reach its placed state')
    frames, layers = [], []
    for dt in (.62, 1.9):
        r.frame(RELEASE + dt)
        im = r.eye()
        frames.append(im)
        layers.append({'offset_s': dt, 'near_red_pixels': int(colored(im, True).sum()),
                       'far_cyan_pixels': int(colored(im, False).sum())})
    panel(frames, ['Diagnostic depth colors  /  release +0.62 s',
                   'Red = nearest 15%; cyan = farthest 15%  /  +1.90 s']).save(
        folder / 'tagged-depth-reveal.jpg', quality=94)
    return {'source_z_p15_p85': r.asset['recolored_depth_percentiles'], 'frames': layers}


def movie(r, folder):
    # The opaque-VR virtual handset is visible in this clip. The flat matte is
    # added only when encoding. Individual eye pixels are measured before encoding.
    calibrate(r)
    fps, frames = 24, 144
    def encoder(name, size):
        return subprocess.Popen(['ffmpeg', '-v', 'error', '-y', '-f', 'rawvideo', '-pixel_format', 'rgb24',
            '-video_size', size, '-framerate', str(fps), '-i', 'pipe:0', '-an', '-c:v', 'libx264',
            '-pix_fmt', 'yuv420p', '-crf', '17', '-preset', 'veryfast', '-movflags', '+faststart',
            str(folder / (name+'.mp4'))], stdin=subprocess.PIPE)
    mono = encoder('native-center-motion', f'{W}x{H}')
    pair = encoder('native-stereo-motion', f'{2*W}x{H}')
    try:
        for i in range(frames):
            t, head = i/fps, 0
            if t < .55:
                r.optical(2+t, PICKUP, passthrough=False)
            elif t < 2.2:
                k = min(1., max(0., (t-1.12)/.90))
                k = k*k*(3-2*k)
                point = tuple(p+(q-p)*k for p,q in zip(PICKUP, HELD_B))
                r.optical(2+t, point, pinch=True, passthrough=False, aim=True)
            else:
                if t > 3.9:
                    head = .13 * math.sin((t-3.9)/2.1 * math.tau)
                r.frame(2+t, head=head, passthrough=False)
                # Releasing an optical grab requires a tracked open hand.
                if i == math.ceil(2.2*fps):
                    r.optical(2+t+.0001, HELD_B, passthrough=False)
            l, center_image, right = (composite(r.eye(head, s)) for s in (-1, 0, 1))
            stereo = Image.new('RGB', (2*W, H))
            stereo.paste(l, (0, 0))
            stereo.paste(right, (W, 0))
            mono.stdin.write(center_image.tobytes())
            pair.stdin.write(stereo.tobytes())
        gestures = r.events()
        if (not gestures or gestures[0] != 'lift,1,701' or gestures[-1] != 'place,2,701'
                or set(gestures[1:-1]) != {'move,1,701'}):
            raise AssertionError(f'Movie gesture sequence: {gestures}')
    finally:
        mono.stdin.close()
        pair.stdin.close()
        rc = [mono.wait(), pair.wait()]
        if any(rc):
            raise RuntimeError(f'ffmpeg exit codes {rc}')


def check_clip(path, width):
    stream = json.loads(subprocess.check_output(['ffprobe', '-v', 'error', '-count_frames', '-select_streams',
        'v:0', '-show_entries', 'stream=width,height,avg_frame_rate,duration,nb_read_frames', '-of', 'json',
        str(path)]))['streams'][0]
    decoded = subprocess.check_output(['ffmpeg', '-v', 'error', '-i', str(path), '-map', '0:v:0',
                                       '-f', 'framemd5', '-'], text=True)
    hashes = [line.rsplit(',', 1)[1].strip() for line in decoded.splitlines() if not line.startswith('#')]
    if (stream['width'] != width or stream['height'] != H or stream['avg_frame_rate'] != '24/1' or
            stream['nb_read_frames'] != '144' or len(set(hashes)) < 75):
        raise AssertionError(f'Incomplete or static video: {stream}')
    return dict(stream=stream, unique_decoded_frames=len(set(hashes)), sha256=sha(path))


def write_summary(out, report):
    info = report['samples']
    labels = {'waterfall': '洞穴瀑布', 'autumn': '秋日长椅', 'snow': '雪夜街道', 'georgia': '格鲁吉亚山道'}
    count = sum(len(s['checks']) for s in info.values())
    passed = sum(sum(s['checks'].values()) for s in info.values())
    lines = ['# 原生双目离屏验收', '',
             f'{passed}/{count} 项像素检查通过。每眼 640 × 512，瞳距 64 mm，头部横移 120 mm。'
             '校准坐标、每眼位姿、右手 26 个关节、捏合状态与时间均由脚本提供。实际照片使用随项目发布的 Depth Anything V2 Small 单图重建。',
             '', '当前运行直接编译 Android 的 scene_renderer.cpp、GLSL、phone_alignment.cpp，在 EGL pbuffer 的 sRGB8 + 24 位深度附件绘制。'
             f'渲染驱动为 {next(iter(info.values()))["gl"]}。运行时间为 {report["captured_utc"]}。'
             ' [原始数值、输入与生产源码 SHA-256](results.json)', '',
             '真机光学追踪、PICO 透视、显示延迟、实际手机配准误差和室内物体遮挡仍需佩戴实测。', '']
    if any(n in info for n in labels):
        lines.extend(['## 实际样片', '',
            '左右眼与平移后的中心眼独立匹配纹理块。表中近、远分别取通过三视图一致性检查的视差第 90、10 百分位点。'
            '视差扣除了双眼合成投影主点间的 8.32 px。横移量来自第三次渲染的像素匹配。', '',
            '| 样片 | 一致纹理块 | 近/远视差 px | 近/远横移 px | 中眼前手镂空像素 | 中眼后手改变像素 |',
            '| --- | ---: | ---: | ---: | ---: | ---: |'])
        for n, title in labels.items():
            if n not in info:
                continue
            s = info[n]
            m = s['real_photo_patch_matches']
            if 'near_p90' not in m:
                lines.append(f'| {title} | {m["count"]} | 无可用量测 | — | — | — |')
                continue
            near, far = m['near_p90'], m['far_p10']
            o = s['occlusion']
            lines.append(f'| [{title}]({n}/measured-disparity.jpg) | {m["count"]} | {near["disparity_px"]:.2f} / '
                         f'{far["disparity_px"]:.2f} | {near["motion_px"]} / {far["motion_px"]} | '
                         f'{o["front"]["opaque_to_clear_pixels"]:,} | {o["behind"]["changed_rgba_pixels"]} |')
        lines.extend(['', '前手与后手分别位于同一视线上的 0.38 m 和 4.0 m。数字统计 alpha 从大于 100 变为不超过 4 的像素，'
                      '后手列逐个比较 RGBA 四通道。左右眼的独立计数在各景 measurements.json 中。', '',
                      '## 从照片到世界固定', '',
                      '用稳定的三点合成捏合校准手机，再在图片右侧捏取。原生逻辑依次发出 lift、move 与 place。'
                      '先保持指尖静止观察照片移出并收拢，再改变指尖位置测粒团位移。松手成形后移动手并恢复原头位，比较完整画面。', '',
                      '| 样片 | 抽取 +0.04 / +0.42 / +0.90 s 质心 x | 粒团跟手 dx | 成形后回到原视点的差异像素 | +0.62 s 近 / 远像素 | +1.90 s 远像素 |',
                      '| --- | ---: | ---: | ---: | ---: | ---: |'])
        for n, title in labels.items():
            if n not in info:
                continue
            s = info[n]
            curve = ' / '.join(f'{p["center_xy_px"][0]:.1f}' for p in s['lift'])
            early, late = s['diagnostic_depth_tags']['frames']
            lines.append(f'| [{title}]({n}/tagged-depth-reveal.jpg) | {curve} | {s["held_dx_px"]:.1f} px | '
                         f'{s["stationary_changed_pixels_after_hand_and_head_return"]} | '
                         f'{early["near_red_pixels"]:,} / {early["far_cyan_pixels"]:,} | {late["far_cyan_pixels"]:,} |')
        lines.extend(['', '揭示顺序另跑一次深度标色。临时拷贝将每张真实样片模型中最近 15% 点标红、最远 15% 标青，'
                      '保留几何、协方差和透明度。原色双目截帧和标色诊断各自保存。',
                      '', '原色 PNG 保存 glReadPixels 的原始 RGBA。像素按线性光预乘后以 sRGB 编码，JPEG 预览和视频在线性光下合成纯色底。', ''])
    if 'control' in info:
        s = info['control']['layers']
        lines.extend(['## 双深度对照', '',
            f'人工几何的近层和远层视差分别为 {s["near"]["disparity_px"]:.2f}、{s["far"]["disparity_px"]:.2f} px，'
            f'头移对应 {s["near"]["x_motion_12cm_px"]:.2f}、{s["far"]["x_motion_12cm_px"]:.2f} px。'
            f'松开后 0.62 s 有 {s["near"]["early_colored_pixels"]} 个近色像素、{s["far"]["early_colored_pixels"]} 个远色像素。'
            ' [双层双眼截帧](control/placed-stereo.jpg)', ''])
    if 'movie' in report:
        n = report['movie']['sample']
        lines.extend(['## 连续录屏', '',
            '6 秒，24 fps，各 144 帧。近距离虚拟手机在画面中，右手输入触发取图，松手后相机横移。视频使用纯色背景。'
            f' [中眼]({n}/native-center-motion.mp4) · [并排双眼]({n}/native-stereo-motion.mp4)', ''])
    (out / 'report.md').write_text('\n'.join(lines) + '\n')


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument('--out', required=True, type=Path)
    parser.add_argument('--angle', type=Path)
    parser.add_argument('--ndk', type=Path)
    parser.add_argument('--samples', nargs='+', default=['control', 'waterfall', 'autumn', 'snow', 'georgia'])
    parser.add_argument('--movie', choices=['waterfall', 'autumn', 'snow', 'georgia'])
    args = parser.parse_args()
    args.out = args.out.resolve()
    args.out.mkdir(parents=True, exist_ok=True)
    report = dict(platform=platform.platform(), captured_utc=datetime.now(timezone.utc).isoformat(),
                  per_eye_px=[W, H], ipd_m=IPD,
                  eye_projection_x_offsets=[-EYE_OFFSET, EYE_OFFSET], horizontal_focal_px=FOCAL,
                  synthetic_head_translation_m=.12, samples={},
                  production_source_sha256={name: sha(NATIVE / name) for name in BUILD_INPUTS})
    with TemporaryDirectory(prefix='.native-', dir=args.out) as tmp:
        base = Path(tmp)
        binary, env = build(base, args)
        for name in args.samples:
            if name not in ('control','waterfall','autumn','snow','georgia'):
                parser.error(f'Unknown sample {name}')
            folder = args.out / name
            folder.mkdir(exist_ok=True)
            work = base / name
            work.mkdir()
            r = Replay(binary, env, work, name)
            try:
                stats = measure(r, folder, name == 'control')
            finally:
                r.close()
            if name != 'control':
                tagged_dir = base / (name+'-recolored')
                tagged_dir.mkdir()
                r = Replay(binary, env, tagged_dir, name, depth_tags=True)
                try:
                    tagged = tagged_reveal(r, folder)
                finally:
                    r.close()
                stats['diagnostic_depth_tags'] = tagged
                a, b = tagged['frames']
                stats['checks']['real_geometry_near_first'] = (
                    a['near_red_pixels'] > 100 and a['far_cyan_pixels'] == 0 and b['far_cyan_pixels'] > 100)
            report['samples'][name] = stats
            (folder / 'measurements.json').write_text(json.dumps(stats, indent=2) + '\n')
            print(name, stats['checks'], flush=True)
        if args.movie:
            work = base / 'clip'
            work.mkdir()
            folder = args.out / args.movie
            folder.mkdir(exist_ok=True)
            r = Replay(binary, env, work, args.movie)
            try:
                movie(r, folder)
                report['movie'] = {'sample': args.movie, 'duration_s': 6, 'fps': 24, 'frames': 144,
                                   'input': 'synthetic right hand and head, native virtual handset, matte composite',
                                   'center': check_clip(folder / 'native-center-motion.mp4', W),
                                   'stereo': check_clip(folder / 'native-stereo-motion.mp4', W*2)}
            finally:
                r.close()
    (args.out / 'results.json').write_text(json.dumps(report, indent=2) + '\n')
    write_summary(args.out, report)
    return 0 if all(all(s['checks'].values()) for s in report['samples'].values()) else 1


if __name__ == '__main__':
    sys.exit(main())
