import { execFile } from 'node:child_process';
import { createHash, randomBytes } from 'node:crypto';
import { once } from 'node:events';
import { constants } from 'node:fs';
import { mkdtemp, open, readFile, rmdir, unlink, writeFile } from 'node:fs/promises';
import { request } from 'node:http';
import { isIP } from 'node:net';
import { networkInterfaces, tmpdir } from 'node:os';
import { basename, join, resolve } from 'node:path';
import { setTimeout as delay } from 'node:timers/promises';
import { fileURLToPath, pathToFileURL } from 'node:url';
import { parseArgs, promisify } from 'node:util';
import { imageSize } from '../server/images.mjs';
import { createPortalServer } from '../server/index.mjs';
import { advertiseWebPhone } from '../server/nearby.mjs';
import { defaultLanInterface, localAddress, physicalInterface } from '../server/network.mjs';

const run = promisify(execFile);
const mib = 1024 * 1024;
const maxPhoto = 12 * mib;
const converter = fileURLToPath(new URL('./prepare-selected-photo.js', import.meta.url));
const help = '用法：macos/send-selected-photo.command [--interface en0] [--] [一张照片]\n未提供文件时，将打开系统的单文件选择框。\n可选：--make-finder-app <已有目录> 在指定位置制作可拖入单张照片的本地应用。';
const fail = message => { throw new Error(message); };

async function readOneFile(path, limit) {
  const file = await open(path, constants.O_RDONLY | constants.O_NONBLOCK);
  try {
    const { size } = await file.stat().then(stat => stat.isFile() ? stat : fail('请选择一张照片文件。'));
    if (size < 1 || size > limit) fail('所选照片为空或过大。');
    const bytes = Buffer.alloc(size);
    let used = 0;
    while (used < size) {
      const { bytesRead } = await file.read(bytes, used, size - used);
      if (!bytesRead) fail('所选文件在读取时改变，请重新选择。');
      used += bytesRead;
    }
    if ((await file.read(Buffer.alloc(1), 0, 1)).bytesRead) fail('所选文件在读取时改变，请重新选择。');
    return bytes;
  } finally { await file.close(); }
}

export async function prepareSelectedPhoto(path, signal) {
  const original = await readOneFile(path, 64 * mib);
  const catalog = JSON.parse(await readFile(new URL('../assets/catalog.json', import.meta.url), 'utf8'));
  const sha = createHash('sha256').update(original).digest('hex');
  if (catalog.photos.some(photo => photo.sha256 === sha) && original.length <= maxPhoto) {
    imageSize(original, 'image/jpeg');
    return { mime: 'image/jpeg', bytes: original };
  }
  const dir = await mkdtemp(join(tmpdir(), 'photo-portal-selected-'));
  const input = join(dir, 'source'), output = join(dir, 'photo');
  try {
    // ImageIO works on this private snapshot even if Finder later moves or replaces the source.
    await writeFile(input, original, { mode: 0o600, flag: 'wx' });
    let mime;
    try {
      mime = (await run('/usr/bin/osascript', ['-l', 'JavaScript', converter, input, output],
        { signal, timeout: 30000, maxBuffer: 2048 })).stdout.trim();
    } catch {
      signal?.throwIfAborted();
      fail('无法转换这张照片。请交付一张 JPEG、PNG、HEIC、WebP 或 TIFF 图片。');
    }
    const bytes = await readOneFile(output, maxPhoto);
    imageSize(bytes, mime);
    return { mime, bytes };
  } finally {
    for (const path of [input, output]) await unlink(path).catch(error => { if (error.code !== 'ENOENT') throw error; });
    await rmdir(dir);
  }
}

async function lanAddress(preferred) {
  const primary = preferred || await defaultLanInterface();
  const candidates = [];
  for (const [name, ips] of Object.entries(networkInterfaces())) {
    if (!physicalInterface(name) || (preferred && preferred !== name)) continue;
    for (const { internal, address } of ips) {
      // Scoped IPv6 literals cannot serve as a common HTTP origin for the two devices.
      if (internal || !localAddress(address) || address.includes('%') || /^fe[89ab]/i.test(address)) continue;
      const rank = (address.startsWith('169.254.') ? 8 : 0) +
        (name === primary ? 0 : name === 'en0' ? 2 : 4) + (isIP(address) === 4 ? 0 : 1);
      candidates.push({ address, rank });
    }
  }
  candidates.sort((a, b) => a.rank - b.rank);
  return candidates[0]?.address || fail('请把 Mac 和头显连到可以互访的同一局域网。');
}

function ownerRequest(origin, op, owner, { headers, body, signal } = {}) {
  return new Promise((ok, reject) => {
    const req = request(new URL('/api/nearby' + (op ? '/' + op : ''), origin), {
      method: 'POST', agent: false, signal, headers: { Origin: origin, 'X-Photo-Portal': 'nearby',
        ...(owner && { Authorization: 'Bearer ' + owner }), ...headers, 'Content-Length': body?.length || 0 },
    }, res => {
      const chunks = [];
      let total = 0;
      res.on('data', part => {
        total += part.length;
        if (total > 32 * 1024) res.destroy(new Error('收到的状态数据过大。'));
        else chunks.push(part);
      });
      res.on('error', reject);
      res.on('end', () => {
        if (res.statusCode < 200 || res.statusCode > 299) return reject(new Error('拾景接收请求已取消或过期。'));
        try { ok(total ? JSON.parse(Buffer.concat(chunks).toString('utf8')) : null); } catch { reject(new Error('拾景状态无效。')); }
      });
    });
    req.setTimeout(10000, () => req.destroy(new Error('等待拾景响应超时。')));
    req.on('error', reject);
    req.end(body);
  });
}

const askFile = 'POSIX path of (choose file of type {"public.image"} with prompt "选择刚收到的那一张照片，用拾景投送")';
const askPeer = 'on run argv\nset d to display dialog ("允许头显「" & item 1 of argv & "」接收所选照片「" & item 2 of argv & "」？") with title "拾景 · 单张照片" buttons {"拒绝", "允许"} default button "拒绝" giving up after 30\nreturn (not gave up of d) and (button returned of d is "允许")\nend run';
async function makeFinderApp(folder) {
  let directory;
  try { directory = await mkdtemp(join(resolve(folder), '拾景投送-')); }
  catch { fail('请选择一个现有并且可写的目录，用于保存 Finder 投送应用。'); }
  const bundle = join(directory, '投送这一张.app');
  const runner = fileURLToPath(new URL('./send-selected-photo.command', import.meta.url)).replaceAll('\\', '\\\\').replaceAll('"', '\\"');
  const script = [
    'on open itemsToSend', 'if (count of itemsToSend) is not 1 then', 'display alert "请只拖入一张照片。"', 'return',
    'end if', 'my sendOne(item 1 of itemsToSend)', 'end open',
    'on run', 'my sendOne(choose file of type {"public.image"} with prompt "选择刚收到的一张照片")', 'end run',
    'on sendOne(theFile)', 'try', 'with timeout of 240 seconds',
    'set output to do shell script (quoted form of "' + runner + '" & " --finder -- " & quoted form of (POSIX path of theFile))',
    'end timeout', 'display alert (last paragraph of output) as informational',
    'on error errText number errNumber', 'if errNumber is not -128 then display alert "未完成投送" message errText', 'end try', 'end sendOne',
  ].join('\n');
  try { await run('/usr/bin/osacompile', ['-l', 'AppleScript', '-o', bundle, '-e', script]); }
  catch { await rmdir(directory).catch(() => {}); fail('Mac 无法生成 Finder 投送应用。仍可双击 send-selected-photo.command 选择照片。'); }
  console.log(bundle);
}

async function confirmOnMac(peer, name, signal) {
  try { return (await run('/usr/bin/osascript', ['-e', askPeer, '--', peer, name], { signal, timeout: 34000 })).stdout.trim() === 'true'; }
  catch { return false; }
}

export async function sendSelectedPhoto(file, { address, register = advertiseWebPhone, confirm = confirmOnMac,
  notify = console.log, signal, timeoutMs = 180000, pollMs = 500 } = {}) {
  if (!isIP(address) || !localAddress(address)) fail('需要本机可用的局域网地址。');
  const until = AbortSignal.timeout(timeoutMs);
  signal = signal ? AbortSignal.any([signal, until]) : until;
  const photo = await prepareSelectedPhoto(file, signal);
  const alias = 'Mac 选图 ' + randomBytes(3).toString('hex').toUpperCase();
  const server = createPortalServer({ maxSessions: 1, nearby: { leaseMs: 60000, singlePhoto: true,
    register: (link, _name, port, status) => register(link, alias, port, status) } });
  // Only this Mac can reach the private owner API. The separate advertised pull listener
  // retains the production subnet, invitation, photo grant and receipt checks.
  server.prependListener('connection', socket => { if (socket.remoteAddress !== address) socket.destroy(); });
  let origin, owner;
  try {
    server.listen(0, address);
    await once(server, 'listening', { signal });
    origin = 'http://' + (isIP(address) === 6 ? '[' + address + ']' : address) + ':' + server.address().port;
    const opened = await ownerRequest(origin, '', '', { signal });
    owner = opened.owner;
    let delivered = false;
    notify('在头显点「连接手机」，选择「' + alias + '」，随后在 Mac 上确认。');
    for (;;) {
      const state = await ownerRequest(origin, 'poll', owner, { signal });
      if (state.discovery === 'unavailable') fail('Mac 的 Bonjour 发布失败。请检查本地网络权限及同一 Wi-Fi 后重试。');
      if (state.photo === 'received' && delivered) return 'received';
      if (delivered && !state.connected) fail('头显在确认收到前断开。');
      if (state.invitation && !delivered) {
        const invite = state.invitation;
        const allow = await confirm(invite.name, basename(file), signal);
        const body = Buffer.from(JSON.stringify({ id: invite.id, allow }));
        const next = await ownerRequest(origin, 'answer', owner, { body, signal, headers: { 'Content-Type': 'application/json' } });
        if (!allow) return 'declined';
        await ownerRequest(origin, 'photo', owner, { signal, body: photo.bytes,
          headers: { 'Content-Type': photo.mime, 'X-Photo-Grant': next.connectionId } });
        delivered = true;
        notify('照片已就绪，正在等待头显接收回执。');
      }
      await delay(pollMs, undefined, { signal });
    }
  } finally {
    if (origin && owner) await ownerRequest(origin, 'close', owner).catch(() => {});
    server.closeAllConnections();
    if (server.listening) await new Promise(done => server.close(done));
    else server.close();
  }
}

async function main() {
  const { values, positionals } = parseArgs({ allowPositionals: true, options: {
    interface: { type: 'string' }, help: { type: 'boolean' }, finder: { type: 'boolean' }, 'make-finder-app': { type: 'string' },
  } });
  if (values.help) { console.log(help); return; }
  if (values['make-finder-app']) {
    if (positionals.length) fail(help);
    return makeFinderApp(values['make-finder-app']);
  }
  if (positionals.length > 1) fail('一次只能投送一张照片。');
  const controller = new AbortController();
  const stop = () => controller.abort();
  process.once('SIGINT', stop); process.once('SIGTERM', stop);
  try {
    let path = positionals[0];
    if (!path) {
      try { path = (await run('/usr/bin/osascript', ['-e', askFile], { signal: controller.signal })).stdout.replace(/\n$/, ''); }
      catch { return; }
    }
    const notify = message => {
      console.log(message);
      if (values.finder) run('/usr/bin/osascript', ['-e', 'on run a\ndisplay notification (item 1 of a) with title "拾景 · 单张照片"\nend run', '--', message],
        { timeout: 2000 }).catch(() => {});
    };
    const status = await sendSelectedPhoto(resolve(path), { address: await lanAddress(values.interface), signal: controller.signal, notify });
    console.log(status === 'received' ? '头显已确认收到这张照片。' : '已拒绝这次投送。原文件保留在 Mac。');
  } catch (error) {
    const message = error.name === 'AbortError' || error.name === 'TimeoutError' ? '已取消或等待头显超时。'
      : error.code === 'ENOENT' ? '找不到所选照片。' : error.message;
    fail(message + ' 原文件仍在 Mac。可重新运行并选择它。');
  } finally { process.off('SIGINT', stop); process.off('SIGTERM', stop); }
}

if (process.argv[1] && import.meta.url === pathToFileURL(resolve(process.argv[1])).href) main().catch(error => {
  console.error(error.message);
  process.exitCode = 1;
});
