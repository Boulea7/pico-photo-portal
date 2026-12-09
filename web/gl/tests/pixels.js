import {createGaussianRenderer} from '../gaussian.js';

const size = 512;
const metadata = {
  camera: {width:size, height:size, fx:size, fy:size, cx:size/2, cy:size/2},
  depth: {p05:1.4, p50:2, p95:2.6},
};
const projection = new Float32Array([2,0,0,0, 0,2,0,0, 0,0,-1.00002,-1, 0,0,-0.0200002,0]);
const red = [255,0,0,244], blue = [0,0,255,244], identityRotation = [255,128,128,128];

function camera(x = 0, reverse = false) {
  const dir = reverse ? -1 : 1;
  return new Float32Array([dir,0,0,0, 0,1,0,0, 0,0,dir,0, -x,0,-1,1]);
}

function row(x,y,z,sx,sy,sz,rgba,quat = identityRotation) {
  return [x,y,z,sx,sy,sz,...rgba,...quat];
}

function encode(rows) {
  const buffer = new ArrayBuffer(rows.length * 32);
  const view = new DataView(buffer), bytes = new Uint8Array(buffer);
  rows.forEach((record, index) => {
    for (let i=0; i<6; i++) view.setFloat32(index*32+i*4, record[i], true);
    bytes.set(record.slice(6), index*32+24);
  });
  return buffer;
}

function moments(pixels, channel) {
  let weight=0, x=0, y=0, xx=0, yy=0, xy=0, xmin=size, xmax=-1;
  for (let j=0; j<size; j++) for (let i=0; i<size; i++) {
    const value = pixels[(j*size+i)*4+channel]/255;
    if (value < 0.02) continue;
    weight+=value; x+=i*value; y+=j*value; xx+=i*i*value; yy+=j*j*value; xy+=i*j*value;
    xmin=Math.min(xmin,i); xmax=Math.max(xmax,i);
  }
  if (!weight) return {weight:0};
  x/=weight; y/=weight; xx=xx/weight-x*x; yy=yy/weight-y*y; xy=xy/weight-x*y;
  return {weight, x, sigmaX:Math.sqrt(xx), sigmaY:Math.sqrt(yy), width:xmax-xmin+1,
    angle:Math.atan2(2*xy,xx-yy)*90/Math.PI};
}

function checkBackend(software) {
  const canvas = document.createElement('canvas');
  canvas.width=canvas.height=size;
  const gl = software ? null : canvas.getContext('webgl2', {alpha:true, antialias:false, preserveDrawingBuffer:true});
  if (!gl && !software) throw new Error('WebGL2 is unavailable on this browser.');
  const renderer = createGaussianRenderer(canvas, software ? {forceCanvas:true} : {gl});
  const ctx = software ? canvas.getContext('2d') : null;
  const read = () => {
    if (ctx) return ctx.getImageData(0,0,size,size).data;
    const pixels = new Uint8Array(size*size*4);
    gl.readPixels(0,0,size,size,gl.RGBA,gl.UNSIGNED_BYTE,pixels);
    return pixels;
  };
  const draw = (rows, viewMatrix = camera(), options = {}) => {
    if (rows) renderer.setSplat(encode(rows),metadata);
    renderer.draw({viewMatrix,projectionMatrix:projection,edgeFade:0,...options});
    return read();
  };
  const center = pixels => [...pixels.slice((256*size+256)*4,(256*size+256)*4+4)];
  try {
    const overlap = [row(0,0,1.4,.057,.057,.025,red),row(0,0,2.6,.095,.095,.035,blue)];
    const front = center(draw(overlap)), back = center(draw(null,camera(0,true)));
    const separate = [row(0,.19,1.4,.04,.04,.02,red),row(0,-.31,2.6,.06,.06,.02,blue)];
    const left = draw(separate,camera(-.032)), right = draw(null,camera(.032));
    const disparity = [0,2].map(channel => moments(left,channel).x-moments(right,channel).x);
    const expected = [size*.064/.7,size*.064/1.3];
    const early = draw(null,camera(),{reveal:.45});
    const earlyWeight = [moments(early,0).weight,moments(early,2).weight];
    const full = draw(null,camera(),{reveal:1});
    const fullWeight = [moments(full,0).weight,moments(full,2).weight];
    const emptyWeight = moments(draw(null,camera(),{reveal:0}),3).weight;
    const horizontal = moments(draw([row(0,0,2,.125,.021,.03,red)]),0);
    const tilted = moments(draw([row(0,0,2,.125,.021,.03,red,[246,128,128,177])]),0);
    const zAxis = moments(draw([row(0,0,2,.02,.024,.14,red)]),0).sigmaX;
    renderer.drawOrbit({yaw:Math.PI/3,edgeFade:0,fit:1});
    const zAxisTurned = moments(read(),0).sigmaX;
    const field = [];
    for (let y=0; y<24; y++) for (let x=0; x<36; x++) {
      field.push(row((x/35-.5)*1.7,(y/23-.5)*1.3,2,.025,.025,.013,[110,170,90,245]));
    }
    const widths = [moments(draw(field),3).width, moments(draw(null,camera(),{gather:1}),3).width];
    const debugInfo = gl?.getExtension('WEBGL_debug_renderer_info');
    const error = gl?.getError() ?? 0;
    // RGB readback on canvas 2D is straight alpha, while WebGL returns premultiplied RGB.
    const tolerance = software ? 1 : .10;
    return {
      passed: front[0] > 220 && front[2] < 30 && back[2] > 220 && back[0] < 30
        && disparity.every((v,i)=>Math.abs(v-expected[i])<tolerance) && emptyWeight===0
        && earlyWeight[0]>100 && earlyWeight[1]===0 && fullWeight.every(w=>w>100)
        && horizontal.sigmaX>4*horizontal.sigmaY && Math.abs(Math.abs(tilted.angle)-45)<1
        && zAxisTurned>4*zAxis && widths[0]>4*widths[1] && error===0,
      backend:renderer.stats.backend,
      gpu:debugInfo ? gl.getParameter(debugInfo.UNMASKED_RENDERER_WEBGL) : undefined,
      front, back, disparity, expected, earlyWeight, fullWeight, emptyWeight,
      horizontalSigma:[horizontal.sigmaX,horizontal.sigmaY], tiltedAngle:tilted.angle,
      depthAxisSigma:[zAxis,zAxisTurned], widths, error,
    };
  } finally {
    renderer.dispose();
  }
}

async function checkPhoto() {
  const image = new Image();
  image.src='/assets/snow.jpg';
  await image.decode();
  const canvas=document.createElement('canvas');
  canvas.width=512; canvas.height=384;
  const gl=canvas.getContext('webgl2',{alpha:true,antialias:false,preserveDrawingBuffer:true});
  const renderer=createGaussianRenderer(canvas,{gl});
  try {
    await renderer.setImage(image);
    renderer.drawOrbit({edgeFade:0});
    const pixels=new Uint8Array(512*384*4);
    gl.readPixels(0,0,512,384,gl.RGBA,gl.UNSIGNED_BYTE,pixels);
    const ref=document.createElement('canvas');
    ref.width=512; ref.height=384;
    const ctx=ref.getContext('2d',{willReadFrequently:true});
    const scale=.92*Math.min(512/image.width,384/image.height);
    const w=image.width*scale, h=image.height*scale;
    ctx.drawImage(image,(512-w)/2,(384-h)/2,w,h);
    const original=ctx.getImageData(0,0,512,384).data;
    let sum=0, channels=0;
    for (let y=Math.ceil((384-h)/2+.1*h); y<(384-h)/2+.9*h; y++) {
      for (let x=Math.ceil((512-w)/2+.1*w); x<(512-w)/2+.9*w; x++) {
        const a=(y*512+x)*4, b=((383-y)*512+x)*4;
        for (let c=0; c<3; c++) { sum+=Math.abs(original[a+c]-pixels[b+c]); channels++; }
      }
    }
    const error=sum/channels;
    return {passed:error<8 && pixels[3]===0 && renderer.stats.kind==='photo-preview',
      source:[image.width,image.height], samplePixels:channels/3, meanAbsoluteRGBError:error,
      cornerAlpha:pixels[3], kind:renderer.stats.kind};
  } finally {
    renderer.dispose();
  }
}

async function checkContour() {
  const root = '/assets/scenes/waterfall/';
  const [meta, data] = await Promise.all([
    fetch(root + 'scene.json').then(response => response.json()),
    fetch(root + 'scene.splat').then(response => response.arrayBuffer()),
  ]);
  const canvas = document.createElement('canvas');
  canvas.width = 860; canvas.height = 600;
  const gl = canvas.getContext('webgl2', {alpha:true, antialias:false, preserveDrawingBuffer:true});
  const renderer = createGaussianRenderer(canvas, {gl});
  const {width, height} = canvas;
  const pixels = edgeFade => {
    renderer.drawOrbit({edgeFade});
    const result = new Uint8Array(width*height*4);
    gl.readPixels(0, 0, width, height, gl.RGBA, gl.UNSIGNED_BYTE, result);
    return result;
  };
  try {
    renderer.setSplat(data, meta);
    const full = pixels(0), bounded = pixels(1);
    const scale = .92*Math.min(width/meta.camera.width, height/meta.camera.height);
    const w = meta.camera.width*scale, h = meta.camera.height*scale;
    let corePixels = 0, coreChanges = 0, roomPixels = 0;
    const leftBoundary = [];
    for (let y=0; y<height; y++) {
      let first = -1;
      for (let x=0; x<width; x++) {
        const k = (y*width+x)*4;
        if (full[k+3] > 180 && bounded[k+3] < 30) roomPixels++;
        if (first < 0 && bounded[k+3] > 230) first = x;
        const u = (x-(width-w)/2)/w, v = (height-1-y-(height-h)/2)/h;
        if (Math.min(u,v,1-u,1-v) <= .27) continue;
        corePixels++;
        if (full[k] !== bounded[k] || full[k+1] !== bounded[k+1]
          || full[k+2] !== bounded[k+2] || full[k+3] !== bounded[k+3]) coreChanges++;
      }
      if (first >= 0 && Math.abs(y-height/2) < h*.36) leftBoundary.push(first);
    }
    const contourSpan = Math.max(...leftBoundary) - Math.min(...leftBoundary);
    return {
      passed: corePixels > 50000 && coreChanges < corePixels*.0001 && roomPixels > 25000 && contourSpan > 35,
      corePixels, coreChanges, roomPixels, contourSpan,
    };
  } finally {
    renderer.dispose();
  }
}

export async function checkPixels() {
  const webgl=checkBackend(false), canvas2d=checkBackend(true), originalPhoto=await checkPhoto();
  const contour=await checkContour();
  return {passed:webgl.passed && canvas2d.passed && originalPhoto.passed && contour.passed,
    webgl, canvas2d, originalPhoto, contour};
}
