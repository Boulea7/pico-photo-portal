import { prepare } from '../phone/photos.js';

const el = id => document.getElementById(id);
let owner = '', state, selected, sent, viewed, wanted = true;
let lifetime = 0, pickVersion = 0, timer, transfer, opening = false, uploading = false, deciding = false, notice = '';

async function post(op, key, options = {}) {
  const response = await fetch('/api/nearby' + (op ? '/' + op : ''), { method: 'POST', mode: 'same-origin',
    credentials: 'omit', redirect: 'error', cache: 'no-store', referrerPolicy: 'same-origin', ...options, headers: {
      'X-Photo-Portal': 'nearby', ...(key ? { Authorization: 'Bearer ' + key } : {}), ...options.headers,
    } });
  if (!response.ok) {
    const result = await response.json().catch(() => ({}));
    throw Object.assign(new Error('relay'), { status: response.status, code: result.error });
  }
  return response.status === 204 ? null : response.json();
}

function render() {
  const connected = state?.connected, invitation = state?.invitation;
  el('toggle').textContent = wanted ? '停止共享' : '开启共享';
  el('connection').textContent = !wanted ? '已停止附近共享' : connected ? '已连接头显' :
    state?.discovery === 'ready' ? '在头显点「连接手机」，然后选择' : state?.discovery === 'unavailable' ?
    '附近发现暂不可用，可用下方配对码入口。' : '正在连接中继并发布本机…';
  el('device').textContent = connected || (state?.discovery === 'ready' ? state.name : '');
  el('invitation').hidden = !invitation;
  el('caller').textContent = invitation?.name || '';
  el('allow').textContent = selected ? '允许并发送这张照片' : '允许连接';
  el('allow').disabled = el('deny').disabled = deciding;
  el('pick').disabled = !wanted || uploading;
  el('preview').hidden = !selected;
  el('pick-label').textContent = connected ? (selected ? '换一张并发送' : '选择并发送照片') : selected ? '换一张照片' : '＋ 选择一张照片';
  el('pick').setAttribute('aria-label', el('pick-label').textContent);
  el('view').hidden = !selected || !connected;
  el('send').hidden = !connected || !selected || selected === sent;
  el('send').disabled = uploading;
  el('status').textContent = notice || (!wanted ? '重新开启共享会生成新的附近手机名称。' : uploading ? '正在发送…' :
    selected && selected !== sent ? (connected ? '已选好照片，点击发送。' : '照片已保留。请在头显选择上方名称，再回手机允许发送。') :
    state?.photo === 'received' ? '头显已接收。打开原图，按头显提示捏合编号角标。' : state?.photo === 'selected' ? '已发送，正在等待头显确认接收。' :
    connected ? '选中的照片将发送给已连接的头显。' : '请在头显选择上方的手机名称，再回到这里允许连接。');
  if (state?.discovery === 'unavailable') el('advanced').open = true;
  if (selected && sent === selected && viewed !== sent && connected && state?.photo === 'received') showOriginal();
}

function showOriginal() {
  if (!selected || !state?.connected) return;
  viewed = selected;
  el('full-photo').src = selected.url;
  if (!el('original').open) el('original').showModal();
}

el('view').onclick = showOriginal;
el('back').onclick = () => el('original').close();
el('replace').onclick = () => { el('original').close(); el('pick').click(); };

function update(next, key) {
  if (key !== owner || (state && state.version > next.version)) return;
  if (state?.connected && !next.connected) {
    sent = null; if (el('original').open) el('original').close();
    notice = '头显已断开，请在头显上重新选择这台手机。';
  }
  state = next;
  render();
}

function forget() {
  pickVersion++;
  if (selected) URL.revokeObjectURL(selected.url);
  selected = sent = viewed = null;
  if (el('original').open) el('original').close();
  el('full-photo').removeAttribute('src');
  el('preview').removeAttribute('src');
  el('file').value = '';
}

function stop(keepSelection = false) {
  const key = owner;
  lifetime++;
  clearTimeout(timer);
  transfer?.abort(); transfer = null;
  owner = ''; state = null; opening = uploading = deciding = false;
  if (keepSelection) {
    sent = viewed = null;
    if (el('original').open) el('original').close();
  } else forget();
  notice = ''; render();
  if (key) post('close', key, { keepalive: true }).catch(() => {});
}

async function poll(key) {
  if (key !== owner || document.hidden) return;
  try { update(await post('poll', key), key); }
  catch (error) {
    if (key !== owner) return;
    stop(true);
    notice = '中继连接中断，照片已保留。正在重新连接…'; render();
    if (wanted) timer = setTimeout(start, 1000);
    return;
  }
  if (key === owner && !document.hidden) timer = setTimeout(() => poll(key), 800);
}

async function start() {
  if (!wanted || document.hidden || navigator.onLine === false || owner || opening) return;
  const run = lifetime;
  opening = true; notice = ''; render();
  try {
    const { owner: key, ...next } = await post('', '');
    if (run !== lifetime || document.hidden) { await post('close', key, { keepalive: true }); return; }
    owner = key; update(next, key); poll(key);
  } catch (error) {
    if (run !== lifetime) return;
    const reason = { invalid_origin: '浏览器来源校验未通过', same_origin_required: '浏览器来源校验未通过',
      same_lan_required: '中继未找到手机连接使用的网卡', lan_only: '中继无法识别当前局域网连接',
      too_many_attempts: '连接尝试较多', nearby_full: '中继正在为其他手机服务' }[error.code];
    notice = reason ? reason + '，正在重试。' : '中继暂未响应，正在重试。'; render();
    timer = setTimeout(start, 3500);
  } finally { if (run === lifetime) opening = false; }
}

el('toggle').onclick = () => { wanted = !wanted; if (wanted) start(); else stop(); };
for (const [id, allow] of [['allow', true], ['deny', false]]) {
  el(id).onclick = async () => {
    const key = owner, pending = state?.invitation, chosen = selected;
    if (!pending || deciding || document.hidden) return;
    deciding = true; render();
    try {
      notice = '';
      const next = await post('answer', key, { headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ id: pending.id, allow }) });
      update(next, key);
      if (allow && chosen && chosen === selected && key === owner) await sendPhoto(chosen, next.connectionId);
    } catch { if (key === owner) notice = '邀请已结束，请在头显重新选择。'; }
    finally { if (key === owner) { deciding = false; render(); } }
  };
}

el('pick').onclick = () => el('file').click();
el('file').onchange = async () => {
  const file = el('file').files[0];
  el('file').value = '';
  if (!file || !wanted) return;
  const version = ++pickVersion, url = URL.createObjectURL(file), connection = state?.connectionId;
  notice = '正在准备照片…'; render();
  try {
    const next = await prepare({ kind: 'personal', file, url });
    if (version !== pickVersion) { URL.revokeObjectURL(next.url); return; }
    if (selected) URL.revokeObjectURL(selected.url);
    sent = viewed = null;
    selected = next; el('preview').src = next.url; notice = '';
    if (connection && state?.connectionId === connection) await sendPhoto(next, connection);
  } catch (error) { if (version === pickVersion) notice = error.message; }
  finally { URL.revokeObjectURL(url); render(); }
};

async function sendPhoto(photo, connection) {
  const key = owner;
  if (!key || document.hidden || !connection || state?.connectionId !== connection || !photo || uploading || photo === sent) return;
  uploading = true; notice = ''; render();
  const controller = new AbortController();
  transfer = controller;
  try {
    const next = await post('photo', key, { headers: { 'Content-Type': photo.blob.type, 'X-Photo-Grant': connection },
      body: photo.blob, signal: controller.signal });
    if (key === owner && photo === selected) { sent = photo; update(next, key); }
  } catch { if (key === owner) notice = '照片未送达。请确认头显连接后重试。'; }
  finally { if (transfer === controller) transfer = null; if (key === owner) { uploading = false; render(); } }
}
el('send').onclick = () => sendPhoto(selected, state?.connectionId);

document.addEventListener('visibilitychange', () => {
  // A hidden tab withdraws its grant and network image. Only the user's chosen
  // local preview survives. A returning tab needs a new invitation and consent.
  if (document.hidden) stop(true);
  else start();
});
window.addEventListener('pagehide', event => stop(event.persisted));
window.addEventListener('pageshow', start);
window.addEventListener('offline', () => { stop(true); notice = '网络连接中断，照片已保留。'; render(); });
window.addEventListener('online', start);
start();
