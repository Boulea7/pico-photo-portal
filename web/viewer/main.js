import { encode } from './vendor/uqr.js';
import { ViewerSession, sleep } from './session.js';
import { SpatialScene } from './scene.js';
import { staticFile, publicPhoto, publicScene, keepPublicScene, releasePublicAssets } from './public-assets.js';

const $ = id => document.getElementById(id);
const empty = () => ({ phase: 'empty', photo: null, x: .5, y: .5, progress: 0, reconstruction: { status: 'idle' } });
const unit = value => Math.max(0, Math.min(1, value));
const maxBytes = 12 * 1024 * 1024;
const titleKey = 'photo-portal.viewer.current-title.v1';
const studio = $('studio');
let current = empty();
let catalog = [];
let local = null;
let remote = empty();
let displayed = '';
let lastRequest = '';
let generationProblem = '';
let uploadBusy = false;
let uploadLabel = '';
let uploadProblem = '';
let attemptedUpload = null;
let retryAction;
let demoRun = null;
let tourKey = '';
let drag = null;
let touchOrbit = null;
let noticeTimer;
let audio;
let soundScene;
let known;
try { known = JSON.parse(sessionStorage.getItem(titleKey)); } catch { known = null; }
let sessionNotice = '';
let focusTimer;
let usedKeyboard = false;
let focusTap;
let lastSurface = 'none';
let generationRetry;
let busyRetries = 0;

const scene = new SpatialScene({
  element: $('spatial-object'), canvas: $('scene'), poster: $('poster'), grab: $('grab'),
  onChange: () => render(),
});
const session = new ViewerSession({
  onConnection() {
    render();
    if ($('pair-panel').open) updatePair();
    if (session.connection === 'online' && !local && current.reconstruction.status === 'idle') {
      lastRequest = '';
      ensureReconstruction();
    }
  },
  onState(state, events, id) {
    remote = state;
    // A reconnect to an untouched empty session leaves an explicitly chosen local preview visible.
    if (local && !state.photo && !events.some(event => event.type === 'reset')) return;
    if (local?.sessionId === id && session.seq <= local.seq) return;
    local = null;
    apply(state, id);
  },
  onExpired() {
    remote = empty();
    if (!local) apply(remote, '');
    sessionNotice = '原配对已到期，请让手机重新扫码。';
    notify(sessionNotice);
  },
});

function notify(message) {
  const notice = $('notice');
  notice.textContent = message;
  notice.hidden = false;
  clearTimeout(noticeTimer);
  noticeTimer = setTimeout(() => { notice.hidden = true; }, 3500);
}

function describeError(error) {
  switch (error.status) {
    case 400: case 415: case 422: return '照片格式无法读取，请选择 JPEG、PNG 或 WebP。';
    case 403: case 404: return '原配对已到期，请重新连接。';
    case 409: return '另一端已更新这张照片。';
    case 413: return '照片超过 12 MB，请选择较小的照片。';
    case 429: case 503: return '电脑正忙，请稍后重试。';
    default: return '暂时无法连接电脑，请检查局域网后重试。';
  }
}

function selectedSample() {
  if (!current.photo) return null;
  const hash = current.photo.sha256 || scene.metadata?.sourceSha256;
  return local?.sample || catalog.find(item => item.sha256 === hash || item.id === current.reconstruction?.sampleId)
    || (known?.id === current.photo.id ? known.sample : null);
}

function render() {
  const photo = current.photo;
  const status = current.reconstruction?.status;
  const sample = selectedSample();
  const newGaussian = scene.kind === 'gaussian' && lastSurface !== scene.kind;
  lastSurface = scene.kind;
  studio.dataset.phase = current.phase;
  studio.dataset.render = scene.kind;
  studio.dataset.connection = session.connection;
  $('mode-name').textContent = local ? '离线预演' : session.connection === 'offline' ? '连接中断' : '桌面预演';
  $('album-stack').hidden = !!photo || !catalog.length;
  $('demo').disabled = !demoRun && (uploadBusy || (!photo && !catalog.length) || !!drag || (!!photo && !local && session.connection !== 'online'));
  $('demo-text').textContent = demoRun ? '停止重演' : current.phase === 'lifted' ? '放回照片' : photo ? '重演照片' : '重演样片';
  $('focus-view').hidden = current.phase !== 'placed';
  $('reset').hidden = !photo;
  $('reset').disabled = uploadBusy || (!local && session.connection !== 'online');
  $('upload').disabled = uploadBusy;
  $('scene-title').textContent = sample?.title || (photo && (local?.title || (known?.id === photo.id && known.title) || '传入的照片')) || '选择照片';
  const instructions = {
    empty: '打开相册，或配对手机传入照片。',
    staged: '按住照片拖开，松手后放入空间。',
    lifted: '拖到房间里，再松手。',
    placed: '移动视角可看景深，滚动或双指缩放可近看。',
  };
  let hint = instructions[current.phase];
  let media = '';
  let retryLabel = '';
  retryAction = null;
  if (photo) {
    if (scene.kind === 'gaussian') media = local ? '本地高斯场景' : '高斯场景';
    else if (scene.sceneError) {
      media = scene.sceneError + ' · 正在显示原图';
      retryLabel = '重新载入场景';
      retryAction = () => ensureReconstruction(true);
    } else if (scene.imageError && scene.kind === 'none') {
      media = scene.imageError;
      retryLabel = '重新载入原图';
      retryAction = () => { displayed = ''; apply(current, local ? 'local' : session.details?.id); };
    } else if (generationProblem || status === 'failed') {
      const reasons = {
        engine_unavailable: '电脑未就绪，暂时无法重建',
        memory_full: '电脑内存不足，未完成重建',
        generation_timeout: '空间重建超时',
        invalid_scene: '生成的空间场景未能通过校验',
        scene_too_large: '生成的空间场景超过容量限制',
      };
      media = generationProblem || (reasons[current.reconstruction?.error] || '空间重建失败') + ' · 正在显示原图';
      retryLabel = '重试空间重建';
      retryAction = () => ensureReconstruction(true);
    } else if (status === 'processing') media = '原图预览 · 电脑正在生成高斯场景';
    else if (scene.sceneLoading) media = '正在载入高斯场景';
    else if (status === 'unavailable') media = '原图预览 · 空间重建需要连接电脑';
    else if (scene.kind === 'fallback') media = '原图预览';
    else if (scene.kind === 'none') media = '正在载入原图';
    else media = '原图预览';
    if (current.phase === 'placed' && scene.kind !== 'gaussian') hint = '松手位置已记录，当前显示照片预览。';
  }
  if (!local && session.connection === 'offline') {
    hint = photo ? '连接中断，正在重新连接这场预演。' : '电脑暂时离线，可打开相册在本机预演。';
    if (photo && scene.objectUrl) {
      retryLabel = '用这张照片离线预演';
      retryAction = continueOffline;
    }
  }
  if (uploadBusy) media = uploadLabel;
  if (uploadProblem) {
    media = uploadProblem;
    retryLabel = '重新上传';
    retryAction = attemptedUpload && (() => stage(attemptedUpload));
  }
  if ($('instruction').textContent !== hint) $('instruction').textContent = hint;
  $('media-text').textContent = media;
  $('media-state').hidden = !media;
  $('retry').hidden = !retryAction;
  $('retry').textContent = retryLabel;
  const nextSound = current.phase === 'placed' ? sample?.id || null : null;
  if (audio && nextSound !== soundScene) {
    soundScene = nextSound;
    audio.setScene(nextSound);
  }
  if (newGaussian && current.phase === 'placed') scheduleFocus();
  if (tourKey && tourKey === displayed && current.phase === 'placed' && scene.kind === 'gaussian') {
    tourKey = '';
    scene.startTour();
  }
}

function apply(state, origin) {
  const previous = current;
  current = state;
  const key = state.photo ? origin + '/' + state.photo.id : '';
  const changedPhoto = key !== displayed;
  if (changedPhoto) {
    displayed = key;
    if (known && (known.id !== state.photo?.id || known.sessionId !== origin)) {
      known = null;
      try { sessionStorage.removeItem(titleKey); } catch { /* Storage is optional. */ }
    }
    tourKey = '';
    clearTimeout(generationRetry);
    busyRetries = 0;
    lastRequest = generationProblem = uploadProblem = '';
    if (!uploadBusy) attemptedUpload = null;
    if (!state.photo) {
      scene.clear();
    } else {
      const id = encodeURIComponent(state.photo.id);
      const blob = local?.blob;
      scene.begin(key, blob ? () => blob : async signal => (await session.get('photo/' + id, signal)).blob());
    }
  }
  scene.update(state, changedPhoto && state.phase !== 'staged');
  if (!local && state.photo && (changedPhoto || previous.phase !== state.phase)) {
    sessionNotice = '';
    if ($('pair-panel').open) $('pair-panel').close();
  }
  if (!changedPhoto && previous.phase !== state.phase) {
    if (state.phase === 'lifted') audio?.cue('grab', (state.x - .5) * 2);
    if (state.phase === 'placed') audio?.cue('release', (state.x - .5) * 2);
  }
  if (state.phase !== 'placed') touchOrbit = null;
  if (previous.phase === 'placed' && state.phase !== 'placed') tourKey = '';
  if (state.phase !== previous.phase || changedPhoto) {
    setFocus(false);
    scheduleFocus();
  }
  ensureReconstruction();
  render();
}

async function readGaussian(signal) {
  const id = encodeURIComponent(current.photo.id);
  if (local?.sample) return publicScene(local.sample);
  const candidate = selectedSample();
  const read = file => session.get('scene/' + id + '/' + file, signal);
  const result = await Promise.all([read('scene.json').then(r => r.json()), read('scene.splat').then(r => r.arrayBuffer())]);
  keepPublicScene(candidate, result);
  return result;
}

function ensureReconstruction(force = false) {
  if (!current.photo) return;
  const { status } = current.reconstruction || {};
  if (status === 'ready' || status === 'cached') {
    if (!scene.sceneError || force) void scene.loadScene(readGaussian);
    return;
  }
  if (local || session.connection !== 'online' || status === 'processing' || (!force && status === 'failed')) return;
  const key = displayed;
  if (!force && lastRequest === key) return;
  lastRequest = key;
  generationProblem = '';
  void session.reconstruct(current.photo.id).catch(error => {
    if (displayed !== key) return;
    generationProblem = error.status === 429 ? '电脑正忙，尚未开始重建' : '空间重建请求失败';
    if (error.status === 429 && busyRetries++ < 5) {
      clearTimeout(generationRetry);
      generationRetry = setTimeout(() => {
        if (displayed === key && current.reconstruction.status === 'idle') ensureReconstruction(true);
      }, Math.min(12000, 1400 * busyRetries));
    }
    render();
  });
}

async function loadCatalog() {
  try {
    const { photos } = await (await staticFile('/assets/catalog.json')).json();
    catalog = photos.filter(photo => photo.id && photo.title && photo.url && /^[a-f0-9]{64}$/.test(photo.sha256) && new URL(photo.url, location.href).origin === location.origin);
    if (!catalog.length) throw new Error('Empty catalog');
    const cards = catalog.map(sample => {
      const button = document.createElement('button');
      button.className = 'sample';
      button.type = 'button';
      const image = document.createElement('img');
      void publicPhoto(sample).then(asset => { image.src = asset.url; }).catch(() => {});
      image.alt = '';
      const title = document.createElement('span');
      title.textContent = sample.title;
      button.append(image, title);
      button.addEventListener('click', () => { $('album-panel').close(); void stage({ sample }); });
      return button;
    });
    $('samples').replaceChildren(...cards);
    const stack = [...document.querySelectorAll('.stack-photos img')].reverse();
    stack.forEach((image, index) => {
      void publicPhoto(catalog[index % catalog.length]).then(asset => { image.src = asset.url; }).catch(() => {});
    });
    $('catalog-status').hidden = true;
    // Keep the opening sample usable if the relay disappears while this page stays open.
    void Promise.allSettled([import('/gl/gaussian.js'), publicScene(catalog[0])]);
  } catch {
    $('catalog-status').textContent = '样片相册暂时无法载入，仍可选择设备照片。';
    $('catalog-status').hidden = false;
  }
  render();
}

async function stage(selection) {
  if (uploadBusy) return false;
  uploadBusy = true;
  uploadLabel = '正在读取照片…';
  uploadProblem = '';
  attemptedUpload = selection;
  render();
  let uploading = false;
  try {
    const { sample } = selection;
    const blob = selection.file || (await publicPhoto(sample)).blob;
    if (!['image/jpeg', 'image/png', 'image/webp'].includes(blob.type)) throw { status: 415 };
    if (!blob.size || blob.size > maxBytes) throw { status: 413 };
    const title = sample?.title || selection.file.name.replace(/\.[^.]+$/, '') || '所选照片';
    if (session.connection === 'connecting') {
      for (let i = 0; i < 15 && session.connection === 'connecting'; i++) await sleep(100);
    }
    if (session.connection === 'online') {
      uploading = true;
      uploadLabel = '正在上传照片…';
      render();
      const result = await session.upload(blob);
      known = { id: result.state.photo?.id, title, sample, sessionId: session.details?.id };
      try { sessionStorage.setItem(titleKey, JSON.stringify({ id: known.id, title, sessionId: known.sessionId })); }
      catch { /* The current photograph still keeps its label until this tab closes. */ }
    } else {
      // Local mode is entered only by picking an actual image while the relay is unavailable.
      const id = 'local-' + Date.now();
      local = { blob, title, sample, sessionId: session.details?.id, seq: session.seq };
      apply({ ...empty(), phase: 'staged', photo: { id }, reconstruction: { status: sample ? 'cached' : 'unavailable' } }, 'local');
      notify('已打开本机离线预演。');
    }
    attemptedUpload = null;
    return true;
  } catch (error) {
    uploadProblem = uploading || error.status ? describeError(error) : '选中的样片未能载入。';
    notify(uploadProblem);
    return false;
  } finally {
    uploadBusy = false;
    render();
  }
}

async function continueOffline() {
  const key = displayed;
  const photo = current.photo;
  if (!photo || !scene.objectUrl) return;
  try {
    const blob = await (await fetch(scene.objectUrl)).blob();
    if (key !== displayed || session.connection === 'online') return;
    const sample = selectedSample();
    local = { blob, title: $('scene-title').textContent, sample, sessionId: session.details?.id, seq: session.seq };
    // Keep the already installed photograph and GPU scene when switching from a disconnected relay.
    displayed = 'local/' + photo.id;
    const status = scene.kind === 'gaussian' ? 'ready' : sample ? 'cached' : 'unavailable';
    const phase = current.phase === 'lifted' ? 'staged' : current.phase;
    const motion = phase === 'staged' ? { x: .5, y: .5, progress: 0 } : {};
    apply({ ...current, ...motion, phase, reconstruction: { status } }, 'local');
    notify('已在本机继续预演。');
  } catch { notify('这张原图暂时无法离线读取。'); }
}

async function action(type, motion = {}, photoId = current.photo?.id) {
  if (!local) return session.action(type, { photoId, ...motion });
  if (!current.photo || current.photo.id !== photoId) throw { status: 409 };
  if (type === 'reset') {
    local = null;
    apply(session.connection === 'online' ? remote : empty(), session.details?.id || '');
    return;
  }
  const phases = { lift: 'lifted', move: 'lifted', drop: 'placed', cancel: 'staged', replay: 'staged' };
  const phase = phases[type];
  const centered = phase === 'staged' ? { x: .5, y: .5, progress: 0 } : motion;
  apply({ ...current, phase, ...centered }, 'local');
}

async function runDemo() {
  if (demoRun) {
    const finished = demoRun;
    demoRun = null;
    if (current.phase === 'lifted' && current.photo?.id === finished.id) {
      await action('cancel').catch(error => notify(describeError(error)));
    }
    render();
    return;
  }
  const run = {};
  demoRun = run;
  render();
  try {
    if (!current.photo && !await stage({ sample: catalog[0] })) return;
    if (demoRun !== run) return;
    run.id = current.photo.id;
    const active = () => demoRun === run && current.photo?.id === run.id;
    if (current.phase === 'placed') await action('replay', {}, run.id);
    // The desktop shortcut publishes the same lift, moves and drop that a paired phone sees.
    await sleep(260);
    if (!active() || current.phase !== 'staged') return;
    await action('lift', { x: .5, y: .5, progress: 0 }, run.id);
    for (let step = 1; step <= 9 && active(); step++) {
      await sleep(105);
      if (!active() || current.phase !== 'lifted') return;
      const t = step / 9;
      await action('move', { x: .5 + .18 * t, y: .5 - .065 * Math.sin(t * Math.PI / 2), progress: t }, run.id);
    }
    if (active() && current.phase === 'lifted') {
      tourKey = displayed;
      await action('drop', { x: .68, y: .435, progress: 1 }, run.id);
    }
  } catch (error) {
    tourKey = '';
    notify(describeError(error));
  } finally {
    if (demoRun === run) demoRun = null;
    render();
  }
}

function paintQR(value) {
  const { size, data } = encode(value, { ecc: 'M', border: 4 });
  const qr = document.createElement('canvas');
  qr.width = qr.height = size * 5;
  const ctx = qr.getContext('2d');
  ctx.fillStyle = '#fff';
  ctx.fillRect(0, 0, qr.width, qr.height);
  ctx.fillStyle = '#171812';
  data.forEach((row, y) => row.forEach((dark, x) => { if (dark) ctx.fillRect(x * 5, y * 5, 5, 5); }));
  $('qr').replaceChildren(qr);
}

let qrSession;
function updatePair() {
  const info = session.details;
  const ready = session.connection === 'online' && info;
  $('pair-content').hidden = !ready;
  $('pair-retry').hidden = !!ready;
  $('pair-return').hidden = !ready || !local;
  if (!ready) {
    $('pair-note').textContent = session.connection === 'connecting' ? '正在建立配对会话…' : '暂时连接不到电脑。电脑与手机需要在同一局域网。';
    return;
  }
  $('pair-note').textContent = sessionNotice || '手机和电脑连接同一局域网，再用相机扫码。';
  if (info.id === qrSession) return;
  const url = new URL(info.phoneUrl);
  if (!['http:', 'https:'].includes(url.protocol)) return;
  qrSession = info.id;
  paintQR(url.href);
  $('pair-code').textContent = info.pairCode || '';
  $('phone-link').href = url.href;
  $('phone-link').textContent = url.host + url.pathname;
}

async function copyPair() {
  const url = session.details?.phoneUrl;
  if (!url || session.connection !== 'online') return;
  try {
    if (!navigator.clipboard?.writeText) throw new Error('Use local clipboard');
    await navigator.clipboard.writeText(url);
  } catch {
    // Clipboard API needs HTTPS; a LAN-only HTTP pairing address still needs to be copyable.
    const field = document.createElement('textarea');
    field.value = url;
    field.setAttribute('readonly', '');
    field.style.cssText = 'position:fixed;left:0;top:0;width:1px;height:1px;opacity:0';
    $('pair-panel').append(field);
    field.select();
    const copied = document.execCommand('copy');
    field.remove();
    $('copy').focus();
    if (!copied) { notify('请长按手机地址并选择复制链接。'); return; }
  }
  $('pair-note').textContent = '已复制完整手机地址。';
}

function openSheet(id) {
  setFocus(false);
  if (id === 'pair-panel') updatePair();
  if (id === 'album-panel' && !catalog.length) void loadCatalog();
  $(id).showModal();
}

function setFocus(hidden) {
  clearTimeout(focusTimer);
  studio.classList.toggle('is-focused', hidden);
  document.querySelector('.mast').inert = hidden;
  document.querySelector('.controls').inert = hidden;
  $('restore-controls').hidden = !hidden;
}

function scheduleFocus() {
  clearTimeout(focusTimer);
  if (current.phase !== 'placed' || usedKeyboard || studio.classList.contains('is-focused') || document.querySelector('dialog[open]')) return;
  focusTimer = setTimeout(() => {
    // Leave errors and recovery actions visible until the user resolves them or hides them explicitly.
    if (scene.kind === 'gaussian' && !scene.sceneError && !uploadProblem && $('retry').hidden &&
        !uploadBusy && !document.querySelector('dialog[open]')) setFocus(true);
  }, 4900);
}

$('focus-view').addEventListener('click', () => setFocus(true));
$('restore-controls').addEventListener('click', () => { setFocus(false); scheduleFocus(); });
studio.addEventListener('pointerdown', event => {
  usedKeyboard = false;
  if (event.target === $('interaction') && studio.classList.contains('is-focused')) focusTap = { x: event.clientX, y: event.clientY, id: event.pointerId };
}, { capture: true });
studio.addEventListener('pointerup', event => {
  if (focusTap?.id === event.pointerId && Math.hypot(event.clientX - focusTap.x, event.clientY - focusTap.y) < 8) {
    setFocus(false);
    scheduleFocus();
  }
  focusTap = null;
});
studio.addEventListener('pointermove', event => {
  if (event.pointerType === 'mouse' && event.clientY > innerHeight - 74 && studio.classList.contains('is-focused')) {
    setFocus(false);
    scheduleFocus();
  }
});

$('album-open').addEventListener('click', () => openSheet('album-panel'));
$('album-stack').addEventListener('click', () => openSheet('album-panel'));
$('pair-open').addEventListener('click', () => openSheet('pair-panel'));
$('pair-retry').addEventListener('click', () => session.start());
$('pair-return').addEventListener('click', () => {
  local = null;
  apply(remote, session.details.id);
  $('pair-panel').close();
});
$('copy').addEventListener('click', () => void copyPair());
$('demo').addEventListener('click', () => {
  if (current.phase === 'lifted' && !demoRun) void action('cancel').catch(error => notify(describeError(error)));
  else void runDemo();
});
$('retry').addEventListener('click', () => { if (retryAction) void retryAction(); });
$('upload').addEventListener('click', () => $('file').click());
$('file').addEventListener('change', event => {
  const [file] = event.target.files;
  event.target.value = '';
  if (file) { $('album-panel').close(); void stage({ file }); }
});
$('reset').addEventListener('click', async () => {
  demoRun = null;
  try { await action('reset'); } catch (error) { notify(describeError(error)); }
  render();
});
for (const dialog of document.querySelectorAll('dialog')) {
  dialog.addEventListener('close', scheduleFocus);
  dialog.querySelector('[data-close]').addEventListener('click', () => dialog.close());
  dialog.addEventListener('click', event => {
    const r = dialog.getBoundingClientRect();
    if (event.target === dialog && (event.clientX < r.left || event.clientX > r.right || event.clientY < r.top || event.clientY > r.bottom)) dialog.close();
  });
}

const interaction = $('interaction');
const touches = new Map();
const distanceBetween = ([a, b]) => Math.hypot(a.x - b.x, a.y - b.y);

function motionAt(job, event) {
  const dx = event.clientX - job.startX;
  const dy = event.clientY - job.startY;
  const length = Math.hypot(dx, dy);
  return { distance: length, x: unit(.5 + dx / innerWidth), y: unit(.5 + dy / innerHeight), progress: unit(length / (Math.min(innerWidth, innerHeight) * .32)) };
}

async function transmitDrag(job) {
  try {
    await action('lift', { x: .5, y: .5, progress: 0 }, job.photoId);
    // Keep the most recent movement while an HTTP write is in flight. Drop always follows the last move.
    while (drag === job && current.photo?.id === job.photoId && current.phase === 'lifted') {
      if (job.finish) {
        const { x, y, progress } = job.latest || { x: .5, y: .5, progress: 0 };
        await action(job.finish, { x, y, progress }, job.photoId);
        break;
      }
      if (job.latest) {
        const { x, y, progress } = job.latest;
        job.latest = null;
        await action('move', { x, y, progress }, job.photoId);
      }
      await sleep(32);
    }
  } catch (error) {
    notify(describeError(error));
  } finally {
    if (drag === job) drag = null;
    render();
  }
}

function beginViewPointer(event) {
  tourKey = '';
  scene.stopTour();
  touches.set(event.pointerId, { x: event.clientX, y: event.clientY });
  const points = [...touches.values()];
  if (points.length === 2) touchOrbit = { separation: distanceBetween(points), distance: scene.targetDistance };
  else if (points.length === 1) touchOrbit = { x: event.clientX, y: event.clientY, yaw: scene.targetYaw, pitch: scene.targetPitch };
  interaction.setPointerCapture(event.pointerId);
}

interaction.addEventListener('pointerdown', event => {
  if (event.button !== 0) return;
  if (current.phase === 'placed') { beginViewPointer(event); return; }
  if (event.target !== $('grab') || drag || demoRun || uploadBusy || (!local && session.connection !== 'online')) return;
  event.preventDefault();
  interaction.setPointerCapture(event.pointerId);
  const job = { pointer: event.pointerId, photoId: current.photo.id, startX: event.clientX, startY: event.clientY };
  drag = job;
  void transmitDrag(job);
});

interaction.addEventListener('pointermove', event => {
  if (drag?.pointer === event.pointerId && !drag.finish) {
    drag.latest = motionAt(drag, event);
    return;
  }
  if (current.phase !== 'placed') return;
  tourKey = '';
  if (touches.has(event.pointerId)) {
    touches.set(event.pointerId, { x: event.clientX, y: event.clientY });
    if (!touchOrbit) return;
    if (touches.size === 2 && touchOrbit.separation) {
      const separation = distanceBetween([...touches.values()]);
      scene.zoom(touchOrbit.distance * touchOrbit.separation / Math.max(8, separation));
    } else if (touches.size === 1) {
      scene.orbit(touchOrbit.yaw + (event.clientX - touchOrbit.x) / innerWidth * .92,
        touchOrbit.pitch + (touchOrbit.y - event.clientY) / innerHeight * .70);
    }
  } else if (!event.buttons && event.pointerType === 'mouse') {
    scene.orbit((event.clientX / innerWidth - .5) * .42, (.5 - event.clientY / innerHeight) * .26);
  }
});

function endPointer(event, cancelled) {
  if (touches.delete(event.pointerId)) {
    const [point] = touches.values();
    touchOrbit = point ? { ...point, yaw: scene.targetYaw, pitch: scene.targetPitch } : null;
  }
  if (drag?.pointer !== event.pointerId || drag.finish) return;
  const motion = motionAt(drag, event);
  const threshold = Math.max(26, Math.min(40, Math.min(innerWidth, innerHeight) * .065));
  drag.latest = motion;
  drag.finish = !cancelled && motion.distance >= threshold ? 'drop' : 'cancel';
}
interaction.addEventListener('pointerup', event => endPointer(event, false));
interaction.addEventListener('pointercancel', event => endPointer(event, true));
interaction.addEventListener('lostpointercapture', event => {
  if (drag?.pointer === event.pointerId && !drag.finish) drag.finish = 'cancel';
});
interaction.addEventListener('wheel', event => {
  if (current.phase !== 'placed') return;
  tourKey = '';
  event.preventDefault();
  scene.zoom(scene.targetDistance * Math.exp(Math.max(-.36, Math.min(.36, event.deltaY * .0017))));
}, { passive: false });
$('grab').addEventListener('click', event => { if (event.detail === 0 && current.phase === 'staged') void runDemo(); });
document.addEventListener('keydown', event => {
  usedKeyboard = true;
  clearTimeout(focusTimer);
  if (document.querySelector('dialog[open]')) return;
  if (current.phase === 'placed' && event.key.toLowerCase() === 'f' && !event.ctrlKey && !event.metaKey && !event.altKey) {
    event.preventDefault();
    setFocus(!studio.classList.contains('is-focused'));
    return;
  }
  if (studio.classList.contains('is-focused') && (event.key === 'Escape' || event.key === 'Tab')) {
    setFocus(false);
    if (event.key === 'Escape') $('album-open').focus();
    return;
  }
  if (event.key === 'Escape') {
    if (drag) drag.finish = 'cancel';
    else if (demoRun) void runDemo();
    else if (current.phase === 'lifted') void action('cancel').catch(error => notify(describeError(error)));
    return;
  }
  if (current.phase !== 'placed' || event.ctrlKey || event.metaKey || event.altKey) return;
  const keys = {
    ArrowLeft: () => scene.orbit(scene.targetYaw - .045, scene.targetPitch),
    ArrowRight: () => scene.orbit(scene.targetYaw + .045, scene.targetPitch),
    ArrowUp: () => scene.orbit(scene.targetYaw, scene.targetPitch + .045),
    ArrowDown: () => scene.orbit(scene.targetYaw, scene.targetPitch - .045),
    '+': () => scene.zoom(scene.targetDistance * .9),
    '=': () => scene.zoom(scene.targetDistance * .9),
    '-': () => scene.zoom(scene.targetDistance / .9),
  };
  if (Object.hasOwn(keys, event.key)) { event.preventDefault(); tourKey = ''; keys[event.key](); }
});
window.addEventListener('blur', () => { if (drag && !drag.finish) drag.finish = 'cancel'; });

void import('/assets/audio/scene-audio.js').then(({ createSceneAudio }) => {
  audio = createSceneAudio();
  const button = $('mute');
  const reflect = () => {
    button.setAttribute('aria-pressed', String(audio.muted));
    button.title = audio.muted ? '开启声音' : '静音';
    button.querySelector('use').setAttribute('href', audio.muted ? '#i-mute' : '#i-sound');
  };
  const unlock = event => { if (event.isTrusted) void audio.unlock(); };
  window.addEventListener('pointerdown', unlock, { capture: true });
  window.addEventListener('keydown', unlock, { capture: true });
  button.addEventListener('click', () => { audio.setMuted(!audio.muted); reflect(); });
  button.hidden = false;
  reflect();
  render();
}).catch(() => {});

window.addEventListener('online', () => { if (session.connection !== 'online') session.start(); });
window.addEventListener('offline', () => session.start());
window.addEventListener('pagehide', event => {
  session.stop();
  if (!event.persisted) { scene.dispose(); audio?.dispose(); releasePublicAssets(); }
});
window.addEventListener('pageshow', event => { if (event.persisted) session.start(); });
render();
session.start();
void loadCatalog();
