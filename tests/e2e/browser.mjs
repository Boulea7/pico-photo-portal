import { access, mkdir, writeFile } from 'node:fs/promises';
import { join } from 'node:path';

export const sleep = ms => new Promise(resolve => setTimeout(resolve, ms));

export async function viewport(page, mobile) {
  const width = mobile ? 390 : 1280;
  const height = mobile ? 844 : 720;
  await page.cdp('Emulation.setDeviceMetricsOverride', {
    width, height, screenWidth: width, screenHeight: height, deviceScaleFactor: 1, mobile,
  });
  await page.cdp('Emulation.setTouchEmulationEnabled', { enabled: mobile, maxTouchPoints: mobile ? 5 : 1 });
}

export async function privatePairCode(page, url) {
  await page.goto(url);
  await page.waitForSelector('#studio[data-connection="online"]', { timeout: 18000 });
  await page.evaluate(() => {
    const connect = AudioNode.prototype.connect;
    AudioNode.prototype.connect = function (destination, ...options) {
      const result = connect.call(this, destination, ...options);
      if (destination === this.context.destination) {
        // Copy the app's own master signal. The visitor's normal destination,
        // cue timing and gain remain part of the original audio graph.
        window.__portalEvidenceAudio = { master: this, context: this.context };
        AudioNode.prototype.connect = connect;
      }
      return result;
    };
  });
  await page.click('#pair-open');
  await page.waitForSelector('#pair-panel[open] #pair-content:not([hidden])');
  const code = await page.evaluate(() => document.querySelector('#pair-code').textContent.trim());
  await page.click('#pair-panel [data-close]');
  if (!/^[A-Z2-9]{4}-[A-Z2-9]{4}$/.test(code)) throw new Error('Pairing code was unavailable.');
  return code;
}

export async function joinPhone(page, { url, code }) {
  await page.goto(url);
  await page.waitForSelector('#open-pair');
  await page.click('#open-pair');
  await page.fill('#pair-code', code);
  await page.click('#connect');
  await page.waitForSelector('#open-pair[data-status=online]', { timeout: 18000 });
  await page.waitForFunction(() => document.querySelector('#photo').naturalWidth > 0);
}

export async function album(page) {
  if (await page.evaluate(() => document.querySelector('#viewer').dataset.quiet === 'true')) {
    const { x, y } = await center(page, '#photo');
    await page.mouse.click(x, y);
  }
  await page.click('#open-album');
  await page.waitForSelector('#album[open]');
}

export async function selectFile(page, path) {
  await album(page);
  const pending = page.waitForFileChooser({ timeout: 10000 });
  await page.click('#choose-file');
  const chooser = await pending;
  await chooser.setFiles(path);
  await page.waitForFunction(() => !document.querySelector('#album').open && document.querySelector('#photo').naturalWidth > 0);
  await page.waitForFunction(() => !document.querySelector('#send').disabled && document.querySelector('#send').textContent === '投送到空间');
}

export async function selectSample(page, title) {
  await album(page);
  const selector = '#sample-grid button[aria-label=' + JSON.stringify(title) + ']';
  await sleep(740);
  await page.click(selector);
  await page.waitForFunction(t => !document.querySelector('#album').open && document.querySelector('#photo').alt === t, title);
  await page.waitForFunction(() => !document.querySelector('#send').disabled && document.querySelector('#send').textContent === '投送到空间');
}

export async function center(page, selector) {
  return page.evaluate(s => {
    const box = document.querySelector(s).getBoundingClientRect();
    return { x: box.x + box.width / 2, y: box.y + box.height / 2 };
  }, selector);
}

// Page-owned credentials stay inside this anonymous test's tab. Keep only the
// public photo hash and reconstruction facts from the relay acknowledgement.
export async function state(page) {
  return page.evaluate(async () => {
    const session = JSON.parse(sessionStorage.getItem('photo-portal.viewer.v1'));
    const response = await fetch('/api/sessions/' + session.id + '/events?after=0&wait=0', {
      headers: { Authorization: 'Bearer ' + session.viewerToken }, cache: 'no-store',
    });
    if (!response.ok) throw new Error('Relay acknowledgement unavailable');
    const { seq, state } = await response.json();
    const { status, source, sampleId, error } = state.reconstruction;
    return { seq, phase: state.phase, sha256: state.photo?.sha256, width: state.photo?.width,
      height: state.photo?.height, status, source, sampleId, error };
  });
}

export async function collectGenerated(page) {
  await page.waitForFunction(() => {
    const studio = document.querySelector('#studio');
    return studio.dataset.render === 'gaussian' || !document.querySelector('#retry').hidden;
  }, undefined, { timeout: 140000 });
  return state(page);
}

export async function imageSignature(page, selector) {
  return page.evaluate(s => {
    const image = document.querySelector(s);
    const canvas = document.createElement('canvas');
    canvas.width = 32; canvas.height = 24;
    const ctx = canvas.getContext('2d');
    ctx.drawImage(image, 0, 0, 32, 24);
    return Array.from(ctx.getImageData(0, 0, 32, 24).data);
  }, selector);
}

export async function touchDrag(page) {
  const { x, y } = await center(page, '#photo');
  const touch = (type, at) => page.cdp('Input.dispatchTouchEvent', {
    type, touchPoints: at === null ? [] : [{ x: at, y, id: 4, radiusX: 5, radiusY: 5 }],
  });
  await touch('touchStart', x - 42);
  for (let i = 1; i <= 14; i++) {
    await touch('touchMove', x - 42 + i * 15);
    await sleep(38);
  }
  await touch('touchEnd', null);
}

export async function waitForStage(page, title) {
  await page.waitForFunction(t => document.querySelector('#scene-title').textContent === t &&
    document.querySelector('#studio').dataset.phase === 'staged' && document.querySelector('#poster').naturalWidth > 0,
  title, { timeout: 25000 });
}

export async function screenshot(page, path) {
  if (await page.evaluate(() => !!location.hash || !!document.querySelector('#pair-panel[open], #pair[open]'))) {
    throw new Error('Pairing UI must be closed before a screenshot.');
  }
  await page.screenshot({ path });
}

export async function startAudio(page) {
  return page.evaluate(async () => {
    const audio = window.__portalEvidenceAudio;
    if (!audio || audio.context.state !== 'running') throw new Error('Page master audio signal is unavailable.');
    // A MediaRecorder can omit leading silence from the page's master. An
    // AudioWorklet copies every stereo sample with its original context frame.
    const code = `class Capture extends AudioWorkletProcessor {
      constructor() { super(); this.left = []; this.right = []; this.first = null;
        this.port.onmessage = () => { this.flush(); this.port.postMessage({done:true}); this.stopped=true; }; }
      flush() { if (this.first===null) return;
        const left = Float32Array.from(this.left), right = Float32Array.from(this.right);
        this.port.postMessage({first:this.first,left,right}, [left.buffer,right.buffer]);
        this.left = []; this.right = []; this.first = null; }
      process(inputs, outputs) { if (this.stopped) return false;
        if (this.next!==undefined && currentFrame!==this.next) this.flush();
        if (this.first===null) this.first=currentFrame;
        const input=inputs[0], n=outputs[0][0].length;
        for(let i=0;i<n;i++){this.left.push(input[0]?.[i] ?? 0);this.right.push(input[1]?.[i] ?? input[0]?.[i] ?? 0);}
        this.next=currentFrame+n;
        if(this.left.length>=4096) this.flush();
        return true;
      }}; registerProcessor('portal-evidence-pcm', Capture);`;
    const url = URL.createObjectURL(new Blob([code], { type: 'application/javascript' }));
    try { await audio.context.audioWorklet.addModule(url); } finally { URL.revokeObjectURL(url); }
    const node = new AudioWorkletNode(audio.context, 'portal-evidence-pcm', {
      numberOfInputs: 1, numberOfOutputs: 1, outputChannelCount: [2], channelCountMode: 'explicit', channelCount: 2,
    });
    audio.parts = [];
    audio.node = node;
    const first = new Promise(resolve => { audio.first = resolve; });
    node.port.onmessage = event => {
      if (event.data.done) { audio.done(); return; }
      audio.parts.push(event.data);
      if (audio.parts.length === 3) {
        const stamp = audio.context.getOutputTimestamp();
        const epoch = (performance.timeOrigin + stamp.performanceTime) / 1000;
        audio.first(epoch + audio.parts[0].first / audio.context.sampleRate - stamp.contextTime);
      }
    };
    audio.master.connect(node);
    // The worklet outputs digital silence. Only the pre-existing master path is audible.
    node.connect(audio.context.destination);
    return first;
  });
}

export async function stopAudio(page, path) {
  const info = await page.evaluate(async () => {
    const audio = window.__portalEvidenceAudio;
    await new Promise(resolve => { audio.done = resolve; audio.node.port.postMessage('stop'); });
    audio.master.disconnect(audio.node);
    audio.node.disconnect();
    const first = audio.parts[0].first;
    const last = audio.parts.at(-1);
    const frames = last.first + last.left.length - first;
    const gaps = [];
    audio.parts.slice(1).forEach((part, i) => {
      const previous = audio.parts[i].first + audio.parts[i].left.length;
      if (part.first !== previous) gaps.push({ offset: previous-first, frames: part.first-previous });
    });
    return { chunks: audio.parts.length, frames, rate: audio.context.sampleRate, gaps };
  });
  const wav = Buffer.alloc(44 + info.frames * 4);
  wav.write('RIFF'); wav.writeUInt32LE(wav.length - 8, 4); wav.write('WAVEfmt ', 8); wav.writeUInt32LE(16, 16);
  wav.writeUInt16LE(1, 20); wav.writeUInt16LE(2, 22); wav.writeUInt32LE(info.rate, 24);
  wav.writeUInt32LE(info.rate * 4, 28); wav.writeUInt16LE(4, 32); wav.writeUInt16LE(16, 34);
  wav.write('data', 36); wav.writeUInt32LE(wav.length - 44, 40);
  for (let start = 0; start < info.chunks; start += 8) {
    const encoded = await page.evaluate(start => {
      const parts = window.__portalEvidenceAudio.parts.slice(start, start + 8);
      const toSample = v => Math.round(Math.min(1, Math.max(-1, v)) * 32767);
      const end = parts.at(-1);
      const bytes = new Uint8Array((end.first + end.left.length - parts[0].first) * 4);
      const view = new DataView(bytes.buffer);
      for (const part of parts) {
        const base = (part.first - parts[0].first) * 4;
        for (let i = 0; i < part.left.length; i++) {
          view.setInt16(base + i * 4, toSample(part.left[i]), true);
          view.setInt16(base + i * 4 + 2, toSample(part.right[i]), true);
        }
      }
      let data = '';
      for (let i = 0; i < bytes.length; i += 16384) data += String.fromCharCode(...bytes.subarray(i, i + 16384));
      return { data: btoa(data), offset: parts[0].first - window.__portalEvidenceAudio.parts[0].first };
    }, start);
    Buffer.from(encoded.data, 'base64').copy(wav, 44 + encoded.offset * 4);
  }
  await writeFile(path, wav, { mode: 0o600 });
  return info;
}

export async function capture(page, options) {
  const { directory, maxMs = 65000 } = options;
  const frames = [];
  await mkdir(directory, { recursive: true, mode: 0o700 });
  await page.cdp('Page.enable');
  await page.events();
  const started = Date.now();
  const deadline = started + maxMs;
  const stop = join(directory, 'stop');
  try {
    while (Date.now() < deadline) {
      if (await access(stop).then(() => true, () => false)) break;
      // Ego's Page wrapper reserves sessionId. Rearm after the compositor
      // supplies a frame to avoid passing its acknowledgement as a CDP target.
      await page.cdp('Page.startScreencast', { format: 'jpeg', quality: 88, everyNthFrame: 1 });
      let found = false;
      for (let i = 0; i < 18 && !found; i++) {
        const events = await page.events();
        for (const event of events) {
          if (event.method !== 'Page.screencastFrame') continue;
          found = true;
          const { data, metadata } = event.params;
          const t = metadata.timestamp;
          if (frames.length && t - frames.at(-1).t < 0.029) continue;
          const safe = await page.evaluate(() => !location.hash && !document.querySelector('#pair-panel[open], #pair[open]'));
          if (!safe) throw new Error('Pairing UI was visible. Recording stopped before saving this frame.');
          const file = String(frames.length).padStart(5, '0') + '.jpg';
          await writeFile(join(directory, file), Buffer.from(data, 'base64'), { mode: 0o600 });
          const frame = { file, t };
          if (options.scene) {
            // The CSS box moves independently of the source camera. It locates
            // samples in the captured pixels without supplying their colors.
            const geometry = await page.evaluate(() => {
              const r = document.querySelector('#scene').getBoundingClientRect();
              return { box: [r.x, r.y, r.width, r.height], phase: document.querySelector('#studio').dataset.phase };
            });
            Object.assign(frame, geometry);
          }
          frames.push(frame);
        }
        if (!found) await sleep(4);
      }
      await page.cdp('Page.stopScreencast');
      if (frames.length === 1) await writeFile(join(directory, 'active'), '');
      await sleep(7);
    }
  } finally {
    await page.cdp('Page.stopScreencast').catch(() => {});
    await writeFile(join(directory, 'frames.json'), JSON.stringify(frames));
  }
  if (!frames.length) throw new Error('Compositor produced no timestamped frames.');
  return { count: frames.length, start: frames[0].t, end: frames.at(-1).t };
}
