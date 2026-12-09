// Start ego-qa --worker portal-nearby-browser, then run this script with the printed service name.
// Only the two loopback listeners and a local-only Bonjour registration are used.
import assert from 'node:assert/strict';
import { spawn } from 'node:child_process';
import { createHash } from 'node:crypto';
import { once } from 'node:events';
import { mkdtemp, rmdir, unlink, writeFile } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { setTimeout as delay } from 'node:timers/promises';
import { fileURLToPath } from 'node:url';
import { createPortalServer } from '../../server/index.mjs';
import { advertiseWebPhone } from '../../server/nearby.mjs';

const service = process.argv[2];
if (!service || !/^[\w-]+$/.test(service)) throw new Error('Pass the isolated Ego QA service name.');
const space = 'Photo Portal nearby browser test', loop = '127.0.0.1';
let spaceId = Number(process.argv[3]) || undefined;
async function browse(fn, value) {
  const command = spawn('ego-browser', ['--ego-server-name=' + service, 'nodejs'], { stdio: ['pipe', 'pipe', 'pipe'] });
  let out = '', err = '';
  command.stdout.on('data', bytes => { out += bytes; });
  command.stderr.on('data', bytes => { err += bytes; });
  command.stdin.end('const task = await taskSpace(' + JSON.stringify(spaceId ?? space) + ');\n' +
    'const page = task.page("p1");\nconst { viewport } = await import(' + JSON.stringify(new URL('./browser.mjs', import.meta.url).href) + ');\n' +
    'await viewport(page, true);\nconst result = await (' + fn.toString() + ')(task, page, ' + JSON.stringify(value ?? null) + ');\n' +
    'console.log("PORTAL_CHECK=" + JSON.stringify({ id:task.spaceId, result }));');
  const [status] = await once(command, 'close');
  if (status) throw new Error('Browser action failed: ' + (err || out).split('\n').filter(Boolean).slice(-4).join(' '));
  const line = (out + '\n' + err).split('\n').find(s => s.startsWith('PORTAL_CHECK='));
  assert.ok(line, 'Browser check did not report a result.');
  const result = JSON.parse(line.slice('PORTAL_CHECK='.length));
  spaceId = result.id;
  return result.result;
}

const ports = new Map();
const newRelay = () => createPortalServer({ nearby: { register(link, name, port, state, publicId) {
  assert.equal(link.internal, true);
  ports.set(name, port);
  const stop = advertiseWebPhone(link, name, port, state, publicId);
  return () => { stop(); ports.delete(name); };
} } });
let relay = newRelay();
relay.listen(0, loop);
await once(relay, 'listening');
const base = 'http://' + loop + ':' + relay.address().port;
async function fixedPath(name) {
  const reply = await fetch(base + '/api/nearby/phones');
  assert.equal(reply.status, 200);
  const { phones } = await reply.json();
  const phone = phones.find(record => record.name === name);
  assert.ok(phone && phone.service === name && phone.port === ports.get(name) && /^\/api\/nearby\/phones\/[\w-]{24}$/.test(phone.path));
  return base + phone.path;
}
const temp = await mkdtemp(join(tmpdir(), 'nearby-public-photo-')), portrait = join(temp, 'portrait.png');
// Seven by twenty-three transparent pixels. The second selection changes both shape and format.
await writeFile(portrait, Buffer.from('iVBORw0KGgoAAAANSUhEUgAAAAcAAAAXCAYAAADHhFVIAAAAjklEQVR4nDXJEVOEAQCE4eWbxfg4juPjj4/jOI7jOD6O4/i4/7LtzM4LDz3KocAjKMcp8AjNh8AjNM+BR2g+Bh6h+RR4hOZz4BGal8AjNI/AIzSvgUdovgQeofkaeITmW+ARmu+BR2h+BB6h+Rl4hOZX4BGat8AjNL8Dj9D8CTxC8zfwCM174BGaf4FH+Af+6Bw9gF8FDgAAAABJRU5ErkJggg==', 'base64'));
let original, passed = false;
try {
  let name = await browse(async (_task, page, url) => {
    await page.goto(url);
    await page.waitForFunction(() => document.querySelector('#device').textContent.startsWith('网页手机'), undefined, { timeout: 12000 });
    const snap = await page.snapshot();
    if (!snap.includes('选择一张照片') && !snap.includes('从系统相册选择')) throw new Error('Missing photo chooser');
    return page.evaluate(() => document.querySelector('#device').textContent);
  }, base + '/nearby/');
  const port = ports.get(name);
  let native = await fixedPath(name);
  assert.ok(port);
  // Verify that the advertised instance resolves through mDNSResponder to this tab's listener.
  const lookup = spawn('/usr/bin/dns-sd', ['-lo', '-L', name, '_pp-phone._tcp', 'local.'], { stdio: ['ignore', 'pipe', 'ignore'] });
  let resolved = false, records = '';
  const timer = setTimeout(() => lookup.kill(), 6000);
  lookup.stdout.on('data', data => {
    records += data;
    if (records.includes(':' + port + ' ') && records.includes('browserId=' + native.split('/').at(-1))) { resolved = true; lookup.kill(); }
  });
  await once(lookup, 'close'); clearTimeout(timer);
  assert.ok(resolved, 'Local Bonjour resolution did not return the tab port.');

  const invite = () => fetch(native + '/v1/connect', { method: 'POST', headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ version: 1, delivery: 'pull', headsetName: '测试头显', id: 'local-room',
      phoneToken: 'test-placeholder', origin: base }) });
  const decide = async selector => {
    const waiting = invite();
    waiting.catch(() => {});
    await browse(async (_task, page, selector) => {
      await page.waitForSelector('#invitation:not([hidden])');
      await page.click(selector);
      await page.waitForSelector('#invitation[hidden]', { state: 'attached' });
    }, selector);
    return waiting;
  };
  assert.equal((await decide('#deny')).status, 403);
  const approved = await decide('#allow');
  assert.equal(approved.status, 200);
  const { pullToken } = await approved.json(), auth = { Authorization: 'Bearer ' + pullToken };
  const pull = headers => fetch(native + '/v1/photo', { headers: { ...auth, ...headers } });
  assert.equal((await pull()).status, 204);

  const store = await (await fetch(base + '/api/sessions', { method: 'POST' })).json();
  let previousTag;
  for (const item of [fileURLToPath(new URL('../../assets/room.webp', import.meta.url)), portrait]) {
    const expected = await browse(async (_task, page, path) => {
      const chooser = page.waitForFileChooser({ timeout: 8000 });
      if (await page.evaluate(() => document.querySelector('#original').open)) await page.click('#replace');
      else await page.click('#pick');
      await (await chooser).setFiles(path);
      await page.waitForFunction(() => document.querySelector('#status').textContent.includes('等待头显确认'));
      const expected = await page.evaluate(async () => {
        const img = document.querySelector('#preview');
        const bytes = await (await fetch(img.src)).arrayBuffer();
        const digest = await crypto.subtle.digest('SHA-256', bytes);
        return { sha: [...new Uint8Array(digest)].map(b => b.toString(16).padStart(2, '0')).join(''), count: bytes.byteLength };
      });
      return expected;
    }, item);
    const read = await pull(previousTag ? { 'If-None-Match': previousTag } : {});
    const bytes = Buffer.from(await read.arrayBuffer()), tag = read.headers.get('etag');
    assert.equal(read.status, 200); assert.ok(tag && tag !== previousTag);
    assert.ok(bytes.length === expected.count && createHash('sha256').update(bytes).digest('hex') === expected.sha);
    const stored = await fetch(base + '/api/sessions/' + store.id + '/photo', { method: 'POST',
      headers: { Authorization: 'Bearer ' + store.phoneToken, 'Content-Type': read.headers.get('content-type') }, body: bytes });
    assert.equal(stored.status, 200);
    const staged = (await stored.json()).state.photo;
    assert.ok(staged.sha256 === expected.sha && staged.bytes === bytes.length);
    assert.equal((await fetch(native + '/v1/ack', { method: 'POST', headers: { ...auth, 'Content-Type': 'application/json' },
      body: JSON.stringify({ revision: tag.slice(1, -1) }) })).status, 204);
    const frame = await browse(async (_task, page) => {
      await page.waitForSelector('#original[open]');
      await page.waitForFunction(() => document.querySelector('#full-photo').naturalWidth > 0);
      return page.evaluate(() => {
        const rect = node => {
          const { left, top, right, bottom } = node.getBoundingClientRect(); return [left, top, right, bottom];
        };
        const frame = rect(document.querySelector('#photo-frame')), image = document.querySelector('#full-photo');
        const corners = [...document.querySelectorAll('.corner')].map(marker => ({ text: marker.textContent, box: rect(marker) }));
        return { viewport: [innerWidth, innerHeight], frame, image: rect(image), fit: getComputedStyle(image).objectFit, corners,
          nav: rect(document.querySelector('#original nav')), header: rect(document.querySelector('#original header')) };
      });
    });
    assert.deepEqual(frame.viewport, [390, 844]);
    assert.equal(frame.fit, 'contain'); assert.deepEqual(frame.image, frame.frame);
    const [a,b,c] = frame.corners, [l,t,r,h] = frame.frame;
    assert.deepEqual([a.text,b.text,c.text], ['1 左上','2 右上','3 右下']);
    assert.ok(a.box[0] === l && a.box[1] === t && b.box[2] === r && b.box[1] === t && c.box[2] === r && c.box[3] === h);
    assert.ok(frame.header[3] <= t && frame.nav[1] >= h);
    if (original) assert.deepEqual(frame.frame, original); else original = frame.frame;
    if (item === portrait && process.env.PORTAL_NEARBY_FRAME_PNG) {
      await browse(async (_task, page, path) => { await page.screenshot({ path }); }, process.env.PORTAL_NEARBY_FRAME_PNG);
    }
    assert.equal((await pull({ 'If-None-Match': tag })).status, 304);
    previousTag = tag;
  }
  const ended = await fetch(native + '/v1/disconnect', { method: 'POST', headers: auth });
  assert.equal(ended.status, 204);
  assert.equal((await pull()).status, 403);
  await browse(async (_task, page) => {
    await page.waitForFunction(() => !document.querySelector('#original').open && document.querySelector('#device').textContent.startsWith('网页手机'));
  });
  const acceptedAgain = await decide('#allow');
  const nextGrant = await acceptedAgain.json();
  await browse(async (_task, page) => {
    await page.waitForFunction(() => document.querySelector('#status').textContent.includes('等待头显确认'));
  });
  const resent = await fetch(native + '/v1/photo', { headers: { Authorization: 'Bearer ' + nextGrant.pullToken } });
  assert.equal(resent.status, 200);
  const retained = Buffer.from(await resent.arrayBuffer());
  const otherTab = await browse(async (task, page) => {
    await page.evaluate(() => { window.__nearbyLocalPreview = document.querySelector('#preview').src; });
    const other = await task.newPage();
    await other.goto('about:blank');
    await other.cdp('Page.bringToFront');
    return other.label;
  });
  for (let i = 0; i < 40 && ports.has(name); i++) await delay(100);
  assert.ok(!ports.has(name), 'A background tab kept its LAN advertisement.');
  await browse(async (task, page, label) => {
    await page.cdp('Page.bringToFront');
    await task.page(label).close();
  }, otherTab);
  async function restored() {
    name = await browse(async (_task, page, oldName) => {
      await page.waitForFunction(previous => {
        const display = document.querySelector('#device').textContent;
        return display.startsWith('网页手机') && display !== previous;
      }, oldName, { timeout: 12000 });
      if (!await page.evaluate(() => document.querySelector('#preview').src === window.__nearbyLocalPreview &&
          document.querySelector('#preview').naturalWidth > 0 && !document.querySelector('#original').open)) throw new Error('Local selection was lost');
      return page.evaluate(() => document.querySelector('#device').textContent);
    }, name);
    native = await fixedPath(name);
    assert.equal((await fetch(native + '/v1/photo', { headers: auth })).status, 403);
    const renewed = await (await decide('#allow')).json();
    await browse(async (_task, page) => {
      await page.waitForFunction(() => document.querySelector('#status').textContent.includes('等待头显确认'));
    });
    const photo = await fetch(native + '/v1/photo', { headers: { Authorization: 'Bearer ' + renewed.pullToken } });
    assert.equal(photo.status, 200);
    assert.ok(Buffer.from(await photo.arrayBuffer()).equals(retained), 'A fresh consent sent different bytes.');
  }
  await restored();
  const relayPort = relay.address().port;
  const closed = once(relay, 'close');
  relay.close(); relay.closeAllConnections(); await closed;
  relay = newRelay(); relay.listen(relayPort, loop); await once(relay, 'listening');
  await restored();
  await browse(async (_task, page) => {
    await page.click('#toggle');
    await page.waitForFunction(() => document.querySelector('#connection').textContent.includes('已停止') &&
      !document.querySelector('#preview').hasAttribute('src'));
  });
  assert.ok(!ports.has(name));
  passed = true;
  console.log('PASS real browser, local Bonjour, fixed-port directory and transfer, two system picks, staged byte hashes, ACK and fixed numbered frame. Background and relay restart retained local bytes and required new consent.');
} finally {
  try {
    if (passed && spaceId) await browse(async task => task.finish({ keep: [] }));
    else if (spaceId) console.log('Inspect the owned QA space ' + spaceId + ' before rerunning.');
  }
  finally { relay.close(); relay.closeAllConnections(); await unlink(portrait); await rmdir(temp); }
}
