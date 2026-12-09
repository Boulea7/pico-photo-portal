// Start a dedicated pico-ego-qa worker, then run this file with its printed service name.
import assert from 'node:assert/strict';
import { execFileSync } from 'node:child_process';
import { once } from 'node:events';
import { resolve } from 'node:path';
import { pathToFileURL } from 'node:url';
import { createPortalServer } from '../../server/index.mjs';

export async function verifyPhotoPreparation(page) {
  const server = createPortalServer({ nearby: { enabled: false } });
  server.listen(0, '127.0.0.1');
  await once(server, 'listening');
  try {
    await page.goto('http://127.0.0.1:' + server.address().port + '/phone/');
    return await page.evaluate(async () => {
      const { loadSamples, prepare } = await import('/phone/photos.js');
      const same = (a, b) => a.length === b.length && a.every((value, index) => value === b[index]);
      const check = (ok, message) => { if (!ok) throw new Error(message); };
      async function select(blob, name) {
        const file = new File([blob], name, { type: blob.type });
        const url = URL.createObjectURL(file);
        try {
          const result = await prepare({ kind: 'personal', file, url });
          try { return { pixels: [result.width, result.height], bytes: new Uint8Array(await result.blob.arrayBuffer()) }; }
          finally { URL.revokeObjectURL(result.url); }
        } finally { URL.revokeObjectURL(url); }
      }

      const entries = await loadSamples();
      const samples = await Promise.all(entries.map(async sample => {
        const blob = await (await fetch(sample.url)).blob();
        return { sample, blob, bytes: new Uint8Array(await blob.arrayBuffer()) };
      }));
      check(samples.length >= 7, 'Missing gallery fixtures');
      const marker = (code, bytes) => {
        const length = bytes.length + 2;
        return new Blob([Uint8Array.of(255, code, length >> 8, length & 255), bytes]);
      };
      const privateComment = marker(0xfe, new TextEncoder().encode('private fixture, omit from upload'));
      const exif = orientation => marker(0xe1, Uint8Array.of(
        69,120,105,102,0,0, 73,73,42,0,8,0,0,0, 1,0, 18,1,3,0,1,0,0,0,orientation,0,0,0, 0,0,0,0));
      const canvas = document.createElement('canvas');
      canvas.width = 3500; canvas.height = 100;
      const context = canvas.getContext('2d');
      context.fillStyle = '#995531'; context.fillRect(0, 0, canvas.width, canvas.height);
      context.fillStyle = '#ffffff'; context.fillRect(0, 0, canvas.width / 3, canvas.height / 2);
      const jpeg = await new Promise(resolve => canvas.toBlob(resolve, 'image/jpeg', 0.9));
      const original = new Uint8Array(await jpeg.arrayBuffer());
      const decorated = orientation => new Blob([jpeg.slice(0, 2), exif(orientation),
        privateComment, jpeg.slice(2), new Uint8Array(9)], { type: 'image/jpeg' });
      const privateFile = decorated(1);
      const target = samples.find(({ sample }) => sample.id === 'naiwa-laugh');
      const padded = new Blob([privateFile, new Uint8Array(target.blob.size - privateFile.size)], { type: 'image/jpeg' });

      // The loopback page exercises native SHA-256 and the same byte-comparison branch used on LAN HTTP.
      for (const useDigest of [true, false]) {
        if (!useDigest) Object.defineProperty(crypto, 'subtle', { value: undefined, configurable: true });
        try {
          for (const { sample, blob, bytes } of samples) {
            const output = await select(blob, 'different-name.jpg');
            check(same(output.bytes, bytes), 'Re-encoded known ' + sample.id);
          }
          const output = await select(padded, target.sample.id + '.jpg');
          check(same(output.bytes, original), 'Same name and length retained private metadata or re-encoded pixels');
          check(output.pixels[0] === 3500 && output.pixels[1] === 100, 'Reduced the original dimensions');
        } finally { if (!useDigest) delete crypto.subtle; }
      }
      const rotated = await select(decorated(6), 'rotated.jpg');
      check(rotated.pixels[0] === 88 && rotated.pixels[1] === 3072, 'Incorrect display orientation');
      const progressive = samples.find(({ sample }) => sample.id === 'waterfall');
      // Metadata can occur between scans in a progressive JPEG.
      const scan = (bytes, start) => bytes.findIndex((value, i) => i >= start && value === 255 && bytes[i + 1] === 218);
      const secondScan = scan(progressive.bytes, scan(progressive.bytes, 0) + 2);
      check(secondScan > 0, 'Expected a progressive fixture');
      const interleaved = new Blob([progressive.blob.slice(0, secondScan), privateComment,
        progressive.blob.slice(secondScan)], { type: 'image/jpeg' });
      check(same((await select(interleaved, 'progressive.jpg')).bytes, progressive.bytes), 'Progressive scans changed');
      const room = await (await fetch('/assets/room.webp')).blob();
      const image = new Image();
      image.src = URL.createObjectURL(room);
      try {
        await image.decode();
        const reference = document.createElement('canvas');
        reference.width = image.naturalWidth; reference.height = image.naturalHeight;
        const ctx = reference.getContext('2d', { alpha: false });
        ctx.fillStyle = '#000'; ctx.fillRect(0, 0, reference.width, reference.height);
        ctx.imageSmoothingQuality = 'high'; ctx.drawImage(image, 0, 0);
        const encoded = await new Promise(resolve => reference.toBlob(resolve, 'image/jpeg', 0.92));
        check(same((await select(room, 'room.webp')).bytes, new Uint8Array(await encoded.arrayBuffer())), 'WebP fallback changed');
      } finally { URL.revokeObjectURL(image.src); }
      return { samples: samples.length, hashPaths: 2, fullWidth: 3500, rotatedSize: rotated.pixels, progressive: true, webp: true };
    });
  } finally {
    server.closeAllConnections();
    await new Promise(done => server.close(done));
  }
}

if (process.argv[1] && pathToFileURL(resolve(process.argv[1])).href === import.meta.url) {
  const service = process.argv[2];
  assert.match(service || '', /^[a-z0-9-]+$/, 'Pass an isolated Ego QA service name');
  const cli = input => execFileSync('ego-browser', ['--ego-server-name=' + service, 'nodejs'], { input, encoding: 'utf8' });
  const space = 'Photo Portal photo preparation';
  const task = 'const task = await taskSpace(' + JSON.stringify(space) + ');';
  const run = 'const { verifyPhotoPreparation } = await import(' + JSON.stringify(import.meta.url) + ');';
  const result = cli(task + run + "console.log(await verifyPhotoPreparation(task.page('p1')));");
  process.stdout.write(result);
  cli(task + 'await task.finish({ keep: [] });');
}
