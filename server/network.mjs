import { execFile, spawn } from 'node:child_process';
import { lookup } from 'node:dns/promises';
import { isIP } from 'node:net';
import { hostname, networkInterfaces } from 'node:os';
import { promisify } from 'node:util';
import { HttpError } from './io.mjs';

function v4(address) {
  return address?.replace(/^::ffff:/i, '') || '';
}

export function localAddress(value) {
  const address = v4(value);
  if (address === '::1' || /^f[cd][a-f0-9]{2}:|^fe[89ab][a-f0-9]:/i.test(address)) return true;
  if (isIP(address) !== 4) return false;
  const [a, b] = address.split('.').map(Number);
  return a === 127 || a === 10 || (a === 192 && b === 168) ||
    (a === 172 && b >= 16 && b <= 31) || (a === 169 && b === 254);
}

function isLoopback(address) {
  return address === '::1' || v4(address).startsWith('127.');
}

export function physicalInterface(name) {
  return /^(?:en\d+|eth\d+|wlan\d+|wl[a-z]\w*|enp\w+|ens\w+)$/.test(name);
}

function localInterfaces() {
  // Physical Wi-Fi/Ethernet should win over VM bridges for a QR opened
  // from a localhost tab on the Mac.
  const entries = Object.entries(networkInterfaces());
  const priority = name => name === 'en0' ? 0 : physicalInterface(name) ? 1 : 2;
  entries.sort(([one], [two]) => priority(one) - priority(two));
  return entries.flatMap(([, records]) => records || []);
}

let defaultNicQuery, nextNicQuery = 0;
export function defaultLanInterface() {
  if (process.platform !== 'darwin') return Promise.resolve(null);
  if (!defaultNicQuery || Date.now() >= nextNicQuery) {
    nextNicQuery = Date.now() + 10_000;
    defaultNicQuery = promisify(execFile)('/sbin/route', ['-n', 'get', 'default'], { timeout: 700 })
      .then(({ stdout }) => /^\s*interface:\s*([\w-]+)\s*$/m.exec(stdout)?.[1] || null, () => null);
  }
  return defaultNicQuery;
}

export function publicBase(value) {
  if (!value) return null;
  let url;
  try { url = new URL(value); } catch { throw new Error('invalid_public_url'); }
  const host = url.hostname.replace(/^\[|\]$/g, '').replace(/\.$/, '');
  const namedLocal = host === 'localhost' || host.endsWith('.local') || host === hostname().toLowerCase();
  if (!['http:', 'https:'].includes(url.protocol) || url.username || url.password ||
      url.search || url.hash || url.pathname !== '/' || (!namedLocal && !localAddress(host))) {
    throw new Error('invalid_public_url');
  }
  return url;
}

export function canonicalHttpOrigin(value) {
  if (typeof value !== 'string' || !/^https?:\/\/(?:[a-z0-9.-]+|\[[a-f0-9:.]+\])(?::[0-9]{1,5})?$/i.test(value)) return null;
  try { return new URL(value).origin; } catch { return null; }
}

export function requestOrigin(request, configured, nearbyBrowser = false) {
  if (!localAddress(request.socket.remoteAddress)) throw new HttpError(403, 'lan_only');
  const authority = request.headers.host;
  if (!authority || /[\s\\/@?#]/.test(authority)) throw new HttpError(400, 'invalid_host');
  let url;
  try { url = new URL('http://' + authority); } catch { throw new HttpError(400, 'invalid_host'); }
  const host = url.hostname.replace(/^\[|\]$/g, '').replace(/\.$/, '').toLowerCase();
  if (!(host === 'localhost' || host.endsWith('.local') || host === hostname().toLowerCase() ||
        configured?.hostname === url.hostname || host === v4(request.socket.localAddress).toLowerCase() ||
        (isIP(host) && localInterfaces().some(entry => entry.address.toLowerCase() === host)))) {
    throw new HttpError(403, 'invalid_host');
  }
  const origin = request.headers.origin;
  const normalized = nearbyBrowser ? canonicalHttpOrigin(origin) : origin;
  if (origin && !(nearbyBrowser && origin === 'null') && normalized !== url.origin && normalized !== configured?.origin) {
    throw new HttpError(403, 'invalid_origin');
  }
  if (request.headers['sec-fetch-site'] === 'cross-site' && request.method !== 'GET' && request.method !== 'HEAD') {
    throw new HttpError(403, 'invalid_origin');
  }
  return url;
}

export function shareOrigin(request, listening, configured) {
  return addressOrigin(request.socket.localAddress, listening, configured);
}

export function addressOrigin(address, listening, configured) {
  if (configured) return configured.origin;
  const local = v4(address);
  address = local;
  if (isLoopback(local) && !isLoopback(listening.address)) {
    const candidates = localInterfaces().filter(entry =>
      !entry.internal && isIP(entry.address) === 4 && localAddress(entry.address)
    );
    address = candidates.find(entry => !entry.address.startsWith('169.254.'))?.address || candidates[0]?.address || local;
  }
  const host = isIP(address) === 6 ? '[' + address + ']' : address;
  return 'http://' + host + ':' + listening.port;
}

export async function localBonjourHost() {
  if (process.platform !== 'darwin') return null;
  let timer;
  try {
    const { stdout } = await promisify(execFile)('/usr/sbin/scutil', ['--get', 'LocalHostName'], { timeout: 1000 });
    const label = stdout.trim();
    if (!/^[a-z\d](?:[a-z\d-]{0,61}[a-z\d])?$/i.test(label)) return null;
    const host = label + '.local';
    const answers = await Promise.race([lookup(host, { all: true }), new Promise(resolve => {
      timer = setTimeout(() => resolve([]), 1800);
    })]);
    const interfaces = localInterfaces().filter(ip => !ip.internal && localAddress(ip.address));
    return answers.some(result => interfaces.some(ip => ip.address === result.address)) ? host : null;
  } catch { return null; } finally { clearTimeout(timer); }
}

export function advertise(port, nearby = false, host = null, onHost) {
  if (process.platform !== 'darwin') return null;
  const txt = ['version=1'];
  if (nearby) {
    txt.push('nearby=/nearby/');
    if (host) txt.push('host=' + host);
  }
  const watch = nearby && host && onHost;
  const child = spawn('/usr/bin/dns-sd', ['-R', 'PICO Photo Portal', '_photoportal._tcp', 'local.', String(port), ...txt], {
    stdio: ['ignore', watch ? 'pipe' : 'ignore', 'ignore'],
  });
  if (watch) {
    let output = '';
    child.stdout.on('data', data => {
      output = (output + data).slice(-2048);
      if (output.includes('Name now registered and active')) onHost(host);
    });
    child.once('close', () => onHost(null));
  }
  child.once('error', () => process.stderr.write('Local service discovery is unavailable.\n'));
  return child;
}
