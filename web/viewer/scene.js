const clamp = (value, min, max) => Math.min(max, Math.max(min, value));
const smooth = value => value * value * (3 - 2 * value);
const duration = (start, length, now) => clamp((now - start) / length, 0, 1);
const reduced = matchMedia('(prefers-reduced-motion: reduce)');
const holdDelay = 900;
const holdDuration = 1250;
const revealDuration = 1800;
const holdCompression = age => reduced.matches ? Number(age >= holdDelay) : smooth(duration(holdDelay, holdDuration, age));

export class SpatialScene {
  constructor({ element, canvas, poster, grab, onChange }) {
    Object.assign(this, { element, canvas, poster, grab, onChange });
    this.phase = 'empty';
    this.key = null;
    this.kind = 'none';
    this.x = this.y = this.targetX = this.targetY = .5;
    this.yaw = this.pitch = this.targetYaw = this.targetPitch = 0;
    this.distance = this.targetDistance = 1.35;
    this.releasedCompression = 0;
    this.tourPan = 0;
    this.listeners = new AbortController();
    const options = { signal: this.listeners.signal };
    window.addEventListener('resize', () => this.resize(), options);
    canvas.addEventListener('webglcontextlost', event => {
      event.preventDefault();
      this.gl?.dispose();
      this.gl = null;
      this.setSurface(this.hasImage ? 'fallback' : 'none');
    }, options);
    canvas.addEventListener('webglcontextrestored', () => {
      if (!this.key) return;
      const { key, readImage, readScene } = this;
      this.begin(key, readImage);
      if (readScene) this.loadScene(readScene);
    }, options);
  }

  setSurface(kind) {
    this.kind = kind;
    this.element.dataset.surface = kind === 'fallback' ? 'image' : 'gl';
    this.element.hidden = kind === 'none';
    this.onChange();
    this.invalidate();
  }

  resize() {
    if (this.gl && !this.element.hidden) this.gl.resize(Math.min(devicePixelRatio || 1, 1.7));
    this.invalidate();
  }

  clear() {
    this.controller?.abort();
    this.controller = null;
    this.gl?.dispose();
    this.gl = null;
    if (this.objectUrl) URL.revokeObjectURL(this.objectUrl);
    this.objectUrl = null;
    this.poster.removeAttribute('src');
    this.key = this.readImage = this.readScene = null;
    this.metadata = this.imageError = this.sceneError = null;
    this.delayedReveal = null;
    this.stopTour();
    this.sceneLoading = this.hasImage = false;
    this.setSurface('none');
  }

  begin(key, readImage) {
    this.clear();
    this.key = key;
    this.readImage = readImage;
    this.controller = new AbortController();
    const { signal } = this.controller;
    this.glReady = this.openRenderer(signal);
    this.imageReady = this.installImage(readImage, signal);
  }

  async openRenderer(signal) {
    try {
      const { createGaussianRenderer } = await import('/gl/gaussian.js');
      if (signal.aborted) return null;
      this.gl = createGaussianRenderer(this.canvas);
    } catch {
      // A 2D image remains available on browsers without a usable WebGL context.
      if (!signal.aborted) this.gl = null;
    }
    return this.gl;
  }

  async installImage(readImage, signal) {
    let url;
    try {
      const blob = await readImage(signal);
      if (signal.aborted) return;
      url = URL.createObjectURL(blob);
      const image = new Image();
      image.src = url;
      await image.decode();
      if (signal.aborted) return;
      this.objectUrl = url;
      this.poster.src = url;
      this.hasImage = true;
      this.setSurface('fallback');
      const gl = await this.glReady;
      if (!gl || signal.aborted) return;
      await gl.setImage(image);
      if (signal.aborted) return;
      this.setSurface('photo');
      this.resize();
    } catch {
      if (signal.aborted) return;
      if (!this.hasImage) this.imageError = '原图载入失败';
      this.onChange();
    } finally {
      if (url && url !== this.objectUrl) URL.revokeObjectURL(url);
    }
  }

  async loadScene(readScene) {
    if (!this.key || this.sceneLoading || this.kind === 'gaussian') return;
    this.readScene = readScene;
    const { signal } = this.controller;
    this.sceneLoading = true;
    this.sceneError = null;
    this.onChange();
    try {
      // Install the original first. A slow image decode must never overwrite the final splats.
      const gl = await this.glReady;
      if (!gl || signal.aborted) return;
      const [metadata, buffer] = await readScene(signal);
      await this.imageReady;
      if (signal.aborted) return;
      gl.setSplat(buffer, metadata);
      this.metadata = metadata;
      // A personal photograph may finish reconstructing well after release. Reveal its actual depth at the existing anchor.
      if (this.phase === 'placed' && !this.restoredPlacement && performance.now() - this.changed > 600) this.delayedReveal = performance.now();
      this.setSurface('gaussian');
      this.resize();
    } catch {
      if (!signal.aborted) this.sceneError = '高斯场景载入失败';
    } finally {
      if (!signal.aborted) {
        this.sceneLoading = false;
        this.onChange();
      }
    }
  }

  update({ phase, x = .5, y = .5 }, immediate = false) {
    this.targetX = Number.isFinite(x) ? x : .5;
    this.targetY = Number.isFinite(y) ? y : .5;
    if (phase !== this.phase) {
      const now = performance.now();
      this.releasedCompression = this.phase === 'lifted' && phase === 'placed' && !immediate
        ? holdCompression(now - this.changed) : 0;
      this.phase = phase;
      this.changed = now - (immediate ? revealDuration : 0);
      this.restoredPlacement = immediate && phase === 'placed';
      this.stopTour();
      this.delayedReveal = null;
      if (phase !== 'placed') { this.orbit(0, 0); this.zoom(1.35); }
      if (phase === 'staged' || phase === 'empty' || immediate) {
        this.x = this.targetX;
        this.y = this.targetY;
      }
    }
    this.grab.hidden = phase !== 'staged';
    this.invalidate();
  }

  orbit(yaw, pitch) {
    this.stopTour();
    this.targetYaw = clamp(yaw, -.36, .36);
    this.targetPitch = clamp(pitch, -.25, .25);
    this.invalidate();
  }

  zoom(distance) {
    this.stopTour();
    this.targetDistance = clamp(distance, .76, 1.8);
    this.invalidate();
  }

  startTour() {
    if (reduced.matches || this.phase !== 'placed' || this.kind !== 'gaussian') return;
    const revealStart = this.delayedReveal || this.changed;
    this.tourStart = Math.max(performance.now(), revealStart + 1150);
    this.invalidate();
  }

  stopTour() {
    this.tourStart = null;
  }

  invalidate() {
    if (!this.frame) this.frame = requestAnimationFrame(now => this.draw(now));
  }

  draw(now) {
    this.frame = 0;
    if (!this.key || this.phase === 'empty') return;
    const elapsed = Math.min(75, now - (this.lastFrame || now - 16));
    this.lastFrame = now;
    if (this.tourStart != null && now >= this.tourStart) {
      // This opt-in desktop replay moves the real 3D camera through the released scene.
      const t = duration(this.tourStart, 2520, now);
      const inward = smooth(Math.min(1, t / .57));
      const outward = smooth(Math.max(0, (t - .57) / .43));
      this.targetYaw = .16 * inward - .07 * outward;
      this.targetPitch = -.033 * inward + .047 * outward;
      this.targetDistance = 1.35 - .18 * inward + .075 * outward;
      this.tourPan = .036 * inward - .024 * outward;
      if (t >= 1) this.stopTour();
    }
    if (this.tourStart == null) this.tourPan *= Math.exp(-Math.max(5, elapsed) / 140);
    const damping = reduced.matches ? 1 : 1 - Math.exp(-Math.max(5, elapsed) / 64);
    for (const [current, goal] of [['x', 'targetX'], ['y', 'targetY'], ['yaw', 'targetYaw'], ['pitch', 'targetPitch'], ['distance', 'targetDistance']]) {
      this[current] += (this[goal] - this[current]) * damping;
    }
    let scale = .35;
    let gather = 0;
    let reveal = 1;
    let compression = 0;
    let animating = false;
    if (this.phase === 'lifted') {
      const age = now - this.changed;
      const t = reduced.matches ? 1 : duration(this.changed, 700, now);
      gather = smooth(t);
      scale = .35 + .56 * smooth(t);
      compression = holdCompression(age);
      animating = age < holdDelay + (reduced.matches ? 0 : holdDuration);
    } else if (this.phase === 'placed') {
      const t = reduced.matches ? 1 : duration(this.changed, revealDuration, now);
      gather = 1 - smooth(Math.min(1, t * 3.7));
      reveal = t;
      if (this.delayedReveal && !reduced.matches) reveal = Math.min(reveal, duration(this.delayedReveal, revealDuration, now));
      if (this.releasedCompression && !reduced.matches) {
        // Carry the visible fingertip particle into the first instants of the depth reveal.
        compression = this.releasedCompression * (1 - smooth(duration(this.changed, 330, now)));
        const fingertip = this.releasedCompression * (1 - smooth(duration(this.changed, 125, now)));
        reveal = Math.max(reveal, fingertip);
      }
      scale = .91 + .13 * smooth(t);
      animating = t < 1 || reveal < 1;
    }
    if (compression > 0) {
      const camera = this.metadata?.camera;
      const aspect = camera?.width / camera?.height || this.poster.naturalWidth / this.poster.naturalHeight || 1;
      const fittedWidth = Math.min(this.element.clientWidth, this.element.clientHeight * aspect);
      // The gathered sphere is 0.15 of the capture width, fitted at 0.92 by the orbit camera.
      const pinpointScale = Math.min(.91, 9 / Math.max(1, fittedWidth * .15 * .92));
      scale *= 1 + (pinpointScale / .91 - 1) * compression;
    }
    this.element.style.opacity = compression ? (1 - .62 * compression).toFixed(3) : '';
    const dx = (this.x - .5) * innerWidth * .54;
    const dy = (this.y - .5) * innerHeight * .55;
    this.element.style.transform = `translate(-50%, -50%) translate(${dx.toFixed(1)}px, ${dy.toFixed(1)}px) scale(${scale.toFixed(4)})`;
    if (this.kind === 'fallback') {
      const size = 1 - gather * .82;
      this.poster.style.transform = `scale(${size})`;
    } else if (this.gl && this.kind !== 'none') {
      const edgeFade = this.phase === 'placed' ? 1 : gather;
      this.gl.drawOrbit({ yaw: this.yaw, pitch: this.pitch, panX: this.yaw * .13 + this.tourPan, panY: this.pitch * .1,
        distance: this.distance, gather, reveal, edgeFade });
    }
    const moving = Math.abs(this.targetX - this.x) + Math.abs(this.targetY - this.y)
      + Math.abs(this.targetYaw - this.yaw) + Math.abs(this.targetPitch - this.pitch) + Math.abs(this.targetDistance - this.distance);
    if (animating || this.tourStart != null || Math.abs(this.tourPan) > .0005 || moving > .00025) this.invalidate();
  }

  dispose() {
    this.listeners.abort();
    this.clear();
    cancelAnimationFrame(this.frame);
    this.frame = 0;
  }
}
