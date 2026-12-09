import {identity, multiply, orbitCamera, DepthOrder} from './camera.js';
import {clamp, decodeSplat, imagePreview} from './scene.js';
import {WebGLBackend} from './webgl.js';
import {CanvasBackend} from './canvas.js';

async function decodedImage(source) {
  if (typeof source === 'string' || source instanceof URL) {
    const image = new Image();
    image.crossOrigin = 'anonymous';
    image.src = String(source);
    await image.decode();
    return image;
  }
  if (typeof Blob !== 'undefined' && source instanceof Blob) return createImageBitmap(source);
  if (source?.decode && !source.complete) await source.decode();
  return source;
}

/**
 * Splat positions use OpenCV meters on disk. Rendering uses OpenGL axes and an
 * object width of one capture frustum at median depth. Matrices are column-major.
 * draw() renders into the currently bound framebuffer and accepts an XR viewport.
 * Use clear:false when compositing with another pass, or clear:true for a transparent layer.
 */
export function createGaussianRenderer(canvas, options = {}) {
  const mobile = /Android|iPhone|iPad|PICO/i.test(globalThis.navigator?.userAgent || '');
  const gl = options.forceCanvas ? null : options.gl || canvas.getContext('webgl2',
    {alpha:true, premultipliedAlpha:true, antialias:false, depth:false, stencil:false, powerPreference:'high-performance'});
  const ctx = gl ? null : canvas.getContext('2d', {alpha:true});
  if (!gl && !ctx) throw new Error('The canvas has no supported graphics context.');
  let backend = gl ? new WebGLBackend(gl) : new CanvasBackend(ctx);
  const maxSplats = Math.max(1, Math.min(options.maxSplats ?? (mobile ? 210000 : 420000),
    gl ? Math.min(1400000, backend.maxTexture ** 2 / 4) : 18000));
  const previewSamples = Math.max(4, Math.min(options.previewSamples ?? (mobile ? 34000 : 52000), maxSplats, gl ? 100000 : 14000));
  const stats = {backend:gl ? 'webgl2' : 'canvas2d', kind:null, engine:null, count:0, sourceCount:0, drawn:0, lost:false};
  let scene = null, order = null, generation = 0, disposed = false, ownedImage = null;
  const onLost = event => { event.preventDefault(); stats.lost = true; };
  const onRestore = () => {
    if (disposed) return;
    backend = new WebGLBackend(gl);
    if (scene) { backend.load(scene); order = new DepthOrder(scene); }
    stats.lost = false;
  };
  if (gl) {
    canvas.addEventListener('webglcontextlost', onLost);
    canvas.addEventListener('webglcontextrestored', onRestore);
  }
  function activate(nextScene, bitmap = null) {
    if (disposed) throw new Error('The Gaussian renderer has been disposed.');
    if (!stats.lost) backend.load(nextScene);
    const oldImage = ownedImage;
    scene = nextScene; order = new DepthOrder(scene); ownedImage = bitmap;
    stats.kind = scene.kind; stats.engine = scene.engine;
    stats.count = scene.count; stats.sourceCount = scene.sourceCount; stats.drawn = 0;
    oldImage?.close();
    return stats;
  }
  function viewport(input) {
    if (Array.isArray(input) || ArrayBuffer.isView(input)) {
      return {x:input[0],y:input[1],width:input[2],height:input[3]};
    }
    return {x:input?.x ?? 0, y:input?.y ?? 0, width:input?.width ?? canvas.width, height:input?.height ?? canvas.height};
  }
  function draw(params = {}) {
    if (disposed || stats.lost) return;
    const view = viewport(params.viewport);
    if (view.width < 1 || view.height < 1) return;
    stats.drawn = backend.draw(scene, order, {
      viewModel:multiply(params.viewMatrix || identity, params.modelMatrix || identity),
      projectionMatrix:params.projectionMatrix || identity, viewport:view,
      opacity:clamp(params.opacity ?? 1), edgeFade:clamp(params.edgeFade ?? 1), gather:clamp(params.gather ?? 0),
      reveal:clamp(params.reveal ?? params.placement ?? 1), clear:params.clear ?? true,
    });
  }
  function drawOrbit(params = {}) {
    const view = viewport(params.viewport);
    draw(scene ? {...params, ...orbitCamera(scene.frame, view, params), viewport:view} : params);
  }
  return {
    stats, draw, drawOrbit,
    setSplat(buffer, metadata) {
      if (disposed) throw new Error('The Gaussian renderer has been disposed.');
      generation++;
      return activate(decodeSplat(buffer, metadata, maxSplats));
    },
    async setImage(source) {
      if (disposed) throw new Error('The Gaussian renderer has been disposed.');
      const request = ++generation;
      const image = await decodedImage(source);
      const bitmap = typeof Blob !== 'undefined' && source instanceof Blob ? image : null;
      if (request !== generation || disposed) { bitmap?.close(); return stats; }
      try { return activate(imagePreview(image, previewSamples), bitmap); }
      catch (error) { bitmap?.close(); throw error; }
    },
    resize(pixelRatio = globalThis.devicePixelRatio || 1) {
      const rect = canvas.getBoundingClientRect();
      const w = Math.max(1, canvas.clientWidth || rect.width), h = Math.max(1, canvas.clientHeight || rect.height);
      const pixels = gl ? (mobile ? 1400000 : 3200000) : 560000;
      const ratio = Math.min(Math.max(0.1, pixelRatio), 2, Math.sqrt(pixels / (w*h)), 4096/Math.max(w,h));
      const width = Math.max(1, Math.round(w*ratio)), height = Math.max(1, Math.round(h*ratio));
      const changed = canvas.width !== width || canvas.height !== height;
      if (changed) { canvas.width = width; canvas.height = height; }
      return changed;
    },
    dispose() {
      if (disposed) return;
      disposed = true; generation++;
      canvas.removeEventListener('webglcontextlost', onLost);
      canvas.removeEventListener('webglcontextrestored', onRestore);
      if (!stats.lost) backend.dispose();
      ownedImage?.close(); scene = order = ownedImage = null;
    },
  };
}
