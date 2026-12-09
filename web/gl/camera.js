import {clamp, smooth, STRIDE} from './scene.js';

export const identity = new Float32Array([1, 0, 0, 0, 0, 1, 0, 0, 0, 0, 1, 0, 0, 0, 0, 1]);

export function multiply(a, b) {
  const result = new Float32Array(16);
  for (let col = 0; col < 4; col++) for (let row = 0; row < 4; row++) {
    let value = 0;
    for (let k = 0; k < 4; k++) value += a[k * 4 + row] * b[col * 4 + k];
    result[col * 4 + row] = value;
  }
  return result;
}

export function orbitCamera(frame, area, options) {
  const {yaw = 0, distance = 1.35, panX = 0, panY = 0, target = [0, 0, 0],
    scale = 1, position = [0, 0, 0], fit = 0.92} = options;
  const pitch = clamp(options.pitch || 0, -1.55, 1.55);
  const cy = Math.cos(yaw), sy = Math.sin(yaw), cp = Math.cos(pitch), sp = Math.sin(pitch);
  const right = [cy, 0, -sy], up = [-sy * sp, cp, -cy * sp], back = [sy * cp, sp, cy * cp];
  const radius = frame.eye[2] * Math.max(0.005, distance) / 1.35;
  const eye = target.map((value, i) => value + right[i] * (panX + frame.eye[0])
    + up[i] * (panY + frame.eye[1]) + back[i] * radius);
  const dotEye = axis => -(axis[0] * eye[0] + axis[1] * eye[1] + axis[2] * eye[2]);
  const viewMatrix = new Float32Array([
    right[0], up[0], back[0], 0, right[1], up[1], back[1], 0,
    right[2], up[2], back[2], 0, dotEye(right), dotEye(up), dotEye(back), 1,
  ]);
  const ar = area.width / Math.max(area.height, 1);
  const fitX = Math.min(1, frame.aspect / ar) * fit;
  const fitY = Math.min(1, ar / frame.aspect) * fit;
  const near = 0.003, far = 10000;
  const projectionMatrix = new Float32Array([
    2 * frame.fx / frame.width * fitX, 0, 0, 0,
    0, 2 * frame.fy / frame.height * fitY, 0, 0,
    (1 - 2 * frame.cx / frame.width) * fitX, (2 * frame.cy / frame.height - 1) * fitY,
    (near + far) / (near - far), -1, 0, 0, 2 * near * far / (near - far), 0,
  ]);
  const modelMatrix = new Float32Array(identity);
  modelMatrix[0] = modelMatrix[5] = modelMatrix[10] = scale;
  modelMatrix.set(position, 12);
  return {viewMatrix, projectionMatrix, modelMatrix};
}

export function gatherWeights(gather) {
  const mix = smooth(0, 1, gather);
  // The same affine combination is used for sorting and drawing during the pinch.
  const spread = 1.85 * Math.sin(Math.PI * mix);
  return {original: 1 - mix, orb: mix + spread, mix};
}

export class DepthOrder {
  constructor(scene) {
    this.scene = scene;
    this.order = new Uint32Array(scene.count);
    this.candidates = new Uint32Array(scene.count);
    this.depths = new Float32Array(scene.count);
    this.bins = new Uint32Array(32768);
    this.keys = new Uint16Array(scene.count);
    // Nested point budgets keep the same particles visible while the room gathers.
    let seed = 0x1af39e2;
    for (let i = 0; i < scene.count; i++) {
      seed = (Math.imul(1664525, seed) + 1013904223) >>> 0;
      const j = Math.floor(seed / 4294967296 * (i + 1));
      this.candidates[i] = this.candidates[j];
      this.candidates[j] = i;
    }
    this.last = [NaN, NaN, NaN, NaN, 0];
  }

  sort(matrix, gather) {
    const {count, data} = this.scene;
    const {mix, original, orb} = gatherWeights(gather);
    const active = Math.round(count + (Math.min(count, 3100) - count) * smooth(0.07, 0.86, mix));
    const length = Math.hypot(matrix[2], matrix[6], matrix[10]) || 1;
    const x = matrix[2] / length, y = matrix[6] / length, z = matrix[10] / length;
    const last = this.last;
    // Translating the eye never changes view-space Z ordering. Stereo views usually share it.
    if (active === last[4] && Math.abs(mix - last[3]) < 1e-5
        && Math.abs(x - last[0]) + Math.abs(y - last[1]) + Math.abs(z - last[2]) < 0.0003) return false;
    this.last = [x, y, z, mix, active];
    const {bins, depths, keys, candidates, order} = this;
    const full = active === count;
    let lo = Infinity, hi = -Infinity;
    for (let i = 0; i < active; i++) {
      const k = (full ? i : candidates[i]) * STRIDE;
      let d = (data[k] * x + data[k + 1] * y + data[k + 2] * z) * original;
      if (orb > 0) d += (data[k + 12] * x + data[k + 13] * y + data[k + 14] * z) * orb;
      depths[i] = d;
      lo = Math.min(lo, d); hi = Math.max(hi, d);
    }
    bins.fill(0);
    const factor = (bins.length - 1) / (hi - lo || 1);
    for (let i = 0; i < active; i++) {
      const key = Math.min(bins.length - 1, Math.max(0, Math.floor((depths[i] - lo) * factor)));
      keys[i] = key;
      bins[key]++;
    }
    let offset = 0;
    for (let i = 0; i < bins.length; i++) {
      const n = bins[i]; bins[i] = offset; offset += n;
    }
    for (let i = 0; i < active; i++) order[bins[keys[i]]++] = full ? i : candidates[i];
    this.count = active;
    return true;
  }
}
