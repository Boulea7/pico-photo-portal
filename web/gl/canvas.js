import {gatherWeights, multiply} from './camera.js';
import {clamp, smooth, STRIDE} from './scene.js';

const kernel = Float32Array.from({length: 256}, (_, i) => Math.exp(-5 * i / 255));

function visibility(phase, progress) {
  const depth2 = phase * phase;
  const start = 0.70 * depth2 * depth2;
  return smooth(start, start + 0.12 + 0.16 * phase, progress);
}

function quadratic(data, k, a, b) {
  return data[k + 4] * a[0] * b[0] + data[k + 7] * a[1] * b[1] + data[k + 9] * a[2] * b[2]
    + data[k + 5] * (a[0] * b[1] + a[1] * b[0]) + data[k + 6] * (a[0] * b[2] + a[2] * b[0])
    + data[k + 8] * (a[1] * b[2] + a[2] * b[1]);
}

function shade(buffer, i, r, g, b, alpha) {
  const rem = 1 - alpha;
  buffer[i] = r * alpha + buffer[i] * rem;
  buffer[i + 1] = g * alpha + buffer[i + 1] * rem;
  buffer[i + 2] = b * alpha + buffer[i + 2] * rem;
  buffer[i + 3] = 255 * alpha + buffer[i + 3] * rem;
}

function point(matrix, x, y, z) {
  return [matrix[0]*x+matrix[4]*y+matrix[8]*z+matrix[12],
    matrix[1]*x+matrix[5]*y+matrix[9]*z+matrix[13],
    matrix[2]*x+matrix[6]*y+matrix[10]*z+matrix[14], matrix[3]*x+matrix[7]*y+matrix[11]*z+matrix[15]];
}

export class CanvasBackend {
  constructor(context) {
    this.ctx = context;
    this.buffer = document.createElement('canvas');
    this.bufferContext = this.buffer.getContext('2d');
  }

  load(scene) {
    this.photo = null;
    if (!scene.photo) return;
    const {width, height} = scene.frame;
    const ratio = Math.min(1, 1024 / Math.max(width, height));
    const scratch = document.createElement('canvas');
    scratch.width = Math.max(1, Math.round(width * ratio)); scratch.height = Math.max(1, Math.round(height * ratio));
    const ctx = scratch.getContext('2d', {willReadFrequently:true});
    ctx.drawImage(scene.photo.image, 0, 0, scratch.width, scratch.height);
    this.photo = ctx.getImageData(0, 0, scratch.width, scratch.height);
  }

  draw(scene, order, p) {
    const v = p.viewport;
    const top = this.ctx.canvas.height - v.y - v.height;
    if (p.clear) this.ctx.clearRect(v.x, top, v.width, v.height);
    if (!scene || p.opacity === 0 || p.reveal === 0) return 0;
    const scale = Math.min(1, 720 / Math.max(v.width, v.height));
    const w = Math.max(1, Math.round(v.width * scale)), h = Math.max(1, Math.round(v.height * scale));
    if (this.buffer.width !== w || this.buffer.height !== h || !this.image) {
      this.buffer.width = w; this.buffer.height = h;
      this.image = this.bufferContext.createImageData(w, h);
    }
    const output = this.image.data;
    output.fill(0);
    const matrix = multiply(p.projectionMatrix, p.viewModel);
    const {original, orb, mix} = gatherWeights(p.gather);
    const mesh = scene.photo ? 1 - smooth(0, 0.25, mix) : 0;
    let drawn = 0;
    if (mesh < 0.999) {
      order.sort(p.viewModel, p.gather);
      const data = scene.data;
      const inflation = original ** 2 * Math.min(16, scene.decimation ?? 1);
      const jx = [0,0,0], jy = [0,0,0];
      for (let s = 0; s < order.count; s++) {
        const k = order.order[s] * STRIDE;
        const alpha = (data[k + 15] % 256) / 255 * p.opacity * (1 - mesh) * visibility(data[k + 3], p.reveal)
          * (1 - p.edgeFade * original * (1 - data[k + 10]));
        if (alpha < 0.003) continue;
        const clip = point(matrix, data[k]*original + data[k+12]*orb, data[k+1]*original + data[k+13]*orb,
          data[k+2]*original + data[k+14]*orb);
        if (clip[3] <= 0.00001 || Math.abs(clip[2]) > clip[3]) continue;
        const invW = 1 / clip[3], nx = clip[0] * invW, ny = clip[1] * invW;
        const cx = (1 + nx)*w/2, cy = (1 - ny)*h/2;
        let aa = 0.22, bb = 0, dd = 0.22;
        for (let j = 0; j < 3; j++) {
          jx[j] = (matrix[j*4] - nx*matrix[j*4+3]) * (w/2) * invW;
          jy[j] = (matrix[j*4+1] - ny*matrix[j*4+3]) * (-h/2) * invW;
          const variance = mix * mix * 0.0000019;
          aa += variance * jx[j]*jx[j]; bb += variance * jx[j]*jy[j]; dd += variance * jy[j]*jy[j];
        }
        aa += inflation * quadratic(data,k,jx,jx); bb += inflation * quadratic(data,k,jx,jy);
        dd += inflation * quadratic(data,k,jy,jy);
        const det = aa*dd-bb*bb;
        if (det <= 0.000001) continue;
        const rx = 3.15*Math.sqrt(aa), ry = 3.15*Math.sqrt(dd);
        const x0 = Math.max(0,Math.floor(cx-rx)), x1 = Math.min(w-1,Math.ceil(cx+rx));
        const y0 = Math.max(0,Math.floor(cy-ry)), y1 = Math.min(h-1,Math.ceil(cy+ry));
        const r = Math.floor(data[k+11]/256), g = data[k+11]%256, b = Math.floor(data[k+15]/256);
        for (let y = y0; y <= y1; y++) for (let x = x0; x <= x1; x++) {
          const dx = x+0.5-cx, dy = y+0.5-cy;
          const e = (dd*dx*dx-2*bb*dx*dy+aa*dy*dy)/det;
          if (e < 9.92) shade(output,(y*w+x)*4,r,g,b,alpha*kernel[Math.max(0,Math.round(e*25.5))]);
        }
      }
      drawn = order.count;
    }
    if (mesh > 0.001) this.drawPhoto(scene.photo, matrix, p, w, h, mesh);
    for (let i = 0; i < output.length; i += 4) {
      const a = output[i + 3];
      if (a > 0 && a < 255) {
        const inv = 255 / a;
        output[i] *= inv; output[i + 1] *= inv; output[i + 2] *= inv;
      }
    }
    this.bufferContext.putImageData(this.image, 0, 0);
    this.ctx.drawImage(this.buffer, v.x, top, v.width, v.height);
    return drawn;
  }

  drawPhoto({mesh, indices}, matrix, p, w, h, opacity) {
    const tex = this.photo, output = this.image.data;
    const vertices = [];
    for (let i=0; i<mesh.length; i+=6) {
      const c = point(matrix, mesh[i],mesh[i+1],mesh[i+2]);
      const inv = 1 / c[3];
      vertices.push([(1+c[0]*inv)*w/2,(1-c[1]*inv)*h/2,inv,
        mesh[i+3]*inv,mesh[i+4]*inv,clamp((0.093-mesh[i+2])/0.15)*inv,
        c[3]>0 && Math.abs(c[2])<=c[3], mesh[i+5]*inv]);
    }
    for (let i=0; i<indices.length; i+=3) {
      const a=vertices[indices[i]], b=vertices[indices[i+1]], c=vertices[indices[i+2]];
      if (!a[6] || !b[6] || !c[6]) continue;
      const det = (b[1]-c[1])*(a[0]-c[0]) + (c[0]-b[0])*(a[1]-c[1]);
      if (Math.abs(det)<0.0001) continue;
      const x0=Math.max(0,Math.floor(Math.min(a[0],b[0],c[0]))), x1=Math.min(w-1,Math.ceil(Math.max(a[0],b[0],c[0])));
      const y0=Math.max(0,Math.floor(Math.min(a[1],b[1],c[1]))), y1=Math.min(h-1,Math.ceil(Math.max(a[1],b[1],c[1])));
      for (let y=y0; y<=y1; y++) for (let x=x0; x<=x1; x++) {
        const dx=x+0.5-c[0], dy=y+0.5-c[1];
        const la=((b[1]-c[1])*dx+(c[0]-b[0])*dy)/det, lb=((c[1]-a[1])*dx+(a[0]-c[0])*dy)/det, lc=1-la-lb;
        if (Math.min(la,lb,lc)<0) continue;
        const depth=1/(la*a[2]+lb*b[2]+lc*c[2]);
        const u=(la*a[3]+lb*b[3]+lc*c[3])*depth, v=(la*a[4]+lb*b[4]+lc*c[4])*depth;
        const phase=(la*a[5]+lb*b[5]+lc*c[5])*depth;
        const edge=(la*a[7]+lb*b[7]+lc*c[7])*depth;
        const index=(Math.round(clamp(v)*(tex.height-1))*tex.width+Math.round(clamp(u)*(tex.width-1)))*4;
        const alpha=tex.data[index+3]/255*opacity*p.opacity*(1-p.edgeFade*(1-edge))*visibility(phase,p.reveal);
        shade(output,(y*w+x)*4,tex.data[index],tex.data[index+1],tex.data[index+2],alpha);
      }
    }
  }

  dispose() {
    this.image = this.photo = null;
    this.buffer.width = this.buffer.height = 1;
  }
}
