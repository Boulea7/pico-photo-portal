import { createHash, randomBytes, timingSafeEqual } from 'node:crypto';
import { HttpError, sendJson } from './io.mjs';

const alphabet = '23456789ABCDEFGHJKLMNPQRSTUVWXYZ';
const historyLimit = 128;
const actionTypes = new Set(['lift', 'move', 'drop', 'cancel', 'reset', 'replay']);
const centered = { x: 0.5, y: 0.5, progress: 0 };

export const digest = data => createHash('sha256').update(data).digest('hex');
export const opaqueId = () => randomBytes(12).toString('base64url');
export const normalizeCode = value => typeof value === 'string' ? value.toUpperCase().replace(/[\s-]/g, '') : '';
const formattedCode = code => code.slice(0, 4) + '-' + code.slice(4);

export class Sessions {
  byId = new Map();
  byCode = new Map();

  constructor(maxSessions, ttlMs) {
    this.maxSessions = maxSessions;
    this.ttlMs = ttlMs;
  }

  create() {
    this.sweep();
    if (this.byId.size >= this.maxSessions) throw new HttpError(503, 'sessions_full');
    let code;
    do {
      code = [...randomBytes(8)].map(byte => alphabet[byte % alphabet.length]).join('');
    } while (this.byCode.has(code));
    const viewerToken = randomBytes(32).toString('base64url');
    const session = new Session(code, viewerToken, Date.now() + this.ttlMs);
    this.byId.set(session.id, session);
    this.byCode.set(code, session);
    return { session, viewerToken, pairCode: formattedCode(code) };
  }

  get(id) {
    const session = this.byId.get(id);
    if (session && Date.now() >= session.deadline) this.remove(session);
    if (!session || session.closed) throw new HttpError(404, 'session_not_found');
    return session;
  }

  pair(value) {
    const session = this.byCode.get(normalizeCode(value));
    if (!session) throw new HttpError(404, 'code_not_found');
    return this.get(session.id);
  }

  remove(session) {
    this.byId.delete(session.id);
    this.byCode.delete(session.code);
    session.closed = true;
    session.phoneToken = '';
    session.phoneKey.fill(0);
    session.viewerKey.fill(0);
    session.lifetime.abort();
    session.clearPhoto();
    for (const { response } of session.waiters.values()) sendJson(response, 404, { error: 'session_not_found' });
    session.waiters.clear();
  }

  sweep() {
    for (const session of this.byId.values()) {
      if (session.deadline <= Date.now()) this.remove(session);
    }
  }
}

export class Session {
  id = opaqueId();
  phoneToken = randomBytes(32).toString('base64url');
  seq = 0;
  uploadVersion = 0;
  phase = 'empty';
  motion = { ...centered };
  reconstruction = { status: 'idle', photoId: null };
  photo = null;
  scene = null;
  job = null;
  closed = false;
  lifetime = new AbortController();
  history = [];
  operations = new Map();
  waiters = new Set();

  constructor(code, viewerToken, deadline) {
    this.code = code;
    this.deadline = deadline;
    this.expiresAt = new Date(deadline).toISOString();
    this.viewerKey = Buffer.from(digest(viewerToken), 'hex');
    this.phoneKey = Buffer.from(digest(this.phoneToken), 'hex');
  }

  role(header) {
    const match = /^Bearer ([A-Za-z0-9_-]{43})$/i.exec(header || '');
    if (match) {
      const key = Buffer.from(digest(match[1]), 'hex');
      if (timingSafeEqual(key, this.viewerKey)) return 'viewer';
      if (timingSafeEqual(key, this.phoneKey)) return 'phone';
    }
    throw new HttpError(403, 'invalid_token');
  }

  snapshot() {
    return {
      seq: this.seq,
      state: {
        phase: this.phase,
        photo: this.photo?.info || null,
        ...this.motion,
        reconstruction: this.reconstruction,
      },
    };
  }

  clearPhoto() {
    this.uploadVersion++;
    this.job?.abort();
    this.job = null;
    this.photo?.lease.release();
    this.scene?.lease?.release();
    this.photo = null;
    this.scene = null;
    this.phase = 'empty';
    this.motion = { ...centered };
    this.reconstruction = { status: 'idle', photoId: null };
  }

  stage(photo) {
    this.clearPhoto();
    this.photo = photo;
    this.phase = 'staged';
    this.reconstruction = { status: 'idle', photoId: photo.info.id };
    this.emit('photo');
  }

  emit(type) {
    const event = { seq: ++this.seq, type, phase: this.phase, photoId: this.photo?.info.id || null, ...this.motion };
    if (type === 'reconstruction') event.reconstruction = this.reconstruction;
    this.history.push(event);
    if (this.history.length > historyLimit) this.history.shift();
    for (const waiter of this.waiters) waiter.finish();
  }

  feed(after) {
    const truncated = after !== null && after < (this.history[0]?.seq || 1) - 1;
    return {
      ...this.snapshot(),
      events: after === null ? [] : this.history.filter(event => event.seq > after),
      truncated,
    };
  }

  poll(response, after, waitMs) {
    if (!waitMs || after !== this.seq) return sendJson(response, 200, this.feed(after));
    if (this.waiters.size >= 12) throw new HttpError(429, 'too_many_listeners');
    let timer;
    const cleanup = () => {
      clearTimeout(timer);
      this.waiters.delete(waiter);
      response.removeListener('close', cleanup);
    };
    const waiter = {
      response,
      finish: () => {
        cleanup();
        if (response.destroyed || response.writableEnded) return;
        if (Date.now() >= this.deadline) sendJson(response, 404, { error: 'session_not_found' });
        else sendJson(response, 200, this.feed(after));
      },
    };
    const until = Math.min(this.deadline, Date.now() + waitMs);
    const onTimeout = () => {
      const remaining = until - Date.now();
      if (remaining > 0) timer = setTimeout(onTimeout, remaining);
      else waiter.finish();
    };
    timer = setTimeout(onTimeout, Math.max(0, until - Date.now()));
    this.waiters.add(waiter);
    response.once('close', cleanup);
  }

  action(role, input) {
    const { type, photoId, operationId } = input;
    if (!actionTypes.has(type)) throw new HttpError(400, 'invalid_action');
    if (photoId !== undefined && typeof photoId !== 'string') throw new HttpError(400, 'invalid_photo_id');
    if (operationId !== undefined && (typeof operationId !== 'string' || !/^[\w-]{1,80}$/.test(operationId))) {
      throw new HttpError(400, 'invalid_operation_id');
    }
    const coords = {};
    for (const name of ['x', 'y', 'progress']) {
      if (input[name] === undefined) continue;
      const value = input[name];
      if (!Number.isFinite(value) || value < 0 || value > 1) throw new HttpError(400, 'invalid_' + name);
      coords[name] = value;
    }
    const key = role + '/' + operationId;
    const signature = JSON.stringify([type, photoId, coords]);
    const prior = operationId && this.operations.get(key);
    if (prior) {
      if (prior.signature !== signature) throw new HttpError(409, 'operation_conflict');
      return { ...this.snapshot(), appliedSeq: prior.seq, duplicate: true };
    }
    if (photoId !== undefined && photoId !== this.photo?.info.id) throw new HttpError(409, 'stale_photo');
    const allowed = {
      lift: ['staged'], move: ['lifted'], drop: ['lifted'], cancel: ['lifted'],
      replay: ['placed'], reset: ['empty', 'staged', 'lifted', 'placed'],
    };
    if (!allowed[type].includes(this.phase)) throw new HttpError(409, 'invalid_transition');
    // Resets release bytes, while a cancelled or replayed throw keeps the
    // same photo (and any completed reconstruction) ready for another grab.
    if (type === 'reset') {
      this.clearPhoto();
    } else if (type === 'replay' || type === 'cancel') {
      this.phase = 'staged';
      this.motion = { ...centered };
    } else {
      this.phase = type === 'drop' ? 'placed' : 'lifted';
      this.motion = { ...this.motion, ...coords };
      if (type === 'drop') this.motion.progress = 1;
    }
    this.emit(type);
    if (operationId) {
      this.operations.set(key, { signature, seq: this.seq });
      if (this.operations.size > historyLimit) this.operations.delete(this.operations.keys().next().value);
    }
    return this.snapshot();
  }
}
