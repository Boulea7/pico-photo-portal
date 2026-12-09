// Start pico-ego-qa with a dedicated worker, then pass its service name and an optional screenshot directory.
import assert from 'node:assert/strict';
import { execFileSync } from 'node:child_process';
import { createHash } from 'node:crypto';
import { once } from 'node:events';
import { mkdir, mkdtemp, rmdir, unlink, writeFile } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { join, resolve } from 'node:path';
import { pathToFileURL } from 'node:url';
import { createPortalServer } from '../../server/index.mjs';
import { joinPhone, screenshot, selectFile, viewport } from './browser.mjs';

async function geometry(page) {
  return page.evaluate(() => {
    const box = el => {
      const { left, top, width, height, right, bottom } = el.getBoundingClientRect();
      return { left, top, width, height, right, bottom };
    };
    const image = document.querySelector('#photo');
    return {
      frame: box(document.querySelector('#stage')), image: box(image), fit: getComputedStyle(image).objectFit,
      size: [image.naturalWidth, image.naturalHeight], header: box(document.querySelector('.top')),
      footer: box(document.querySelector('.bottom')), marks: [...document.querySelectorAll('.corner')].map(el =>
        ({ label: el.textContent, box: box(el), inner: getComputedStyle(el).borderColor, outer: getComputedStyle(el).boxShadow })),
    };
  });
}

async function testPhoto(page, path, width, height, color) {
  const png = await page.evaluate(({ width, height, color }) => {
    const canvas = document.createElement('canvas');
    canvas.width = width; canvas.height = height;
    const ctx = canvas.getContext('2d');
    ctx.fillStyle = color; ctx.fillRect(0, 0, width, height);
    return canvas.toDataURL('image/png').split(',')[1];
  }, { width, height, color });
  await writeFile(path, Buffer.from(png, 'base64'));
  await selectFile(page, path);
  await page.waitForFunction(([w, h]) => {
    const image = document.querySelector('#photo');
    return image.complete && image.naturalWidth === w && image.naturalHeight === h && !document.querySelector('#corners').hidden;
  }, [width, height]);
}

export async function verifyPhoneFrame(page, output) {
  if (output) await mkdir(output, { recursive: true });
  const capture = async name => { if (output) await screenshot(page, join(output, name + '.png')); };
  const folder = await mkdtemp(join(tmpdir(), 'portal-frame-'));
  const files = [];
  const server = createPortalServer({ nearby: { enabled: false } });
  server.listen(0, '127.0.0.1');
  await once(server, 'listening');
  const base = 'http://127.0.0.1:' + server.address().port;
  const session = await (await fetch(base + '/api/sessions', { method: 'POST' })).json();
  const view = base + '/api/sessions/' + session.id;
  const headers = { Authorization: 'Bearer ' + session.viewerToken };
  const read = async (after = 0) => (await fetch(view + '/events?after=' + after, { headers })).json();
  const touch = (type, points = []) => page.cdp('Input.dispatchTouchEvent', { type,
    touchPoints: points.map(([x, y], id) => ({ x, y, id: id + 1, radiusX: 3, radiusY: 3 })) });
  try {
    await viewport(page, true);
    await joinPhone(page, { url: base + '/phone/', code: session.pairCode });
    assert.equal((await read()).state.photo, null);
    assert.equal(await page.evaluate(() => document.querySelector('#photo-surface').hidden), true);
    const initial = (await geometry(page)).frame;
    await capture('connected-empty');
    const catalog = await (await fetch(base + '/assets/catalog.json')).json();
    const sample = catalog.photos.find(item => item.id === 'waterfall');
    await page.click('#open-album');
    await page.click('#sample-grid button[aria-label="' + sample.title + '"]');
    await page.waitForFunction(() => document.querySelector('#hint').textContent.includes('中继已收图'));
    assert.equal((await read()).state.photo.sha256, sample.sha256);
    await capture('calibration-photo');
    for (const [name, width, height, color] of [['bright-panorama', 1200, 180, '#fff'], ['dark-portrait', 180, 1000, '#151515']]) {
      const path = join(folder, name + '.png');
      files.push(path);
      await testPhoto(page, path, width, height, color);
      const layout = await geometry(page), frame = layout.frame;
      assert.deepEqual(frame, initial);
      assert.deepEqual(layout.image, frame);
      assert.equal(layout.fit, 'contain');
      assert.ok(layout.header.bottom <= frame.top && layout.footer.top >= frame.bottom);
      assert.deepEqual(layout.marks.map(mark => mark.label), ['1 左上', '2 右上', '3 右下']);
      const [a, b, c] = layout.marks.map(mark => mark.box);
      assert.ok(a.left - frame.left <= 2 && a.top - frame.top <= 2 && frame.right - b.right <= 2 &&
        b.top - frame.top <= 2 && frame.right - c.right <= 2 && frame.bottom - c.bottom <= 2);
      assert.ok(layout.marks.every(mark => mark.inner === 'rgb(17, 17, 17)' && mark.outer.includes('rgb(255, 255, 255)')));
      await capture(name);
      const before = await read();
      assert.deepEqual([before.state.photo.width, before.state.photo.height], [width, height]);
      const sent = await fetch(view + '/photo/' + before.state.photo.id, { headers });
      const origin = await page.evaluate(async () => {
        const image = document.querySelector('#photo');
        const digest = await crypto.subtle.digest('SHA-256', await (await fetch(image.src)).arrayBuffer());
        return Array.from(new Uint8Array(digest), byte => byte.toString(16).padStart(2, '0')).join('');
      });
      assert.equal(createHash('sha256').update(Buffer.from(await sent.arrayBuffer())).digest('hex'), origin);
      const scale = Math.min(frame.width / width, frame.height / height);
      const w = scale * width, h = scale * height;
      const left = frame.left + (frame.width - w) / 2, top = frame.top + (frame.height - h) / 2;
      const blank = width > height ? [frame.left + 80, (top + frame.top) / 2] : [(left + frame.left) / 2, frame.top + 140];
      await touch('touchStart', [blank]);
      await touch('touchMove', [[blank[0] + 60, blank[1]]]);
      assert.equal(await page.evaluate(() => document.querySelector('#lift-copy').hidden), true);
      await touch('touchEnd');
      assert.equal((await read()).seq, before.seq);
      // The initial lift must report the grabbed source pixel, including both letterbox offsets.
      const x = left + w * 0.22, y = top + h * 0.27;
      await touch('touchStart', [[x, y]]);
      await touch('touchMove', [[x + 18, y]]);
      await page.waitForFunction(() => !document.querySelector('#lift-copy').hidden);
      await touch('touchMove', [[Math.min(frame.right - 2, x + Math.max(30, w * 0.45)), y]]);
      await touch('touchEnd');
      await page.waitForFunction(() => document.querySelector('#send').textContent === '再次拿取');
      const changes = (await read(before.seq)).events;
      const lifts = changes.filter(e => e.type === 'lift');
      assert.equal(lifts.length, 1);
      assert.ok(Math.abs(lifts[0].x - 0.22) < 0.02 && Math.abs(lifts[0].y - 0.27) < 0.02);
      assert.ok(changes.some(e => e.type === 'drop'));
    }
    const cx = initial.left + initial.width / 2, cy = initial.top + initial.height / 2;
    await touch('touchStart', [[cx - 12, cy], [cx + 12, cy]]);
    await touch('touchMove', [[cx - 24, cy], [cx + 24, cy]]);
    await touch('touchEnd');
    await page.waitForFunction(() => document.querySelector('#corners').hidden &&
      new DOMMatrix(getComputedStyle(document.querySelector('#photo')).transform).a > 1.5);
    for (let i = 0; i < 2; i++) {
      await touch('touchStart', [[cx, cy]]);
      await touch('touchEnd');
    }
    await page.waitForFunction(() => !document.querySelector('#corners').hidden &&
      new DOMMatrix(getComputedStyle(document.querySelector('#photo')).transform).a === 1);
    const beforeCancel = (await read()).seq;
    await touch('touchStart', [[cx, cy]]);
    await touch('touchMove', [[cx + 13, cy]]);
    await page.waitForFunction(() => !document.querySelector('#lift-copy').hidden);
    await touch('touchEnd');
    await page.waitForFunction(() => document.querySelector('#send').textContent === '投送到空间');
    assert.ok((await read(beforeCancel)).events.some(event => event.type === 'cancel'));
    await page.cdp('Emulation.setDeviceMetricsOverride', { width: 844, height: 390, mobile: true, deviceScaleFactor: 1 });
    const landscape = await geometry(page);
    assert.ok(landscape.header.bottom <= landscape.frame.top && landscape.footer.top >= landscape.frame.bottom);
    assert.ok(landscape.footer.bottom <= 390 && landscape.frame.width > landscape.frame.height);
    await capture('landscape-phone');
    await fetch(view, { method: 'DELETE', headers });
    await page.waitForSelector('#open-pair[data-status=unpaired]');
    // A photo explicitly chosen before pairing wins over a previously staged photo in the new room.
    const nextSample = catalog.photos.find(item => item.id === 'snow');
    await page.click('#open-album');
    await page.click('#sample-grid button[aria-label="' + nextSample.title + '"]');
    await page.waitForFunction(title => document.querySelector('#photo-title').textContent === title &&
      !document.querySelector('#corners').hidden, nextSample.title);
    const next = await (await fetch(base + '/api/sessions', { method: 'POST' })).json();
    const nextRoom = base + '/api/sessions/' + next.id;
    const previous = await fetch(base + sample.url);
    assert.equal((await fetch(nextRoom + '/photo', { method: 'POST',
      headers: { Authorization: 'Bearer ' + next.phoneToken, 'Content-Type': 'image/jpeg' },
      body: await previous.arrayBuffer() })).status, 200);
    await page.click('#open-pair');
    await page.fill('#pair-code', next.pairCode);
    await page.click('#connect');
    await page.waitForFunction(() => document.querySelector('#hint').textContent.includes('中继已收图'));
    const nextState = await (await fetch(nextRoom + '/events', { headers: { Authorization: 'Bearer ' + next.viewerToken } })).json();
    assert.equal(nextState.state.photo.sha256, nextSample.sha256);
    return { viewport: [390, 844], frame: initial, photos: ['sample original SHA-256', '1200×180 white', '180×1000 dark'],
      touch: 'letterbox ignored, source UV, drag to place, cancel, pinch zoom and double-tap reset verified',
      selectedBeforePairing: true, landscape: [844, 390] };
  } finally {
    await fetch(view, { method: 'DELETE', headers });
    server.close(); server.closeAllConnections();
    await Promise.all(files.map(path => unlink(path).catch(error => { if (error.code !== 'ENOENT') throw error; })));
    await rmdir(folder);
  }
}

if (process.argv[1] && pathToFileURL(resolve(process.argv[1])).href === import.meta.url) {
  const service = process.argv[2];
  if (!service || !/^[a-z0-9-]+$/.test(service)) throw new Error('Pass an isolated Ego QA service name.');
  const output = process.argv[3] ? resolve(process.argv[3]) : null;
  const cli = source => execFileSync('ego-browser', ['--ego-server-name=' + service, 'nodejs'], { input: source, encoding: 'utf8' });
  const space = 'Photo Portal frame and touch';
  const result = cli(`const task = await taskSpace(${JSON.stringify(space)});\nconst { verifyPhoneFrame } = await import(${JSON.stringify(import.meta.url)});\nconsole.log(await verifyPhoneFrame(task.page('p1'), ${JSON.stringify(output)}));`);
  process.stdout.write(result);
  cli(`const task = await taskSpace(${JSON.stringify(space)}); await task.finish({ keep: [] });`);
}
