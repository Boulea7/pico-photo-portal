// An opt-in DNS-SD phone fixture. Run with --help for the headset and terminal steps.
import { spawn } from 'node:child_process';
import { createHash, randomBytes } from 'node:crypto';
import { once } from 'node:events';
import { open } from 'node:fs/promises';
import { createServer, request } from 'node:http';
import { networkInterfaces } from 'node:os';
import { createInterface } from 'node:readline';
import { parseArgs } from 'node:util';
import { imageSize } from '../../server/images.mjs';
import { createPortalServer } from '../../server/index.mjs';
import { validatePhoneInvitation } from '../../server/nearby.mjs';
import { HttpError, MemoryBudget, MiB, readJson, sendJson } from '../../server/io.mjs';
import { localAddress } from '../../server/network.mjs';

const help = `Run from the repository root with Node 22 or later.
  node tests/e2e/nearby-phone.mjs check
      Runs on IPv4 loopback with the real relay and bundled waterfall scene.
  node tests/e2e/nearby-phone.mjs serve --interface en0 --file assets/room.webp --name "Portal QA 12ab34cd"
      Publishes a test phone on the chosen macOS LAN interface until quit or Ctrl+C.
      --name is optional. Use a unique "Portal QA " prefix and eight lowercase hex digits.
      Choose one public JPEG, PNG or WebP (up to 12 MiB). The room image exercises generation.
      assets/waterfall.jpg has a bundled scene. The fixture reads just the given file.
      Select its exact name on PICO. At INVITATION type allow or deny (45 second timeout).
      After ACCEPTED type send to release that image once. Wait for EMPTY 204 first
      to exercise an empty pull. A new read returns 200 and an unchanged image returns 304.
      ACK 204 means PICO reported staging the image. Check the scene on PICO for
      reconstruction. Older push receivers also expose reconstruction to this terminal.`;

class FixtureError extends Error {}
function check(ok, message) { if (!ok) throw new FixtureError(message); }
const token = bytes => randomBytes(bytes).toString('base64url');
const hash = bytes => createHash('sha256').update(bytes).digest('hex');
const json = value => Buffer.from(JSON.stringify(value));
const jsonType = { 'Content-Type': 'application/json' };

async function loadPhoto(path) {
  const file = await open(path, 'r');
  try {
    const stat = await file.stat();
    check(stat.isFile() && stat.size > 0 && stat.size <= 12 * MiB, 'Choose a regular test image up to 12 MiB.');
    const bytes = await file.readFile();
    check(bytes.length === stat.size, 'The selected file changed while being read.');
    const type = bytes[0] === 0xff ? 'image/jpeg' : bytes[0] === 0x89 ? 'image/png' : 'image/webp';
    imageSize(bytes, type);
    return { bytes, type, sha: hash(bytes) };
  } finally { await file.close(); }
}

// All hosts come from the numeric TCP peer or loopback. Direct HTTP has no redirect or proxy lookup.
function exchange(url, { method = 'GET', headers = {}, body, signal, localAddress, limit = 256 * 1024 } = {}) {
  return new Promise((resolve, reject) => {
    const deadline = AbortSignal.timeout(65_000);
    const req = request(url, { method, agent: false, headers, localAddress,
      signal: signal ? AbortSignal.any([signal, deadline]) : deadline }, res => {
      const chunks = [];
      let size = 0;
      res.on('data', chunk => {
        size += chunk.length;
        if (size > limit) return res.destroy(new FixtureError('Response exceeded the protocol limit.'));
        chunks.push(chunk);
      });
      res.on('error', reject);
      res.on('end', () => resolve({ status: res.statusCode, headers: res.headers, bytes: Buffer.concat(chunks) }));
    });
    req.on('error', reject);
    req.end(body);
  });
}

async function roomCall(room, path, options = {}) {
  const result = await exchange(room.base + path, { ...options, signal: room.signal, localAddress: room.localAddress,
    headers: { Authorization: 'Bearer ' + room.key, ...options.headers } });
  check(result.status === 200 || (path === '/reconstruct' && result.status === 202), 'Room request failed with HTTP ' + result.status + '.');
  return JSON.parse(result.bytes);
}

function staged(state, photo) {
  check(state?.photo?.id && state.photo.sha256 === photo.sha && state.photo.bytes === photo.bytes.length,
    'The staged photo differs from the selected image.');
  return state.photo.id;
}

async function observe(room, photo, id, seq, log) {
  const until = Date.now() + 180_000;
  let seenPhoto = false, lastStatus;
  while (Date.now() < until) {
    const update = await roomCall(room, '/events?after=' + seq + '&wait=2000');
    seq = update.seq;
    check(staged(update.state, photo) === id, 'The active photo changed.');
    seenPhoto ||= update.events.some(event => event.type === 'photo' && event.photoId === id);
    const job = update.state.reconstruction;
    check(job.photoId === id && ['idle', 'processing', 'ready', 'failed'].includes(job.status),
      'Reconstruction did not match the staged photo.');
    if (job.status !== lastStatus) log('RECONSTRUCTION ' + job.status);
    lastStatus = job.status;
    check(job.status !== 'failed', 'Headset reconstruction failed.');
    if (job.status === 'ready') {
      check(seenPhoto, 'The receiver missed the event for the new photo.');
      return job;
    }
  }
  throw new FixtureError('Timed out waiting for headset reconstruction.');
}

function phoneFixture(photo, log, consentMs = 45_000) {
  const budget = new MemoryBudget(32 * 1024), lifetime = new AbortController();
  let pending, active;
  const server = createServer({ maxHeaderSize: 8192, headersTimeout: 5000, requestTimeout: 10_000 }, (req, res) => {
    res.setHeader('Cache-Control', 'no-store');
    res.setHeader('Connection', 'close');
    handle(req, res).catch(error => {
      if (!res.destroyed && !res.headersSent) sendJson(res, error instanceof HttpError ? error.status : 400, {});
    });
  });
  server.maxConnections = 8;

  function answer(status) {
    if (!pending) return;
    const { res, grant, timer } = pending;
    clearTimeout(timer);
    pending = undefined;
    if (res.destroyed) return;
    if (status !== 200) {
      const outcome = status === 408 ? 'timeout' : 'declined';
      sendJson(res, status, { status: outcome });
      log(outcome.toUpperCase() + ' ' + status);
      return;
    }
    const reply = { status: 'accepted' };
    if (grant.pull) Object.assign(reply, { delivery: 'pull', pullToken: grant.pullKey });
    res.once('finish', () => {
      if (lifetime.signal.aborted) return;
      active = grant;
      log('ACCEPTED ' + (grant.pull ? 'pull' : 'push') + ' — type send to select the image.');
    });
    sendJson(res, 200, reply);
  }

  async function handle(req, res) {
    const peer = req.socket.remoteAddress;
    if (!localAddress(peer) || 'origin' in req.headers) throw new HttpError(403);
    if (req.method === 'POST' && req.url === '/v1/connect') {
      const offer = await readJson(req, budget);
      validatePhoneInvitation(offer, peer);
      if (offer.delivery !== undefined && offer.delivery !== 'pull') throw new HttpError(400);
      if (active || pending) throw new HttpError(409);
      const grant = { peer, localAddress: req.socket.localAddress, pull: offer.delivery === 'pull', pullKey: token(32), key: offer.phoneToken,
        base: new URL('/api/sessions/' + offer.id, offer.origin).href, signal: lifetime.signal };
      const timer = setTimeout(() => answer(408), consentMs);
      pending = { res, timer, grant };
      res.once('close', () => {
        if (pending?.res === res) { clearTimeout(timer); pending = undefined; log('INVITATION withdrawn.'); }
      });
      log('INVITATION — type allow or deny.');
      server.emit('invitation');
      return;
    }
    const read = req.method === 'GET' && req.url === '/v1/photo';
    const ack = req.method === 'POST' && req.url === '/v1/ack';
    if (!read && !ack) throw new HttpError(404);
    const grant = active;
    if (!grant?.pull || peer !== grant.peer || req.headers.authorization !== 'Bearer ' + grant.pullKey) throw new HttpError(403);
    if (read) {
      if (!grant.revision) {
        if (!grant.empty) log('EMPTY 204');
        grant.empty = true;
        return res.writeHead(204).end();
      }
      const etag = '"' + grant.revision + '"';
      if (req.headers['if-none-match'] === etag) {
        if (!grant.unchanged) log('UNCHANGED 304');
        grant.unchanged = true;
        return res.writeHead(304, { ETag: etag }).end();
      }
      res.once('finish', () => {
        if (!grant.read) log('PHOTO_READ 200');
        grant.read = true;
      });
      return res.writeHead(200, { ETag: etag, 'Content-Type': photo.type, 'Content-Length': photo.bytes.length }).end(photo.bytes);
    }
    const input = await readJson(req, budget);
    if (!grant.read || input.revision !== grant.revision) throw new HttpError(409);
    if (!grant.acked) log('ACK 204 — headset confirmed the photo.');
    grant.acked = true;
    res.writeHead(204).end();
  }

  async function command(word) {
    if (pending && ['allow', 'deny'].includes(word)) return answer(word === 'allow' ? 200 : 403);
    if (word !== 'send' || !active || active.revision) { log('Waiting for an invitation, an answer, or the first send.'); return; }
    active.revision = token(16);
    log('SELECTED one test image.');
    if (active.pull) return;
    const base = await roomCall(active, '/events');
    check(base.state.photo === null, 'The invitation room already contains a photo.');
    const upload = await roomCall(active, '/photo', { method: 'POST', headers: { 'Content-Type': photo.type }, body: photo.bytes });
    const id = staged(upload.state, photo);
    log('UPLOAD 200 — receiver staged the photo.');
    return observe(active, photo, id, base.seq, log);
  }

  function close() {
    lifetime.abort();
    if (pending) clearTimeout(pending.timer);
    pending = undefined;
    active = undefined;
    server.close();
    server.closeAllConnections();
  }
  return { server, command, close };
}

async function listen(server, address) {
  server.listen(0, address);
  await once(server, 'listening');
  return 'http://' + address + ':' + server.address().port;
}

async function serve(values) {
  check(process.platform === 'darwin' && values.interface && values.file, 'Serve requires macOS, --interface and --file.');
  const name = values.name ?? ('Portal QA ' + randomBytes(4).toString('hex'));
  check(/^Portal QA [a-f0-9]{8}$/.test(name), 'Use an instance name such as "Portal QA 12ab34cd".');
  const address = networkInterfaces()[values.interface]?.find(ip => ip.family === 'IPv4' && !ip.internal && localAddress(ip.address));
  check(address, 'Choose a LAN interface with a local IPv4 address.');
  const phone = phoneFixture(await loadPhoto(values.file), console.log);
  await listen(phone.server, address.address);
  const ad = spawn('/usr/bin/dns-sd', ['-i', values.interface, '-R', name, '_pp-phone._tcp', 'local.', String(phone.server.address().port)],
    { stdio: ['ignore', 'inherit', 'inherit'] });
  const terminal = createInterface({ input: process.stdin, terminal: false });
  let stopped = false;
  function stop() {
    if (stopped) return;
    stopped = true;
    phone.close(); ad.kill(); terminal.close();
    process.stdin.pause();
  }
  function failed(error) { if (!stopped) { report(error); stop(); } }
  ad.once('error', failed);
  ad.once('exit', () => { if (!stopped) failed(new FixtureError('DNS-SD registration ended.')); });
  for (const signal of ['SIGINT', 'SIGTERM', 'SIGHUP']) process.once(signal, stop);
  terminal.once('close', stop);
  terminal.on('line', line => {
    const word = line.trim().toLowerCase();
    if (word === 'quit') stop();
    else phone.command(word).catch(failed);
  });
  console.log('FIXTURE ' + name + ' — select this test phone on PICO. Type quit to stop.');
}

async function smoke() {
  const photo = await loadPhoto(new URL('../../assets/waterfall.jpg', import.meta.url));
  const relay = createPortalServer({ generator: '/usr/bin/false' });
  const loop = '127.0.0.1';
  const origin = await listen(relay, loop);
  try {
    for (const mode of ['pull', 'push']) {
      const phone = phoneFixture(photo, () => {}, 200);
      try {
        const sender = await listen(phone.server, loop);
        const created = await exchange(origin + '/api/sessions', { method: 'POST' });
        check(created.status === 201, 'Loopback relay could not create the test room.');
        const session = JSON.parse(created.bytes), base = origin + '/api/sessions/' + session.id;
        const viewer = { base, key: session.viewerToken }, uploader = { base, key: session.phoneToken };
        const invite = () => exchange(sender + '/v1/connect', { method: 'POST', headers: jsonType, body: json({
          version: 1, headsetName: 'Loopback PICO fixture', origin, id: session.id, phoneToken: session.phoneToken,
          ...(mode === 'pull' ? { delivery: 'pull' } : {}),
        }) });
        const replyTo = async answer => {
          const pending = once(phone.server, 'invitation');
          const reply = invite();
          await pending;
          if (answer === 'deny') check((await invite()).status === 409, 'A second invitation bypassed the pending decision.');
          await phone.command(answer);
          return reply;
        };
        check((await replyTo('deny')).status === 403 && (await invite()).status === 408, 'Decline or consent expiry failed.');
        check((await exchange(sender + '/v1/photo')).status === 403, 'Photo access survived refusal.');
        const allowed = await replyTo('allow');
        const grant = JSON.parse(allowed.bytes);
        check(allowed.status === 200 && grant.status === 'accepted', 'Consent handshake failed.');
        const initial = await roomCall(viewer, '/events');
        check(initial.state.photo === null, 'The test room did not start empty.');
        const notified = roomCall(viewer, '/events?after=' + initial.seq + '&wait=4000');
        let sending;
        if (mode === 'pull') {
          check(grant.delivery === 'pull' && /^[\w-]{43}$/.test(grant.pullToken) && grant.pullToken !== session.phoneToken, 'Invalid pull grant.');
          const headers = { Authorization: 'Bearer ' + grant.pullToken };
          const read = extra => exchange(sender + '/v1/photo', { headers: { ...headers, ...extra }, limit: 12 * MiB });
          const ack = revision => exchange(sender + '/v1/ack', { method: 'POST', headers: { ...headers, ...jsonType }, body: json({ revision }) });
          check((await read()).status === 204, 'A photo was shared before selection.');
          await phone.command('send');
          check((await read({ Authorization: 'Bearer ' + session.phoneToken })).status === 403, 'The room token granted photo access.');
          const got = await read(), etag = got.headers.etag;
          check(got.status === 200 && /^"[\w-]{1,96}"$/.test(etag) && got.headers['content-type'] === photo.type &&
            +got.headers['content-length'] === photo.bytes.length && hash(got.bytes) === photo.sha, 'Pull returned different photo bytes.');
          const upload = await roomCall(uploader, '/photo', { method: 'POST', headers: { 'Content-Type': photo.type }, body: got.bytes });
          staged(upload.state, photo);
          check((await ack('other-revision')).status === 409, 'An unrelated revision was acknowledged.');
          for (let i = 0; i < 2; i++) check((await ack(etag.slice(1, -1))).status === 204, 'A staged photo acknowledgement failed.');
          check((await read({ 'If-None-Match': etag })).status === 304, 'An unchanged photo was sent twice.');
        } else {
          check(!grant.delivery && !grant.pullToken, 'Legacy consent unexpectedly exposed a pull grant.');
          sending = phone.command('send');
          sending.catch(() => {});
        }
        const updated = await notified;
        const id = staged(updated.state, photo);
        check(updated.events.some(e => e.type === 'photo' && e.photoId === id), 'The viewer missed the new photo.');
        await roomCall(viewer, '/reconstruct', { method: 'POST', headers: jsonType, body: json({ photoId: id }) });
        const ready = sending ? await sending : await observe(viewer, photo, id, initial.seq, () => {});
        const meta = await roomCall(viewer, '/scene/' + id + '/scene.json');
        check(ready.source === 'sample' && meta.sourceSha256 === photo.sha && meta.count > 0, 'Scene did not match the selected photo.');
        console.log('PASS loopback ' + mode + ' — consent, refusal, timeout, staged photo event and matching ready scene.');
      } finally { phone.close(); }
    }
  } finally { relay.close(); relay.closeAllConnections(); }
}

function report(error) {
  console.error(error instanceof FixtureError ? error.message : 'Fixture failed. Check the selected image, interface and peer connection.');
  process.exitCode = 1;
}

try {
  const { positionals, values } = parseArgs({ allowPositionals: true, options: {
    help: { type: 'boolean' }, interface: { type: 'string' }, name: { type: 'string' }, file: { type: 'string' },
  } });
  if (values.help || !positionals.length) console.log(help);
  else if (positionals.length === 1 && positionals[0] === 'check') await smoke();
  else if (positionals.length === 1 && positionals[0] === 'serve') await serve(values);
  else throw new FixtureError('Use check, serve, or --help.');
} catch (error) { report(error); }
