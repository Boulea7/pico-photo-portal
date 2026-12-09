const MAX_EDGE = 3072;
const MAX_UPLOAD = 12 * 1024 * 1024;
let catalogRequest;

function fetchPublicPhotoAsset(url) {
  // A stalled relay must not prevent selecting a personal photo for local preview.
  return fetch(url, { credentials: "omit", signal: globalThis.AbortSignal?.timeout?.(8000) });
}

async function fetchSamples() {
  const response = await fetchPublicPhotoAsset("/assets/catalog.json");
  if (!response.ok) throw new Error("示例照片暂时无法载入。你仍可从系统相册选取照片。");
  const { photos } = await response.json();
  return photos.filter(photo => typeof photo?.id === "string" && /^[a-z0-9_-]{1,64}$/.test(photo.id) &&
    photo.url === `/assets/${photo.id}.jpg` && typeof photo.sha256 === "string" && /^[a-f0-9]{64}$/.test(photo.sha256))
    .map(({ id, title, url, sha256, bytes }) => ({ id, title, url, sha256, bytes, kind: "sample" }));
}

export function loadSamples() {
  catalogRequest ??= fetchSamples().catch(error => { catalogRequest = undefined; throw error; });
  return catalogRequest;
}

async function isPublishedSample(data) {
  try {
    const candidates = (await loadSamples()).filter(sample => !Number.isSafeInteger(sample.bytes) || sample.bytes === data.length);
    if (!candidates.length) return false;
    if (globalThis.crypto?.subtle) {
      const hash = new Uint8Array(await crypto.subtle.digest("SHA-256", data));
      const hex = Array.from(hash, byte => byte.toString(16).padStart(2, "0")).join("");
      return candidates.some(sample => sample.sha256 === hex);
    }
    // Ordinary LAN HTTP has no SubtleCrypto. Compare with the public bytes on
    // the phone; a matching filename or length alone never exempts metadata.
    for (const sample of candidates) {
      const response = await fetchPublicPhotoAsset(sample.url);
      if (!response.ok) continue;
      const size = response.headers.get("Content-Length");
      if (size !== null && Number(size) !== data.length) {
        await response.body?.cancel();
        continue;
      }
      const original = new Uint8Array(await response.arrayBuffer());
      if (original.length === data.length && original.every((value, index) => value === data[index])) return true;
    }
  } catch { /* An unavailable catalog still allows a private, sanitized upload. */ }
  return false;
}

export function albumFiles(files) {
  return Array.from(files).map(file => ({
    file, kind: "personal", url: URL.createObjectURL(file),
    title: file.name.replace(/\.[^.]+$/, "") || "我的照片",
  }));
}

async function decode(url) {
  const img = new Image();
  img.decoding = "async";
  img.src = url;
  await img.decode();
  if (!img.naturalWidth || !img.naturalHeight) throw new Error("这张照片没有可用的像素。");
  return img;
}

function jpeg(canvas, quality) {
  return new Promise((resolve, reject) => canvas.toBlob(
    blob => blob ? resolve(blob) : reject(new Error("照片转换失败，请重新选择。")),
    "image/jpeg", quality,
  ));
}

function signature(bytes, start, end, text) {
  if (start + text.length > end) return false;
  for (let i = 0; i < text.length; i++) {
    if (bytes[start + i] !== text.charCodeAt(i)) return false;
  }
  return true;
}

function uprightExif(bytes, start, end) {
  // Only read the primary orientation tag. Other IFDs, including GPS and the
  // embedded thumbnail, are discarded with the entire APP1 segment.
  if (end - start < 8) return false;
  const tiff = new DataView(bytes.buffer, bytes.byteOffset + start, end - start);
  const order = tiff.getUint16(0);
  const little = order === 0x4949;
  if ((!little && order !== 0x4d4d) || tiff.getUint16(2, little) !== 42) return false;
  const ifd = tiff.getUint32(4, little);
  if (ifd < 8 || ifd + 2 > tiff.byteLength) return false;
  const count = tiff.getUint16(ifd, little);
  if (ifd + 2 + count * 12 + 4 > tiff.byteLength) return false;
  for (let i = 0; i < count; i++) {
    const entry = ifd + 2 + i * 12;
    if (tiff.getUint16(entry, little) === 0x0112 &&
      (tiff.getUint16(entry + 2, little) !== 3 || tiff.getUint32(entry + 4, little) !== 1 ||
       tiff.getUint16(entry + 8, little) !== 1)) return false;
  }
  return true;
}

function endOfScan(bytes, offset) {
  while (offset < bytes.length) {
    const start = bytes.indexOf(0xff, offset);
    if (start < 0) return -1;
    offset = start + 1;
    while (bytes[offset] === 0xff) offset++;
    const marker = bytes[offset++];
    // Escaped FF bytes and restart markers are part of the compressed scan.
    if (marker !== 0x00 && !(marker >= 0xd0 && marker <= 0xd7)) return start;
  }
  return -1;
}

function cleanJpeg(bytes, width, height) {
  const parts = [bytes.subarray(0, 2)];
  let offset = 2, sawFrame = false, sawScan = false;
  // A normal progressive JPEG has few segments. Bound work on unusual inputs.
  for (let segments = 0; offset < bytes.length && segments < 4096; segments++) {
    const start = offset;
    if (bytes[offset++] !== 0xff) return null;
    while (bytes[offset] === 0xff) offset++;
    const marker = bytes[offset++];
    if (marker === 0xd9) {
      if (!sawScan) return null;
      parts.push(bytes.subarray(start, offset));
      return new Blob(parts, { type: "image/jpeg" }); // Exclude motion-photo and other appended payloads.
    }
    const length = bytes[offset] * 256 + bytes[offset + 1];
    const payload = offset + 2, end = offset + length;
    if (offset + 2 > bytes.length || length < 2 || end > bytes.length) return null;
    if (marker >= 0xe0 && marker <= 0xef) {
      if (marker === 0xe1 && signature(bytes, payload, end, "Exif\0\0") && !uprightExif(bytes, payload + 6, end)) return null;
      if (marker === 0xe2 && signature(bytes, payload, end, "MPF\0")) return null;
      if (marker === 0xe0 && signature(bytes, payload, end, "JFIF\0")) {
        if (length < 16) return null;
        // Keep JFIF color interpretation and density, remove any private thumbnail.
        parts.push(Uint8Array.of(0xff, 0xe0, 0, 16), bytes.subarray(payload, payload + 12), Uint8Array.of(0, 0));
      } else if ((marker === 0xe2 && length > 16 && signature(bytes, payload, end, "ICC_PROFILE\0")) ||
                 (marker === 0xee && length === 14 && signature(bytes, payload, end, "Adobe"))) {
        parts.push(bytes.subarray(start, end));
      }
    } else if (marker !== 0xfe) {
      if (marker === 0xc0 || marker === 0xc2) {
        if (sawFrame || length < 11 || bytes[payload] !== 8 ||
          bytes[payload + 1] * 256 + bytes[payload + 2] !== height ||
          bytes[payload + 3] * 256 + bytes[payload + 4] !== width) return null;
        sawFrame = true;
      } else if (![0xc4, 0xdb, 0xdd, 0xda].includes(marker)) return null;
      parts.push(bytes.subarray(start, end));
      if (marker === 0xda) {
        if (!sawFrame) return null;
        const scanEnd = endOfScan(bytes, end);
        if (scanEnd <= end) return null;
        parts.push(bytes.subarray(end, scanEnd));
        offset = scanEnd;
        sawScan = true;
        continue;
      }
    }
    offset = end;
  }
  return null;
}

async function originalJpeg(file, width, height) {
  if (file.size > MAX_UPLOAD || Math.max(width, height) > 32768 || width * height > 64_000_000) return null;
  const magic = new Uint8Array(await file.slice(0, 2).arrayBuffer());
  if (magic[0] !== 0xff || magic[1] !== 0xd8) return null;
  const data = new Uint8Array(await file.arrayBuffer());
  if (await isPublishedSample(data)) return file.slice(0, file.size, "image/jpeg");
  return cleanJpeg(data, width, height);
}

async function normalize(file, source) {
  if (!file.size) throw new Error("照片文件为空，请重新选择。");
  if (file.type === "image/svg+xml" || /\.svgz?$/i.test(file.name)) {
    throw new Error("请选择 JPEG、PNG、WebP 或系统能够打开的照片。");
  }
  let image;
  try {
    image = await decode(source);
  } catch {
    if (/hei[cf]/i.test(file.type + " " + file.name)) {
      throw new Error("此浏览器无法解码这张 HEIC 照片。请在系统相册中以“兼容性最佳”或 JPEG 导出后重新选择。");
    }
    throw new Error("无法打开这张照片，请选择其他照片，或从系统相册导出 JPEG。");
  }

  let original;
  try { original = await originalJpeg(file, image.naturalWidth, image.naturalHeight); }
  catch { /* A picker may release its file after the browser has already decoded the image. */ }
  if (original) return { blob: original, width: image.naturalWidth, height: image.naturalHeight, url: URL.createObjectURL(original) };

  // The browser applies rotation and mirroring to the fallback raster and drops its source metadata.
  const ratio = Math.min(1, MAX_EDGE / Math.max(image.naturalWidth, image.naturalHeight));
  const canvas = document.createElement("canvas");
  const width = Math.max(1, Math.round(image.naturalWidth * ratio));
  const height = Math.max(1, Math.round(image.naturalHeight * ratio));
  canvas.width = width;
  canvas.height = height;
  try {
    const context = canvas.getContext("2d", { alpha: false });
    if (!context) throw new Error("手机内存不足，请从系统相册选择尺寸较小的照片。");
    context.fillStyle = "#000";
    context.fillRect(0, 0, width, height);
    context.imageSmoothingQuality = "high";
    context.drawImage(image, 0, 0, width, height);
    let blob = await jpeg(canvas, 0.92);
    if (blob.size > MAX_UPLOAD) blob = await jpeg(canvas, 0.76);
    if (blob.size > MAX_UPLOAD) throw new Error("转换后的照片仍然太大，请从系统相册选择尺寸较小的照片。");
    return { blob, width, height, url: URL.createObjectURL(blob) };
  } finally {
    canvas.width = 0;
    canvas.height = 0;
  }
}

export async function prepare(item) {
  if (item.kind === "personal") return normalize(item.file, item.url);
  const image = await decode(item.url);
  let blob = item.blob;
  if (!blob) {
    // Preserve the sample's original bytes so its spatial asset can be matched by hash.
    const response = await fetch(item.url, { credentials: "omit" });
    if (!response.ok) throw new Error("无法读取示例照片，请重新选择。");
    blob = await response.blob();
  }
  return { blob, width: image.naturalWidth, height: image.naturalHeight, url: item.url };
}

export function releasePrepared(item, prepared) {
  if (item?.kind === "personal" && prepared) URL.revokeObjectURL(prepared.url);
}

export function shareableFile(item, blob) {
  if (!window.isSecureContext || !navigator.share || !navigator.canShare || !blob) return null;
  const ext = { "image/jpeg": "jpg", "image/png": "png", "image/webp": "webp" }[blob.type];
  if (!ext) return null;
  try {
    const file = new File([blob], item.title + "." + ext, { type: blob.type });
    return navigator.canShare({ files: [file] }) ? file : null;
  } catch {
    return null;
  }
}
