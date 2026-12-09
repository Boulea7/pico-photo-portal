import { spawn } from 'node:child_process';
import { randomBytes, timingSafeEqual } from 'node:crypto';
import { once } from 'node:events';
import { createServer } from 'node:http';
import { BlockList, isIP } from 'node:net';
import { networkInterfaces } from 'node:os';
import { imageSize, photoTypes } from './images.mjs';
import { HttpError, mimeType, readBody, readJson, sendBuffer, sendJson } from './io.mjs';
import { canonicalHttpOrigin, defaultLanInterface, localAddress, physicalInterface } from './network.mjs';

const token = bytes => randomBytes(bytes).toString('base64url');
const refuse = (status, code) => { throw new HttpError(status, code); };
const cleanIp = value => (value || '').split('%')[0].replace(/^::ffff:(\d+\.)/i, '$1');
const ipKey = ip => isIP(ip) === 6 ? new URL('http://[' + ip + ']').hostname : ip;

// A foreign web origin cannot set this non-simple header without a successful CORS
// preflight. These routes reject OPTIONS and send no CORS permissions. Some WebKit
// contexts omit Origin or serialize it as null on an otherwise same-origin POST.
export function nearbyBrowserRequest(req) {
  return req.method === 'POST' && /^\/api\/nearby(?:\/[a-z]+)?$/.test(req.url) &&
    req.headers['x-photo-portal'] === 'nearby' && (!req.headers['sec-fetch-site'] || req.headers['sec-fetch-site'] === 'same-origin');
}

export function logNearbyFailure(req, error) {
  if (process.env.PORTAL_NEARBY_DIAGNOSTICS !== '1' || req.url !== '/api/nearby' || req.method !== 'POST') return;
  const code = error instanceof HttpError ? error.code : 'internal_error';
  // Application-owned error codes carry no request values, device identifiers, or image data.
  process.stderr.write('Nearby browser registration: HTTP ' + (error instanceof HttpError ? error.status : 500) + ' ' + code + '\n');
}

// The upload origin in an invitation must describe its numeric TCP peer. A browser phone
// uses pull delivery exclusively and never follows that origin or keeps the room token.
export function validatePhoneInvitation(offer, source) {
  const peer = cleanIp(source);
  const origin = typeof offer.origin === 'string' && /^http:\/\/(\[[0-9a-f:.]+\]|[0-9.]+):([1-9]\d{0,4})\/?$/i.exec(offer.origin);
  const ip = origin && cleanIp(origin[1].replace(/^\[|\]$/g, ''));
  if (!origin || !isIP(ip) || Number(origin[2]) > 65535 || offer.version !== 1 ||
      typeof offer.headsetName !== 'string' || typeof offer.id !== 'string' || !/^[\w-]{1,128}$/.test(offer.id) ||
      typeof offer.phoneToken !== 'string' || !/^[A-Za-z0-9._~-]{8,256}$/.test(offer.phoneToken)) refuse(400, 'invalid_invitation');
  const name = offer.headsetName.trim();
  if (!name || [...name].length > 64 || /[\p{Cc}\p{Cf}]/u.test(name)) refuse(400, 'invalid_name');
  if (!localAddress(peer) || ipKey(ip) !== ipKey(peer)) refuse(403, 'origin_mismatch');
  return name;
}

function interfaceFor(socket, interfaces = networkInterfaces()) {
  const ip = cleanIp(socket.localAddress), peer = cleanIp(socket.remoteAddress);
  for (const [name, records] of Object.entries(interfaces)) {
    const entry = records.find(record => cleanIp(record.address) === ip);
    if (!entry?.cidr || !localAddress(ip)) continue;
    const family = isIP(ip) === 4 ? 'ipv4' : 'ipv6';
    const subnet = new BlockList();
    subnet.addSubnet(ip, Number(entry.cidr.split('/')[1]), family);
    if (localAddress(peer)) {
      return { address: ip, bindAddress: /^fe[89ab]/i.test(ip) ? ip + '%' + name : ip, name, internal: entry.internal, accepts: other =>
        isIP(other) === isIP(ip) && localAddress(other) && subnet.check(other, family) };
    }
  }
  refuse(503, 'same_lan_required');
}

function thisHost(peer, interfaces) {
  return Object.values(interfaces).some(records => records.some(ip => cleanIp(ip.address) === cleanIp(peer)));
}

// A remote phone fixes the publication link by the address it actually reached. When
// the Mac itself opens a wildcard relay, Bonjour can instead resolve to its own USB
// or Thunderbolt address. Publish that local browser on one physical LAN interface.
export function browserPublicationLink(socket, listening, interfaces, primary) {
  const ingress = interfaceFor(socket, interfaces);
  if (!['0.0.0.0', '::'].includes(listening) || !thisHost(socket.remoteAddress, interfaces)) return ingress;
  const candidates = [];
  for (const [name, records] of Object.entries(interfaces)) {
    if (!physicalInterface(name)) continue;
    for (const record of records) {
      const ip = cleanIp(record.address);
      if (record.internal || !record.cidr || !localAddress(ip) || (listening === '0.0.0.0' && isIP(ip) !== 4)) continue;
      const linkLocal = ip.startsWith('169.254.') || /^fe[89ab]/i.test(ip);
      // A usable private LAN wins over autoconfiguration, even if the system
      // currently sends Internet traffic through a VPN or a link-local adapter.
      const rank = (linkLocal ? 8 : 0) + (name === primary ? 0 : name === 'en0' ? 2 : 4) + (isIP(ip) === 4 ? 0 : 1);
      candidates.push({ ip, rank });
    }
  }
  candidates.sort((a, b) => a.rank - b.rank);
  const chosen = candidates[0]?.ip;
  if (chosen) return interfaceFor({ localAddress: chosen, remoteAddress: socket.remoteAddress }, interfaces);
  if (ingress.internal || physicalInterface(ingress.name)) return ingress;
  // An isolated VM or tunnel without a physical LAN can use the same-Mac fallback.
  const loop = Object.values(interfaces).flat().find(ip => ip.internal && isIP(ip.address) === 4);
  return loop ? interfaceFor({ localAddress: loop.address, remoteAddress: socket.remoteAddress }, interfaces) : ingress;
}

export function advertiseWebPhone(link, name, port, status, publicId) {
  if (process.platform !== 'darwin') { status('unavailable'); return () => {}; }
  // Loopback registrations stay local even when the Mac also has live physical interfaces.
  const args = link.internal ? ['-lo'] : ['-i', link.name];
  const txt = publicId ? ['browserId=' + publicId] : [];
  const child = spawn('/usr/bin/dns-sd', [...args, '-R', name, '_pp-phone._tcp', 'local.', String(port), ...txt],
    { stdio: ['ignore', 'pipe', 'ignore'] });
  let output = '', stopped = false;
  child.stdout.on('data', data => {
    output = (output + data).slice(-2048);
    if (!stopped && output.includes('Name now registered and active')) status('ready');
  });
  child.on('error', () => { if (!stopped) status('unavailable'); });
  child.on('exit', () => { if (!stopped) status('unavailable'); });
  return () => { stopped = true; child.kill(); };
}

function sameToken(candidate, expected) {
  const a = Buffer.from(candidate || ''), b = Buffer.from('Bearer ' + expected);
  return a.length === b.length && timingSafeEqual(a, b);
}

function nativePeer(req, link) {
  const peer = cleanIp(req.socket.remoteAddress), local = cleanIp(req.socket.localAddress);
  const authority = /^(\[[0-9a-f:.]+\]|[0-9.]+):(\d+)$/i.exec(req.headers.host || '');
  const host = authority && authority[1].replace(/^\[|\]$/g, '');
  if (local !== link.address || !link.accepts(peer) || 'origin' in req.headers || 'sec-fetch-site' in req.headers ||
      !isIP(host || '') || ipKey(host) !== ipKey(local) || Number(authority[2]) !== req.socket.localPort) refuse(403, 'native_peer_required');
  return peer;
}

class BrowserPhone {
  version = 0;
  discovery = 'starting';
  lifetime = new AbortController();
  uploadVersion = 0;
  singleReceived = false;
  publicId = token(18);
  reads = new Set();
  constructor(hub, request, name, link, localOwner) {
    this.hub = hub;
    this.link = link;
    this.localOwner = localOwner;
    this.browserAddress = cleanIp(request.socket.localAddress);
    this.ownerIp = cleanIp(request.socket.remoteAddress);
    this.name = name;
    this.touch();
    this.native = createServer({ maxHeaderSize: 8192, headersTimeout: 6000, requestTimeout: 10_000 }, (req, res) => {
      res.setHeader('Connection', 'close');
      res.setHeader('Cache-Control', 'no-store');
      res.setHeader('Cross-Origin-Resource-Policy', 'same-origin');
      this.receive(req, res).catch(error => {
        if (!req.complete) req.resume();
        if (res.destroyed || res.headersSent) return res.destroy();
        sendJson(res, error instanceof HttpError ? error.status : 400, {});
      });
    });
    this.native.maxConnections = 8;
  }
  async start() {
    this.native.listen(0, this.link.bindAddress);
    await once(this.native, 'listening');
    this.started = true;
    this.publish();
  }
  publish() {
    if (this.lifetime.signal.aborted || this.withdraw) return;
    this.discovery = 'starting';
    this.withdraw = this.hub.register(this.link, this.name, this.native.address().port, state => {
      this.discovery = state;
      this.version++;
    }, this.publicId);
  }
  touch() { this.expires = Date.now() + this.hub.leaseMs; }
  sweep() {
    if (Date.now() >= this.expires) this.close();
    else if (this.grant && !this.paused && Date.now() >= this.grant.expires) {
      this.grant = null;
      this.clearPhoto();
    }
  }
  clearPhoto() {
    this.uploadVersion++;
    for (const response of this.reads) response.destroy();
    this.reads.clear();
    this.photo?.lease.release();
    this.photo = null;
    this.version++;
  }
  close() {
    if (this.lifetime.signal.aborted) return;
    this.lifetime.abort();
    this.decision(403);
    this.grant = null;
    this.clearPhoto();
    this.withdraw?.();
    this.withdraw = null;
    this.native.close();
    this.native.closeAllConnections();
    this.hub.phones.delete(this.owner);
  }
  snapshot() {
    return { name: this.name, version: this.version, discovery: this.discovery,
      invitation: this.pending ? { id: this.pending.id, name: this.pending.name } : null,
      connected: this.grant?.name || null, connectionId: this.grant?.id || null,
      photo: (this.singleReceived || this.photo?.acked) ? 'received' : this.photo ? 'selected' : 'empty' };
  }
  decision(code) {
    const invite = this.pending;
    if (!invite) return;
    this.pending = null;
    clearTimeout(invite.timer);
    this.version++;
    if (invite.res.destroyed) return;
    if (code !== 200) return sendJson(invite.res, code, { status: code === 408 ? 'timeout' : 'declined' });
    const grant = { id: invite.id, peer: invite.peer, name: invite.name, key: token(32), expires: Date.now() + this.hub.peerMs };
    this.grantCount = (this.grantCount || 0) + 1;
    this.grant = grant;
    invite.res.once('close', () => {
      if (!invite.res.writableFinished && this.grant === grant) { this.grant = null; this.clearPhoto(); }
    });
    sendJson(invite.res, 200, { status: 'accepted', delivery: 'pull', pullToken: grant.key,
      ...(this.hub.singlePhoto ? { singlePhoto: true } : {}) });
  }
  async receive(req, res, path = req.url) {
    this.sweep();
    if (this.lifetime.signal.aborted) refuse(410, 'expired');
    const peer = nativePeer(req, this.link);
    if (req.method === 'POST' && path === '/v1/connect') {
      const input = await readJson(req, this.hub.control);
      const name = validatePhoneInvitation(input, peer);
      if (input.delivery !== 'pull') refuse(400, 'pull_required');
      if (this.lifetime.signal.aborted || this.paused || this.singleReceived) refuse(410, 'inactive');
      if (this.grant || this.pending) refuse(409, 'busy');
      const timer = setTimeout(() => this.decision(408), this.hub.consentMs);
      this.pending = { peer, name, id: token(12), res, timer };
      this.version++;
      res.once('close', () => {
        if (this.pending?.res === res) { clearTimeout(timer); this.pending = null; this.version++; }
      });
      return;
    }
    const grant = this.grant;
    if (!grant || grant.peer !== peer || !sameToken(req.headers.authorization, grant.key)) refuse(403, 'unapproved');
    grant.expires = Date.now() + this.hub.peerMs;
    if (req.method === 'POST' && path === '/v1/disconnect') {
      if (req.headers['transfer-encoding'] || Number(req.headers['content-length'] || 0)) refuse(400, 'unexpected_body');
      this.grant = null;
      this.clearPhoto();
      return res.writeHead(204).end();
    }
    if (req.method === 'GET' && path === '/v1/photo') {
      if (req.headers['transfer-encoding'] || Number(req.headers['content-length'] || 0)) refuse(400, 'unexpected_body');
      const photo = this.photo;
      if (!photo || this.paused) return res.writeHead(204).end();
      const etag = '"' + photo.revision + '"';
      res.setHeader('ETag', etag);
      if (req.headers['if-none-match'] === etag) return res.writeHead(304).end();
      this.reads.add(res);
      res.once('close', () => this.reads.delete(res));
      res.once('finish', () => { photo.read = true; });
      return sendBuffer(req, res, photo.lease, photo.bytes, photo.mime);
    }
    if (req.method === 'POST' && path === '/v1/ack') {
      const { revision } = await readJson(req, this.hub.control);
      if (typeof revision !== 'string' || !/^[\w-]{1,96}$/.test(revision)) refuse(400, 'invalid_revision');
      // An old receipt can arrive after the user has already selected another photo.
      if (this.grant === grant && this.photo?.revision === revision && this.photo.read && !this.photo.acked) {
        this.photo.acked = true;
        // The headset can disconnect before the single-file owner next polls.
        // Retain only the receipt after its photo bytes and grant are cleared.
        if (this.hub.singlePhoto) this.singleReceived = true;
        this.version++;
      }
      return res.writeHead(204).end();
    }
    refuse(404, 'not_found');
  }
  async operation(op, req, res) {
    if (!['answer', 'photo'].includes(op) && (req.headers['transfer-encoding'] || Number(req.headers['content-length'] || 0))) {
      refuse(400, 'unexpected_body');
    }
    if (op === 'close') { this.close(); return res.writeHead(204).end(); }
    if (op === 'pause') {
      // Older tabs send a picker pause instead of closing. They also need a new
      // headset invitation after returning, even if the browser kept the same owner.
      this.paused = true;
      this.publicId = null;
      this.decision(403);
      this.grant = null;
      this.clearPhoto();
      this.withdraw?.(); this.withdraw = null;
      this.discovery = 'paused';
      this.expires = Date.now() + this.hub.pickerMs;
    } else if (op === 'resume') {
      if (this.paused) this.publicId = token(18);
      this.paused = false;
      this.touch();
      if (this.grant) this.grant.expires = Date.now() + this.hub.peerMs;
      this.publish();
      this.version++;
    } else {
      if (this.paused) refuse(409, 'background');
      this.touch();
      if (op === 'answer') {
        const body = await readJson(req, this.hub.control);
        if (!this.pending || body.id !== this.pending.id || typeof body.allow !== 'boolean') refuse(409, 'invitation_ended');
        this.decision(body.allow ? 200 : 403);
      } else if (op === 'photo') {
        const grant = this.grant, mime = mimeType(req);
        if (!grant) refuse(403, 'unapproved');
        if (this.singleReceived) refuse(409, 'already_received');
        // A tab loaded before per-grant upload headers can finish its first approved
        // handoff without reselecting the photo. Later grants always require the nonce.
        const approval = req.headers['x-photo-grant'];
        if (approval !== grant.id && !(approval === undefined && this.grantCount === 1)) refuse(409, 'connection_changed');
        if (!photoTypes.has(mime)) refuse(415, 'unsupported_image_type');
        const generation = ++this.uploadVersion;
        const { lease, bytes } = await readBody(req, this.hub.budget, this.hub.maxPhoto, this.lifetime.signal);
        try {
          if (generation !== this.uploadVersion || this.grant !== grant || this.paused || this.singleReceived) refuse(409, 'selection_changed');
          imageSize(bytes, mime);
          this.clearPhoto();
          this.photo = { lease, bytes, mime, revision: token(16) };
        } catch (error) { lease.release(); throw error; }
      } else if (op !== 'poll') refuse(404, 'not_found');
    }
    sendJson(res, 200, this.snapshot());
  }
}

export class NearbyBrowserPhones {
  phones = new Map();
  constructor({ control, budget, maxPhoto, limit, register = advertiseWebPhone, leaseMs = 18_000,
    peerMs = 45_000, consentMs = 45_000, pickerMs = 90_000, singlePhoto = false }) {
    Object.assign(this, { control, budget, maxPhoto, limit, register, leaseMs, peerMs, consentMs, pickerMs });
    this.singlePhoto = singlePhoto === true;
    this.timer = setInterval(() => { for (const phone of this.phones.values()) phone.sweep(); }, Math.min(1000, leaseMs));
    this.timer.unref();
  }
  close() {
    clearInterval(this.timer);
    for (const phone of this.phones.values()) phone.close();
  }
  async route(path, req, res, origin, limitAnonymous, listening) {
    if (path === '/api/nearby/phones' || path.startsWith('/api/nearby/phones/')) {
      if (path !== req.url) refuse(404, 'not_found');
      const link = interfaceFor(req.socket);
      nativePeer(req, link);
      // Only the aliases already shared on this link are public. The per-tab owner,
      // inviting headset and its grant are never returned by the directory.
      const current = [];
      for (const phone of this.phones.values()) {
        phone.sweep();
        if (phone.started && phone.publicId && !phone.paused && !phone.lifetime.signal.aborted &&
            phone.link.address === link.address) current.push(phone);
      }
      if (path === '/api/nearby/phones') {
        if (req.method !== 'GET') refuse(405, 'method_not_allowed');
        return sendJson(res, 200, { version: 1, phones: current.filter(phone => !phone.singleReceived).map(phone => ({
          id: phone.publicId, name: phone.name, service: phone.name, port: phone.native.address().port,
          path: '/api/nearby/phones/' + phone.publicId,
        })) });
      }
      const match = /^\/api\/nearby\/phones\/([\w-]{24})(\/v1\/(?:connect|photo|ack|disconnect))$/.exec(path);
      const phone = match && current.find(candidate => candidate.publicId === match[1]);
      if (!phone) refuse(404, 'not_found');
      res.setHeader('Connection', 'close');
      return phone.receive(req, res, match[2]);
    }
    if (req.method !== 'POST') refuse(405, 'method_not_allowed');
    const supplied = req.headers.origin;
    if (!nearbyBrowserRequest(req) || (supplied && supplied !== 'null' && canonicalHttpOrigin(supplied) !== origin.origin)) refuse(403, 'same_origin_required');
    if (path === '/api/nearby') {
      limitAnonymous(req.socket.remoteAddress);
      if (req.headers['transfer-encoding'] || Number(req.headers['content-length'] || 0)) refuse(400, 'unexpected_body');
      const interfaces = networkInterfaces(), localOwner = thisHost(req.socket.remoteAddress, interfaces);
      const primary = localOwner && ['0.0.0.0', '::'].includes(listening) ? await defaultLanInterface() : null;
      const link = browserPublicationLink(req.socket, listening, interfaces, primary);
      if (this.phones.size >= this.limit) refuse(503, 'nearby_full');
      const owner = token(32);
      const names = new Set(Array.from(this.phones.values(), phone => phone.name));
      let name;
      do { name = '网页手机 ' + randomBytes(3).toString('hex').toUpperCase(); } while (names.has(name));
      const phone = new BrowserPhone(this, req, name, link, localOwner);
      phone.owner = owner;
      this.phones.set(owner, phone);
      try {
        await phone.start();
        if (res.destroyed || phone.lifetime.signal.aborted) refuse(410, 'expired');
        return sendJson(res, 201, { owner, ...phone.snapshot() });
      } catch (error) { phone.close(); throw error; }
    }
    const auth = /^Bearer ([\w-]{43})$/.exec(req.headers.authorization || '');
    const phone = auth && this.phones.get(auth[1]);
    if (!phone) refuse(403, 'invalid_owner');
    const allowed = phone.localOwner ? thisHost(req.socket.remoteAddress, networkInterfaces()) :
      phone.ownerIp === cleanIp(req.socket.remoteAddress) && phone.browserAddress === cleanIp(req.socket.localAddress);
    if (!allowed) refuse(403, 'invalid_owner');
    phone.sweep();
    if (phone.lifetime.signal.aborted) refuse(410, 'expired');
    return phone.operation(path.slice('/api/nearby/'.length), req, res);
  }
}
