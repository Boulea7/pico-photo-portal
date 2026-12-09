import {gatherWeights} from './camera.js';
import {smooth, STRIDE} from './scene.js';

const common = `
uniform mat4 uViewModel, uProjection;
uniform vec4 uEffect;  // opacity, edge fade, gathered fraction, depth reveal
float visibility(float phase) {
  float depth2 = phase * phase;
  float start = 0.70 * depth2 * depth2;
  return smoothstep(start, start + mix(0.12, 0.28, phase), uEffect.w);
}`;

const splatVertex = `#version 300 es
precision highp float;
precision highp int;
layout(location=0) in vec2 aCorner;
layout(location=1) in uint aIndex;
uniform highp sampler2D uRecords;
uniform int uPerRow;
uniform vec2 uViewport, uWeights;
uniform float uCoverage;
${common}
out vec2 vSigma;
flat out vec4 vColor;
void main() {
  ivec2 base = ivec2(int(aIndex) % uPerRow * 4, int(aIndex) / uPerRow);
  vec4 p = texelFetch(uRecords, base, 0);
  vec4 more = texelFetch(uRecords, base + ivec2(2,0), 0);
  vec4 orb = texelFetch(uRecords, base + ivec2(3,0), 0);
  float alpha = mod(orb.w, 256.0) / 255.0 * uEffect.x * visibility(p.w)
    * mix(1.0, more.z, uEffect.y * (1.0 - uEffect.z));
  vec3 center = p.xyz * uWeights.x + orb.xyz * uWeights.y;
  vec4 clip = uProjection * uViewModel * vec4(center, 1.0);
  vColor = vec4(0.0);
  vSigma = aCorner * 3.15;
  if (alpha < 0.003 || clip.w < 0.00001 || abs(clip.z) > clip.w) {
    gl_Position = vec4(2.0,2.0,2.0,1.0); return;
  }

  vec4 q = texelFetch(uRecords, base + ivec2(1,0), 0);
  mat3 cov = mat3(q.x,q.y,q.z, q.y,q.w,more.x, q.z,more.x,more.y);
  float scale = uWeights.x * uCoverage;
  float orbVariance = uEffect.z * uEffect.z * 0.0000019;
  cov = cov * (scale * scale) + mat3(orbVariance);

  // The quotient-rule Jacobian supports off-axis stereo and perspective cameras.
  // Applying Vᵀ to its rows also carries model rotation and nonuniform scale.
  vec3 rowX = vec3(uProjection[0].x, uProjection[1].x, uProjection[2].x);
  vec3 rowY = vec3(uProjection[0].y, uProjection[1].y, uProjection[2].y);
  vec3 rowW = vec3(uProjection[0].w, uProjection[1].w, uProjection[2].w);
  mat3 transposeView = transpose(mat3(uViewModel));
  vec3 jx = transposeView * (rowX - (clip.x / clip.w) * rowW) * (0.5 * uViewport.x / clip.w);
  vec3 jy = transposeView * (rowY - (clip.y / clip.w) * rowW) * (0.5 * uViewport.y / clip.w);
  float a = max(0.0, dot(jx, cov * jx)), b = dot(jx, cov * jy), d = max(0.0, dot(jy, cov * jy));
  float det = max(0.0, a*d-b*b);
  a += 0.22; d += 0.22;
  float filterAlpha = sqrt(clamp(det / max(0.00001, a*d-b*b), 0.0, 1.0));
  float disc = length(vec2(0.5*(a-d), b)), mid = 0.5*(a+d);
  vec2 major = abs(b) > 0.00001 ? normalize(a >= d ? vec2(disc+0.5*(a-d), b) : vec2(b, disc+0.5*(d-a)))
    : (a >= d ? vec2(1,0) : vec2(0,1));
  vec2 sigma = min(sqrt(max(vec2(mid+disc, mid-disc), vec2(0.12))), vec2(max(uViewport.x,uViewport.y)));
  vec2 delta = sigma.x * major * vSigma.x + sigma.y * vec2(-major.y,major.x) * vSigma.y;
  gl_Position = vec4(clip.xy + 2.0 * delta / uViewport * clip.w, clip.zw);
  vec3 rgb = vec3(floor(more.w / 256.0), mod(more.w, 256.0), floor(orb.w / 256.0)) / 255.0;
  vColor = vec4(mix(rgb, min(vec3(1.0), rgb * 1.28 + 0.035), uEffect.z),
    alpha * mix(filterAlpha, max(filterAlpha, 0.40), uEffect.z));
}`;

const splatFragment = `#version 300 es
precision highp float;
in vec2 vSigma;
flat in vec4 vColor;
out vec4 color;
void main() {
  float r2 = dot(vSigma, vSigma);
  float alpha = min(0.996, vColor.a * exp(-0.5*r2));
  if (r2 > 9.92 || alpha < 0.003) discard;
  color = vec4(vColor.rgb * alpha, alpha);
}`;

const meshVertex = `#version 300 es
precision highp float;
layout(location=0) in vec3 aPosition;
layout(location=1) in vec2 aUV;
layout(location=2) in float aFeather;
${common}
out vec2 vUV;
out float vPhase, vFeather;
void main(){
  gl_Position = uProjection * uViewModel * vec4(aPosition,1.0);
  vUV = aUV;
  vFeather = aFeather;
  vPhase = clamp((0.093 - aPosition.z) / 0.15, 0.0, 1.0);
}`;
const meshFragment = `#version 300 es
precision highp float;
uniform sampler2D uPhoto;
${common}
in vec2 vUV;
in float vPhase, vFeather;
out vec4 color;
void main() {
  vec4 rgb = texture(uPhoto, vUV);
  float alpha = rgb.a * uEffect.x * mix(1.0,vFeather,uEffect.y) * visibility(vPhase);
  color = vec4(rgb.rgb*alpha,alpha);
}`;

function program(gl, vert, frag, names) {
  const p = gl.createProgram();
  try {
    for (const [type, source] of [[gl.VERTEX_SHADER,vert], [gl.FRAGMENT_SHADER,frag]]) {
      const shader = gl.createShader(type);
      try {
        gl.shaderSource(shader, source); gl.compileShader(shader);
        if (!gl.getShaderParameter(shader, gl.COMPILE_STATUS)) throw new Error(gl.getShaderInfoLog(shader));
        gl.attachShader(p, shader);
      } finally { gl.deleteShader(shader); }
    }
    gl.linkProgram(p);
    if (!gl.getProgramParameter(p, gl.LINK_STATUS)) throw new Error(gl.getProgramInfoLog(p));
    return {id: p, ...Object.fromEntries(names.map(name => [name, gl.getUniformLocation(p, name)]))};
  } catch (error) {
    gl.deleteProgram(p); throw error;
  }
}

function texture(gl, linear) {
  const tex = gl.createTexture();
  gl.bindTexture(gl.TEXTURE_2D, tex);
  const filter = linear ? gl.LINEAR : gl.NEAREST;
  gl.texParameteri(gl.TEXTURE_2D, gl.TEXTURE_MIN_FILTER, filter);
  gl.texParameteri(gl.TEXTURE_2D, gl.TEXTURE_MAG_FILTER, filter);
  gl.texParameteri(gl.TEXTURE_2D, gl.TEXTURE_WRAP_S, gl.CLAMP_TO_EDGE);
  gl.texParameteri(gl.TEXTURE_2D, gl.TEXTURE_WRAP_T, gl.CLAMP_TO_EDGE);
  return tex;
}

function photoSource(image, limit) {
  const w = image.naturalWidth || image.videoWidth || image.width;
  const h = image.naturalHeight || image.videoHeight || image.height;
  if (Math.max(w, h) <= limit) return image;
  const canvas = document.createElement('canvas');
  const scale = limit / Math.max(w, h);
  canvas.width = Math.max(1, Math.round(w * scale));
  canvas.height = Math.max(1, Math.round(h * scale));
  canvas.getContext('2d').drawImage(image, 0, 0, canvas.width, canvas.height);
  return canvas;
}

export class WebGLBackend {
  constructor(gl) {
    this.gl = gl;
    this.maxTexture = gl.getParameter(gl.MAX_TEXTURE_SIZE);
    const shared = ['uViewModel','uProjection','uEffect'];
    this.splat = program(gl, splatVertex, splatFragment, [...shared,'uRecords','uPerRow','uViewport','uWeights','uCoverage']);
    this.mesh = program(gl, meshVertex, meshFragment, [...shared,'uPhoto']);
    this.splatVAO = gl.createVertexArray();
    this.meshVAO = gl.createVertexArray();
    this.buffers = Array.from({length: 4}, () => gl.createBuffer());
    const [corners, order, vertices, indices] = this.buffers;
    gl.bindVertexArray(this.splatVAO);
    gl.bindBuffer(gl.ARRAY_BUFFER, corners);
    gl.bufferData(gl.ARRAY_BUFFER, new Float32Array([-1,-1, 1,-1, -1,1, 1,1]), gl.STATIC_DRAW);
    gl.enableVertexAttribArray(0); gl.vertexAttribPointer(0, 2, gl.FLOAT, false, 0, 0);
    gl.bindBuffer(gl.ARRAY_BUFFER, order);
    gl.enableVertexAttribArray(1); gl.vertexAttribIPointer(1, 1, gl.UNSIGNED_INT, 0, 0); gl.vertexAttribDivisor(1, 1);
    gl.bindVertexArray(this.meshVAO);
    gl.bindBuffer(gl.ARRAY_BUFFER, vertices);
    gl.enableVertexAttribArray(0); gl.vertexAttribPointer(0, 3, gl.FLOAT, false, 24, 0);
    gl.enableVertexAttribArray(1); gl.vertexAttribPointer(1, 2, gl.FLOAT, false, 24, 12);
    gl.enableVertexAttribArray(2); gl.vertexAttribPointer(2, 1, gl.FLOAT, false, 24, 20);
    gl.bindBuffer(gl.ELEMENT_ARRAY_BUFFER, indices);
    gl.bindVertexArray(null);
    this.records = texture(gl, false);
    this.photo = texture(gl, true);
  }

  load(scene) {
    const gl = this.gl, [,,vertices,indices] = this.buffers;
    this.perRow = Math.min(1024, this.maxTexture / 4, Math.max(1, scene.count));
    const width = 4 * this.perRow, height = Math.max(1, Math.ceil(scene.count / this.perRow));
    if (height > this.maxTexture) throw new Error('Scene exceeds the GPU texture budget.');
    gl.activeTexture(gl.TEXTURE0);
    gl.bindTexture(gl.TEXTURE_2D, this.records);
    gl.pixelStorei(gl.UNPACK_FLIP_Y_WEBGL, false);
    gl.pixelStorei(gl.UNPACK_PREMULTIPLY_ALPHA_WEBGL, false);
    // Upload complete rows and the unpadded tail without duplicating a large CPU cloud.
    gl.texImage2D(gl.TEXTURE_2D, 0, gl.RGBA32F, width, height, 0, gl.RGBA, gl.FLOAT, null);
    const rows = Math.floor(scene.count / this.perRow), used = this.perRow * rows;
    if (rows) gl.texSubImage2D(gl.TEXTURE_2D, 0, 0, 0, width, rows, gl.RGBA, gl.FLOAT, scene.data);
    if (scene.count > used) gl.texSubImage2D(gl.TEXTURE_2D, 0, 0, rows, (scene.count-used)*4, 1,
      gl.RGBA, gl.FLOAT, scene.data, used * STRIDE);
    gl.bindBuffer(gl.ARRAY_BUFFER, this.buffers[1]);
    gl.bufferData(gl.ARRAY_BUFFER, Math.max(4, scene.count * 4), gl.DYNAMIC_DRAW);
    gl.bindTexture(gl.TEXTURE_2D, this.photo);
    if (scene.photo) {
      gl.texImage2D(gl.TEXTURE_2D, 0, gl.RGBA, gl.RGBA, gl.UNSIGNED_BYTE,
        photoSource(scene.photo.image, Math.min(this.maxTexture, 2560)));
      gl.texParameteri(gl.TEXTURE_2D, gl.TEXTURE_MIN_FILTER, gl.LINEAR_MIPMAP_LINEAR);
      gl.generateMipmap(gl.TEXTURE_2D);
      gl.bindVertexArray(this.meshVAO);
      gl.bindBuffer(gl.ARRAY_BUFFER, vertices);
      gl.bufferData(gl.ARRAY_BUFFER, scene.photo.mesh, gl.STATIC_DRAW);
      gl.bindBuffer(gl.ELEMENT_ARRAY_BUFFER, indices);
      gl.bufferData(gl.ELEMENT_ARRAY_BUFFER, scene.photo.indices, gl.STATIC_DRAW);
      gl.bindVertexArray(null);
    } else {
      gl.texImage2D(gl.TEXTURE_2D, 0, gl.RGBA, 1, 1, 0, gl.RGBA, gl.UNSIGNED_BYTE, null);
    }
  }

  draw(scene, order, p) {
    const gl = this.gl, v = p.viewport;
    gl.viewport(v.x, v.y, v.width, v.height);
    gl.colorMask(true,true,true,true);
    if (p.clear) {
      const scissored = gl.isEnabled(gl.SCISSOR_TEST);
      const old = scissored && gl.getParameter(gl.SCISSOR_BOX);
      gl.enable(gl.SCISSOR_TEST); gl.scissor(v.x,v.y,v.width,v.height);
      gl.clearColor(0,0,0,0); gl.clear(gl.COLOR_BUFFER_BIT);
      if (scissored) gl.scissor(...old); else gl.disable(gl.SCISSOR_TEST);
    }
    if (!scene || p.opacity === 0 || p.reveal === 0) return 0;
    gl.disable(gl.CULL_FACE); gl.disable(gl.DEPTH_TEST);
    gl.enable(gl.BLEND); gl.blendEquation(gl.FUNC_ADD); gl.blendFunc(gl.ONE, gl.ONE_MINUS_SRC_ALPHA);
    gl.activeTexture(gl.TEXTURE0);
    const {mix, original, orb} = gatherWeights(p.gather);
    const meshAlpha = scene.photo ? 1 - smooth(0, 0.25, mix) : 0;
    const uniforms = (program, opacity) => {
      gl.useProgram(program.id);
      gl.uniformMatrix4fv(program.uViewModel, false, p.viewModel);
      gl.uniformMatrix4fv(program.uProjection, false, p.projectionMatrix);
      gl.uniform4f(program.uEffect, opacity, p.edgeFade, mix, p.reveal);
    };
    let drawn = 0;
    if (meshAlpha < 0.999 && scene.count) {
      if (order.sort(p.viewModel, p.gather)) {
        gl.bindBuffer(gl.ARRAY_BUFFER, this.buffers[1]);
        gl.bufferSubData(gl.ARRAY_BUFFER, 0, order.order, 0, order.count);
      }
      const shader = this.splat;
      uniforms(shader, p.opacity * (1 - meshAlpha));
      gl.bindTexture(gl.TEXTURE_2D, this.records); gl.uniform1i(shader.uRecords, 0);
      gl.uniform1i(shader.uPerRow, this.perRow); gl.uniform2f(shader.uViewport, v.width, v.height);
      gl.uniform2f(shader.uWeights, original, orb);
      gl.uniform1f(shader.uCoverage, Math.min(2, Math.sqrt(scene.decimation ?? 1)));
      gl.bindVertexArray(this.splatVAO);
      gl.drawArraysInstanced(gl.TRIANGLE_STRIP, 0, 4, order.count);
      drawn = order.count;
    }
    if (meshAlpha > 0.001) {
      const shader = this.mesh;
      uniforms(shader, p.opacity * meshAlpha);
      gl.bindTexture(gl.TEXTURE_2D, this.photo); gl.uniform1i(shader.uPhoto, 0);
      gl.bindVertexArray(this.meshVAO);
      gl.drawElements(gl.TRIANGLES, scene.photo.indices.length, gl.UNSIGNED_SHORT, 0);
    }
    gl.bindVertexArray(null);
    return drawn;
  }

  dispose() {
    const gl = this.gl;
    for (const buf of this.buffers) gl.deleteBuffer(buf);
    for (const vao of [this.splatVAO, this.meshVAO]) gl.deleteVertexArray(vao);
    gl.deleteProgram(this.splat.id); gl.deleteProgram(this.mesh.id);
    gl.deleteTexture(this.records); gl.deleteTexture(this.photo);
  }
}
