import { realpath, stat } from 'node:fs/promises';
import { resolve, sep } from 'node:path';

export const MiB = 1024 * 1024;

export class HttpError extends Error {
  constructor(status, code) {
    super(code);
    this.status = status;
    this.code = code;
  }
}

// A slow response can outlive the photo it serves. Keep its buffer charged
// until both the session and the last socket release their references.
export class MemoryBudget {
  used = 0;

  constructor(limit) {
    this.limit = limit;
  }

  allocate(bytes) {
    if (this.used + bytes > this.limit) throw new HttpError(503, 'memory_full');
    const buffer = Buffer.allocUnsafeSlow(bytes);
    let references = 1;
    this.used += bytes;
    return {
      buffer,
      retain() { references++; },
      release: () => {
        if (--references !== 0) return;
        buffer.fill(0);
        this.used -= bytes;
      },
    };
  }

  compact(lease, used) {
    // Chunked uploads and workers reserve their upper bound before reading.
    // Return unused capacity when the smaller copy also fits in the budget.
    if (lease.buffer.length - used < MiB || this.used + used > this.limit) return lease;
    const compact = this.allocate(used);
    lease.buffer.copy(compact.buffer, 0, 0, used);
    lease.release();
    return compact;
  }
}

export async function readBody(request, budget, limit, lifetime) {
  const length = request.headers['content-length'];
  const capacity = length === undefined ? limit : Number(length);
  if (!Number.isSafeInteger(capacity) || capacity < 0) throw new HttpError(400, 'invalid_length');
  if (capacity > limit) throw new HttpError(413, 'body_too_large');
  let lease = budget.allocate(capacity);
  let offset = 0;
  const stop = () => request.destroy();
  try {
    if (lifetime?.aborted) throw new HttpError(404, 'session_not_found');
    lifetime?.addEventListener('abort', stop, { once: true });
    // The bounded buffer also supports chunked phone uploads without holding
    // a second full-sized copy during concatenation.
    for await (const chunk of request.iterator({ destroyOnReturn: false })) {
      if (offset + chunk.length > capacity) throw new HttpError(413, 'body_too_large');
      chunk.copy(lease.buffer, offset);
      offset += chunk.length;
    }
    if (length !== undefined && offset !== capacity) throw new HttpError(400, 'incomplete_body');
    lease = budget.compact(lease, offset);
    return { lease, bytes: lease.buffer.subarray(0, offset) };
  } catch (error) {
    lease.release();
    throw error;
  } finally {
    lifetime?.removeEventListener('abort', stop);
  }
}

export async function readJson(request, budget) {
  if (mimeType(request) !== 'application/json') throw new HttpError(415, 'expected_json');
  const { lease, bytes } = await readBody(request, budget, 4096);
  try {
    const value = JSON.parse(bytes.toString('utf8'));
    if (!value || typeof value !== 'object' || Array.isArray(value)) throw new Error();
    return value;
  } catch {
    throw new HttpError(400, 'invalid_json');
  } finally {
    lease.release();
  }
}

export function mimeType(request) {
  return String(request.headers['content-type'] || '').split(';')[0].trim().toLowerCase();
}

export function sendJson(response, status, value) {
  const bytes = Buffer.from(JSON.stringify(value));
  response.writeHead(status, { 'Content-Type': 'application/json; charset=utf-8', 'Content-Length': bytes.length });
  response.end(bytes);
}

export function sendBuffer(request, response, lease, bytes, mime) {
  response.writeHead(200, { 'Content-Type': mime, 'Content-Length': bytes.length });
  if (request.method === 'HEAD') return response.end();
  lease.retain();
  response.once('close', () => lease.release());
  response.end(bytes);
}

// Check resolved paths as well as request segments so development symlinks
// cannot publish a file outside the static tree.
export async function publicFile(root, ...segments) {
  if (segments.some(part => !part || part.startsWith('.') || /[\\/\0]/.test(part))) {
    throw new HttpError(404, 'not_found');
  }
  try {
    const base = await realpath(root);
    const file = await realpath(resolve(base, ...segments));
    if (!file.startsWith(base + sep)) throw new Error();
    const details = await stat(file);
    if (!details.isFile()) throw new Error();
    return { file, size: details.size };
  } catch {
    throw new HttpError(404, 'not_found');
  }
}
