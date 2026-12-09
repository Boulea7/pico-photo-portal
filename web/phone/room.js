const ROOM_STORAGE = "photo-portal:phone-room";

export function getPair() {
  const params = new URLSearchParams(location.hash.slice(1));
  if (location.hash) {
    history.replaceState(history.state, "", location.pathname + location.search);
    const id = params.get("s");
    const token = params.get("t");
    if (id && token) return { id, token };
  }
  try {
    const previous = JSON.parse(sessionStorage.getItem(ROOM_STORAGE));
    return previous?.id && previous?.token ? previous : null;
  } catch {
    return null;
  }
}

export function rememberPair(pair) {
  try {
    if (pair) sessionStorage.setItem(ROOM_STORAGE, JSON.stringify(pair));
    else sessionStorage.removeItem(ROOM_STORAGE);
  } catch {
    // Private browsing may disable storage. The open tab can still sync.
  }
}

export class RelayError extends Error {
  constructor(status) {
    super("空间请求失败");
    this.status = status;
  }
}

export async function pairByCode(code) {
  const abort = new AbortController();
  const timer = setTimeout(() => abort.abort(), 12000);
  try {
    const response = await fetch("/api/pair", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      credentials: "omit",
      body: JSON.stringify({ code }),
      signal: abort.signal,
    });
    if (!response.ok) throw new RelayError(response.status);
    const { id, phoneToken } = await response.json();
    return { id, token: phoneToken };
  } finally {
    clearTimeout(timer);
  }
}

export class PhoneRoom {
  constructor(pair, onState, onConnection) {
    this.pair = pair;
    this.onState = onState;
    this.onConnection = onConnection;
    this.seq = -1;
    this.state = null;
    this.end = new AbortController();
    this.writes = Promise.resolve();
  }

  stop() {
    this.end.abort();
  }

  async request(path, { method = "GET", body, type, binary = false, timeout = 26000 } = {}) {
    if (this.end.signal.aborted) throw new DOMException("会话已关闭", "AbortError");
    const abort = new AbortController();
    const stop = () => abort.abort();
    this.end.signal.addEventListener("abort", stop, { once: true });
    const timer = setTimeout(stop, timeout);
    try {
      const headers = { Authorization: "Bearer " + this.pair.token };
      if (type) headers["Content-Type"] = type;
      const base = "/api/sessions/" + encodeURIComponent(this.pair.id);
      const response = await fetch(base + path, {
        method, body, headers, signal: abort.signal,
        cache: "no-store", credentials: "omit", referrerPolicy: "no-referrer",
      });
      if (!response.ok) throw new RelayError(response.status);
      return binary ? await response.blob() : await response.json();
    } finally {
      clearTimeout(timer);
      this.end.signal.removeEventListener("abort", stop);
    }
  }

  accept(payload) {
    if (this.end.signal.aborted || payload.seq <= this.seq) return;
    this.seq = payload.seq;
    this.state = payload.state;
    this.onState(payload.state);
  }

  enqueue(work) {
    // Photo swaps, final moves, and releases share a single ordered write stream.
    const result = this.writes.then(() => {
      if (this.end.signal.aborted) throw new DOMException("会话已关闭", "AbortError");
      return work();
    });
    this.writes = result.catch(() => {});
    return result;
  }

  async upload(blob) {
    const result = await this.request("/photo", {
      method: "POST", body: blob, type: blob.type, timeout: 45000,
    });
    this.accept(result);
    return result.state.photo;
  }

  async action(type, photoId, position = {}) {
    const result = await this.request("/actions", {
      method: "POST", type: "application/json",
      body: JSON.stringify({ type, photoId, ...position }),
    });
    this.accept(result);
    return result.state;
  }

  photo(id) {
    return this.request("/photo/" + encodeURIComponent(id), { binary: true });
  }

  async listen() {
    let delay = 600;
    while (!this.end.signal.aborted) {
      try {
        const path = this.seq < 0 ? "/events" : "/events?after=" + this.seq + "&wait=18000";
        const snapshot = await this.request(path);
        if (this.end.signal.aborted) return;
        this.onConnection("online");
        this.accept(snapshot);
        delay = 600;
      } catch (error) {
        if (this.end.signal.aborted) return;
        if (error.status === 403 || error.status === 404 || error.status === 410) {
          this.onConnection("expired");
          this.stop();
          return;
        }
        this.onConnection("retry");
        await new Promise(resolve => setTimeout(resolve, delay));
        delay = Math.min(8000, Math.round(delay * 1.7));
      }
    }
  }
}
