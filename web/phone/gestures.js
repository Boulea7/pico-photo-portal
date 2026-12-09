const clamp = (n, lo, hi) => Math.max(lo, Math.min(hi, n));
const midpoint = (a, b) => ({ x: (a.x + b.x) / 2, y: (a.y + b.y) / 2 });
const distance = (a, b) => Math.hypot(a.x - b.x, a.y - b.y);

function containedPhoto(box, photo) {
  if (!photo.naturalWidth || !photo.naturalHeight) return null;
  const scale = Math.min(box.width / photo.naturalWidth, box.height / photo.naturalHeight);
  const width = photo.naturalWidth * scale;
  const height = photo.naturalHeight * scale;
  const left = box.left + (box.width - width) / 2;
  const top = box.top + (box.height - height) / 2;
  return { left, top, width, height, right: left + width, bottom: top + height };
}

export function photoGestures(stage, surface, photo, handlers) {
  const fingers = new Map();
  let first = null;
  let pinch = null;
  let dragging = false;
  let zoom = 1;
  let pan = { x: 0, y: 0 };
  let lastTap = null;
  let capturedClick = false;

  function transform(scale, x, y) {
    const image = containedPhoto(surface.getBoundingClientRect(), photo);
    const limitX = image ? Math.max(0, (image.width * scale - stage.clientWidth) / 2) : 0;
    const limitY = image ? Math.max(0, (image.height * scale - stage.clientHeight) / 2) : 0;
    zoom = scale;
    pan = { x: clamp(x, -limitX, limitX), y: clamp(y, -limitY, limitY) };
    photo.style.transform = "translate(" + pan.x + "px," + pan.y + "px) scale(" + zoom + ")";
    handlers.zoomChanged(zoom);
  }

  function setZoom(newZoom, anchor, oldAnchor, originPan, originZoom) {
    // Keep the same photo pixel under the midpoint of the two fingers.
    const frame = stage.getBoundingClientRect();
    const cx = frame.left + frame.width / 2;
    const cy = frame.top + frame.height / 2;
    const ratio = newZoom / originZoom;
    transform(newZoom, anchor.x - cx - (oldAnchor.x - cx - originPan.x) * ratio,
      anchor.y - cy - (oldAnchor.y - cy - originPan.y) * ratio);
  }

  function cancel() {
    if (dragging) handlers.end(false);
    dragging = false;
    first = null;
    pinch = null;
    fingers.clear();
  }

  function position(point) {
    const dx = point.x - first.x;
    const image = first.image;
    return {
      x: clamp((point.x - image.left) / image.width, 0, 1),
      y: clamp((point.y - image.top) / image.height, 0, 1),
      progress: clamp(dx / first.distance, 0, 1),
      clientX: point.x, clientY: point.y,
    };
  }

  stage.addEventListener("pointerdown", event => {
    capturedClick = false;
    if (event.button !== 0 || surface.hidden) return;
    const point = { x: event.clientX, y: event.clientY };
    // An object-fit image fills its CSS box, including the bars outside the source pixels.
    const image = containedPhoto(photo.getBoundingClientRect(), photo);
    if (!image || !image.width || !image.height) return;
    if (!fingers.size && (point.x < image.left || point.x > image.right ||
        point.y < image.top || point.y > image.bottom)) return;
    capturedClick = true;
    fingers.set(event.pointerId, point);
    stage.setPointerCapture(event.pointerId);
    if (fingers.size === 1) {
      first = {
        ...point, pan, image, moved: false,
        distance: clamp(image.right - point.x - 5, 20, Math.max(20, Math.min(175, image.width * 0.38))),
      };
    } else if (fingers.size === 2) {
      if (dragging) handlers.end(false);
      dragging = false;
      first = null;
      const [a, b] = fingers.values();
      pinch = { midpoint: midpoint(a, b), distance: Math.max(1, distance(a, b)), zoom, pan };
      lastTap = null;
    }
  });

  function move(event) {
    if (!fingers.has(event.pointerId)) return;
    const point = { x: event.clientX, y: event.clientY };
    fingers.set(event.pointerId, point);
    if (pinch && fingers.size === 2) {
      const [a, b] = fingers.values();
      const scale = clamp(pinch.zoom * distance(a, b) / pinch.distance, 1, 4);
      setZoom(scale, midpoint(a, b), pinch.midpoint, pinch.pan, pinch.zoom);
      return;
    }
    if (!first || fingers.size !== 1) return;
    const dx = point.x - first.x;
    const dy = point.y - first.y;
    if (Math.hypot(dx, dy) > 8) first.moved = true;
    if (zoom > 1.01) {
      transform(zoom, first.pan.x + dx, first.pan.y + dy);
      return;
    }
    if (!dragging && dx > 9 && dx > Math.abs(dy) * 0.6) dragging = handlers.begin(position(first));
    if (dragging) handlers.move(position(point));
  }
  stage.addEventListener("pointermove", move);

  stage.addEventListener("pointerup", event => {
    if (!fingers.has(event.pointerId)) return;
    const point = { x: event.clientX, y: event.clientY };
    if (dragging && first) {
      const end = position(point);
      handlers.move(end);
      handlers.end(end.progress >= 0.88);
    } else if (first && !first.moved) {
      const now = performance.now();
      if (lastTap && now - lastTap.time < 320 && distance(point, lastTap) < 30) {
        setZoom(zoom > 1.01 ? 1 : 2, point, point, pan, zoom);
        lastTap = null;
      } else {
        handlers.tap();
        lastTap = { ...point, time: now };
      }
    }
    dragging = false;
    first = null;
    pinch = null;
    fingers.delete(event.pointerId);
  });
  stage.addEventListener("pointercancel", cancel);
  stage.addEventListener("lostpointercapture", event => {
    if (fingers.has(event.pointerId)) cancel();
  });
  // The bare black margins are also a generous target for restoring the controls.
  stage.addEventListener("click", event => {
    if (!capturedClick || (event.target === surface && event.detail === 0)) handlers.tap();
    capturedClick = false;
  });
  surface.addEventListener("contextmenu", event => event.preventDefault());
  window.addEventListener("blur", cancel);
  window.addEventListener("resize", cancel);
  document.addEventListener("visibilitychange", () => { if (document.hidden) cancel(); });
  return {
    cancel,
    resetZoom() { lastTap = null; transform(1, 0, 0); },
  };
}

export function liftedCopy(node) {
  const image = node.querySelector("img");
  const canvas = node.querySelector("canvas");
  const context = canvas.getContext("2d");
  let pixels = [];
  let width = 100;
  let height = 70;
  let anchor;

  function source(photo, point) {
    anchor = point;
    image.src = photo.src;
    const ratio = photo.naturalWidth / photo.naturalHeight;
    width = Math.min(124, 96 * ratio);
    height = width / ratio;
    node.style.width = width + "px";
    node.style.height = height + "px";
    canvas.width = Math.ceil(width * 1.9 * 2);
    canvas.height = Math.ceil(height * 1.9 * 2);
    const sample = document.createElement("canvas");
    sample.width = Math.max(3, Math.round(width / 4));
    sample.height = Math.max(3, Math.round(height / 4));
    const reader = sample.getContext("2d");
    reader.drawImage(photo, 0, 0, sample.width, sample.height);
    const data = reader.getImageData(0, 0, sample.width, sample.height).data;
    pixels = [];
    for (let y = 0; y < sample.height; y++) {
      for (let x = 0; x < sample.width; x++) {
        const i = (y * sample.width + x) * 4;
        const angle = (i * 2.39996) % (2 * Math.PI);
        pixels.push({
          x: (x + 0.5) / sample.width - 0.5,
          y: (y + 0.5) / sample.height - 0.5,
          dx: Math.cos(angle), dy: Math.sin(angle),
          color: "rgb(" + data[i] + "," + data[i+1] + "," + data[i+2] + ")",
        });
      }
    }
  }

  function draw({ clientX, clientY, progress }) {
    node.hidden = false;
    // Keep the picked pixel under the finger while the photo contracts to its centre.
    const left = clientX - width * (0.5 + (anchor.x - 0.5) * (1 - progress));
    const top = clientY - height * (0.5 + (anchor.y - 0.5) * (1 - progress));
    node.style.transform = "translate3d(" + left + "px," + top + "px,0)";
    image.style.opacity = String(Math.max(0, 1 - progress * 2.2));
    image.style.transform = "scale(" + (1 - progress * 0.8) + ")";
    if (!context) return;
    const w = canvas.width;
    const h = canvas.height;
    context.clearRect(0, 0, w, h);
    const spread = Math.sin(progress * Math.PI) * 0.1;
    const collapse = Math.pow(1 - progress, 0.72);
    context.globalAlpha = Math.min(1, progress * 2.2);
    for (const p of pixels) {
      const x = w / 2 + (p.x * collapse + p.dx * spread) * width * 2;
      const y = h / 2 + (p.y * collapse + p.dy * spread) * height * 2;
      context.fillStyle = p.color;
      context.fillRect(x, y, 2.8, 2.8);
    }
    if (progress > 0.68) {
      const radius = (progress - 0.68) * 50;
      const light = context.createRadialGradient(w/2, h/2, 0, w/2, h/2, radius);
      light.addColorStop(0, "#fff8e9");
      light.addColorStop(0.32, "#ffebcce6");
      light.addColorStop(1, "#fff0d400");
      context.fillStyle = light;
      context.fillRect(w/2 - radius, h/2 - radius, radius * 2, radius * 2);
    }
  }
  return { source, draw, hide() { node.hidden = true; } };
}
