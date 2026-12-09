import assert from 'node:assert/strict';
import { once } from 'node:events';
import { mkdir, mkdtemp, symlink, writeFile, rm } from 'node:fs/promises';
import { request as httpRequest } from 'node:http';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { setTimeout as delay } from 'node:timers/promises';
import test from 'node:test';
import { createPortalServer } from './index.mjs';
import { digest } from './session.mjs';

const pixel = Buffer.from('iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+jZ10AAAAASUVORK5CYII=', 'base64');
const auth = token => ({ Authorization: 'Bearer ' + token });
const json = (url, value, token) => fetch(url, {
  method: 'POST', headers: { 'Content-Type': 'application/json', ...(token ? auth(token) : {}) },
  body: JSON.stringify(value),
});

async function start(t, options = {}) {
  const server = createPortalServer(options);
  server.listen(0, '127.0.0.1');
  await once(server, 'listening');
  t.after(async () => {
    server.closeAllConnections();
    await new Promise(done => server.close(done));
  });
  const base = 'http://127.0.0.1:' + server.address().port;
  return { base, create: async () => {
    const response = await fetch(base + '/api/sessions', { method: 'POST' });
    assert.equal(response.status, 201);
    const room = await response.json();
    room.url = base + '/api/sessions/' + room.id;
    room.upload = (data = pixel, mime = 'image/png', token = room.phoneToken) => fetch(room.url + '/photo', {
      method: 'POST', headers: { ...auth(token), 'Content-Type': mime }, body: data,
    });
    room.act = (fields, token = room.viewerToken) => json(room.url + '/actions', fields, token);
    room.events = async (query = '') => {
      const response = await fetch(room.url + '/events' + query, { headers: auth(room.viewerToken) });
      assert.equal(response.status, 200);
      return response.json();
    };
    return room;
  } };
}

async function scratch(t) {
  const dir = await mkdtemp(join(tmpdir(), 'photo-portal-relay-test-'));
  t.after(() => rm(dir, { recursive: true }));
  return dir;
}

async function ready(room, seq) {
  for (let attempt = 0; attempt < 5; attempt++) {
    const snap = await room.events('?after=' + seq + '&wait=1000');
    if (snap.state.reconstruction.status !== 'processing') return snap;
    seq = snap.seq;
  }
  throw new Error('Test worker did not finish');
}

test('paired phone uploads the original; viewer gestures survive retries and reconnect', async t => {
  const { base, create } = await start(t);
  const room = await create();
  const link = new URL(room.phoneUrl);
  assert.equal(link.pathname, '/phone/');
  assert.equal(link.search, '');
  assert.ok(new URLSearchParams(link.hash.slice(1)).get('t') === room.phoneToken);
  assert.ok((await json(base + '/api/pair', { code: room.pairCode.toLowerCase().replace('-', '') }).then(r => r.json())).phoneToken === room.phoneToken);
  assert.equal((await room.upload(pixel, 'image/png', room.viewerToken)).status, 403);
  const other = await create();
  assert.equal((await fetch(room.url + '/events', { headers: auth(other.viewerToken) })).status, 403);
  assert.equal((await fetch(room.url + '/events?t=' + room.viewerToken)).status, 403);
  const waiting = room.events('?after=0&wait=1000');
  const staged = await (await room.upload()).json();
  const photo = staged.state.photo;
  assert.equal(staged.state.phase, 'staged');
  assert.equal(photo.sha256, digest(pixel));
  assert.equal((await waiting).events[0].type, 'photo');
  const original = await fetch(room.url + '/photo/' + photo.id, { headers: auth(room.viewerToken) });
  assert.deepEqual(Buffer.from(await original.arrayBuffer()), pixel);
  const lift = { type: 'lift', photoId: photo.id, operationId: 'grip-1' };
  assert.equal((await (await room.act(lift)).json()).state.phase, 'lifted');
  assert.equal((await (await room.act(lift)).json()).duplicate, true);
  assert.equal((await room.act({ ...lift, x: 0.1 })).status, 409);
  assert.equal((await room.act({ type: 'move', photoId: photo.id, x: 0.75, y: 0.25, progress: 0.6 })).status, 200);
  assert.equal((await (await room.act({ type: 'drop', photoId: photo.id })).json()).state.progress, 1);
  const restored = await room.events('?after=1');
  assert.equal(restored.state.phase, 'placed');
  assert.deepEqual(restored.events.map(e => e.type), ['lift', 'move', 'drop']);
  assert.deepEqual(restored.events.map(e => e.seq), [2, 3, 4]);
  await room.act({ type: 'replay', photoId: photo.id });
  await room.act({ type: 'lift', photoId: photo.id }, room.phoneToken);
  assert.equal((await (await room.act({ type: 'cancel', photoId: photo.id })).json()).state.phase, 'staged');
  const newer = await (await room.upload()).json();
  assert.notEqual(newer.state.photo.id, photo.id);
  assert.equal((await room.act({ type: 'lift', photoId: photo.id })).status, 409);
  assert.equal((await fetch(room.url + '/photo/' + photo.id, { headers: auth(room.phoneToken) })).status, 404);
  const cleared = await (await room.act({ type: 'reset', photoId: newer.state.photo.id })).json();
  assert.equal(cleared.state.photo, null);
  assert.equal(cleared.state.phase, 'empty');
});

test('incomplete, oversized, invalid, and concurrently superseded uploads leave coherent state', async t => {
  const { create } = await start(t, { maxPhotoBytes: 256, maxMemoryBytes: 2048 });
  const room = await create();
  assert.equal((await room.upload(Buffer.alloc(257))).status, 413);
  assert.equal((await room.upload(pixel, 'image/svg+xml')).status, 415);
  assert.equal((await room.upload(pixel, 'image/jpeg')).status, 415);
  const enormous = Buffer.from(pixel);
  enormous.writeUInt32BE(120_000, 16);
  assert.equal((await room.upload(enormous)).status, 413);
  const uploadInChunks = () => httpRequest(room.url + '/photo', {
    method: 'POST', headers: { ...auth(room.phoneToken), 'Content-Type': 'image/png', Expect: '100-continue' },
  });
  const partial = uploadInChunks();
  partial.on('error', () => {});
  partial.write(pixel.subarray(0, 10));
  await once(partial, 'continue');
  partial.destroy();
  const older = uploadInChunks();
  older.write(pixel.subarray(0, 10));
  await once(older, 'continue');
  const latest = await (await room.upload()).json();
  const previousResult = once(older, 'response');
  older.end(pixel.subarray(10));
  const [response] = await previousResult;
  assert.equal(response.statusCode, 409);
  response.resume();
  assert.equal((await room.events()).state.photo.id, latest.state.photo.id);
  const over = uploadInChunks();
  const rejected = once(over, 'response');
  over.end(Buffer.alloc(257));
  const [tooLarge] = await rejected;
  assert.equal(tooLarge.statusCode, 413);
  tooLarge.resume();
  assert.equal((await room.events()).seq, latest.seq);
});

test('bounded sessions, expiry, and global byte accounting free capacity', async t => {
  const { base, create } = await start(t, { maxSessions: 2, maxMemoryBytes: pixel.length * 2 - 1 });
  const first = await create();
  const second = await create();
  assert.equal((await fetch(base + '/api/sessions', { method: 'POST' })).status, 503);
  const photo = (await (await first.upload()).json()).state.photo;
  await fetch(first.url + '/photo/' + photo.id, { headers: auth(first.viewerToken) }).then(r => r.arrayBuffer());
  assert.equal((await second.upload()).status, 503);
  assert.equal((await first.act({ type: 'reset' })).status, 200);
  assert.equal((await first.upload()).status, 200);
  assert.equal((await fetch(first.url, { method: 'DELETE', headers: auth(first.phoneToken) })).status, 403);
  assert.equal((await fetch(first.url, { method: 'DELETE', headers: auth(first.viewerToken) })).status, 204);
  assert.equal((await second.upload()).status, 200);
  await create();
  const short = await start(t, { ttlMs: 100, maxSessions: 1 });
  const expires = await short.create();
  const pending = fetch(expires.url + '/events?after=0&wait=500', { headers: auth(expires.viewerToken) });
  assert.equal((await pending).status, 404);
  assert.equal((await json(short.base + '/api/pair', { code: expires.pairCode })).status, 404);
  await short.create();
});

test('a delayed listener gets a bounded event history and the current snapshot', async t => {
  const { create } = await start(t);
  const room = await create();
  const photo = (await (await room.upload()).json()).state.photo.id;
  await room.act({ type: 'lift', photoId: photo });
  for (let i = 0; i < 130; i++) {
    assert.equal((await room.act({ type: 'move', photoId: photo, x: i / 130 })).status, 200);
  }
  await room.act({ type: 'drop', photoId: photo });
  const resumed = await room.events('?after=1');
  assert.equal(resumed.truncated, true);
  assert.equal(resumed.events.length, 128);
  assert.equal(resumed.state.phase, 'placed');
  assert.equal(resumed.seq, resumed.events.at(-1).seq);
});

test('only intended public files are served; range requests support local media', async t => {
  const dir = await scratch(t);
  const web = join(dir, 'web');
  const assets = join(dir, 'assets');
  await mkdir(web);
  await mkdir(assets);
  await writeFile(join(web, 'index.html'), '<body>portal</body>');
  await writeFile(join(assets, 'room.webp'), Buffer.from('range'));
  await writeFile(join(assets, 'private.jpg'), pixel);
  await writeFile(join(assets, 'catalog.json'), JSON.stringify({ photos: [
    { id: 'private', url: '/elsewhere/private.jpg', sha256: digest(pixel) },
    { id: 'private', url: '/assets/private.jpg', sha256: 'bad' },
  ] }));
  await symlink(join(assets, 'private.jpg'), join(web, 'outside.jpg'));
  const { base } = await start(t, { web, assets });
  assert.equal((await fetch(base + '/')).status, 200);
  assert.equal((await fetch(base + '/assets/private.jpg')).status, 404);
  assert.equal((await fetch(base + '/outside.jpg')).status, 404);
  const range = await fetch(base + '/assets/room.webp', { headers: { Range: 'bytes=0-1' } });
  assert.equal(range.status, 206);
  assert.equal(await range.text(), 'ra');
  assert.equal((await fetch(base + '/assets/room.webp', { headers: { Range: 'bytes=15-16' } })).status, 416);
  assert.equal((await fetch(base + '/api/sessions', { method: 'POST', headers: { Origin: 'https://other.invalid' } })).status, 403);
});

test('only one model worker runs and stale or timed-out jobs cannot attach to the current photo', async t => {
  const dir = await scratch(t);
  const worker = join(dir, 'slow-test-worker');
  await writeFile(worker, '#!/usr/bin/env node\nprocess.stdin.resume(); setTimeout(() => {}, 20000);', { mode: 0o700 });
  const { create } = await start(t, { assets: dir, generator: worker, jobTimeoutMs: 120 });
  const one = await create();
  const two = await create();
  const first = (await (await one.upload()).json()).state.photo.id;
  const second = (await (await two.upload()).json()).state.photo.id;
  const startJob = (room, photoId) => json(room.url + '/reconstruct', { photoId }, room.viewerToken);
  assert.equal((await startJob(one, first)).status, 202);
  assert.equal((await startJob(one, first)).status, 202);
  assert.equal((await startJob(two, second)).status, 429);
  const replacement = await (await one.upload()).json();
  assert.notEqual(replacement.state.photo.id, first);
  let queued = await startJob(two, second);
  for (let attempt = 0; queued.status === 429 && attempt < 20; attempt++) {
    await delay(10);
    queued = await startJob(two, second);
  }
  assert.equal(queued.status, 202);
  const failed = await ready(two, (await queued.json()).seq);
  assert.equal(failed.state.reconstruction.status, 'failed');
  assert.equal(failed.state.reconstruction.error, 'generation_timeout');
  const current = await one.events();
  assert.equal(current.state.photo.id, replacement.state.photo.id);
  assert.equal(current.state.reconstruction.status, 'idle');
  assert.equal((await fetch(one.url + '/scene/' + first + '/scene.splat', { headers: auth(one.viewerToken) })).status, 404);
});

test('known demo requires matching source bytes; generated scene stays authenticated and in memory', async t => {
  const dir = await scratch(t);
  const assets = join(dir, 'assets');
  const id = 'additional-sample';
  const photo = { id, title: 'Gallery fixture', url: `/assets/${id}.jpg`, sha256: digest(pixel) };
  const scene = join(assets, 'scenes', id);
  await mkdir(scene, { recursive: true });
  const meta = { sourceSha256: digest(pixel), count: 1, engine: 'protocol-test' };
  await writeFile(join(scene, 'scene.json'), JSON.stringify({ ...meta, splatSha256: digest(Buffer.alloc(32, 7)) }));
  await writeFile(join(scene, 'scene.splat'), Buffer.alloc(32, 7));
  await writeFile(join(assets, `${id}.jpg`), pixel);
  await writeFile(join(assets, 'catalog.json'), JSON.stringify({ photos: [photo] }));
  const fixture = join(dir, 'fixture-worker');
  const workerCode = [
    '#!/usr/bin/env node',
    'const { createHash } = require("node:crypto");',
    'const hash = createHash("sha256");',
    'process.stdin.on("data", data => hash.update(data));',
    'process.stdin.on("end", () => {',
    '  const json = Buffer.from(JSON.stringify({ sourceSha256:hash.digest("hex"), count:1, engine:"protocol-test" }));',
    '  const prefix = Buffer.from("PPS1xxxx"); prefix.writeUInt32LE(json.length,4);',
    '  process.stdout.write(Buffer.concat([prefix,json,Buffer.alloc(32,8)]));',
    '});',
  ].join('\n');
  await writeFile(fixture, workerCode, { mode: 0o700 });
  const { base, create } = await start(t, { assets, generator: fixture, maxSceneBytes: 4096 });
  assert.deepEqual(Buffer.from(await (await fetch(base + photo.url)).arrayBuffer()), pixel);
  assert.equal((await (await fetch(`${base}/assets/scenes/${id}/scene.json`)).json()).sourceSha256, photo.sha256);
  assert.deepEqual(Buffer.from(await (await fetch(`${base}/assets/scenes/${id}/scene.splat`)).arrayBuffer()), Buffer.alloc(32, 7));
  const room = await create();
  async function reconstruct() {
    const uploaded = await (await room.upload()).json();
    const photoId = uploaded.state.photo.id;
    const queued = await json(room.url + '/reconstruct', { photoId }, room.viewerToken);
    assert.equal(queued.status, 202);
    const started = await queued.json();
    const state = (await ready(room, started.seq)).state.reconstruction;
    assert.equal(state.status, 'ready');
    assert.equal((await json(room.url + '/reconstruct', { photoId }, room.viewerToken)).status, 200);
    return { id: photoId, state, url: room.url + '/scene/' + photoId };
  }
  const sample = await reconstruct();
  assert.equal(sample.state.source, 'sample');
  assert.equal(sample.state.sampleId, id);
  await writeFile(join(scene, 'scene.splat'), Buffer.alloc(32, 9));
  const sampleData = await fetch(sample.url + '/scene.splat', { headers: auth(room.phoneToken) });
  assert.equal(Buffer.from(await sampleData.arrayBuffer())[0], 7);
  assert.equal((await reconstruct()).state.source, 'generated');
  await writeFile(join(scene, 'scene.splat'), Buffer.alloc(32, 7));
  await writeFile(join(assets, 'catalog.json'), JSON.stringify({ photos: [{ ...photo, sha256: digest(Buffer.from('stale')) }] }));
  assert.equal((await reconstruct()).state.source, 'generated');
  await writeFile(join(assets, 'catalog.json'), JSON.stringify({ photos: [photo] }));
  await writeFile(join(assets, `${id}.jpg`), Buffer.from('different original'));
  const generated = await reconstruct();
  assert.equal(generated.state.source, 'generated');
  assert.equal((await fetch(generated.url + '/scene.splat')).status, 403);
  const jsonData = await fetch(generated.url + '/scene.json', { headers: auth(room.phoneToken) });
  assert.deepEqual(await jsonData.json(), meta);
  const splat = await fetch(generated.url + '/scene.splat', { headers: auth(room.viewerToken) });
  assert.deepEqual(Buffer.from(await splat.arrayBuffer()), Buffer.alloc(32, 8));
  assert.equal((await fetch(sample.url + '/scene.json', { headers: auth(room.phoneToken) })).status, 404);
});
