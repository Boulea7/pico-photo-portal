import { createReadStream } from 'node:fs';
import { extname } from 'node:path';
import { pipeline } from 'node:stream/promises';
import { HttpError, publicFile } from './io.mjs';
import { catalogSamples } from './scenes.mjs';

const mime = {
  '.html': 'text/html; charset=utf-8', '.css': 'text/css; charset=utf-8',
  '.js': 'text/javascript; charset=utf-8', '.mjs': 'text/javascript; charset=utf-8',
  '.json': 'application/json; charset=utf-8', '.jpg': 'image/jpeg', '.jpeg': 'image/jpeg',
  '.png': 'image/png', '.webp': 'image/webp', '.svg': 'image/svg+xml', '.ico': 'image/x-icon',
  '.woff2': 'font/woff2', '.woff': 'font/woff', '.wasm': 'application/wasm',
  '.splat': 'application/octet-stream', '.webmanifest': 'application/manifest+json', '.m4a': 'audio/mp4',
};

export async function sendFile(request, response, root, segments) {
  const type = mime[extname(segments.at(-1)).toLowerCase()];
  if (!type) throw new HttpError(404, 'not_found');
  const { file, size } = await publicFile(root, ...segments);
  let start = 0;
  let end = size - 1;
  const range = request.headers.range;
  // WebKit asks for a small byte range before playing local AAC tracks.
  if (range) {
    const match = /^bytes=(\d*)-(\d*)$/.exec(range);
    if (match && (match[1] || match[2])) {
      start = match[1] ? Number(match[1]) : Math.max(0, size - Number(match[2]));
      if (match[1] && match[2]) end = Math.min(end, Number(match[2]));
    }
    if (!match || (!match[1] && !match[2]) || !Number.isSafeInteger(start) || end < start) {
      response.setHeader('Content-Range', 'bytes */' + size);
      throw new HttpError(416, 'invalid_range');
    }
    response.setHeader('Content-Range', 'bytes ' + start + '-' + end + '/' + size);
  }
  response.writeHead(range ? 206 : 200, {
    'Content-Type': type, 'Content-Length': end - start + 1, 'Accept-Ranges': 'bytes',
  });
  if (request.method === 'HEAD' || !size) return response.end();
  await pipeline(createReadStream(file, { start, end }), response);
}

export function publicAsset(parts, samples) {
  if (parts.length === 1) {
    return ['catalog.json', 'room.webp'].includes(parts[0]) || samples.some(({ id }) => parts[0] === id + '.jpg');
  }
  if (parts.length === 2 && parts[0] === 'audio') {
    return ['scene-audio.js', 'grab.m4a', 'release.m4a'].includes(parts[1]) ||
      samples.some(({ id }) => parts[1] === id + '.m4a');
  }
  return parts.length === 3 && parts[0] === 'scenes' && ['scene.json', 'scene.splat'].includes(parts[2]) &&
    samples.some(({ id }) => id === parts[1]);
}

export async function staticResponse(request, response, path, web, assets) {
  if (request.method !== 'GET' && request.method !== 'HEAD') throw new HttpError(405, 'method_not_allowed');
  if (path === '/phone' || path === '/viewer' || path === '/nearby') {
    response.writeHead(308, { Location: path + '/' });
    return response.end();
  }
  if (path === '/viewer/') return sendFile(request, response, web, ['index.html']);
  const parts = path.split('/').slice(1);
  if (parts.at(-1) === '') parts[parts.length - 1] = 'index.html';
  if (parts[0] === 'assets') {
    const asset = parts.slice(1);
    if (!publicAsset(asset, await catalogSamples(assets))) throw new HttpError(404, 'not_found');
    return sendFile(request, response, assets, asset);
  }
  return sendFile(request, response, web, parts);
}
