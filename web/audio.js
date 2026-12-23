import { decode, encode, message, requireValid } from "./wire.js";

const algorithm = { name: "ECDH", namedCurve: "P-256" };
const baseLead = .10;
const maxBuffer = 1.5;
const minRate = .97;
// Include the incoming 40 ms block even at the slowest playback speed.
const maxLead = maxBuffer - .04 / minRate;
const waitThresholds = [100, 300, 600, 1000];
export const micStates = new Map([
  ["ok", "Microphone active"],
  ["unchecked", "Microphone active · mute status unknown"],
  ["starting", "Starting microphone…"],
  ["muted", "Android has silenced the microphone"],
  ["stalled", "The phone’s microphone stopped sending sound"],
  ["error", "Microphone unavailable · restart on the phone"],
]);

const steps = [
  7,8,9,10,11,12,13,14,16,17,19,21,23,25,28,31,34,37,41,45,50,55,60,66,73,80,88,
  97,107,118,130,143,157,173,190,209,230,253,279,307,337,371,408,449,494,544,598,658,
  724,796,876,963,1060,1166,1282,1411,1552,1707,1878,2066,2272,2499,2749,3024,3327,
  3660,4026,4428,4871,5358,5894,6484,7132,7845,8630,9493,10442,11487,12635,13899,
  15289,16818,18500,20350,22385,24623,27086,29794,32767,
];
const change = [-1,-1,-1,-1,2,4,6,8];

// One self-contained 40 ms IMA block. There is no state across packets.
function decodePcm(block, pcm) {
  const view = new DataView(block);
  let sample = view.getInt16(0, true), index = view.getUint8(2);
  requireValid(block.byteLength === 324 && index <= 88 && view.getUint8(3) === 0);
  pcm[0] = sample / 32768;
  let peak = Math.abs(sample);
  for (let i = 1; i < pcm.length; i++) {
    const byte = view.getUint8(4 + ((i - 1) >> 1));
    const code = i % 2 ? byte & 15 : byte >> 4;
    const step = steps[index];
    let delta = step >> 3;
    if (code & 4) delta += step;
    if (code & 2) delta += step >> 1;
    if (code & 1) delta += step >> 2;
    sample = Math.max(-32768, Math.min(32767, sample + (code & 8 ? -delta : delta)));
    index = Math.max(0, Math.min(88, index + change[code & 7]));
    peak = Math.max(peak, Math.abs(sample));
    pcm[i] = sample / 32768;
  }
  return peak / 32768;
}

// The user gesture opens playback. Keep that choice across authenticated
// handoffs, but discard all old packets, playback nodes and lease keys.
export class Listener {
  constructor() {
    this.volume = 100;
    this.nodes = new Set();
    this.key = "";
    this.clear();
  }

  setVolume(value) {
    requireValid(Number.isInteger(value) && value >= 1 && value <= 100);
    this.volume = value;
    if (this.gain) this.gain.gain.setTargetAtTime(value / 100, this.context.currentTime, .015);
  }

  async start() {
    const context = this.context = new AudioContext({ latencyHint: "playback" });
    await context.resume();
    const pair = await crypto.subtle.generateKey(algorithm, false, ["deriveBits"]);
    const key = encode(await crypto.subtle.exportKey("spki", pair.publicKey));
    if (context !== this.context) return;
    requireValid(context.state === "running");
    this.gain = context.createGain();
    this.gain.gain.value = this.volume / 100;
    this.gain.connect(context.destination);
    this.pair = pair;
    this.key = key;
    this.since = Date.now();
  }

  clear() {
    this.stats = null;
    this.generation = Symbol();
    this.lease = null;
    this.last = this.next = this.level = this.catchUp = 0;
    this.arrival = null;
    this.late = this.reserve = this.holdUntil = 0;
    for (const node of this.nodes) {
      node.stop();
      node.disconnect();
    }
    this.nodes.clear();
  }

  stop() {
    this.clear();
    this.gain?.disconnect();
    this.gain = null;
    this.pair = null;
    this.key = "";
    this.context?.close().catch(() => {});
    this.context = null;
  }

  async accept(session, nonce, listen, source, sent) {
    if (!source || listen !== this.key) return this.clear();
    const generation = this.generation;
    const peer = await crypto.subtle.importKey("spki", decode(source, 91), algorithm, false, []);
    if (listen !== this.key) return;
    const shared = await crypto.subtle.deriveBits({ name: "ECDH", public: peer }, this.pair.privateKey, 256);
    const secret = await crypto.subtle.importKey("raw", shared, "HKDF", false, ["deriveKey"]);
    new Uint8Array(shared).fill(0);
    const key = await crypto.subtle.deriveKey({
      name: "HKDF", hash: "SHA-256", salt: decode(nonce, 32),
      info: message("ima1", session, listen, source),
    }, secret, { name: "AES-GCM", length: 256 }, false, ["decrypt"]);
    if (generation === this.generation && listen === this.key) this.lease = { key, sent, count: 0 };
  }

  diagnostics(enabled) {
    if (!enabled || !this.context) {
      this.stats = null;
      return "";
    }
    const now = performance.now();
    const s = this.stats ??= { start: now, packets: 0, dropped: 0, late: 0, full: 0,
      gaps: 0, last: null, wait: 0, waits: waitThresholds.map(() => 0), processing: 0 };
    const rate = now - s.start < 1000 ? "…" : (1000 * s.packets / (now - s.start)).toFixed(1);
    const buffered = Math.max(0, Math.round(1000 * (this.next - this.context.currentTime)));
    const waits = waitThresholds.map((ms, i) => `>${ms}ms=${s.waits[i]}`).join(" ");
    return `In ${s.packets} (avg ${rate}/s) · dropped ${s.dropped} (${s.late} late, ${s.full} full) · ` +
      `playback gaps ${s.gaps} · max wait ${Math.round(s.wait)} ms · max processing ${Math.round(s.processing)} ms · buffer ${buffered} ms · ` +
      `waits in ${Math.floor((now - s.start) / 1000)} s ${waits}`;
  }

  drop(reason) {
    if (!this.stats) return;
    this.stats.dropped++;
    if (reason) this.stats[reason]++;
  }

  async play(data, received) {
    requireValid(data.byteLength === 348);
    const s = this.stats;
    if (s) {
      received ??= performance.now();
      s.packets++;
      if (s.last !== null) {
        const wait = received - s.last;
        s.wait = Math.max(s.wait, wait);
        for (let i = 0; i < waitThresholds.length; i++) {
          if (wait > waitThresholds[i]) s.waits[i]++;
        }
      }
      s.last = received;
    }
    const lease = this.lease;
    if (!lease) return this.drop();
    const header = new DataView(data, 0, 8);
    const count = header.getUint32(0), elapsed = header.getUint32(4);
    const age = () => Date.now() - lease.sent - elapsed;
    const delay = age();
    if (count <= lease.count || count > 256 || elapsed >= 5000 || delay < -100) return this.drop();
    if (delay > 1500) return this.drop("late");
    const iv = new Uint8Array(12);
    iv.set(new Uint8Array(data, 0, 4), 8);
    const raw = await crypto.subtle.decrypt({ name: "AES-GCM", iv, additionalData: header },
      lease.key, new Uint8Array(data, 8));
    try {
      if (this.lease !== lease) return;
      if (s) s.processing = Math.max(s.processing, performance.now() - received);
      if (age() > 1500) return this.drop("late");
      lease.count = count;
      const ctx = this.context;
      const now = ctx.currentTime;
      // Keep a hard ceiling even if the device stops draining its audio buffer.
      if (ctx.state !== "running") return this.drop();
      if (this.next - now > maxLead) return this.drop("full");
      const buffer = ctx.createBuffer(1, 640, 16000);
      const peak = decodePcm(raw, buffer.getChannelData(0));
      this.level = Math.max(peak, this.level * .90);
      const node = ctx.createBufferSource();
      node.buffer = buffer;
      node.connect(this.gain);
      this.nodes.add(node);
      node.onended = () => { this.nodes.delete(node); node.disconnect(); };
      this.schedule(node, now);
      this.last = Date.now();
    } finally { new Uint8Array(raw).fill(0); }
  }

  schedule(node, now) {
    const duration = node.buffer.duration;
    // Measure delays on the audio clock. Late blocks often arrive in a
    // burst. Count that delay once, then subtract it as the burst drains.
    if (this.arrival === null || now - this.arrival > 1.5) {
      this.late = this.reserve = this.holdUntil = 0;
    } else {
      // Allow for small differences between capture and playback clocks.
      this.late = Math.max(0, Math.min(maxBuffer, this.late + now - this.arrival - duration * 1.04));
      // Similar stalls can be tens of seconds apart. Hold the reserve
      // for 20 s after a near-peak delay, then give back 10 ms per second.
      if (this.late > 0 && this.late >= .95 * this.reserve) this.holdUntil = now + 20;
      if (now > this.holdUntil) this.reserve -= duration * .01;
      this.reserve = Math.min(maxLead - baseLead, Math.max(this.late, this.reserve));
    }
    this.arrival = now;
    const target = Math.max(.06, baseLead + this.reserve - this.late);
    if (this.next < now + .005) {
      if (this.stats && this.next) this.stats.gaps++;
      this.next = now + target;
      this.catchUp = 0;
    }
    // Rebuild a thin buffer without inserting silence. Keep the rate
    // unchanged near the target and gently drain any excess afterwards.
    const error = this.next - now - target;
    const adjust = error < -.02 ? error + .02 : Math.max(0, error - .02) * .4;
    this.catchUp += .18 * (Math.max(minRate - 1, Math.min(.045, adjust)) - this.catchUp);
    node.playbackRate.value = 1 + this.catchUp;
    node.start(this.next);
    this.next += duration / node.playbackRate.value;
  }

  status(mic) {
    const enabled = !!this.key;
    const healthy = mic === "ok" || mic === "unchecked";
    let label = micStates.get(mic), warning = !healthy, level = 0;
    if (enabled && healthy) {
      if (this.context.state !== "running") {
        label = "Playback paused. Turn room sound off and back on.";
        warning = true;
      } else if (Date.now() - (this.last || this.since) > 1500) {
        label = "Audio stopped arriving";
        warning = true;
      } else if (this.last) {
        label = "Listening live";
        if (Date.now() - this.last < 300) level = this.level;
      } else label = "Waiting for audio…";
    }
    return { enabled, warning, label, level };
  }
}
