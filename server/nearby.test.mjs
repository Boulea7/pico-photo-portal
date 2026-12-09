import assert from 'node:assert/strict';
import { once } from 'node:events';
import { request as httpRequest } from 'node:http';
import test from 'node:test';
import { setTimeout as delay } from 'node:timers/promises';
import { readFile } from 'node:fs/promises';
import { createPortalServer } from './index.mjs';
import { browserPublicationLink } from './nearby.mjs';

const image = await readFile(new URL('../assets/waterfall.jpg', import.meta.url));
const json = value => ({ headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(value) });

test('a local browser publishes on one physical LAN while a remote browser and explicit loopback keep their ingress', () => {
  const ips = (address, prefix, internal = false) => [{ address, internal, cidr: address + '/' + prefix }];
  const lo0 = ips('127.0.0.1', 8, true), en0 = ips('192.168.31.5', 24), en12 = ips('169.254.31.2', 16);
  const interfaces = { lo0, en12, utun5: ips('10.10.0.1', 16), bridge100: ips('192.168.66.1', 24), en0 };
  const select = (localAddress, remoteAddress, devices = interfaces, listen = '0.0.0.0', primary = 'utun5') =>
    browserPublicationLink({ localAddress, remoteAddress }, listen, devices, primary).name;
  assert.equal(select(en12[0].address, en12[0].address), 'en0');
  assert.equal(select(lo0[0].address, lo0[0].address), 'en0');
  assert.equal(select(en12[0].address, '169.254.31.10'), 'en12');
  assert.equal(select(lo0[0].address, lo0[0].address, interfaces, '127.0.0.1'), 'lo0');
  assert.equal(select(en0[0].address, en0[0].address, { lo0, en0 }), 'en0');
  assert.equal(select(en12[0].address, en12[0].address, { lo0, en12 }), 'en12');
  assert.equal(select(lo0[0].address, lo0[0].address, { ...interfaces, en4: ips('10.31.0.2', 24) }, '::', 'en4'), 'en4');
});

async function setup(t, options = {}) {
  const live = new Map();
  const server = createPortalServer({ nearby: { ...options, register(_link, name, port, status) {
    live.set(name, 'http://127.0.0.1:' + port); status('ready');
    return () => live.delete(name);
  } } });
  server.listen(0, '127.0.0.1');
  await once(server, 'listening');
  t.after(async () => { server.closeAllConnections(); await new Promise(done => server.close(done)); });
  const base = 'http://127.0.0.1:' + server.address().port;
  const api = (op, owner, extra = {}) => fetch(base + '/api/nearby' + (op ? '/' + op : ''), {
    method: 'POST', ...extra, headers: { Origin: base, 'X-Photo-Portal': 'nearby',
      ...(owner ? { Authorization: 'Bearer ' + owner } : {}), ...extra.headers },
  });
  const open = async () => {
    const opened = await api('');
    assert.equal(opened.status, 201);
    const { owner, name } = await opened.json();
    return { name, native: live.get(name), call: (op, extra) => api(op, owner, extra) };
  };
  return { base, open, api, live, server };
}

test('health includes only the currently advertised Bonjour host of an enabled nearby service', async t => {
  for (const enabled of [true, false]) {
    const { base, server } = await setup(t, { enabled });
    const health = () => fetch(base + '/api/health').then(response => response.json());
    assert.ok(!Object.hasOwn(await health(), 'nearbyHost'));
    server.nearbyHost = 'Portal-QA.local';
    const published = await health();
    assert.equal(published.nearby, enabled ? '/nearby/' : null);
    assert.equal(published.nearbyHost, enabled ? 'Portal-QA.local' : undefined);
    server.nearbyHost = null;
    assert.ok(!Object.hasOwn(await health(), 'nearbyHost'));
  }
});

const offer = { version: 1, delivery: 'pull', headsetName: 'Test headset', origin: 'http://127.0.0.1:12345',
  id: 'loopback-room', phoneToken: 'test-placeholder' };
const invite = (phone, fields = {}, headers = {}) => fetch(phone.native + '/v1/connect', {
  method: 'POST', body: JSON.stringify({ ...offer, ...fields }), headers: { ...headers, 'Content-Type': 'application/json' },
});
async function pending(phone) {
  for (let i = 0; i < 100; i++) {
    const value = await (await phone.call('poll')).json();
    if (value.invitation) return value.invitation.id;
    await delay(5);
  }
  throw new Error('Invitation did not reach the owner.');
}
async function consent(phone, allow) {
  const result = invite(phone), id = await pending(phone);
  assert.equal((await phone.call('answer', json({ id, allow }))).status, 200);
  return result;
}
function peer(phone, key) {
  const auth = { Authorization: 'Bearer ' + key };
  return { read: tag => fetch(phone.native + '/v1/photo', { headers: { ...auth, ...(tag ? { 'If-None-Match': tag } : {}) } }),
    ack: tag => fetch(phone.native + '/v1/ack', { method: 'POST', headers: { ...auth, 'Content-Type': 'application/json' },
      body: JSON.stringify({ revision: tag.slice(1, -1) }) }) };
}
async function publish(phone) {
  const status = await (await phone.call('poll')).json();
  return phone.call('photo', { headers: { 'Content-Type': 'image/jpeg', 'X-Photo-Grant': status.connectionId || '' }, body: image });
}

test('nearby browser phone consents to one peer and delivers each selection with its own ETag and receipt', async t => {
  const { open, live } = await setup(t);
  const one = await open(), two = await open();
  assert.notEqual(one.name, two.name);
  assert.notEqual(one.native, two.native);
  assert.equal((await publish(one)).status, 403);
  assert.equal((await consent(one, false)).status, 403);
  const approved = await consent(one, true);
  assert.equal(approved.status, 200);
  const grant = await approved.json();
  assert.ok(grant.status === 'accepted' && grant.delivery === 'pull' && /^[\w-]{43}$/.test(grant.pullToken));
  assert.ok(!Object.hasOwn(grant, 'singlePhoto'));
  const client = peer(one, grant.pullToken);
  assert.equal((await client.read()).status, 204);
  assert.equal((await peer(two, grant.pullToken).read()).status, 403);
  assert.equal((await invite(one)).status, 409);
  assert.equal((await publish(one)).status, 200);
  const first = await client.read(), firstTag = first.headers.get('etag');
  assert.equal(first.status, 200);
  assert.ok(Buffer.from(await first.arrayBuffer()).equals(image));
  assert.equal((await client.ack(firstTag)).status, 204);
  assert.equal((await client.read(firstTag)).status, 304);
  assert.equal((await (await one.call('poll')).json()).photo, 'received');
  assert.equal((await publish(one)).status, 200);
  const next = await client.read(firstTag), nextTag = next.headers.get('etag');
  assert.equal(next.status, 200);
  await next.arrayBuffer();
  assert.ok(nextTag !== firstTag);
  assert.equal((await client.ack(firstTag)).status, 204);
  assert.equal((await (await one.call('poll')).json()).photo, 'selected');
  assert.equal((await client.ack(nextTag)).status, 204);
  assert.equal((await client.ack(nextTag)).status, 204);
  await one.call('pause');
  assert.ok(!live.has(one.name) && live.has(two.name));
  assert.equal((await client.read()).status, 403);
  await one.call('resume');
  assert.ok(live.has(one.name));
  assert.equal((await client.read()).status, 403);
  const fresh = await (await consent(one, true)).json();
  assert.equal((await peer(one, fresh.pullToken).read()).status, 204);
  const left = await fetch(one.native + '/v1/disconnect', { method: 'POST', headers: { Authorization: 'Bearer ' + fresh.pullToken } });
  assert.equal(left.status, 204);
  assert.equal((await client.read()).status, 403);
  assert.equal((await (await one.call('poll')).json()).connected, null);
  await one.call('close');
  assert.ok(!live.has(one.name));
  await assert.rejects(client.read());
  assert.equal((await one.call('poll')).status, 403);
});

test('nearby creation requires the browser origin and native invitations require the actual TCP peer', async t => {
  const { api, base, open } = await setup(t);
  assert.equal((await fetch(base + '/api/nearby', { method: 'POST' })).status, 403);
  assert.equal((await api('', '', { headers: { Origin: 'http://elsewhere.invalid' } })).status, 403);
  assert.equal((await api('', '', { headers: { 'Sec-Fetch-Site': 'cross-site' } })).status, 403);
  const opaque = await api('', '', { headers: { Origin: 'null', 'Sec-Fetch-Site': 'same-origin' } });
  assert.equal(opaque.status, 201);
  assert.equal((await api('close', (await opaque.json()).owner)).status, 204);
  const legacy = await fetch(base + '/api/nearby', { method: 'POST', headers: { 'X-Photo-Portal': 'nearby' } });
  assert.equal(legacy.status, 201);
  assert.equal((await api('close', (await legacy.json()).owner)).status, 204);
  assert.equal((await fetch(base + '/api/nearby', { method: 'OPTIONS', headers: { Origin: 'null',
    'Access-Control-Request-Headers': 'x-photo-portal' } })).status, 403);
  assert.equal((await api('', '', { headers: { Origin: 'null', 'Sec-Fetch-Site': 'cross-site' } })).status, 403);
  const port = new URL(base).port;
  // Fetch rewrites Host to the URL host. Use a loopback socket with the real
  // Bonjour authority so the request matches mixed-case mobile HTTP traffic.
  const createHostname = origin => new Promise((resolve, reject) => {
    const req = httpRequest(base + '/api/nearby', { method: 'POST', headers: { Origin: origin,
      Host: 'portal-mac.local:' + port, 'X-Photo-Portal': 'nearby' } }, res => {
      let data = '';
      res.on('data', chunk => { data += chunk; });
      res.on('end', () => resolve({ status: res.statusCode, data: JSON.parse(data) }));
    });
    req.on('error', reject);
    req.end();
  });
  const mixed = await createHostname('http://Portal-Mac.local:' + port);
  assert.equal(mixed.status, 201);
  await api('close', mixed.data.owner);
  for (const value of ['https://portal-mac.local:' + port, 'http://u@portal-mac.local:' + port,
    'http://portal-mac.local:' + port + '/private', 'http://portal-mac.local:81', 'http://portal-mac.local:' + port + '#a']) {
    assert.equal((await createHostname(value)).status, 403);
  }
  assert.equal((await api('poll', 'wrong-owner')).status, 403);
  const phone = await open();
  assert.equal((await invite(phone, { origin: 'http://127.0.0.2:12345' })).status, 403);
  assert.equal((await invite(phone, {}, { Origin: base })).status, 403);
  assert.equal((await invite(phone, { delivery: 'push' })).status, 400);
  const current = invite(phone), id = await pending(phone);
  assert.equal((await phone.call('answer', json({ id: 'previous', allow: true }))).status, 409);
  assert.equal((await invite(phone)).status, 409);
  await phone.call('answer', json({ id, allow: false }));
  assert.equal((await current).status, 403);
});

test('expired consent, a lost headset and an abandoned browser remove grants and photos', async t => {
  const { open, live } = await setup(t, { leaseMs: 400, peerMs: 60, consentMs: 75 });
  const phone = await open();
  assert.equal((await invite(phone)).status, 408);
  const approved = await consent(phone, true), { pullToken } = await approved.json();
  assert.equal((await publish(phone)).status, 200);
  await delay(100);
  assert.equal((await peer(phone, pullToken).read()).status, 403);
  const state = await (await phone.call('poll')).json();
  assert.equal(state.connected, null);
  assert.equal(state.photo, 'empty');
  await delay(850);
  assert.ok(!live.has(phone.name));
  assert.equal((await phone.call('poll')).status, 403);
});

test('fixed relay port lists only active aliases and forwards invitations, conditional reads, ACKs and disconnects to the right tab', async t => {
  const { base, open } = await setup(t);
  const list = async () => {
    const response = await fetch(base + '/api/nearby/phones');
    assert.equal(response.status, 200);
    const value = await response.json();
    assert.equal(value.version, 1);
    return value.phones;
  };
  assert.deepEqual(await list(), []);
  // A native requester uses the resolved numeric endpoint even when the browser
  // bookmark used the Mac's human-readable Bonjour name.
  const nameStatus = await new Promise((resolve, reject) => {
    const req = httpRequest(base + '/api/nearby/phones', { headers: { Host: 'portal-mac.local:' + new URL(base).port } }, res => {
      res.resume(); resolve(res.statusCode);
    });
    req.on('error', reject); req.end();
  });
  assert.equal(nameStatus, 403);
  const one = await open(), two = await open();
  assert.equal((await fetch(base + '/api/nearby/phones', { headers: { Origin: base } })).status, 403);
  const current = await list();
  assert.equal(current.length, 2);
  const fixed = phone => {
    const record = current.find(item => item.name === phone.name);
    assert.deepEqual(Object.keys(record).sort(), ['id','name','path','port','service']);
    assert.ok(/^[\w-]{24}$/.test(record.id) && record.path === '/api/nearby/phones/' + record.id);
    assert.equal(record.port, Number(new URL(phone.native).port));
    assert.equal(record.service, phone.name);
    return { ...phone, native: base + record.path };
  };
  const first = fixed(one), second = fixed(two);
  const proposal = invite(first);
  const choice = await pending(one);
  assert.equal((await list()).length, 2);
  assert.equal((await two.call('answer', json({ id: choice, allow: true }))).status, 409);
  assert.equal((await one.call('answer', json({ id: choice, allow: false }))).status, 200);
  assert.equal((await proposal).status, 403);
  const key = (await (await consent(first, true)).json()).pullToken;
  assert.equal((await peer(second, key).read()).status, 403);
  const remote = peer(first, key);
  assert.equal((await remote.read()).status, 204);
  assert.equal((await publish(one)).status, 200);
  const download = await remote.read();
  assert.equal(download.status, 200);
  assert.ok(Buffer.from(await download.arrayBuffer()).equals(image));
  const tag = download.headers.get('etag');
  assert.equal((await remote.ack(tag)).status, 204);
  assert.equal((await remote.read(tag)).status, 304);
  assert.equal((await (await one.call('poll')).json()).photo, 'received');
  assert.equal((await fetch(first.native + '/v1/disconnect', { method: 'POST', headers: { Authorization: 'Bearer ' + key } })).status, 204);
  assert.equal((await remote.read()).status, 403);
  await one.call('close');
  assert.deepEqual((await list()).map(item => item.name), [two.name]);
  assert.equal((await remote.read()).status, 404);
  await two.call('pause');
  assert.deepEqual(await list(), []);
  await two.call('resume');
  const refreshed = await list();
  assert.equal(refreshed.length, 1);
  assert.ok(base + refreshed[0].path !== second.native);
  assert.equal((await invite(second)).status, 404);
});

test('a single-file owner retains a real receipt across immediate disconnect and rejects another invitation', async t => {
  const { base, open } = await setup(t, { singlePhoto: true });
  const phone = await open();
  const directory = () => fetch(base + '/api/nearby/phones').then(res => res.json());
  const fixed = { ...phone, native: base + (await directory()).phones[0].path };
  const disconnect = pullToken => fetch(fixed.native + '/v1/disconnect', { method: 'POST',
    headers: { Authorization: 'Bearer ' + pullToken } });
  for (const confirmed of [false, true]) {
    const grant = await (await consent(fixed, true)).json();
    assert.equal(grant.singlePhoto, true);
    const client = peer(fixed, grant.pullToken);
    assert.equal((await publish(phone)).status, 200);
    const received = await client.read();
    assert.ok(Buffer.from(await received.arrayBuffer()).equals(image));
    const tag = confirmed ? received.headers.get('etag') : '"stale"';
    assert.equal((await client.ack(tag)).status, 204);
    assert.equal((await disconnect(grant.pullToken)).status, 204);
    assert.equal((await client.read()).status, 403);
    const state = await (await phone.call('poll')).json();
    assert.equal(state.connected, null);
    assert.equal(state.photo, confirmed ? 'received' : 'empty');
  }
  assert.equal((await invite(fixed)).status, 410);
  assert.deepEqual((await directory()).phones, []);
});
