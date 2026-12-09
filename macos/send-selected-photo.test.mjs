import assert from 'node:assert/strict';
import { execFile } from 'node:child_process';
import { createHash } from 'node:crypto';
import { once } from 'node:events';
import { chmod, copyFile, mkdtemp, readFile, rmdir, unlink, writeFile } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import test from 'node:test';
import { setTimeout as delay } from 'node:timers/promises';
import { fileURLToPath } from 'node:url';
import { promisify } from 'node:util';
import { imageSize } from '../server/images.mjs';
import { createPortalServer } from '../server/index.mjs';
import { prepareSelectedPhoto, sendSelectedPhoto } from './send-selected-photo.mjs';

const bundled = new URL('../assets/waterfall.jpg', import.meta.url);
const json = body => ({ method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(body) });
const entered = () => { let resolve; const promise = new Promise(done => { resolve = done; }); return { promise, resolve }; };

test('ImageIO converts only the selected HEIC with new metadata', { skip: process.platform !== 'darwin' }, async t => {
  const run = promisify(execFile), dir = await mkdtemp(join(tmpdir(), 'portal-selected-heic-'));
  const input = join(dir, 'picked.heic'), output = join(dir, 'staged.jpg');
  t.after(async () => {
    for (const file of [input, output]) await unlink(file).catch(error => { if (error.code !== 'ENOENT') throw error; });
    await rmdir(dir);
  });
  await run('/usr/bin/sips', ['-Z', '96', '-s', 'format', 'heic', '-s', 'description', 'private-marker',
    fileURLToPath(bundled), '--out', input]);
  assert.match((await run('/usr/bin/sips', ['-g', 'description', input])).stdout, /private-marker/);
  const source = await readFile(input);
  const prepared = await prepareSelectedPhoto(input);
  assert.equal(prepared.mime, 'image/jpeg');
  assert.deepEqual(imageSize(prepared.bytes, prepared.mime), { width: 96, height: 64 });
  await writeFile(output, prepared.bytes);
  assert.doesNotMatch((await run('/usr/bin/sips', ['-g', 'description', output])).stdout, /private-marker/);
  assert.deepEqual(await readFile(input), source);
});

test('a single Finder selection goes through the production receiver room; a denial leaves its bytes on the Mac', async t => {
  const dir = await mkdtemp(join(tmpdir(), 'portal-finder-fixture-'));
  const file = join(dir, '相册中的一张 .jpg'), untouched = join(dir, 'unrelated.txt');
  await copyFile(bundled, file);
  await writeFile(untouched, 'Private test fixture. Do not read.', { mode: 0 });
  t.after(async () => { await chmod(untouched, 0o600); await unlink(untouched); await unlink(file); await rmdir(dir); });
  const expected = await readFile(bundled);
  const receiver = createPortalServer();
  receiver.listen(0, '127.0.0.1');
  await once(receiver, 'listening');
  t.after(async () => { receiver.closeAllConnections(); await new Promise(done => receiver.close(done)); });
  const origin = 'http://127.0.0.1:' + receiver.address().port;
  const room = await (await fetch(origin + '/api/sessions', { method: 'POST' })).json();
  const offer = { version: 1, delivery: 'pull', headsetName: '隔离接收端', origin, id: room.id, phoneToken: room.phoneToken };
  for (const allow of [false, true]) {
    const started = entered();
    const completed = sendSelectedPhoto(file, { address: '127.0.0.1', pollMs: 250, timeoutMs: 10000, notify() {},
      register(_link, alias, port, status) {
        assert.match(alias, /^Mac 选图 [0-9A-F]{6}$/);
        status('ready'); started.resolve('http://127.0.0.1:' + port);
        return () => {};
      },
      confirm(peer, name) { assert.equal(peer, offer.headsetName); assert.equal(name, '相册中的一张 .jpg'); return allow; },
    });
    const source = await started.promise;
    assert.equal((await fetch(source + '/v1/photo')).status, 403);
    const grant = await fetch(source + '/v1/connect', json(offer));
    if (!allow) {
      assert.equal(grant.status, 403);
      assert.equal(await completed, 'declined');
    } else {
      assert.equal(grant.status, 200);
      const accepted = await grant.json();
      assert.equal(accepted.singlePhoto, true);
      const auth = { Authorization: 'Bearer ' + accepted.pullToken };
      let read;
      for (let i = 0; i < 100; i++) {
        read = await fetch(source + '/v1/photo', { headers: auth });
        if (read.status !== 204) break;
        await delay(10);
      }
      assert.equal(read.status, 200);
      const bytes = Buffer.from(await read.arrayBuffer());
      assert.deepEqual(bytes, expected);
      const stored = await fetch(origin + '/api/sessions/' + room.id + '/photo', { method: 'POST',
        headers: { Authorization: 'Bearer ' + room.phoneToken, 'Content-Type': 'image/jpeg' }, body: bytes });
      assert.equal(stored.status, 200);
      assert.equal((await stored.json()).state.photo.sha256, createHash('sha256').update(expected).digest('hex'));
      const ack = json({ revision: read.headers.get('etag').slice(1, -1) });
      assert.equal((await fetch(source + '/v1/ack', { ...ack, headers: { ...ack.headers, ...auth } })).status, 204);
      // Current headsets release this one-shot grant immediately after acknowledging the image.
      assert.equal((await fetch(source + '/v1/disconnect', { method: 'POST', headers: auth })).status, 204);
      assert.equal((await fetch(source + '/v1/photo', { headers: auth })).status, 403);
      assert.equal(await completed, 'received');
    }
    assert.deepEqual(await readFile(file), expected);
  }
});

test('a missing receipt times out and withdraws the source without reporting success', async () => {
  const before = await readFile(bundled), started = entered();
  let withdrawn = false;
  const completed = sendSelectedPhoto(fileURLToPath(bundled), { address: '127.0.0.1', timeoutMs: 500, pollMs: 10,
    notify() {}, confirm() { return true; }, register(_link, _alias, port, status) {
      status('ready'); started.resolve('http://127.0.0.1:' + port);
      return () => { withdrawn = true; };
    },
  });
  const rejected = assert.rejects(completed, error => error.name === 'AbortError' || error.name === 'TimeoutError');
  const source = await started.promise;
  const grant = await fetch(source + '/v1/connect', json({ version: 1, delivery: 'pull', headsetName: '断开测试',
    origin: 'http://127.0.0.1:32001', id: 'test-room', phoneToken: 'example-test-grant' }));
  assert.equal(grant.status, 200);
  await grant.arrayBuffer();
  await rejected;
  assert.equal(withdrawn, true);
  assert.deepEqual(await readFile(bundled), before);
});
