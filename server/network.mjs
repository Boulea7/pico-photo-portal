import { spawn } from 'node:child_process';
import { isIP } from 'node:net';
import { hostname, networkInterfaces } from 'node:os';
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

function localInterfaces() {
  // Physical Wi-Fi/Ethernet should win over VM bridges for a QR opened
  // from a localhost tab on the Mac.
  const entries = Object.entries(networkInterfaces());
  const priority = name => name === 'en0' ? 0 : /^(en\d+|eth\d+|wlan\d+|wl[a-z]|enp|ens)/.test(name) ? 1 : 2;
  entries.sort(([one], [two]) => priority(one) - priority(two));
  return entries.flatMap(([, records]) => records || []);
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

export function requestOrigin(request, configured) {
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
  if (origin && origin !== url.origin && origin !== configured?.origin) throw new HttpError(403, 'invalid_origin');
  if (request.headers['sec-fetch-site'] === 'cross-site' && request.method !== 'GET' && request.method !== 'HEAD') {
    throw new HttpError(403, 'invalid_origin');
  }
  return url;
}

export function shareOrigin(request, listening, configured) {
  if (configured) return configured.origin;
  const local = v4(request.socket.localAddress);
  let address = local;
  if (isLoopback(local) && !isLoopback(listening.address)) {
    const candidates = localInterfaces().filter(entry =>
      !entry.internal && isIP(entry.address) === 4 && localAddress(entry.address)
    );
    address = candidates.find(entry => !entry.address.startsWith('169.254.'))?.address || candidates[0]?.address || local;
  }
  const host = isIP(address) === 6 ? '[' + address + ']' : address;
  return 'http://' + host + ':' + listening.port;
}

export function advertise(port) {
  if (process.platform !== 'darwin') return null;
  const child = spawn('/usr/bin/dns-sd', ['-R', 'PICO Photo Portal', '_photoportal._tcp', 'local.', String(port), 'version=1'], {
    stdio: 'ignore',
  });
  child.once('error', () => process.stderr.write('Local service discovery is unavailable.\n'));
  return child;
}
