// Four RGBA32F texels carry a normalized center, a symmetric covariance,
// source-depth reveal, edge weight, a particle destination and two color pairs.
export const STRIDE = 16;
export const clamp = (x, lo = 0, hi = 1) => Math.max(lo, Math.min(hi, x));

export function smooth(lo, hi, x) {
  x = clamp((x - lo) / (hi - lo));
  return x * x * (3 - 2 * x);
}

function noise(index, salt) {
  let n = Math.imul(index ^ salt, 0x45d9f3b);
  n = Math.imul(n ^ (n >>> 16), 0x45d9f3b);
  return ((n ^ (n >>> 16)) >>> 0) / 4294967296;
}

export function sceneEdge(u, v, depthPhase, sourceIndex) {
  const x = Math.abs(2 * u - 1), y = Math.abs(2 * v - 1);
  if (Math.max(x, y) < 0.51) return 1;
  const xx = x * x, yy = y * y;
  const border = 0.5 * (1 - Math.sqrt(Math.sqrt(xx * xx + yy * yy)));
  // The contour is fixed to the photographed surface. Nearby leaves and rocks can
  // cross the receding skyline and stay attached when the observer translates.
  const waves = 0.52 * Math.sin(13.1*u + 6.8*v + 1.6*Math.sin(5.1*v-2.1*u))
    + 0.28 * Math.sin(15.4*v - 17.8*u + 0.9*Math.sin(8.9*u))
    + 0.14 * Math.sin(40.8*u + 33.3*v) + 0.06 * Math.sin(89.1*v - 51.7*u);
  const far = smooth(0.08, 0.90, depthPhase);
  const inset = 0.026 + 0.025*waves + far*(0.049 + 0.063*(1-v) + 0.042*waves);
  const feather = 0.015 + 0.022*far;
  const inner = inset + feather;
  const outer = inset - (2.5 - 0.6*far)*feather;
  if (border <= outer) return 0;
  if (border >= inner) return 1;
  const solid = smooth(inset-feather, inner, border);
  if (sourceIndex == null) return solid;
  // Thin the outermost observed Gaussians into stable groups. Keeping the hash in
  // source coordinates leaves room visible between particles under stereo motion.
  const cell = Math.floor(u*210) + 4096*Math.floor(v*210);
  const grain = 0.42*noise(cell, 2713) + 0.58*noise(sourceIndex, 8867);
  const band = smooth(outer, inner, border);
  const keep = smooth(grain-0.065, grain+0.065, band*band);
  return solid + 0.94*(1-smooth(0.72, 1, band))*(keep-solid);
}

function finishRecord(data, k, index, u, v, phase, red, green, blue, alpha) {
  data[k + 3] = clamp(phase * 0.91 + noise(index, 513) * 0.09);
  data[k + 10] = sceneEdge(u, v, phase, index);
  data[k + 11] = red * 256 + green;
  const z = noise(index, 7621) * 2 - 1;
  const angle = noise(index, 4879) * 2 * Math.PI;
  const radius = 0.075 * Math.cbrt(noise(index, 1817));
  const ring = radius * Math.sqrt(1 - z * z);
  data[k + 12] = ring * Math.cos(angle);
  data[k + 13] = ring * Math.sin(angle);
  data[k + 14] = radius * z;
  data[k + 15] = blue * 256 + alpha;
}

function covariance(data, k, sx, sy, sz, w, x, y, z, axisSign) {
  const length = Math.hypot(w, x, y, z);
  if (length === 0) w = 1;
  else {
    w /= length; x /= length; y /= length; z /= length;
  }
  // Columns of R diag(s). The axes conversion acts on both sides of R S² Rᵀ.
  const a = (1 - 2 * (y * y + z * z)) * sx;
  const b = 2 * (x * y - w * z) * sy;
  const c = 2 * (x * z + w * y) * sz;
  const d = axisSign * 2 * (x * y + w * z) * sx;
  const e = axisSign * (1 - 2 * (x * x + z * z)) * sy;
  const f = axisSign * 2 * (y * z - w * x) * sz;
  const g = axisSign * 2 * (x * z - w * y) * sx;
  const h = axisSign * 2 * (y * z + w * x) * sy;
  const i = axisSign * (1 - 2 * (x * x + y * y)) * sz;
  data[k + 4] = a * a + b * b + c * c;
  data[k + 5] = a * d + b * e + c * f;
  data[k + 6] = a * g + b * h + c * i;
  data[k + 7] = d * d + e * e + f * f;
  data[k + 8] = d * g + e * h + f * i;
  data[k + 9] = g * g + h * h + i * i;
}

function sampleBounds(view, total) {
  const axes = [[], [], []];
  const count = Math.min(total, 8192);
  for (let i = 0; i < count; i++) {
    const offset = Math.floor((i + 0.5) * total / count) * 32;
    const x = view.getFloat32(offset, true);
    const y = view.getFloat32(offset + 4, true);
    const z = view.getFloat32(offset + 8, true);
    if (Number.isFinite(x + y + z)) {
      axes[0].push(x); axes[1].push(y); axes[2].push(z);
    }
  }
  if (!axes[0].length) throw new Error('The splat contains no finite centers.');
  for (const axis of axes) axis.sort((a, b) => a - b);
  const at = (axis, fraction) => axis[Math.round((axis.length - 1) * fraction)];
  return {
    min: axes.map(axis => at(axis, 0.01)),
    max: axes.map(axis => at(axis, 0.99)),
    depth: {p05: at(axes[2], 0.05), p50: at(axes[2], 0.5), p95: at(axes[2], 0.95)},
  };
}

function cameraFrame(camera, mid, units, cx3, cy3) {
  return {...camera, aspect: camera.width / camera.height, eye: [-cx3 / units, cy3 / units, mid / units]};
}

export function decodeSplat(input, metadata = {}, limit = 360000) {
  const bytes = ArrayBuffer.isView(input)
    ? new Uint8Array(input.buffer, input.byteOffset, input.byteLength) : new Uint8Array(input);
  if (!bytes.length || bytes.length % 32) throw new Error('A .splat file needs complete 32-byte records.');
  const view = new DataView(bytes.buffer, bytes.byteOffset, bytes.byteLength);
  const total = bytes.byteLength / 32;
  if (metadata?.stride != null && metadata.stride !== 32) throw new Error('Unsupported splat record size.');
  if (metadata?.count != null && metadata.count !== total) throw new Error('The scene metadata and splat record count differ.');
  const budget = Math.min(total, Math.max(1, Math.floor(limit)));
  const data = new Float32Array(budget * STRIDE);
  const camera = metadata?.camera;
  const calibrated = camera && [camera.width, camera.height, camera.fx, camera.fy].every(n => Number.isFinite(n) && n > 0)
    && Number.isFinite(camera.cx) && Number.isFinite(camera.cy);
  const quantiles = metadata?.depth;
  const hasDepth = quantiles && [quantiles.p05, quantiles.p50, quantiles.p95].every(Number.isFinite)
    && quantiles.p05 <= quantiles.p50 && quantiles.p50 <= quantiles.p95;
  const bounds = calibrated && hasDepth ? null : sampleBounds(view, total);
  const depth = hasDepth ? metadata.depth : bounds.depth;
  const sign = metadata?.coordinateSystem === 'opengl' ? 1 : -1;
  let center, units, frame;
  if (calibrated && depth.p50 > 0 && sign === -1) {
    center = [(camera.width / 2 - camera.cx) * depth.p50 / camera.fx,
      (camera.height / 2 - camera.cy) * depth.p50 / camera.fy, depth.p50];
    units = depth.p50 * camera.width / camera.fx;
    frame = cameraFrame(camera, depth.p50, units, center[0], center[1]);
  } else {
    const box = bounds ?? sampleBounds(view, total);
    center = box.min.map((min, axis) => (min + box.max[axis]) / 2);
    const extent = box.max.map((max, axis) => max - box.min[axis]);
    units = extent[0] > 1e-5 ? extent[0] : Math.max(...extent, 1);
    const height = clamp(extent[1] / units || 1, 0.05, 20);
    frame = cameraFrame({width: 1, height, fx: 1, fy: 1, cx: 0.5, cy: height / 2}, 1, 1, 0, 0);
  }
  const depthRange = Math.max(1e-5, depth.p95 - depth.p05);
  const logRange = depth.p05 > 0 ? Math.log(Math.max(1.00001, depth.p95 / depth.p05)) : 0;
  let count = 0;
  for (let i = 0; i < budget; i++) {
    // Stratification spans every source layer even when a phone retains a fraction of a large file.
    const index = Math.min(total - 1, Math.floor((i + noise(i, 79)) * total / budget));
    const b = index * 32, k = count * STRIDE;
    const x = view.getFloat32(b, true), y = view.getFloat32(b + 4, true), z = view.getFloat32(b + 8, true);
    const sx = view.getFloat32(b + 12, true), sy = view.getFloat32(b + 16, true), sz = view.getFloat32(b + 20, true);
    if (!Number.isFinite(x + y + z + sx + sy + sz) || Math.min(sx, sy, sz) < 0
        || Math.max(sx, sy, sz) === 0 || bytes[b + 27] === 0) continue;
    data[k] = (x - center[0]) / units;
    data[k + 1] = sign * (y - center[1]) / units;
    data[k + 2] = sign * (z - center[2]) / units;
    covariance(data, k, sx / units, sy / units, sz / units,
      bytes[b + 28] - 128, bytes[b + 29] - 128, bytes[b + 30] - 128, bytes[b + 31] - 128, sign);
    if (!Number.isFinite(data[k] + data[k+1] + data[k+2] + data[k+4] + data[k+7] + data[k+9])) continue;
    let u = 0.5, v = 0.5;
    if (calibrated && z > 0 && sign === -1) {
      u = (camera.fx * x / z + camera.cx) / camera.width;
      v = (camera.fy * y / z + camera.cy) / camera.height;
    }
    let phase = logRange ? Math.log(Math.max(depth.p05, z) / depth.p05) / logRange : (z - depth.p05) / depthRange;
    if (sign === 1) phase = 1 - phase;
    finishRecord(data, k, index, u, v, clamp(phase), bytes[b + 24], bytes[b + 25], bytes[b + 26], bytes[b + 27]);
    count++;
  }
  if (!count) throw new Error('The splat contains no visible, finite Gaussians.');
  return {kind: 'gaussian-splat', engine: metadata?.engine ?? 'splat32', count, sourceCount: total, decimation: total / budget,
    data: data.subarray(0, count * STRIDE), frame};
}

function sampleImage(image, width, height) {
  const canvas = document.createElement('canvas');
  canvas.width = width; canvas.height = height;
  const ctx = canvas.getContext('2d', {willReadFrequently: true});
  ctx.drawImage(image, 0, 0, width, height);
  return ctx.getImageData(0, 0, width, height).data;
}

function bilinear(grid, width, height, u, v) {
  const x = clamp(u) * (width - 1), y = clamp(v) * (height - 1);
  const x0 = Math.floor(x), y0 = Math.floor(y), x1 = Math.min(x0 + 1, width - 1), y1 = Math.min(y0 + 1, height - 1);
  const tx = x - x0, ty = y - y0;
  const upper = grid[y0 * width + x0] * (1 - tx) + grid[y0 * width + x1] * tx;
  const lower = grid[y1 * width + x0] * (1 - tx) + grid[y1 * width + x1] * tx;
  return upper * (1 - ty) + lower * ty;
}

function gridShape(samples, aspect, maxSide) {
  const height = Math.min(maxSide, Math.sqrt(samples / aspect), maxSide / aspect);
  const width = Math.max(2, Math.round(height * aspect));
  return [width, Math.max(2, Math.floor(Math.min(height, samples / width)))];
}

export function imagePreview(image, limit = 48000) {
  const width = image.naturalWidth || image.videoWidth || image.width;
  const height = image.naturalHeight || image.videoHeight || image.height;
  if (!(width > 0 && height > 0)) throw new Error('The image must be decoded before it can be rendered.');
  const aspect = width / height;
  const camera = {width, height, fx: width * 0.94, fy: width * 0.94, cx: width / 2, cy: height / 2};
  const frame = cameraFrame(camera, 0.94, 1, 0, 0);
  const [gw, gh] = gridShape(1200, aspect, 80);
  const coarse = sampleImage(image, gw, gh), relief = new Float32Array(gw * gh);
  for (let i = 0; i < relief.length; i++) {
    const u = (i % gw + 0.5) / gw, v = (Math.floor(i / gw) + 0.5) / gh;
    const tone = (coarse[i * 4] * 0.213 + coarse[i * 4 + 1] * 0.715 + coarse[i * 4 + 2] * 0.072) / 255;
    // A shallow relief keeps the source camera exact. These depths have no metric meaning.
    relief[i] = 0.085 * (v - 0.45) + 0.044 * Math.sin(u * Math.PI) * Math.sin(v * Math.PI) + 0.033 * (tone - 0.5);
  }
  const [cols, rows] = gridShape(limit, aspect, 600);
  const pixels = sampleImage(image, cols, rows);
  const data = new Float32Array(cols * rows * STRIDE);
  let count = 0;
  for (let y = 0; y < rows; y++) for (let x = 0; x < cols; x++) {
    const i = y * cols + x, b = i * 4;
    if (!pixels[b + 3]) continue;
    const u = (x + 0.5) / cols, v = (y + 0.5) / rows, z = bilinear(relief, gw, gh, u, v);
    const ratio = 1 - z / frame.eye[2], k = count * STRIDE;
    data[k] = (u - 0.5) * ratio; data[k + 1] = (0.5 - v) * ratio / aspect; data[k + 2] = z;
    data[k + 4] = (0.59 * ratio / cols) ** 2;
    data[k + 7] = (0.59 * ratio / (rows * aspect)) ** 2;
    data[k + 9] = Math.min(data[k + 4], data[k + 7]) * 0.12;
    finishRecord(data, k, i, u, v, clamp((0.093 - z) / 0.15),
      pixels[b], pixels[b + 1], pixels[b + 2], pixels[b + 3]);
    count++;
  }
  const mesh = new Float32Array(gw * gh * 6);
  for (let y = 0; y < gh; y++) for (let x = 0; x < gw; x++) {
    const i = y * gw + x, u = x / (gw - 1), v = y / (gh - 1), z = relief[i];
    const ratio = 1 - z / frame.eye[2];
    mesh.set([(u - 0.5) * ratio, (0.5 - v) * ratio / aspect, z, u, v,
      sceneEdge(u, v, clamp((0.093 - z) / 0.15))], i * 6);
  }
  const indices = new Uint16Array((gw - 1) * (gh - 1) * 6);
  let n = 0;
  for (let y = 0; y < gh - 1; y++) for (let x = 0; x < gw - 1; x++) {
    const i = y * gw + x;
    indices.set([i, i + gw, i + 1, i + 1, i + gw, i + gw + 1], n);
    n += 6;
  }
  return {kind: 'photo-preview', engine: 'image-relief', count, sourceCount: cols * rows, data: data.subarray(0, count * STRIDE),
    frame, photo: {image, mesh, indices}};
}
