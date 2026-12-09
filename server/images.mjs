import { HttpError } from './io.mjs';

export const photoTypes = new Set(['image/jpeg', 'image/png', 'image/webp']);
const pngMagic = Buffer.from([137, 80, 78, 71, 13, 10, 26, 10]);
const jpegEnd = Buffer.from([255, 217]);

function jpegSize(data) {
  if (data[0] !== 255 || data[1] !== 216) return;
  let size;
  for (let offset = 2; offset + 4 <= data.length;) {
    if (data[offset++] !== 255) return;
    while (data[offset] === 255) offset++;
    const marker = data[offset++];
    if (offset + 2 > data.length) return;
    const length = data.readUInt16BE(offset);
    if (length < 2 || offset + length > data.length) return;
    // Lossless, progressive and baseline JPEGs use different frame markers.
    if (marker >= 192 && marker <= 207 && ![196, 200, 204].includes(marker)) {
      if (length < 8) return;
      size = [data.readUInt16BE(offset + 5), data.readUInt16BE(offset + 3)];
    }
    if (marker === 218) return data.indexOf(jpegEnd, offset + length) >= 0 ? size : undefined;
    offset += length;
  }
}

function pngSize(data) {
  if (data.length < 45 || !data.subarray(0, 8).equals(pngMagic)) return;
  if (data.readUInt32BE(8) !== 13 || data.toString('ascii', 12, 16) !== 'IHDR') return;
  let hasImage = false;
  for (let offset = 8; offset + 12 <= data.length;) {
    const length = data.readUInt32BE(offset);
    const end = offset + 12 + length;
    if (end > data.length) return;
    const type = data.toString('ascii', offset + 4, offset + 8);
    if (type === 'IDAT' && length) hasImage = true;
    if (type === 'IEND' && length === 0 && hasImage) return [data.readUInt32BE(16), data.readUInt32BE(20)];
    offset = end;
  }
}

function webpSize(data) {
  if (data.length < 25 || data.toString('ascii', 0, 4) !== 'RIFF' || data.toString('ascii', 8, 12) !== 'WEBP') return;
  const end = data.readUInt32LE(4) + 8;
  if (end > data.length) return;
  let canvas;
  for (let offset = 12; offset + 8 <= end;) {
    const type = data.toString('ascii', offset, offset + 4);
    const length = data.readUInt32LE(offset + 4);
    const start = offset + 8;
    if (start + length > end) return;
    // Extended containers may place metadata before the actual image.
    if (type === 'VP8X' && length >= 10) {
      canvas = [data.readUIntLE(start + 4, 3) + 1, data.readUIntLE(start + 7, 3) + 1];
    }
    let frame;
    if (type === 'VP8 ' && length >= 10 && data.readUIntLE(start + 3, 3) === 0x2a019d) {
      frame = [data.readUInt16LE(start + 6) & 16383, data.readUInt16LE(start + 8) & 16383];
    } else if (type === 'VP8L' && length >= 5 && data[start] === 47) {
      const bits = data.readUInt32LE(start + 1);
      frame = [(bits & 16383) + 1, ((bits >>> 14) & 16383) + 1];
    }
    if (frame) {
      if (canvas && (canvas[0] !== frame[0] || canvas[1] !== frame[1])) return;
      return frame;
    }
    offset = start + length + (length & 1);
  }
}

export function imageSize(data, mime) {
  const parse = { 'image/jpeg': jpegSize, 'image/png': pngSize, 'image/webp': webpSize }[mime];
  const size = parse?.(data);
  if (!size || size.some(value => !value)) throw new HttpError(415, 'invalid_image');
  const [width, height] = size;
  if (width > 32768 || height > 32768 || width * height > 64_000_000) throw new HttpError(413, 'image_too_large');
  return { width, height };
}
