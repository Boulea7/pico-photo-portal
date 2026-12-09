import { createHash } from 'node:crypto';
import { createReadStream } from 'node:fs';
import { open, readFile } from 'node:fs/promises';
import { spawn } from 'node:child_process';
import { HttpError, MiB, publicFile } from './io.mjs';

const maxMetadata = 256 * 1024;
const recordBytes = 32;

export async function catalogSamples(assets) {
  // Use the same on-disk catalog for public paths and reconstruction, including
  // when a running relay picks up an updated set of bundled photos.
  try {
    const { file, size } = await publicFile(assets, 'catalog.json');
    if (size > 64 * 1024) return [];
    const { photos } = JSON.parse(await readFile(file, 'utf8'));
    if (!Array.isArray(photos)) return [];
    return photos.filter(photo =>
      typeof photo?.id === 'string' && /^[a-z0-9_-]{1,64}$/.test(photo.id) &&
      photo.url === `/assets/${photo.id}.jpg` &&
      typeof photo.sha256 === 'string' && /^[a-f0-9]{64}$/.test(photo.sha256));
  } catch {
    return []; // Personal photos can still use the local generator while the catalog is unavailable.
  }
}

function verify(meta, size, sha) {
  return Number.isSafeInteger(meta?.count) && meta.count > 0 &&
    meta.count * recordBytes === size && meta.sourceSha256 === sha;
}

async function matchingSample(assets, sha, limit, budget) {
  for (const { id, sha256 } of await catalogSamples(assets)) {
    if (sha256 !== sha) continue;
    let lease;
    try {
      const metaFile = await publicFile(assets, 'scenes', id, 'scene.json');
      if (metaFile.size > maxMetadata) continue;
      const metadata = await readFile(metaFile.file);
      const meta = JSON.parse(metadata.toString('utf8'));
      if (meta.sourceSha256 !== sha || !/^[a-f0-9]{64}$/.test(meta.splatSha256)) continue;
      const splatFile = await publicFile(assets, 'scenes', id, 'scene.splat');
      if (splatFile.size > limit || !verify(meta, splatFile.size, sha)) continue;
      const imageFile = await publicFile(assets, id + '.jpg');
      if (imageFile.size > 12 * MiB) continue;
      const hash = createHash('sha256');
      for await (const chunk of createReadStream(imageFile.file)) hash.update(chunk);
      if (hash.digest('hex') !== sha) continue;
      // Keep the verified pair together even if the sample is rebuilt while
      // this session is open. A same-sized replacement can be a different scene.
      lease = budget.allocate(metadata.length + splatFile.size);
      metadata.copy(lease.buffer);
      const json = lease.buffer.subarray(0, metadata.length);
      const splat = lease.buffer.subarray(metadata.length);
      const file = await open(splatFile.file, 'r');
      try {
        let offset = 0;
        while (offset < splat.length) {
          const { bytesRead } = await file.read(splat, offset, splat.length - offset, offset);
          if (!bytesRead) throw new Error('incomplete_scene');
          offset += bytesRead;
        }
      } finally {
        await file.close();
      }
      if (createHash('sha256').update(splat).digest('hex') !== meta.splatSha256) throw new Error('invalid_scene');
      return { source: 'sample', sampleId: id, meta, json, splat, lease };
    } catch (error) {
      lease?.release();
      if (error.code === 'memory_full') throw error;
      // Missing or partially published demo assets fall back to reconstruction.
    }
  }
  return null;
}

function parseScene(lease, length, sha) {
  const bytes = lease.buffer.subarray(0, length);
  if (length < 8 || bytes.toString('ascii', 0, 4) !== 'PPS1') throw new Error('invalid_scene');
  const metadataLength = bytes.readUInt32LE(4);
  const offset = 8 + metadataLength;
  if (!metadataLength || metadataLength > maxMetadata || offset >= length) throw new Error('invalid_scene');
  const json = bytes.subarray(8, offset);
  let meta;
  try {
    meta = JSON.parse(json.toString('utf8'));
  } catch {
    throw new Error('invalid_scene');
  }
  const splat = bytes.subarray(offset);
  if (!verify(meta, splat.length, sha)) throw new Error('invalid_scene');
  if (meta.splatSha256 && createHash('sha256').update(splat).digest('hex') !== meta.splatSha256) {
    throw new Error('invalid_scene');
  }
  return { source: 'generated', lease, json, splat, meta };
}

async function generate(command, photo, budget, maxBytes, timeout, signal) {
  if (signal.aborted) throw new Error('cancelled');
  let lease = budget.allocate(maxBytes);
  let child;
  let timer;
  let failure;
  const stop = reason => {
    failure ||= reason;
    if (!child?.pid) return;
    try {
      // A wrapper can start a model worker. Kill the group created for this
      // single job so expiry or replacement also releases that worker.
      if (process.platform === 'win32') child.kill('SIGKILL');
      else process.kill(-child.pid, 'SIGKILL');
    } catch { /* The process has already exited. */ }
  };
  const abort = () => stop('cancelled');
  try {
    child = spawn(command, ['--input', '-', '--output', '-'], {
      stdio: ['pipe', 'pipe', 'ignore'], detached: process.platform !== 'win32', windowsHide: true,
    });
    let length = 0;
    child.stdout.on('data', chunk => {
      if (failure) return;
      if (length + chunk.length > maxBytes) return stop('scene_too_large');
      chunk.copy(lease.buffer, length);
      length += chunk.length;
    });
    const complete = new Promise((resolve, reject) => {
      child.once('error', () => reject(new Error('engine_unavailable')));
      child.once('close', code => {
        if (failure || code !== 0) reject(new Error(failure || (code === 2 ? 'engine_unavailable' : 'generation_failed')));
        else resolve();
      });
    });
    child.stdin.on('error', () => {}); // Process exit reports a rejected input or an unavailable engine.
    child.stdin.end(photo.bytes);
    timer = setTimeout(() => stop('generation_timeout'), timeout);
    signal.addEventListener('abort', abort, { once: true });
    await complete;
    lease = budget.compact(lease, length);
    return parseScene(lease, length, photo.sha);
  } catch (error) {
    lease.release();
    throw error;
  } finally {
    clearTimeout(timer);
    signal.removeEventListener('abort', abort);
  }
}

export class SceneWorker {
  busy = false;

  constructor({ assets, generator, budget, maxSceneBytes, jobTimeoutMs }) {
    Object.assign(this, { assets, generator, budget, maxSceneBytes, jobTimeoutMs });
  }

  start(session, photoId) {
    if (!photoId || photoId !== session.photo?.info.id) throw new HttpError(409, 'stale_photo');
    const status = session.reconstruction.status;
    if (status === 'ready') return 200;
    if (status === 'processing') return 202;
    if (this.busy) throw new HttpError(429, 'worker_busy');
    this.busy = true;
    const job = new AbortController();
    session.job = job;
    const photo = session.photo;
    photo.lease.retain();
    session.reconstruction = { status: 'processing', photoId };
    session.emit('reconstruction');
    void this.run(session, photo, job);
    return 202;
  }

  async run(session, photo, job) {
    let result;
    try {
      result = await matchingSample(this.assets, photo.sha, this.maxSceneBytes, this.budget);
      if (!result) {
        result = await generate(this.generator, photo, this.budget, this.maxSceneBytes, this.jobTimeoutMs, job.signal);
      }
      // Completion may race a reset or replacement. The originating photo
      // and job must both still belong to this session before publishing.
      if (session.job !== job || job.signal.aborted) {
        result.lease?.release();
        return;
      }
      session.scene = result;
      const engine = result.meta.engine || result.meta.generator;
      session.reconstruction = {
        status: 'ready', photoId: photo.info.id, source: result.source,
        ...(result.sampleId ? { sampleId: result.sampleId } : {}),
        ...(typeof engine === 'string' ? { engine: engine.slice(0, 160) } : {}),
      };
      session.emit('reconstruction');
    } catch (error) {
      if (session.job !== job || job.signal.aborted) return;
      const reasons = ['memory_full', 'engine_unavailable', 'generation_failed', 'generation_timeout', 'invalid_scene', 'scene_too_large'];
      const reason = reasons.includes(error.message) ? error.message : 'generation_failed';
      session.reconstruction = { status: 'failed', photoId: photo.info.id, error: reason };
      session.emit('reconstruction');
    } finally {
      if (session.job === job) session.job = null;
      photo.lease.release();
      this.busy = false;
    }
  }
}
