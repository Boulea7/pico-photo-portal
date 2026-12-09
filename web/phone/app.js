import { getPair, pairByCode, PhoneRoom, rememberPair } from "./room.js";
import { albumFiles, loadSamples, prepare, releasePrepared, shareableFile } from "./photos.js";
import { liftedCopy, photoGestures } from "./gestures.js";

const $ = id => document.getElementById(id);
const viewer = $("viewer");
const surface = $("photo-surface");
const photo = $("photo");
const album = $("album");
const pairing = $("pair");
const send = $("send");
const copy = liftedCopy($("lift-copy"));
const firstPair = getPair();
const personal = [];
const knownPhotos = new Map();
let samples = [];
let current = null;
let room = null;
let connection = "unpaired";
let changeNumber = 0;
let changing = false;
let publishing = null;
let deferredSelection = null;
let restoring = null;
let seedEmptyRoom = false;
let loadedCatalog = false;
let drag = null;
let zoom = 1;
let lastPhase = "";
let quietTimer = 0;
let noticeTimer = 0;

function controls(show = true) {
  clearTimeout(quietTimer);
  viewer.dataset.quiet = String(!show);
  if (show && current && connection === "online" && !current.needsPublish && !changing) {
    quietTimer = setTimeout(() => {
      if (!album.open && !pairing.open && !drag) viewer.dataset.quiet = "true";
    }, 6500);
  }
}

function message(text) {
  const notice = $("notice");
  notice.textContent = text;
  notice.hidden = false;
  clearTimeout(noticeTimer);
  noticeTimer = setTimeout(() => { notice.hidden = true; }, 4300);
}

function sheetMessage(id, text) {
  $(id).textContent = text;
  $(id).hidden = !text;
}

function describeError(error) {
  if (error.status === 409) return "空间中的照片状态已更新，请再试一次。";
  if (error.status === 413) return "照片超过 12 MiB，请选择较小的照片。";
  if (error.status === 415 || error.status === 422) return "空间无法读取此格式，请重新选择照片。";
  if (error.status === 403 || error.status === 404 || error.status === 410) return "配对已失效，请重新扫描空间端的二维码。";
  if (error.status === 429) return "尝试过于频繁，请稍后再试。";
  return "暂时无法联系空间。请确认手机与头显在同一局域网后重试。";
}

function ui() {
  const paired = !!room && connection === "online";
  const state = room?.state;
  const shared = current && state?.photo && current.remoteId === state.photo.id;
  const phase = shared ? state.phase : "empty";
  const labels = { online: "空间已连接", retry: "正在重连", connecting: "正在连接", unpaired: "连接空间" };
  $("connection-label").textContent = labels[connection];
  $("open-pair").dataset.status = connection;
  viewer.dataset.lifted = String(phase === "lifted" || !!drag);
  $("share").hidden = !current?.share;
  $("blank").hidden = !!current || !loadedCatalog || changing;
  send.hidden = !current || !paired;
  send.disabled = !!(changing || publishing || restoring || drag);
  send.textContent = { empty: "同步当前照片", staged: "投送到空间", lifted: "收回照片", placed: "再次拿取" }[phase];

  let hint;
  if (changing || restoring) hint = "正在打开照片…";
  else if (publishing) hint = "正在同步照片…";
  else if (connection === "retry") hint = "正在重新连接空间…";
  else if (connection === "connecting") hint = "正在连接空间…";
  else if (!paired) hint = "连接空间后，即可从照片中拿取场景";
  else if (zoom > 1.01) hint = "双击还原照片，再从空间中拿取";
  else if (drag) hint = drag.latest?.progress >= 0.88 ? "松手投送" : "向右拖出，拖回可取消";
  else if (phase === "staged") hint = "在头显中捏起照片，或用手指向右拖出";
  else if (phase === "lifted") hint = "照片已拿起";
  else if (phase === "placed") hint = "已投送到空间";
  else hint = current ? "同步当前照片后，即可在空间中拿取" : "从相册选取照片";
  $("hint").textContent = hint;
  if (phase !== lastPhase && shared) {
    $("a11y-state").textContent = { staged: "照片已就绪，可以拿取。", lifted: "照片已拿起。", placed: "已投送到空间。" }[phase] || "";
  }
  lastPhase = phase;
}

function renderGrid(grid, items) {
  const entries = items.map(item => {
    const tile = document.createElement("button");
    tile.type = "button";
    tile.className = "tile";
    tile.setAttribute("aria-label", item.title);
    tile.setAttribute("aria-pressed", String(current?.item === item));
    const thumb = document.createElement("img");
    thumb.alt = "";
    thumb.loading = item.kind === "sample" ? "eager" : "lazy";
    thumb.decoding = "async";
    thumb.src = item.url;
    const title = document.createElement("span");
    title.textContent = item.title;
    tile.append(thumb, title);
    tile.addEventListener("click", () => selectPhoto(item));
    return tile;
  });
  grid.replaceChildren(...entries);
}

function albumContent() {
  $("personal-section").hidden = !personal.length;
  $("sample-section").hidden = !samples.length;
  renderGrid($("personal-grid"), personal);
  renderGrid($("sample-grid"), samples);
}

function openAlbum() {
  gestures.cancel();
  controls();
  albumContent();
  album.showModal();
}

function openPair() {
  gestures.cancel();
  controls();
  $("pair-intro").textContent = connection === "online"
    ? "手机已连接到空间。连接其他空间时，可输入新的配对码。"
    : "用手机相机扫描空间端的二维码，或输入空间端显示的配对码。两台设备需连接同一局域网。";
  sheetMessage("pair-error", "");
  pairing.showModal();
}

function dispose(item, prepared) {
  releasePrepared(item, prepared);
  if (item?.kind === "remote") URL.revokeObjectURL(item.url);
}

async function display(item, remoteId, ticket) {
  const prepared = await prepare(item);
  if (ticket !== changeNumber) {
    dispose(item, prepared);
    return false;
  }
  const previous = current;
  current = { item, prepared, remoteId, needsPublish: !remoteId, share: shareableFile(item, prepared.blob) };
  viewer.style.setProperty("--photo-ratio", String(prepared.width / prepared.height));
  photo.alt = item.title;
  photo.src = prepared.url;
  surface.hidden = false;
  gestures.resetZoom();
  if (previous && previous.item !== item) dispose(previous.item, previous.prepared);
  else if (previous) releasePrepared(previous.item, previous.prepared);
  return true;
}

async function selectPhoto(item) {
  if (room?.state?.phase === "lifted" || drag) {
    const prompt = "先收回或放下空间中的照片，再选择下一张。";
    if (album.open) sheetMessage("album-error", prompt);
    else message(prompt);
    return;
  }
  sheetMessage("album-error", "");
  $("notice").hidden = true;
  if (album.open) album.close();
  if (current?.item === item && current.remoteId && room?.state?.photo?.id === current.remoteId) {
    if (room.state.phase === "placed") {
      const owner = room;
      const id = current.remoteId;
      try { await owner.enqueue(() => owner.action("replay", id)); }
      catch (error) { if (owner === room) message(describeError(error)); }
    }
    controls();
    return;
  }
  const ticket = ++changeNumber;
  restoring = null;
  changing = true;
  controls();
  ui();
  try {
    if (!await display(item, null, ticket)) return;
    if (room?.state && connection === "online") await publish(current, room);
    else if (room) deferredSelection = current;
  } catch (error) {
    if (ticket !== changeNumber) return;
    const text = error instanceof TypeError || error.name === "EncodingError"
      ? "无法打开这张照片，请重新选择或导出 JPEG。" : error.message;
    message(text);
    if (item.kind === "personal") {
      const failed = personal.indexOf(item);
      if (failed >= 0 && current?.item !== item) {
        personal.splice(failed, 1);
        URL.revokeObjectURL(item.url);
      }
      openAlbum();
      sheetMessage("album-error", text);
    }
  } finally {
    if (ticket === changeNumber) {
      changing = false;
      controls();
      ui();
      reconcile();
    }
  }
}

async function publish(selection, owner) {
  if (!selection || !owner || publishing === selection) return;
  publishing = selection;
  ui();
  try {
    const result = await owner.enqueue(() => {
      if (owner !== room || selection !== current) return null;
      if (owner.state?.phase === "lifted") {
        throw Object.assign(new Error("照片已拿起"), { status: 409 });
      }
      return owner.upload(selection.prepared.blob);
    });
    if (!result || owner !== room || selection !== current) return;
    selection.remoteId = result.id;
    selection.needsPublish = false;
    // A locally chosen item can be reused if an observer briefly sees an older response.
    if (selection.item.kind !== "remote") knownPhotos.set(result.id, selection.item);
  } catch (error) {
    if (owner === room && selection === current) {
      message(describeError(error));
      controls();
    }
  } finally {
    if (publishing === selection) publishing = null;
    ui();
    if (!changing) reconcile();
  }
}

async function restore(owner, id) {
  if (restoring === id) return;
  const ticket = ++changeNumber;
  restoring = id;
  ui();
  try {
    const hash = owner.state?.photo?.sha256;
    let item = knownPhotos.get(id) || (hash && samples.find(sample => sample.sha256 === hash));
    if (!item) {
      const blob = await owner.photo(id);
      if (ticket !== changeNumber || owner !== room || owner.state?.photo?.id !== id) return;
      item = { kind: "remote", title: "空间中的照片", blob, url: URL.createObjectURL(blob) };
    }
    await display(item, id, ticket);
  } catch (error) {
    if (owner === room && owner.state?.photo?.id === id && ticket === changeNumber) {
      message("当前照片载入失败，请检查连接后重新打开手机页面。");
    }
  } finally {
    if (ticket === changeNumber) {
      restoring = null;
      ui();
      controls();
      if (owner.state?.photo?.id !== id) reconcile();
    }
  }
}

function reconcile() {
  const state = room?.state;
  if (!state || connection !== "online" || changing || publishing) return;
  if (state.photo && !current && !loadedCatalog) return;
  if (deferredSelection && deferredSelection === current && state.phase !== "lifted") {
    deferredSelection = null;
    seedEmptyRoom = false;
    void publish(current, room).then(controls);
    return;
  }
  if (state.photo) {
    seedEmptyRoom = false;
    if (current?.remoteId === state.photo.id || current?.needsPublish) return;
    void restore(room, state.photo.id);
  } else if (seedEmptyRoom && (current || samples.length)) {
    // Only seed an initially empty session. A deliberate reset must stay empty.
    seedEmptyRoom = false;
    if (current) void publish(current, room).then(controls);
    else void selectPhoto(samples[0]);
  } else if (current && !restoring) {
    current.remoteId = null;
    ui();
  }
}

function connect(pair) {
  if (album.open) album.close();
  if (pairing.open) pairing.close();
  room?.stop();
  gestures.cancel();
  drag = null;
  restoring = null;
  publishing = null;
  deferredSelection = null;
  changing = false;
  changeNumber++;
  copy.hide();
  knownPhotos.clear();
  if (current) { current.remoteId = null; current.needsPublish = false; }
  connection = "connecting";
  seedEmptyRoom = true;
  const owner = new PhoneRoom(pair, state => {
    if (room !== owner) return;
    if (drag?.started && !drag.ending && (state.photo?.id !== drag.id || state.phase !== "lifted")) {
      gestures.cancel();
    }
    reconcile();
    ui();
  }, status => {
    if (room !== owner || status === connection) return;
    const reconnecting = connection === "retry";
    connection = status === "expired" ? "unpaired" : status;
    if (status === "expired") {
      room = null;
      rememberPair(null);
      controls();
      message("配对已失效，请重新扫描空间端的二维码。");
      if (!current && !changing && samples.length) void selectPhoto(samples[0]);
    } else if (status === "online") {
      rememberPair(pair);
      if (reconnecting && current?.needsPublish) deferredSelection = current;
      controls();
      queueMicrotask(reconcile);
    } else {
      controls();
    }
    ui();
  });
  room = owner;
  controls();
  ui();
  void owner.listen();
}

function wirePosition(pos) {
  return { x: pos.x, y: pos.y, progress: pos.progress };
}

function stopCopy(g) {
  clearTimeout(g.timer);
  if (drag !== g) return;
  drag = null;
  copy.hide();
  controls();
  ui();
  reconcile();
}

function queueMove(g) {
  if (!g.started || !g.dirty || g.ending || g.sending || g.timer || drag !== g) return;
  const wait = Math.max(0, 70 - (performance.now() - g.sentAt));
  g.timer = setTimeout(async () => {
    g.timer = 0;
    if (g.ending || drag !== g || !g.latest) return;
    const pos = wirePosition(g.latest);
    g.dirty = false;
    g.sending = true;
    g.sentAt = performance.now();
    try {
      await g.room.enqueue(() => {
        if (g.ending || drag !== g) return;
        return g.room.action("move", g.id, pos);
      });
    } catch (error) {
      if (drag === g && !g.ending) {
        message(describeError(error));
        finishDrag(false);
      }
    } finally {
      g.sending = false;
      queueMove(g);
    }
  }, wait);
}

function beginDrag(visible = true) {
  const id = current?.remoteId;
  const state = room?.state;
  if (drag || changing || publishing || restoring || connection !== "online" ||
    !id || state?.photo?.id !== id || !["staged", "placed"].includes(state.phase)) return false;
  if (visible && (!photo.complete || !photo.naturalWidth)) return false;
  const g = { room, id, visible, started: false, ending: false, dirty: false, sentAt: 0, timer: 0 };
  drag = g;
  if (visible) copy.source(photo);
  controls(false);
  ui();
  g.room.enqueue(async () => {
    if (g.room.state.phase === "placed") await g.room.action("replay", id);
    await g.room.action("lift", id, { x: 0.5, y: 0.5, progress: 0 });
    g.started = true;
    queueMove(g);
  }).catch(error => {
    if (drag !== g) return;
    stopCopy(g);
    message(describeError(error));
  });
  return true;
}

function moveDrag(pos) {
  const g = drag;
  if (!g || g.ending) return;
  g.latest = pos;
  g.dirty = true;
  if (g.visible) copy.draw(pos);
  queueMove(g);
}

function finishDrag(place) {
  const g = drag;
  if (!g || g.ending) return;
  g.ending = true;
  clearTimeout(g.timer);
  copy.hide();
  // Queue the release behind the lift even if the finger outruns the LAN round trip.
  g.room.enqueue(async () => {
    if (drag !== g || !g.started || g.room.state.photo?.id !== g.id || g.room.state.phase !== "lifted") return;
    const pos = g.latest ? wirePosition(g.latest) : { x: 0.82, y: 0.5, progress: 1 };
    if (place) await g.room.action("move", g.id, pos);
    await g.room.action(place ? "drop" : "cancel", g.id, pos);
  }).catch(error => {
    if (drag === g) message(describeError(error));
  }).finally(() => stopCopy(g));
}

const gestures = photoGestures($("stage"), surface, photo, {
  tap() { controls(viewer.dataset.quiet === "true"); },
  zoomChanged(value) {
    const changed = (zoom > 1.01) !== (value > 1.01);
    zoom = value;
    if (changed) {
      ui();
      controls();
    }
  },
  begin: beginDrag, move: moveDrag, end: finishDrag,
});

send.addEventListener("click", async () => {
  const owner = room;
  if (!owner || !current || drag || changing || publishing) return;
  const phase = owner.state?.phase;
  if (!current.remoteId || current.remoteId !== owner.state?.photo?.id || phase === "empty") {
    await publish(current, owner);
  } else if (phase === "staged") {
    if (beginDrag(false)) finishDrag(true);
  } else {
    const id = current.remoteId;
    try {
      await owner.enqueue(() => owner.action(phase === "lifted" ? "cancel" : "replay", id));
    } catch (error) {
      if (owner === room) message(describeError(error));
    }
  }
  controls();
});
$("open-album").addEventListener("click", openAlbum);
$("open-pair").addEventListener("click", openPair);
$("choose-file").addEventListener("click", () => $("file").click());
$("file").addEventListener("change", () => {
  const items = albumFiles($("file").files);
  $("file").value = "";
  if (!items.length) return;
  personal.unshift(...items);
  albumContent();
  void selectPhoto(items[0]);
});
document.querySelectorAll("[data-close]").forEach(button => {
  button.addEventListener("click", () => $(button.dataset.close).close());
});
for (const dialog of [pairing, album]) dialog.addEventListener("close", () => controls());
document.addEventListener("keydown", event => {
  if (event.key === "Tab") controls();
  if (event.key === "Escape" && !pairing.open && !album.open) {
    gestures.cancel();
    controls();
  }
});
$("pair-form").addEventListener("submit", async event => {
  event.preventDefault();
  const button = $("connect");
  if (button.disabled) return;
  const code = $("pair-code").value.trim().toUpperCase();
  if (!/^[A-Z0-9]{4}-?[A-Z0-9]{4}$/.test(code)) {
    sheetMessage("pair-error", "请输入空间端显示的 8 位配对码。");
    return;
  }
  button.disabled = true;
  sheetMessage("pair-error", "");
  try {
    const pair = await pairByCode(code);
    if (!pairing.open) return;
    $("pair-code").value = "";
    pairing.close();
    connect(pair);
  } catch (error) {
    sheetMessage("pair-error", error.status === 404 || error.status === 400 || error.status === 403
      ? "配对码无效或已过期，请核对空间端显示的配对码。" : describeError(error));
  } finally {
    button.disabled = false;
  }
});
$("share").addEventListener("click", async () => {
  if (!current?.share) return;
  try {
    await navigator.share({ files: [current.share] });
  } catch (error) {
    if (error.name !== "AbortError") message("系统分享未能打开，请重试。");
  }
});
window.addEventListener("hashchange", () => {
  const pair = getPair();
  if (pair) connect(pair);
});

if (firstPair) connect(firstPair);
else ui();
loadSamples().then(photos => {
  samples = photos;
  albumContent();
  if (!room && !current && !changing && samples.length) void selectPhoto(samples[0]);
  else reconcile();
}).catch(() => {
  sheetMessage("album-error", "示例照片暂时无法载入。你仍可从系统相册选取照片。");
}).finally(() => {
  loadedCatalog = true;
  reconcile();
  ui();
});
