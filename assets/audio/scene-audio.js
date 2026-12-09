// Exact musical periods in seconds. AAC decoders may expose trailing packet padding.
const periods = new Map([
  ["waterfall", 32 * 60 / 88], ["autumn", 20], ["snow", 18], ["georgia", 15],
]);
const cues = new Set(["grab", "release"]);
const muteKey = "portal.audio.muted";
const fadeTime = 0.65;

function savedMute() {
  try { return globalThis.localStorage?.getItem(muteKey) === "1"; }
  catch { return false; }
}

export function createSceneAudio() {
  let muted = savedMute();
  let unlocked = false;
  let active = true;
  let onPage = true;
  let disposed = false;
  let desired = null;
  let context, master, music, pendingSuspension;
  let revision = 0;
  let lastCue = -Infinity;
  const decoded = new Map();
  const voices = new Set();
  const oneShots = new Set();
  const doc = globalThis.document;

  const allowed = () => unlocked && active && onPage && !doc?.hidden && !muted && !disposed;

  function buffer(id) {
    let pending = decoded.get(id);
    if (!pending) {
      const url = new URL(id + ".m4a", import.meta.url);
      pending = fetch(url)
        .then(response => {
          if (!response.ok) throw new Error("Audio HTTP " + response.status);
          return response.arrayBuffer();
        })
        .then(bytes => context.decodeAudioData(bytes))
        .catch(error => { decoded.delete(id); throw error; });
      decoded.set(id, pending);
    }
    return pending;
  }

  function remove(voice) {
    if (!voices.delete(voice)) return;
    clearTimeout(voice.stopTimer);
    voice.source.stop();
    voice.source.disconnect();
    voice.gain.disconnect();
  }

  function gainAt(voice, time) {
    const t = Math.max(0, Math.min(1, (time - voice.start) / voice.duration));
    const smooth = t * t * (3 - 2 * t);
    return Math.sqrt((1 - smooth) * voice.from ** 2 + smooth * voice.to ** 2);
  }

  function fade(voice, target, seconds) {
    const now = context.currentTime;
    if (voice.to === target && now + seconds >= voice.start + voice.duration) return;
    clearTimeout(voice.stopTimer);
    voice.from = gainAt(voice, now);
    voice.to = target;
    voice.start = now;
    voice.duration = seconds;
    const param = voice.gain.gain;
    param.cancelScheduledValues(now);
    param.setValueAtTime(voice.from, now);
    for (let i = 1; i <= 12; i++) {
      const at = now + seconds * i / 12;
      param.linearRampToValueAtTime(gainAt(voice, at), at);
    }
    if (target === 0) voice.stopTimer = setTimeout(() => remove(voice), 1000 * seconds + 40);
  }

  async function sync() {
    const token = ++revision;
    if (!context || context.state !== "running") return;
    if (!allowed() || !desired) {
      for (const voice of voices) fade(voice, 0, muted ? 0.08 : fadeTime);
      return;
    }
    const id = desired;
    let selected = [...voices].find(voice => voice.id === id);
    if (!selected) {
      let data;
      try { data = await buffer(id); }
      catch {
        if (token === revision) for (const voice of voices) fade(voice, 0, fadeTime);
        return;
      }
      if (token !== revision || !allowed() || context.state !== "running") return;
      const source = context.createBufferSource();
      const gain = context.createGain();
      source.buffer = data;
      source.loop = true;
      source.loopEnd = Math.min(data.duration, periods.get(id));
      gain.gain.value = 0;
      source.connect(gain).connect(music);
      selected = { id, source, gain, from: 0, to: 0, start: 0, duration: 0.01 };
      voices.add(selected);
      source.start();
    }
    for (const voice of voices) fade(voice, voice === selected ? 1 : 0, fadeTime);
  }

  function restore() {
    if (!allowed()) return Promise.resolve(false);
    const Audio = globalThis.AudioContext || globalThis.webkitAudioContext;
    if (!Audio) return Promise.resolve(false);
    try {
      if (!context) {
        context = new Audio({ latencyHint: "interactive" });
        master = context.createGain();
        master.connect(context.destination);
        music = context.createGain();
        music.gain.value = 0.62;
        music.connect(master);
        context.onstatechange = () => {
          if (context.state === "running" && !disposed) void sync();
        };
      }
      const now = context.currentTime;
      master.gain.cancelScheduledValues(now);
      master.gain.setTargetAtTime(1, now, 0.012);
      const resumed = pendingSuspension
        ? pendingSuspension.then(() => { if (allowed()) return context.resume(); })
        : context.resume();
      return resumed.then(() => {
        if (!allowed() || context.state !== "running") return false;
        void sync();
        for (const cue of cues) void buffer(cue).catch(() => {});
        return true;
      }, () => false);
    } catch { return Promise.resolve(false); }
  }

  function suspend() {
    revision++;
    for (const voice of voices) remove(voice);
    for (const source of oneShots) source.stop();
    if (context && context.state !== "closed") {
      const suspension = context.suspend().catch(() => {});
      pendingSuspension = suspension;
      void suspension.then(() => {
        if (pendingSuspension === suspension) pendingSuspension = undefined;
      });
    }
  }

  function visibility() {
    if (onPage && !doc?.hidden && active) void restore();
    else suspend();
  }
  const pageHide = () => { onPage = false; visibility(); };
  const pageShow = () => { onPage = true; visibility(); };
  doc?.addEventListener("visibilitychange", visibility);
  globalThis.addEventListener?.("pagehide", pageHide);
  globalThis.addEventListener?.("pageshow", pageShow);

  return {
    get muted() { return muted; },

    // Call from the visitor's tap, key press or XR selection.
    unlock() {
      if (disposed) return Promise.resolve(false);
      unlocked = true;
      return restore();
    },

    setScene(id) {
      desired = periods.has(id) ? id : null;
      void sync();
    },

    setActive(value) {
      active = Boolean(value);
      visibility();
    },

    setMuted(value) {
      muted = Boolean(value);
      try { globalThis.localStorage?.setItem(muteKey, muted ? "1" : "0"); } catch {}
      if (muted) {
        if (context) master.gain.setTargetAtTime(0, context.currentTime, 0.012);
        void sync();
      } else void restore();
    },

    async cue(name, pan = 0) {
      if (!cues.has(name) || !allowed() || context?.state !== "running") return;
      const requested = context.currentTime;
      if (requested - lastCue < 0.09) return;
      lastCue = requested;
      let data;
      try { data = await buffer(name); } catch { return; }
      if (!allowed() || context.state !== "running" || context.currentTime - requested > 0.15) return;
      const source = context.createBufferSource();
      const level = context.createGain();
      source.buffer = data;
      level.gain.value = 0.72;
      source.connect(level);
      const panner = context.createStereoPanner?.();
      if (panner) {
        panner.pan.value = Number.isFinite(pan) ? 0.32 * Math.max(-1, Math.min(1, pan)) : 0;
        level.connect(panner).connect(master);
      } else level.connect(master);
      oneShots.add(source);
      source.onended = () => {
        oneShots.delete(source);
        source.disconnect(); level.disconnect(); panner?.disconnect();
      };
      source.start();
    },

    dispose() {
      if (disposed) return;
      disposed = true;
      doc?.removeEventListener("visibilitychange", visibility);
      globalThis.removeEventListener?.("pagehide", pageHide);
      globalThis.removeEventListener?.("pageshow", pageShow);
      suspend();
      decoded.clear();
      if (context && context.state !== "closed") {
        context.onstatechange = null;
        void context.close().catch(() => {});
      }
    },
  };
}
