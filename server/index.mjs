import { createServer } from 'node:http';
import { resolve } from 'node:path';
import { fileURLToPath, pathToFileURL } from 'node:url';
import { HttpError, MemoryBudget, MiB, mimeType, publicFile, readBody, readJson, sendBuffer, sendJson } from './io.mjs';
import { imageSize, photoTypes } from './images.mjs';
import { addressOrigin, advertise, localBonjourHost, publicBase, requestOrigin, shareOrigin } from './network.mjs';
import { logNearbyFailure, NearbyBrowserPhones, nearbyBrowserRequest } from './nearby.mjs';
import { SceneWorker } from './scenes.mjs';
import { Sessions, digest, opaqueId } from './session.mjs';
import { staticResponse } from './static.mjs';

const project = fileURLToPath(new URL('../', import.meta.url));

function integer(value, fallback, maximum) {
  if (value === null) return fallback;
  const number = Number(value);
  if (!/^\d+$/.test(value) || !Number.isSafeInteger(number) || number > maximum) {
    throw new HttpError(400, 'invalid_parameter');
  }
  return number;
}

function checkMethod(request, ...allowed) {
  if (!allowed.includes(request.method)) throw new HttpError(405, 'method_not_allowed');
}

function noBody(request) {
  if (request.headers['transfer-encoding'] || Number(request.headers['content-length'] || 0) > 0) {
    throw new HttpError(400, 'unexpected_body');
  }
}

function limitAnonymous() {
  let until = 0;
  let total = 0;
  const peers = new Map();
  return peer => {
    if (Date.now() >= until) {
      peers.clear();
      total = 0;
      until = Date.now() + 60_000;
    }
    const hits = peers.get(peer) || 0;
    if (hits >= 24 || total >= 120) throw new HttpError(429, 'too_many_attempts');
    total++;
    peers.set(peer, hits + 1);
  };
}

export function createPortalServer(options = {}) {
  const web = resolve(options.web || resolve(project, 'web'));
  const assets = resolve(options.assets || resolve(project, 'assets'));
  const configured = publicBase(options.publicUrl);
  const maxPhoto = options.maxPhotoBytes ?? 12 * MiB;
  const totalBytes = options.maxMemoryBytes ?? 192 * MiB;
  // Keep room for reset and pairing commands even when photos and scenes
  // fill their allocation. Both allocations fit within the same total cap.
  const controlBytes = Math.min(256 * 1024, Math.floor(totalBytes / 4));
  const control = new MemoryBudget(controlBytes);
  const budget = new MemoryBudget(totalBytes - controlBytes);
  const nearby = new NearbyBrowserPhones({ budget, control, maxPhoto, limit: options.maxSessions ?? 16, ...options.nearby });
  const sessions = new Sessions(options.maxSessions ?? 16, options.ttlMs ?? 30 * 60_000);
  const worker = new SceneWorker({
    assets, budget, generator: resolve(options.generator || resolve(project, 'depth_scene/generate')),
    maxSceneBytes: options.maxSceneBytes ?? 16 * MiB, jobTimeoutMs: options.jobTimeoutMs ?? 120_000,
  });
  const attempt = limitAnonymous();
  const server = createServer({
    maxHeaderSize: 8192, headersTimeout: 15_000, requestTimeout: 60_000,
    keepAliveTimeout: 5_000, connectionsCheckingInterval: 1000,
  }, (request, response) => {
    response.setHeader('Cache-Control', 'no-store');
    response.setHeader('X-Content-Type-Options', 'nosniff');
    response.setHeader('Referrer-Policy', 'no-referrer');
    response.setHeader('Cross-Origin-Resource-Policy', 'same-origin');
    response.setHeader('Content-Security-Policy', "object-src 'none'; base-uri 'self'; frame-ancestors 'self'");
    handle(request, response).catch(error => {
      logNearbyFailure(request, error);
      if (response.headersSent || response.destroyed) return response.destroy();
      if (!request.complete) {
        // Discard unread bytes on this connection; never reuse it for a
        // second request after rejecting an incomplete upload.
        response.setHeader('Connection', 'close');
        request.resume();
      }
      const status = error instanceof HttpError ? error.status : 500;
      if (status === 429) response.setHeader('Retry-After', '2');
      sendJson(response, status, { error: error instanceof HttpError ? error.code : 'internal_error' });
    });
  });
  server.maxConnections = 96;
  server.hasNearbyPage = async () => {
    if (options.nearby?.enabled === false || (process.platform !== 'darwin' && !options.nearby?.register)) return false;
    try {
      await Promise.all([['nearby', 'index.html'], ['nearby', 'nearby.js'], ['nearby', 'nearby.css'], ['phone', 'photos.js']]
        .map(parts => publicFile(web, ...parts)));
      return true;
    } catch { return false; }
  };
  server.maxRequestsPerSocket = 1024;
  const cleanup = setInterval(() => sessions.sweep(), Math.min(options.ttlMs ?? 30_000, 30_000));
  cleanup.unref();
  server.once('close', () => {
    clearInterval(cleanup);
    nearby.close();
    for (const session of sessions.byId.values()) sessions.remove(session);
  });

  async function handle(request, response) {
    const origin = requestOrigin(request, configured, nearbyBrowserRequest(request));
    if (['GET', 'HEAD', 'DELETE'].includes(request.method)) noBody(request);
    if (!request.url.startsWith('/') || request.url.startsWith('//') || request.url.length > 4096) {
      throw new HttpError(400, 'invalid_url');
    }
    let path;
    try { path = decodeURIComponent(request.url.split('?')[0]); }
    catch { throw new HttpError(400, 'invalid_url'); }
    if (/[\\\0]/.test(path) || path.split('/').some(segment => segment === '.' || segment === '..')) {
      throw new HttpError(404, 'not_found');
    }
    const query = new URL(request.url, origin).searchParams;
    if (!path.startsWith('/api/')) {
      if (path === '/nearby/' && await server.hasNearbyPage()) response.setHeader('X-Photo-Portal-Nearby', '1');
      return staticResponse(request, response, path, web, assets);
    }
    if (path === '/api/nearby' || path.startsWith('/api/nearby/')) {
      if (query.size) throw new HttpError(400, 'unexpected_query');
      return nearby.route(path, request, response, origin, attempt, server.address().address);
    }
    if (path === '/api/health') {
      checkMethod(request, 'GET');
      const nearbyPage = await server.hasNearbyPage();
      return sendJson(response, 200, { service: 'pico-photo-portal', version: 1,
        nearby: nearbyPage ? '/nearby/' : null,
        ...(nearbyPage && server.nearbyHost ? { nearbyHost: server.nearbyHost } : {}) });
    }
    if (path === '/api/sessions') {
      checkMethod(request, 'POST');
      noBody(request);
      attempt(request.socket.remoteAddress);
      const { session, viewerToken, pairCode } = sessions.create();
      const base = shareOrigin(request, server.address(), configured);
      const phoneUrl = base + '/phone/#' + new URLSearchParams({ s: session.id, t: session.phoneToken });
      return sendJson(response, 201, {
        id: session.id, viewerToken, phoneToken: session.phoneToken, pairCode, phoneUrl, expiresAt: session.expiresAt, seq: 0,
      });
    }
    if (path === '/api/pair') {
      checkMethod(request, 'POST');
      attempt(request.socket.remoteAddress);
      const { code } = await readJson(request, control);
      const session = sessions.pair(code);
      return sendJson(response, 200, { id: session.id, phoneToken: session.phoneToken, expiresAt: session.expiresAt });
    }

    const [, , resource, id, operation, photoId, assetName, ...extra] = path.split('/');
    if (resource !== 'sessions' || !id || extra.length) throw new HttpError(404, 'not_found');
    const session = sessions.get(id);
    const role = session.role(request.headers.authorization);

    if (!operation && !photoId && !assetName) {
      checkMethod(request, 'DELETE');
      if (role !== 'viewer') throw new HttpError(403, 'viewer_required');
      sessions.remove(session);
      response.writeHead(204);
      return response.end();
    }
    if (operation === 'events' && !photoId && !assetName) {
      checkMethod(request, 'GET');
      const after = integer(query.get('after'), null, Number.MAX_SAFE_INTEGER);
      const wait = integer(query.get('wait'), 0, 20_000);
      return session.poll(response, after, wait);
    }
    if (operation === 'actions' && !photoId && !assetName) {
      checkMethod(request, 'POST');
      const input = await readJson(request, control);
      return sendJson(response, 200, sessions.get(id).action(role, input));
    }
    if (operation === 'photo' && !assetName) {
      if (photoId) {
        checkMethod(request, 'GET', 'HEAD');
        const item = session.photo;
        if (photoId !== item?.info.id) throw new HttpError(404, 'photo_not_found');
        return sendBuffer(request, response, item.lease, item.bytes, item.info.mime);
      }
      checkMethod(request, 'POST');
      if (role !== 'phone') throw new HttpError(403, 'phone_required');
      const mime = mimeType(request);
      if (!photoTypes.has(mime)) throw new HttpError(415, 'unsupported_image_type');
      const version = ++session.uploadVersion;
      const { lease, bytes } = await readBody(request, budget, maxPhoto, session.lifetime.signal);
      try {
        sessions.get(id);
        if (version !== session.uploadVersion) throw new HttpError(409, 'superseded_upload');
        const dimensions = imageSize(bytes, mime);
        const sha = digest(bytes);
        const info = { id: opaqueId(), mime, bytes: bytes.length, sha256: sha, ...dimensions };
        session.stage({ lease, bytes, sha, info });
      } catch (error) {
        lease.release();
        throw error;
      }
      return sendJson(response, 200, session.snapshot());
    }
    if (operation === 'reconstruct' && !photoId && !assetName) {
      checkMethod(request, 'POST');
      const input = await readJson(request, control);
      const status = worker.start(sessions.get(id), input.photoId);
      return sendJson(response, status, session.snapshot());
    }
    if (operation === 'scene' && photoId && ['scene.json', 'scene.splat'].includes(assetName)) {
      checkMethod(request, 'GET', 'HEAD');
      if (session.photo?.info.id !== photoId || !session.scene) throw new HttpError(404, 'scene_not_found');
      const scene = session.scene;
      const meta = assetName === 'scene.json';
      return sendBuffer(request, response, scene.lease, meta ? scene.json : scene.splat,
        meta ? 'application/json' : 'application/octet-stream');
    }
    throw new HttpError(404, 'not_found');
  }
  return server;
}

if (process.argv[1] && import.meta.url === pathToFileURL(resolve(process.argv[1])).href) {
  const port = Number(process.env.PORT ?? 8787);
  const host = process.env.HOST || '0.0.0.0';
  if (!Number.isInteger(port) || port < 1 || port > 65535) throw new Error('invalid_port');
  const server = createPortalServer({
    publicUrl: process.env.PORTAL_PUBLIC_URL,
    generator: process.env.PORTAL_RECONSTRUCTION_COMMAND,
    nearby: process.env.PORTAL_MDNS === '0' ? { enabled: false, register: (_link, _name, _port, status) => {
      status('unavailable'); return () => {};
    } } : undefined,
  });
  let discovery;
  server.on('error', error => {
    process.stderr.write('Photo Portal could not listen (' + (error.code || 'network_error') + ').\n');
    process.exitCode = 1;
  });
  server.listen(port, host, async () => {
    process.stdout.write('PICO Photo Portal is listening on port ' + port + '.\n');
    const local = ['0.0.0.0', '::'].includes(server.address().address) ? '127.0.0.1' : server.address().address;
    const base = addressOrigin(local, server.address(), publicBase(process.env.PORTAL_PUBLIC_URL));
    process.stdout.write('手机附近发送入口 ' + base + '/nearby/\n');
    if (process.env.PORTAL_MDNS !== '0' && !['::1', 'localhost', '127.0.0.1'].includes(host)) {
      const present = await server.hasNearbyPage();
      const name = present ? await localBonjourHost() : null;
      if (server.listening) discovery = advertise(port, present, name, published => { server.nearbyHost = published; });
      if (name) process.stdout.write('手机可收藏 http://' + name + ':' + port + '/nearby/\n');
    }
  });
  const stop = () => {
    discovery?.kill();
    server.close();
    server.closeAllConnections();
  };
  process.once('SIGTERM', stop);
  process.once('SIGINT', stop);
  if (process.platform !== 'win32') process.once('SIGHUP', stop);
  process.once('exit', () => discovery?.kill());
}
