const MAX_EDGE = 3072;
const MAX_UPLOAD = 12 * 1024 * 1024;

export async function loadSamples() {
  const response = await fetch("/assets/catalog.json", { credentials: "omit" });
  if (!response.ok) throw new Error("示例照片暂时无法载入。你仍可从系统相册选取照片。");
  const { photos } = await response.json();
  return photos.map(({ id, title, url, sha256 }) => ({ id, title, url, sha256, kind: "sample" }));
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

  // The browser decodes EXIF orientation. Drawing that oriented frame also drops private metadata.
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
