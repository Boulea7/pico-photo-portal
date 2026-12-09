// Start the app, then run:
// node tests/e2e/rehearse.mjs --origin http://127.0.0.1:8787 --output /absolute/qa
// Requires the macOS pico-ego-qa launcher, ego-browser, uv and ffmpeg.
import assert from 'node:assert/strict';
import { spawn } from 'node:child_process';
import { createHash } from 'node:crypto';
import { access, mkdir, mkdtemp, readFile, writeFile } from 'node:fs/promises';
import { homedir, tmpdir } from 'node:os';
import { dirname, join, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import { parseArgs } from 'node:util';
import { sleep } from './browser.mjs';

const { values } = parseArgs({ options: {
  origin: { type: 'string', default: 'http://127.0.0.1:8787' },
  output: { type: 'string' }, 'desktop-service': { type: 'string' },
  'phone-service': { type: 'string' }, 'keep-spaces': { type: 'boolean' },
} });
const base = new URL(values.origin);
if (!['127.0.0.1', 'localhost', '[::1]'].includes(base.hostname)) throw new Error('Use the local test relay.');
const here = dirname(fileURLToPath(import.meta.url));
const repository = resolve(here, '../..');
const output = values.output ? resolve(values.output) : await mkdtemp(join(tmpdir(), 'photo-portal-'));
const privateRoot = join(output, 'private');
const share = join(output, 'share');
process.umask(0o077);
await Promise.all([mkdir(privateRoot, { recursive: true }), mkdir(share, { recursive: true })]);
const run = await mkdtemp(join(privateRoot, 'run-'));
const prefix = String(process.pid);
const launcher = join(homedir(), '.codex/skills/pico-ego-qa/scripts/launch');
const roles = {}, launched = [];
const runtime = new URL('./browser.mjs', import.meta.url).href;
let recording = false;

function processResult(binary, argv, input = '', timeout = 180000) {
  return new Promise((accept, reject) => {
    const child = spawn(binary, argv, { stdio: ['pipe', 'pipe', 'pipe'] });
    let out = '', error = '';
    const timer = setTimeout(() => child.kill('SIGTERM'), timeout);
    child.stdout.on('data', data => { out += data; });
    child.stderr.on('data', data => { error += data; });
    child.on('error', reject);
    child.on('close', code => {
      clearTimeout(timer);
      if (code) return reject(new Error((error || out).split('\n').filter(Boolean).slice(-8).join('\n')));
      accept(out + '\n' + error);
    });
    child.stdin.on('error', () => {});
    child.stdin.end(input);
  });
}

async function ego(role, action, args = null) {
  const { service, name } = roles[role];
  const source = [
    'const H = await import(' + JSON.stringify(runtime) + ');',
    'const task = await taskSpace(' + JSON.stringify(name) + ');',
    "const page = task.page('p1');",
    recording ? '' : 'await H.viewport(page,' + String(role === 'phone') + ');',
    'const result = await (' + action.toString() + ')(page,' + JSON.stringify(args) + ',H,task);',
    "console.log('QA_RESULT=' + JSON.stringify(result ?? null));",
  ].join('\n');
  const out = await processResult('ego-browser', ['--ego-server-name=' + service, 'nodejs'], source);
  const result = out.split('\n').find(line => line.startsWith('QA_RESULT='));
  if (!result) throw new Error('Browser returned no rehearsal result.');
  return JSON.parse(result.slice('QA_RESULT='.length));
}

async function startRole(role) {
  const supplied = values[role + '-service'];
  const worker = 'portal-' + role + '-' + prefix;
  roles[role] = { service: supplied || 'pico-qa-headless-' + worker,
    name: role === 'phone' ? 'Photo Portal phone rehearsal' : 'Photo Portal desktop and mobile rehearsal' };
  if (!supplied) {
    const child = spawn(launcher, ['--worker', worker], { stdio: 'ignore' });
    launched.push(child);
    child.on('error', () => {});
  }
  let last;
  for (let i = 0; i < 20; i++) {
    try { await ego(role, async page => page.evaluate(() => true)); return; } catch (error) { last = error; await sleep(200); }
  }
  throw last;
}

const desk = (f, a) => ego('desktop', f, a);
const phone = (f, a) => ego('phone', f, a);
const marks = {}, result = {};
const mark = name => { marks[name] = Date.now() / 1000; };
const captureTasks = [];
const folders = ['desktop', 'phone'].map(role => join(run, role));
const png = (role, name) => ego(role, (p, path, h) => h.screenshot(p, path), join(run, name + '.png'));
async function sourceRevision() {
  const files = ['web/index.html', 'web/viewer/main.js', 'web/viewer/scene.js', 'web/viewer/viewer.css',
    'web/gl/gaussian.js', 'web/gl/webgl.js', 'web/gl/scene.js', 'web/gl/camera.js', 'web/gl/canvas.js',
    'web/phone/app.js', 'web/phone/gestures.js', 'web/phone/phone.css', 'assets/audio/scene-audio.js',
    'assets/scenes/waterfall/scene.json', 'assets/scenes/snow/scene.json', 'assets/room.webp'];
  return Object.fromEntries(await Promise.all(files.map(async name => [name,
    createHash('sha256').update(await readFile(join(repository, name))).digest('hex')])));
}
async function waitFile(file) {
  for (let i = 0; i < 100; i++) {
    if (await access(file).then(() => true, () => false)) return;
    await sleep(100);
  }
  throw new Error('Recorder failed to start.');
}

async function stopRecording() {
  if (!captureTasks.length) return;
  await Promise.all(folders.map(dir => writeFile(join(dir, 'stop'), '')));
  const movies = await Promise.all(captureTasks);
  result.recording = { desktop: movies[0], phone: movies[1] };
  recording = false;
  captureTasks.length = 0;
}

try {
  result.sourceRevision = await sourceRevision();
  const catalog = JSON.parse(await readFile(join(repository, 'assets/catalog.json'), 'utf8')).photos;
  const primary = catalog.find(p => p.id === 'waterfall');
  const next = catalog.find(p => p.id === 'snow');
  await Promise.all([startRole('desktop'), startRole('phone')]);
  const code = await desk((p, url, h) => h.privatePairCode(p, url), base.origin + '/');
  await phone((p, args, h) => h.joinPhone(p, args), { url: base.origin + '/phone/', code });
  await phone((p, path, h) => h.selectFile(p, path), join(repository, 'assets/autumn.jpg'));
  await desk((p, t, h) => h.waitForStage(p, t), '传入的照片');
  const [a, b] = await Promise.all([
    phone((p, s, h) => h.imageSignature(p, s), '#photo'),
    desk((p, s, h) => h.imageSignature(p, s), '#poster'),
  ]);
  result.file = await desk((p, _, h) => h.collectGenerated(p));
  result.file.pairedImageMeanError = a.reduce((sum, v, i) => sum + Math.abs(v - b[i]), 0) / a.length;
  assert(result.file.pairedImageMeanError < 3, 'Mobile and desktop decoded different file pixels.');
  assert.notEqual(result.file.sha256, catalog.find(p => p.id === 'autumn').sha256);
  console.log('The real file chooser and cross-browser pixel match passed. Reconstruction:', result.file.status);
  await Promise.all([png('phone', 'file-phone'), png('desktop', 'file-desktop')]);
  for (const [i, role] of ['desktop', 'phone'].entries()) {
    const movie = ego(role, (p, opts, h) => h.capture(p, opts), { directory: folders[i], scene: role === 'desktop' });
    movie.catch(() => {});
    captureTasks.push(movie);
  }
  await Promise.all(folders.map(dir => waitFile(join(dir, 'active'))));
  recording = true;
  result.audioStartedAt = await desk((p, _, h) => h.startAudio(p));
  mark('start');
  await sleep(600);
  await phone((p, title, h) => h.selectSample(p, title), primary.title);
  await desk((p, title, h) => h.waitForStage(p, title), primary.title);
  await desk(async p => p.waitForSelector('#studio[data-render=gaussian]', { timeout: 65000 }));
  result.primary = await desk((p, _, h) => h.state(p));
  assert.equal(result.primary.sha256, primary.sha256);
  assert.equal(result.primary.source, 'sample');
  result.gpu = await desk(async p => p.evaluate(() => {
    const gl = document.querySelector('#scene').getContext('webgl2');
    if (!gl) throw new Error('Viewer did not obtain a WebGL2 context.');
    const info = gl.getExtension('WEBGL_debug_renderer_info');
    return { version: gl.getParameter(gl.VERSION), renderer: info && gl.getParameter(info.UNMASKED_RENDERER_WEBGL) };
  }));
  mark('staged');
  await png('desktop', 'staged');
  await png('phone', 'staged-phone');
  const positions = desk(async (p, folder, h) => {
    const fs = await import('node:fs/promises');
    const path = await import('node:path');
    const { x, y } = await h.center(p, '#grab');
    await p.mouse.move(x, y);
    await p.mouse.down();
    for (let i = 1; i <= 12; i++) {
      await p.mouse.move(x + 7 * i, y - 3 * i);
      await h.sleep(45);
    }
    await p.waitForSelector('#studio[data-phase=lifted]');
    await fs.writeFile(path.join(folder, 'lifted.signal'), '');
    for (let i = 0; i < 100; i++) {
      if (await fs.access(path.join(folder, 'release.signal')).then(() => true, () => false)) break;
      await h.sleep(50);
    }
    await p.mouse.up();
    await p.waitForSelector('#studio[data-phase=placed]');
    return Date.now() / 1000;
  }, run);
  positions.catch(() => {});
  await waitFile(join(run, 'lifted.signal'));
  mark('lifted');
  await phone(async p => p.waitForFunction(() => document.querySelector('#send').textContent === '收回照片'));
  await sleep(450);
  await png('desktop', 'lifted');
  await writeFile(join(run, 'release.signal'), '');
  marks.released = await positions;
  await phone(async p => p.waitForFunction(() => document.querySelector('#send').textContent === '再次拿取'));
  await sleep(1750);
  await desk(async (p, _, h) => {
    await p.mouse.move(640, 360);
    if (!await p.evaluate(() => document.querySelector('#studio').classList.contains('is-focused'))) await p.keyboard.press('f');
    await h.sleep(520);
  });
  mark('front');
  await png('desktop', 'front');
  result.projection = await desk(async p => p.evaluate(() => {
    const box = document.querySelector('#scene').getBoundingClientRect();
    return { x: box.x, y: box.y, width: box.width, height: box.height };
  }));
  await desk(async (p, _, h) => {
    for (let i = 1; i <= 22; i++) {
      await p.mouse.move(640 + i * 24, 360);
      await h.sleep(30);
    }
    await h.sleep(520);
  });
  mark('side');
  await png('desktop', 'side');
  await sleep(1900);
  await desk(async p => {
    if (await p.evaluate(() => document.querySelector('#studio').classList.contains('is-focused'))) await p.keyboard.press('Escape');
  });
  mark('replay');
  await desk(async p => {
    await p.click('#demo');
    await p.waitForSelector('#studio[data-phase=lifted]');
    await p.waitForSelector('#studio[data-phase=placed]');
  });
  mark('replayRelease');
  await sleep(5850);
  mark('replayOrbitEnd');
  await phone((p, title, h) => h.selectSample(p, title), next.title);
  await desk((p, title, h) => h.waitForStage(p, title), next.title);
  await desk(async p => p.waitForSelector('#studio[data-render=gaussian]', { timeout: 35000 }));
  mark('next');
  await phone((p, _, h) => h.touchDrag(p));
  await desk(async p => p.waitForSelector('#studio[data-phase=placed]', { timeout: 10000 }));
  mark('touchRelease');
  await sleep(1900);
  await png('desktop', 'next-side');
  result.next = await desk((p, _, h) => h.state(p));
  assert.equal(result.next.sha256, next.sha256);
  mark('end');
  result.audioCapture = await desk((p, file, h) => h.stopAudio(p, file), join(run, 'page-mix.wav'));
  await stopRecording();
  await writeFile(join(run, 'result.json'), JSON.stringify({ result, marks }, null, 2));
  assert.deepEqual(await sourceRevision(), result.sourceRevision, 'Browser sources changed during this take.');
  await processResult('uv', ['run', '--script', join(here, 'pixels.py'), run, share, repository], '', 180000);
  if (result.file.status !== 'ready' || result.file.source !== 'generated') {
    throw new Error('The normalized file reached the viewer, but runtime reconstruction did not complete.');
  }
  console.log('Desktop, phone, replay, next image, depth reveal, parallax and recording passed.\n' + run);
} finally {
  if (captureTasks.length) await stopRecording().catch(() => {});
  if (!values['keep-spaces']) {
    await Promise.allSettled(Object.keys(roles).map(role => ego(role, async (p, _, h, task) => task.finish({ keep: [] }))));
  }
  for (const child of launched) child.kill('SIGTERM');
}
