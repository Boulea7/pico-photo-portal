// Node.js + FFmpeg. Every note, drum and environmental sound starts in this file.
import { mkdirSync, renameSync, rmSync } from "node:fs";
import { resolve, join } from "node:path";
import { fileURLToPath } from "node:url";
import { spawnSync } from "node:child_process";

const rate = 44100;
const tau = 2 * Math.PI;
const out = process.argv[2] ? resolve(process.argv[2]) : fileURLToPath(new URL("../assets/audio", import.meta.url));
mkdirSync(out, { recursive: true });

function random(seed) {
  return () => {
    seed = (Math.imul(seed, 1664525) + 1013904223) >>> 0;
    return seed / 4294967296;
  };
}

// Ratios, relative levels and damping per partial. The dark, detuned tines and
// short pizzicato releases give the autumn and winter parts different attacks.
const instruments = {
  guitar: { ratios: [1, 2.001, 3.002, 4.005, 5.007, 6.012], levels: [1, .47, .19, .11, .075, .045], decay: [1.45, 2.3, 3.8, 4.8, 6.5, 9], attack: .008, release: .22 },
  bass: { ratios: [1, 2, 3.002, 4.006, 5.01], levels: [.9, .54, .18, .09, .035], decay: [1.4, 2.8, 5, 7, 10], attack: .02, release: .14 },
  tines: { ratios: [1, 1.0023, 1.999, 3.008, 4.008, 7.011], levels: [.76, .23, .25, .16, .095, .035], decay: [.8, .85, 1.6, 3.1, 4, 6], attack: .016, release: .31 },
  mallet: { ratios: [1, 1.0015, 3.98, 6.91], levels: [.82, .17, .16, .034], decay: [1.4, 1.5, 3.8, 7.5], attack: .013, release: .32 },
  pizz: { ratios: [1, 2.002, 3.005, 4.009, 5.015], levels: [1, .42, .23, .085, .03], decay: [3.7, 6.5, 8, 10, 14], attack: .009, release: .17 },
  air: { ratios: [1, 1.0012, 2, 3, 5], levels: [.67, .31, .13, .17, .045], decay: [.05, .06, .27, .48, .8], attack: .47, release: .86 },
  wood: { ratios: [1, 1.994, 3.23, 4.28], levels: [1, .24, .1, .045], decay: [14, 21, 28, 38], attack: .011, release: .08 },
};

class Mix {
  constructor(seconds, seed, looping = true) {
    this.frames = Math.round(seconds * rate);
    this.left = new Float32Array(this.frames);
    this.right = new Float32Array(this.frames);
    this.rng = random(seed);
    this.looping = looping;
  }

  add(at, data, level, pan) {
    const angle = (1 + pan) * Math.PI / 4;
    const left = level * Math.cos(angle), right = level * Math.sin(angle);
    let pos = Math.round(at * rate);
    if (this.looping) pos = (pos + this.frames) % this.frames;
    for (let i = 0; i < data.length; i++, pos++) {
      if (pos >= this.frames) { if (!this.looping) break; pos = 0; }
      if (pos < 0) continue;
      this.left[pos] += left * data[i];
      this.right[pos] += right * data[i];
    }
  }

  note(at, midi, gate, voice, level, pan = 0) {
    const shape = instruments[voice];
    const signal = new Float32Array(Math.ceil((gate + shape.release) * rate));
    const detune = 1 + (this.rng() - .5) * .0015;
    const hz = 440 * 2 ** ((midi - 69) / 12) * detune;
    for (let k = 0; k < shape.ratios.length; k++) {
      const phase = (this.rng() - .5) * .35;
      const omega = tau * hz * shape.ratios[k] / rate;
      const radius = Math.exp(-shape.decay[k] / rate);
      const a = 2 * radius * Math.cos(omega), b = radius * radius;
      let past = shape.levels[k] * Math.sin(phase - omega) / radius;
      let sample = shape.levels[k] * Math.sin(phase);
      for (let i = 0; i < signal.length; i++) {
        signal[i] += sample;
        const next = a * sample - b * past;
        past = sample;
        sample = next;
      }
    }
    const attack = shape.attack * rate, hold = gate * rate, release = shape.release * rate;
    for (let i = 0; i < signal.length; i++) {
      if (i < attack) {
        const t = i / attack;
        signal[i] *= t * t * (3 - 2 * t);
      }
      if (i > hold) {
        const t = (i - hold) / release;
        signal[i] *= Math.max(0, 1 - t * t * (3 - 2 * t));
      }
    }
    this.add(at, signal, level, pan);
  }

  drum(at, type, level, pan = 0) {
    const brush = type === "brush", kick = type === "kick";
    const length = kick ? .23 : brush ? .25 : .09;
    const signal = new Float32Array(Math.ceil(length * rate));
    let phase = 0, low = 0, high = 0;
    const fast = 1 - Math.exp(-tau * (brush ? 3500 : 6100) / rate);
    const slow = 1 - Math.exp(-tau * (brush ? 470 : 2100) / rate);
    for (let i = 0; i < signal.length; i++) {
      const t = i / rate;
      let sample;
      if (kick) {
        phase += tau * (58 + 49 * Math.exp(-32 * t)) / rate;
        sample = Math.exp(-18 * t) * (Math.sin(phase) + .15 * Math.sin(2 * phase));
      } else {
        const noise = 2 * this.rng() - 1;
        low += slow * (noise - low);
        high += fast * (noise - high);
        sample = (high - low) * Math.exp(-(brush ? 17 : 43) * t);
        if (brush) sample += .043 * Math.sin(tau * 192 * t) * Math.exp(-28 * t);
      }
      const attack = brush ? .024 : .005;
      signal[i] = sample * Math.min(1, t / attack) * Math.min(1, (length - t) / .025);
    }
    this.add(at, signal, level, pan);
  }

  breeze(type) {
    // Warm the two filters on the end of the same noise period. Their state and
    // the slow gust envelope then continue naturally across the loop boundary.
    const settings = {
      falls: [120, 3600, .039, 3], leaves: [800, 3800, .017, 5],
      snow: [95, 1300, .019, 3], pass: [150, 1900, .055, 2],
    };
    const [lowHz, highHz, level, gusts] = settings[type];
    const lowAlpha = 1 - Math.exp(-tau * lowHz / rate);
    const highAlpha = 1 - Math.exp(-tau * highHz / rate);
    const noise = new Float32Array(this.frames);
    for (let track = 0; track < 3; track++) {
      for (let i = 0; i < noise.length; i++) noise[i] = 2 * this.rng() - 1;
      let low = 0, high = 0;
      for (let i = -4096; i < this.frames; i++) {
        const x = noise[i < 0 ? this.frames + i : i];
        low += lowAlpha * (x - low);
        high += highAlpha * (x - high);
        if (i < 0) continue;
        const u = tau * i / this.frames;
        const gust = .74 + .18 * Math.sin(u * gusts + .4) + .08 * Math.sin(u * (gusts + 2));
        const y = level * gust * (high - low);
        if (track !== 2) this.left[i] += y * (track === 0 ? .8 : .46);
        if (track !== 1) this.right[i] += y * (track === 0 ? .8 : .46);
      }
    }
  }

  room(scale) {
    const originalL = this.left.slice(), originalR = this.right.slice();
    for (const [ms, level] of [[17, .065], [41, .05], [73, .035], [109, .026], [166, .018]]) {
      const delayL = Math.round(rate * ms / 1000);
      const delayR = Math.round(rate * (ms + 4) / 1000);
      let readL = this.frames - delayL, readR = this.frames - delayR;
      for (let i = 0; i < this.frames; i++) {
        this.left[i] += originalR[readL++] * level * scale;
        this.right[i] += originalL[readR++] * level * scale;
        if (readL === this.frames) readL = 0;
        if (readR === this.frames) readR = 0;
      }
    }
  }
}

function strum(mix, at, notes, hold, amplitude, pan, down = true) {
  const order = down ? notes : notes.slice().reverse();
  order.forEach((pitch, i) => {
    mix.note(at + i * .014, pitch, hold, "guitar", amplitude * (.88 + mix.rng() * .22), pan + i * .013);
  });
}

function melody(mix, bars, beat, beatsPerBar, voice, level, pan) {
  bars.forEach((events, bar) => {
    for (const [offset, pitch, length] of events) {
      mix.note((bar * beatsPerBar + offset) * beat, pitch, length * beat, voice,
        level * (.9 + mix.rng() * .2), pan);
    }
  });
}

function waterfall() {
  const beat = 60 / 88, mix = new Mix(32 * beat, 1309);
  // Open-D fingerpicking. The thumb alternates the bass while a second guitar
  // answers with a short phrase on the upper strings.
  const chords = [
    [50, 57, 62, 64, 66], [43, 55, 59, 62, 64], [47, 54, 57, 62, 66], [45, 52, 57, 59, 64],
    [42, 57, 62, 64, 66], [43, 55, 59, 62, 66], [40, 55, 59, 62, 64], [45, 52, 57, 61, 66],
  ];
  chords.forEach(([root, ...upper], i) => {
    const at = i * 4 * beat;
    mix.note(at, root, beat * 1.52, "guitar", .61, -.17);
    mix.note(at + beat * .53, upper[1], beat * .73, "guitar", .29, -.13);
    strum(mix, at + beat * 1.08, upper, beat * .84, .19, -.19);
    mix.note(at + beat * 2.01, root + (i % 3 === 2 ? 0 : 7), beat, "guitar", .46, -.13);
    mix.note(at + beat * 2.53, upper[2], beat * .62, "guitar", .25, -.13);
    strum(mix, at + beat * (i % 2 === 0 ? 3.02 : 3.45), upper.slice(1), beat * .48, .16, -.12, false);
    for (const pulse of [0, 2.53]) mix.drum(at + pulse * beat, "kick", pulse ? .14 : .19);
    for (const pulse of [1.02, 3.01]) mix.drum(at + pulse * beat, "brush", .2, .17);
    for (const pulse of [.51, 1.52, 2.51, 3.5]) mix.drum(at + pulse * beat, "shaker", .092, .26);
  });
  melody(mix, [
    [[.51, 66, .65], [1.6, 69, .6], [2.82, 64, .76]], [[.52, 64, .48], [1.1, 62, 1.72]],
    [[0, 66, .8], [1.54, 69, .44], [2.02, 71, .78], [3.25, 69, .55]], [[.5, 64, 1], [2.12, 61, 1.1]],
    [[.52, 66, .68], [1.59, 69, .51], [2.76, 73, .9]], [[.15, 71, .76], [1.48, 69, .5], [2.52, 66, 1]],
    [[0, 67, .75], [1.55, 64, .58], [2.52, 62, .65]], [[.5, 61, .74], [2.04, 64, 1.35]],
  ], beat, 4, "guitar", .42, .23);
  mix.breeze("falls");
  mix.room(.9);
  return mix;
}

function autumn() {
  const beat = 60 / 96, mix = new Mix(32 * beat, 2741);
  // A softly swung trio in E-flat. Chord tones move separately against a
  // two-feel upright bass and brushed backbeat.
  const harmony = [
    [39, 55, 58, 62, 65], [36, 55, 58, 62, 63], [41, 56, 60, 63, 67], [34, 56, 62, 67, 72],
    [39, 55, 60, 62, 65], [43, 53, 58, 62, 65], [41, 56, 60, 63, 67], [34, 56, 62, 65, 67],
  ];
  harmony.forEach(([root, ...chord], i) => {
    const at = i * 4 * beat;
    mix.note(at + .009, root, beat * 1.3, "bass", .65, -.08);
    mix.note(at + beat * 2.015, root + (i === 7 ? 4 : 7), beat * .86, "bass", .49, -.08);
    if (i % 2) mix.note(at + 3.5 * beat, harmony[(i + 1) % 8][0] - 1 + 12, beat * .35, "bass", .29, -.08);
    const rhythm = i % 2 ? [[.02, .79], [2.67, .78]] : [[.66, .88], [2.14, .42], [3.65, .32]];
    for (const [offset, hold] of rhythm) {
      chord.forEach((pitch, n) => mix.note(at + beat * offset + n * .009, pitch, beat * hold, "tines", .18, -.19 + n * .022));
    }
    for (let pulse = 0; pulse < 4; pulse++) {
      mix.drum(at + beat * (pulse + .04), "brush", pulse % 2 ? .29 : .13, .22);
      if (pulse % 2) mix.drum(at + beat * (pulse + .67), "shaker", .093, .13);
    }
  });
  melody(mix, [
    [[.68, 67, .64], [1.67, 70, .49], [2.68, 65, .81]], [[.04, 63, 1.33], [2.67, 62, .67]],
    [[.67, 65, .54], [1.67, 68, .72], [3.06, 67, .62]], [[.02, 62, .82], [1.69, 60, 1.13]],
    [[.68, 67, .59], [1.67, 70, .49], [2.68, 72, .79]], [[.02, 70, .8], [1.7, 65, 1.18]],
    [[.67, 68, .56], [1.68, 67, .48], [2.67, 63, .81]], [[.02, 62, 1.06], [2.65, 65, .83]],
  ], beat, 4, "mallet", .31, .18);
  mix.breeze("leaves");
  mix.room(.78);
  return mix;
}

function snow() {
  const beat = 60 / 80, mix = new Mix(24 * beat, 3629);
  const chords = [
    [40, 55, 59, 66], [48, 55, 59, 64], [45, 55, 60, 64], [50, 57, 62, 67],
    [40, 54, 59, 67], [48, 55, 62, 64], [43, 55, 59, 62], [47, 54, 57, 63],
  ];
  chords.forEach(([root, low, mid, high], i) => {
    const at = i * 3 * beat;
    mix.note(at, root, beat * .95, "pizz", .51, -.09);
    mix.note(at + beat * .53, low, beat * .52, "pizz", .3, -.19);
    mix.note(at + beat * 1.04, mid, beat * .59, "pizz", .3, .13);
    if (i % 2 === 0) mix.note(at + beat * 2.03, high, beat * .55, "pizz", .32, -.04);
    else {
      mix.note(at + beat * 1.99, low, beat * .37, "pizz", .21, -.14);
      mix.note(at + beat * 2.52, mid, beat * .36, "pizz", .24, .1);
    }
  });
  melody(mix, [
    [[1.52, 71, .68]], [[.04, 67, .68], [1.52, 64, .9]], [[1.51, 69, .68]], [[.55, 66, 1.01]],
    [[1.52, 71, .49], [2.48, 74, .36]], [[.05, 72, .81], [1.52, 67, .9]],
    [[1.5, 62, 1.04]], [[.52, 66, .72], [2.02, 63, .57]],
  ], beat, 3, "pizz", .32, .18);
  mix.breeze("snow");
  mix.room(1.65);
  return mix;
}

function georgia() {
  const beat = 60 / 72, mix = new Mix(18 * beat, 4889);
  // Slow open fifths and mountain air, with long gaps between the upper notes.
  const roots = [45, 43, 50, 45, 47, 52];
  roots.forEach((root, i) => {
    const at = i * 3 * beat;
    mix.note(at - .12, root - 12, 2.45 * beat, "air", .29, -.11);
    mix.note(at + .05, root + 7, 2.17 * beat, "air", .105, .12);
    mix.note(at + .22 * beat, root + 12, .75 * beat, "guitar", .28, -.21);
    if (i % 2 === 0) mix.note(at + 1.64 * beat, root + 19, .72 * beat, "guitar", .15, .16);
  });
  melody(mix, [
    [[1.22, 64, .94]], [[.45, 62, 1.38]], [[1.02, 69, 1.1]],
    [[1.45, 64, 1.01]], [[.5, 66, .89], [2.08, 62, .63]], [[.55, 59, 1.44]],
  ], beat, 3, "mallet", .21, .16);
  mix.breeze("pass");
  mix.room(2.05);
  return mix;
}

function tactile(releasing) {
  const mix = new Mix(releasing ? .43 : .34, releasing ? 5233 : 6871, false);
  mix.note(.004, releasing ? 69 : 62, .088, "wood", .8);
  mix.note(releasing ? .076 : .054, releasing ? 62 : 69, .082, "wood", .5);
  mix.drum(.004, "brush", .045);
  return mix;
}

function encode(name, mix, targetRms, peakLimit, mono = false) {
  let peak = 0, power = 0;
  for (let i = 0; i < mix.frames; i++) {
    const l = mix.left[i], r = mix.right[i];
    peak = Math.max(peak, Math.abs(l), Math.abs(r));
    power += l * l + r * r;
  }
  const gain = Math.min(peakLimit / peak, targetRms / Math.sqrt(power / (2 * mix.frames)));
  const channels = mono ? 1 : 2;
  const pcm = Buffer.alloc(mix.frames * channels * 4);
  let offset = 0;
  for (let i = 0; i < mix.frames; i++) {
    offset = pcm.writeFloatLE(gain * mix.left[i], offset);
    if (!mono) offset = pcm.writeFloatLE(gain * mix.right[i], offset);
  }
  const destination = join(out, name + ".m4a");
  const partial = join(out, "." + name + "-" + process.pid + ".m4a");
  try {
    const result = spawnSync("ffmpeg", ["-hide_banner", "-loglevel", "error", "-y",
      "-f", "f32le", "-ar", String(rate), "-ac", String(channels), "-i", "pipe:0",
      "-map_metadata", "-1", "-c:a", "aac", "-profile:a", "aac_low", "-b:a", mono ? "64k" : "80k",
      "-movflags", "+faststart", "-fflags", "+bitexact", "-flags:a", "+bitexact", partial],
      { input: pcm, encoding: "utf8", maxBuffer: 1024 * 1024 });
    if (result.error) throw result.error;
    if (result.status !== 0) throw new Error(result.stderr || "FFmpeg failed");
    renameSync(partial, destination);
  } finally { rmSync(partial, { force: true }); }
  console.log(name + ": " + (mix.frames / rate).toFixed(3) + " s");
}

encode("waterfall", waterfall(), .089, .58);
encode("autumn", autumn(), .084, .56);
encode("snow", snow(), .074, .54);
encode("georgia", georgia(), .072, .52);
encode("grab", tactile(false), .037, .17, true);
encode("release", tactile(true), .034, .16, true);
