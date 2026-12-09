const STORAGE_KEY = 'photo-portal.viewer.v1';
export const sleep = milliseconds => new Promise(resolve => setTimeout(resolve, milliseconds));

export class RelayError extends Error {
  constructor(status) {
    super(`Relay returned HTTP ${status}`);
    this.status = status;
  }
}

function remember(value) {
  try {
    if (value) sessionStorage.setItem(STORAGE_KEY, JSON.stringify(value));
    else sessionStorage.removeItem(STORAGE_KEY);
  } catch { /* Pairing still works for the lifetime of this page. */ }
}

function recall() {
  try {
    const saved = JSON.parse(sessionStorage.getItem(STORAGE_KEY));
    return saved?.id && saved.viewerToken && saved.phoneToken && saved.phoneUrl ? saved : null;
  } catch {
    return null;
  }
}

async function request(url, options = {}) {
  const response = await fetch(url, { cache: 'no-store', ...options });
  if (!response.ok) throw new RelayError(response.status);
  return response;
}

export class ViewerSession {
  constructor({ onState, onConnection, onExpired }) {
    this.onState = onState;
    this.onConnection = onConnection;
    this.onExpired = onExpired;
    this.details = recall();
    this.seq = -1;
    this.connection = 'connecting';
    this.run = 0;
  }

  setConnection(connection) {
    if (this.connection === connection) return;
    this.connection = connection;
    this.onConnection(connection);
  }

  stop() {
    this.run++;
    this.poll?.abort();
  }

  start() {
    this.stop();
    const run = this.run;
    this.setConnection('connecting');
    void this.watch(run);
  }

  accept(snapshot, sessionId) {
    // A long poll may finish after the response to a newer local action.
    if (this.details?.id !== sessionId || !snapshot.state || snapshot.seq <= this.seq) return;
    this.seq = snapshot.seq;
    this.onState(snapshot.state, snapshot.events || [], sessionId);
  }

  async watch(run) {
    let backoff = 800;
    let initial = true;
    while (run === this.run) {
      this.poll = new AbortController();
      const controller = this.poll;
      const timeout = setTimeout(() => controller.abort(), initial ? 7000 : 24500);
      try {
        if (!this.details) {
          const response = await request('/api/sessions', { method: 'POST', signal: controller.signal });
          const created = await response.json();
          if (run !== this.run) return;
          if (!created.id || !created.phoneUrl || !created.viewerToken || !created.phoneToken) throw new Error('Invalid pairing response');
          this.details = created;
          this.seq = -1;
          remember(created);
        }
        const sessionId = this.details.id;
        const after = Math.max(0, this.seq);
        const response = await this.get(`events?after=${after}&wait=${initial ? 0 : 18000}`, controller.signal);
        const snapshot = await response.json();
        if (run !== this.run) return;
        this.setConnection('online');
        this.accept(snapshot, sessionId);
        backoff = 800;
        initial = false;
      } catch (error) {
        if (run !== this.run) return;
        if (this.details && (error.status === 403 || error.status === 404)) {
          // Credentials belong to a single expiring session. A new pair must get a new QR.
          this.details = null;
          this.seq = -1;
          remember(null);
          this.onExpired();
        }
        this.setConnection('offline');
        initial = true;
        await sleep(backoff);
        backoff = Math.min(8000, backoff * 2);
      } finally {
        clearTimeout(timeout);
      }
    }
  }

  async get(path, signal, options = {}, role = 'viewerToken') {
    const session = this.details;
    if (!session) throw new Error('Session unavailable');
    return request(`/api/sessions/${encodeURIComponent(session.id)}/${path}`, {
      ...options,
      signal,
      headers: { ...options.headers, Authorization: `Bearer ${session[role]}` },
    });
  }

  async post(path, body, contentType, role) {
    const sessionId = this.details?.id;
    const controller = new AbortController();
    const timeout = setTimeout(() => controller.abort(), 18000);
    try {
      const response = await this.get(path, controller.signal, {
        method: 'POST',
        headers: { 'Content-Type': contentType },
        body,
      }, role);
      const snapshot = await response.json();
      this.accept(snapshot, sessionId);
      return snapshot;
    } finally {
      clearTimeout(timeout);
    }
  }

  upload(blob) {
    return this.post('photo', blob, blob.type, 'phoneToken');
  }

  action(type, fields = {}) {
    const operationId = Array.from(crypto.getRandomValues(new Uint32Array(3)), n => n.toString(16)).join('-');
    return this.post('actions', JSON.stringify({ type, ...fields, operationId }), 'application/json');
  }

  reconstruct(photoId) {
    return this.post('reconstruct', JSON.stringify({ photoId }), 'application/json');
  }
}
