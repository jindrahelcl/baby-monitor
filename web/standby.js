import { encode, decode, message, requireValid } from "./wire.js";
import { Listener, micStates } from "./audio.js";
import { Sound } from "./sound.js";
import { LossAlarm } from "./alarm.js";
import { monitorPower, powerFormat, SessionReport } from "./session.js";
import { videoFormat, Watcher } from "./video.js";

export const release = "0.9";
const protocol = "1";
const noiseFormat = "white1";

export function noiseStatus(value) {
  requireValid(typeof value === "string" &&
    /^(on|off|muted|error),(0|[1-9][0-9]{0,8}),([1-9][0-9]?|100),(0|15|30|60),(0|[1-9][0-9]?)$/.test(value));
  const [mode, ...numbers] = value.split(",");
  const [revision, volume, minutes, left] = numbers.map(Number);
  const playing = mode === "on";
  requireValid(playing && minutes ? left > 0 && left <= minutes : left === 0);
  return { mode, playing, revision, volume, minutes, left };
}

export function versionNotice(relay, monitor) {
  if (relay !== release) return relay ? "Pi and browser versions differ. Update the Pi and refresh this tab." :
    "Older Pi software. Update the Pi for all features.";
  return monitor === release ? "" : "Monitor version differs. Update the phone and refresh this tab for all features.";
}

// Only local controls. Pairing, active connections and alarm arming have separate lifetimes.
export function controls(value) {
  return {
    volume: Number.isInteger(value?.volume) && value.volume >= 1 && value.volume <= 100 ? value.volume : 100,
    delay: [10, 15, 30, 60].includes(value?.delay) ? value.delay : 15,
    power: value?.power !== false,
    recovery: value?.recovery === true,
    desktop: value?.desktop === true,
    dismissedTip: value?.dismissedTip === true,
    mode: ["live", "auto", "notify"].includes(value?.mode) ? value.mode : null,
    name: typeof value?.name === "string" ? value.name.replace(/[\p{Cc}\p{Cf}]/gu, "").trim().slice(0, 32) : "",
  };
}

const algorithm = { name: "ECDSA", namedCurve: "P-256" };
const signing = { name: "ECDSA", hash: "SHA-256" };

export async function invitation(text) {
  requireValid(text.length <= 500);
  const fields = text.trim().split("|");
  const [version, role, host, ticket, owner] = fields;
  requireValid(fields.length === 5 && version === "BM1" && role === "subscriber");
  requireValid(host === location.hostname);
  decode(ticket, 32);
  const monitor = await crypto.subtle.importKey("spki", decode(owner, 91), algorithm, false, ["verify"]);
  const pair = await crypto.subtle.generateKey(algorithm, false, ["sign", "verify"]);
  const key = encode(await crypto.subtle.exportKey("spki", pair.publicKey));
  const hash = await crypto.subtle.digest("SHA-256", decode(key, 91));
  const fingerprint = Array.from(new Uint8Array(hash, 0, 8), n => n.toString(16).padStart(2, "0"))
    .join("").toUpperCase().match(/.{4}/g).join(" ");
  return { ticket, device: { owner, monitor, key, fingerprint, signer: pair.privateKey } };
}

// One binding per browser profile. Store CryptoKeys directly. Never store an invitation.
export function preferences() {
  return new Promise((resolve, reject) => {
    const request = indexedDB.open("monitor-standby", 1);
    request.onerror = () => reject(request.error);
    request.onupgradeneeded = () => request.result.createObjectStore("pairing");
    request.onsuccess = () => {
      const db = request.result;
      const run = (mode, task) => new Promise((done, fail) => {
        const tx = db.transaction("pairing", mode);
        const op = task(tx.objectStore("pairing"));
        tx.oncomplete = () => done(op.result);
        tx.onabort = () => fail(tx.error);
      });
      resolve({
        load: () => run("readonly", store => store.get("device")),
        save: device => run("readwrite", store => store.put(device, "device")),
        controls: () => run("readonly", store => store.get("controls")),
        remember: value => run("readwrite", store => store.put(controls(value), "controls")),
        forget: () => run("readwrite", store => store.clear()),
      });
    };
  });
}

export const warningMs = 5000;
const probeMs = 2000;

// A single tap on Start can span several authenticated connections. Trust
// continuity only when the pinned phone attests to the new channel itself.
async function monitorSession(msg, monitor) {
  const { session, run, sequence, signature } = msg;
  decode(session, 32);
  if (run === undefined && sequence === undefined && signature === undefined) {
    return { session }; // Old monitors can resume only the exact same channel.
  }
  decode(run, 32);
  requireValid(typeof sequence === "string" && /^(0|[1-9][0-9]{0,9})$/.test(sequence));
  requireValid(await crypto.subtle.verify(signing, monitor, decode(signature, 64),
    message("run", run, sequence, session)));
  return { session, run, sequence: Number(sequence) };
}

function canResume(previous, next) {
  if (previous.run !== next.run) return false;
  if (previous.session === next.session) return previous.sequence === next.sequence;
  return !!previous.run && next.sequence > previous.sequence;
}

// One user-initiated connection. Only a verified session can be resumed.
// Each retry uses a new socket, a fresh challenge and no pairing ticket.
export class Link {
  constructor(device, ticket, update) {
    this.device = device;
    this.update = update;
    this.retries = 0;
    this.listener = new Listener();
    this.viewer = new Watcher(frame => this.update("frame", frame));
    this.sound = new Sound();
    this.alarm = new LossAlarm();
    this.report = new SessionReport();
    this.open(ticket);
    this.timer = setInterval(() => this.tick(), 250);
  }

  open(ticket) {
    this.attempt = new Attempt(this.device, ticket, this.session, this.listener, this.sound, this.viewer, (state, value) => {
      if (state === "connected") {
        this.session = this.attempt.binding;
        if (this.lastReply) this.update("age", this.attempt.proof - this.lastReply);
        this.lastReply = this.attempt.proof;
        this.backoff = 1000;
        // A quiet, hidden tab can have its repeating UI timer throttled for
        // a minute. Schedule the next check directly from the verified reply.
        // Attempt.tick still enforces the deadline and one outstanding probe.
        this.checkAt(this.attempt.sent + probeMs);
      }
      this.update(state, value);
      if (state === "connected") {
        this.observeAlarm(Date.now());
        if (this.report.power(this.attempt.supply) && this.alarm.powerCue) this.alarm.cue();
        this.update("power", this.attempt.supply);
      }
    }, reason => this.finish(reason));
  }

  checkAt(due) {
    clearTimeout(this.checkTimer);
    this.checkTimer = setTimeout(() => this.tick(), Math.max(0, due - Date.now()) + 1);
  }

  finish(reason) {
    clearTimeout(this.checkTimer);
    const confirmed = this.attempt?.confirmed;
    this.attempt = null;
    this.update("noise", null);
    this.sound.meter = false;
    this.listener.clear();
    this.viewer.clear();
    if (this.session && ["timeout", "lost", "away", "busy"].includes(reason)) {
      this.retryAt = Date.now() + this.backoff;
      this.checkAt(this.retryAt);
      this.backoff = Math.min(this.backoff * 2, 15000);
      this.update("retrying", this.retries);
      return;
    }
    this.sound.stop();
    this.viewer.stop();
    if (this.alarm.armed && reason !== "disconnected" && !confirmed) {
      this.terminal = true;
      this.listener.stop();
      this.update("unconfirmed", reason);
      this.observeAlarm(Date.now());
      return;
    }
    this.closed = true;
    if (this.report.checks) this.update("report", this.report.summary(Date.now(), this.retries, this.sound.alerts));
    this.alarm.stop();
    this.listener.stop();
    clearInterval(this.timer);
    clearTimeout(this.alarmTimer);
    this.update(reason);
  }

  close() {
    if (this.closed) return;
    if (this.attempt) this.attempt.close();
    else this.finish("disconnected");
  }

  async toggleAlarm(seconds, options) {
    if (this.alarm.armed) {
      this.alarm.stop();
      this.scheduleAlarm(null);
      if (this.terminal) return this.close();
      this.report.observe(Date.now(), this.attempt?.proof, this.alarm);
      this.update("alarm", null);
      return;
    }
    const attempt = this.attempt;
    if (!attempt?.proof || Date.now() - attempt.proof >= warningMs) return;
    try {
      await this.alarm.arm(seconds, attempt.proof, attempt.audio, options);
      if (!this.closed) this.observeAlarm(Date.now());
    } catch {
      if (!this.closed) this.update("alarmError");
    }
  }

  // Check the actual state at the alarm deadline even if the UI timer
  // hasn't run. A timer alone is never evidence that the phone was lost.
  scheduleAlarm(due) {
    if (due === this.alarmDue) return;
    clearTimeout(this.alarmTimer);
    this.alarmDue = due;
    if (due != null) {
      this.alarmTimer = setTimeout(() => {
        this.alarmDue = null;
        this.tick();
      }, Math.max(0, due - Date.now()));
    }
  }

  observeAlarm(now) {
    const proof = this.attempt?.proof;
    if (this.alarm.armed) {
      this.update("alarm", this.alarm.observe(now, proof, this.attempt?.mic,
        this.sound.expecting, this.listener.last, this.terminal));
      const baseline = this.alarm.since ?? this.alarm.lastReply;
      this.scheduleAlarm(this.alarm.ringing || this.alarm.acknowledged ? null : baseline + this.alarm.delay);
    }
    this.report.observe(now, proof, this.alarm);
    if (this.report.checks && (!this.nextReport || now >= this.nextReport)) {
      this.nextReport = now + 1000;
      this.update("report", this.report.summary(now, this.retries, this.sound.alerts));
    }
  }

  acknowledge() {
    this.alarm.acknowledge();
    this.observeAlarm(Date.now());
  }

  async choose(mode) {
    if (this.closed || !this.attempt?.mic || this.changing) return;
    this.changing = true;
    try {
      await this.sound.select(this.sound.mode === mode ? "idle" : mode, this.listener);
    } catch {
      this.listener.stop();
      this.sound.stop();
      if (!this.closed) this.update("playbackError");
    } finally { this.changing = false; }
    this.refresh();
  }

  async watch() {
    if (this.closed || !this.attempt?.video || !this.attempt.proof || this.viewer.creating) return;
    if (this.viewer.key) return this.stopWatching();
    try {
      await this.viewer.start();
    } catch {
      this.viewer.stop();
      if (!this.closed) this.update("videoError");
    }
    this.refresh();
  }

  stopWatching() {
    if (!this.viewer.key && !this.viewer.creating) return;
    this.viewer.stop();
    this.refresh();
  }

  configure(meter, options) {
    if (!this.sound.enabled || this.closed) return;
    this.sound.meter = meter;
    if (options) this.sound.pending = options;
    this.refresh();
  }

  setNoise(revision, volume, minutes) {
    const attempt = this.attempt;
    const now = Date.now();
    if (this.closed || !attempt?.noise || attempt.closed || attempt.status?.revision !== revision ||
        !attempt.permit || attempt.queuedNoise || attempt.sentNoise || now < attempt.proof || now - attempt.proof >= warningMs ||
        !Number.isInteger(volume) || volume < 0 || volume > 100 || ![0, 15, 30, 60].includes(minutes) ||
        (!volume && minutes)) return false;
    attempt.queuedNoise = { revision, value: [revision, volume, minutes].join(","), at: now };
    this.update("noise", { ...attempt.status, pending: true });
    this.refresh();
    return true;
  }

  refresh() {
    const attempt = this.attempt;
    if (attempt?.mic && !attempt.pending) attempt.probe().catch(() => attempt.close("lost"));
    this.tick();
  }

  tick() {
    if (this.closed) return;
    const now = Date.now();
    if (this.lastReply) this.update("age", Math.max(0, now - this.lastReply));
    this.observeAlarm(now);
    if (this.terminal) return;
    if (this.attempt?.mic) {
      this.update("audio", this.sound.status(this.listener, this.attempt.mic));
      this.update("video", this.attempt.video ? this.viewer.status(now) : null);
    }
    if (this.attempt) return this.attempt.tick(now);
    if (now < this.retryAt) return;
    this.update("retrying", ++this.retries);
    try {
      this.open("");
    } catch {
      this.finish("lost");
    }
  }
}

// Keep asynchronous Web Crypto operations in wire order. A closed attempt
// cannot publish status or send messages after a later attempt starts.
class Attempt {
  constructor(device, ticket, expectedSession, listener, sound, viewer, update, finish) {
    this.device = device;
    this.ticket = ticket;
    this.expectedSession = expectedSession;
    this.listener = listener;
    this.sound = sound;
    this.viewer = viewer;
    this.permit = "";
    this.update = update;
    this.finish = finish;
    this.state = "opening";
    this.deadline = Date.now() + 20000;
    this.socket = new WebSocket(`wss://${location.host}/v1/standby`);
    this.socket.binaryType = "arraybuffer";
    let queue = Promise.resolve();
    this.socket.onmessage = event => {
      // Timestamp delivery before waiting on earlier messages.
      const received = this.listener.stats ? performance.now() : undefined;
      queue = queue.then(() => {
        if (this.closed) return;
        if (event.data instanceof ArrayBuffer) {
          requireValid(this.state === "joined" && this.audio);
          if (this.video && new Uint8Array(event.data)[0] === 0x56) {
            this.viewer.packet(event.data);
            return;
          }
          if (this.sound.expecting) return this.listener.play(event.data, received);
          return;
        }
        requireValid(typeof event.data === "string" && event.data.length <= 2048);
        return this.receive(JSON.parse(event.data));
      }).catch(() => this.close("invalid"));
    };
    this.socket.onclose = event => {
      const reason = event.code === 4008 ? "busy" : event.code === 1008 ? "declined" :
        event.code === 1013 ? "away" : "lost";
      queue.then(() => this.close(reason));
    };
  }

  close(reason = "disconnected") {
    if (this.closed) return;
    this.closed = true;
    this.socket.close();
    this.finish(reason);
  }

  async send(type, fields, ...parts) {
    const bytes = await crypto.subtle.sign(signing, this.device.signer, message(type, ...parts));
    if (this.closed) return;
    this.socket.send(JSON.stringify({ type, ...fields, signature: encode(bytes) }));
  }

  async receive(msg) {
    if (this.state === "opening") {
      requireValid(msg.type === "challenge");
      if (msg.protocol !== undefined && msg.protocol !== protocol) return this.close("incompatible");
      this.relayRelease = msg.release;
      decode(msg.nonce, 32);
      const ticket = this.ticket;
      this.ticket = "";
      this.claim = ticket;
      this.state = ticket ? "pairing" : "returning";
      const auth = { role: "subscriber", release, protocol, key: this.device.key, ticket, audio: "ima1", sound: "gate1" };
      auth.roster = "1";
      auth.power = powerFormat;
      auth.noise = noiseFormat;
      if (typeof createImageBitmap === "function") auth.video = videoFormat;
      if (this.expectedSession) auth.resume = "1";
      return this.send("auth", auth, "subscriber", msg.nonce, ticket);
    }
    if (msg.type === "waiting" && this.state === "pairing") {
      this.state = "waiting";
      this.deadline = Date.now() + 120000;
      this.update("waiting");
      return;
    }
    if (msg.type === "paired" && this.state === "waiting") {
      // The monitor can approve this browser while both streams are occupied.
      requireValid(this.claim && Date.now() < this.deadline);
      requireValid(await crypto.subtle.verify(signing, this.device.monitor, decode(msg.signature, 64),
        message("paired", this.device.key, this.claim)));
      this.claim = "";
      return this.close("paired");
    }
    if (msg.type === "joined" && ["waiting", "returning"].includes(this.state)) {
      this.claim = "";
      requireValid(msg.key === this.device.owner);
      this.binding = await monitorSession(msg, this.device.monitor);
      if (this.closed) return;
      if (this.expectedSession && !canResume(this.expectedSession, this.binding)) return this.close("changed");
      this.session = msg.session;
      this.audio = msg.audio === "ima1";
      const controls = this.audio && msg.sound === "gate1";
      this.video = controls && msg.video === videoFormat;
      this.peerRelease = msg.peerRelease;
      this.power = controls && msg.power === powerFormat;
      this.noise = controls && msg.noise === noiseFormat;
      if (!this.video) this.viewer.stop();
      if (this.expectedSession && !controls && ["notify", "auto"].includes(this.sound.mode))
        return this.close("unavailable");
      if (!this.audio) this.listener.stop();
      this.sound.joined(controls, this.listener);
      this.state = "joined";
      this.deadline = Date.now() + 10000;
      if (!this.expectedSession) this.update("verifying");
      return this.probe();
    }
    requireValid(this.state === "joined");
    if (msg.type === "ended" || msg.type === "revoked") {
      if (msg.signature !== undefined) {
        requireValid(msg.nonce === (this.answered || ""));
        requireValid(await crypto.subtle.verify(signing, this.device.monitor, decode(msg.signature, 64),
          message("close", msg.type, this.session, msg.nonce)));
        this.confirmed = true;
      }
      return this.close(msg.type);
    }
    if (msg.type === "sound") {
      requireValid(this.sound.enabled && this.answered && msg.nonce === this.answered &&
        msg.index === String(this.progress + 1));
      requireValid(await crypto.subtle.verify(signing, this.device.monitor, decode(msg.signature, 64),
        message("sound", this.session, msg.nonce, msg.index, msg.sound)));
      if (this.closed) return;
      this.progress++;
      if (this.proof && Date.now() - this.proof < warningMs) {
        this.sound.receive(this.listener, msg.sound, this.granted);
        this.update("audio", this.sound.status(this.listener, this.mic));
      }
      return;
    }
    requireValid(msg.type === "reply" && this.pending && msg.nonce === this.pending);
    const fields = [];
    if (this.audio) {
      decode(msg.permit, 32);
      requireValid(micStates.has(msg.mic));
      if (msg.source !== "") {
        requireValid(this.requested && ["ok", "unchecked"].includes(msg.mic));
        decode(msg.source, 91);
      }
      fields.push(this.requested, msg.mic, msg.permit, msg.source);
      if (this.sound.enabled) fields.push(this.offered, msg.sound);
      if (this.video) {
        requireValid(["idle", "starting", "ok", "error"].includes(msg.camera));
        if (msg.image !== "") {
          requireValid(this.watch && ["ok", "starting"].includes(msg.camera));
          decode(msg.image, 91);
        }
        fields.push(this.watch, msg.camera, msg.image);
      }
      if (this.power) fields.push(msg.power);
      if (this.noise) fields.push(this.sentNoise, msg.noise);
    }
    const valid = await crypto.subtle.verify(signing, this.device.monitor, decode(msg.signature, 64),
      message("reply", this.session, this.pending, ...fields));
    if (this.closed) return;
    requireValid(valid);
    this.answered = this.pending;
    this.granted = this.offered;
    this.progress = 0;
    if (this.audio) this.permit = msg.permit;
    const now = Date.now();
    if (now < this.sent || now >= this.deadline) return this.close("timeout");
    // A reply queued during an outage cannot establish that the phone is
    // reachable now. Ask again without extending the verification deadline.
    if (now - this.sent >= warningMs) {
      this.listener.clear();
      this.viewer.clear();
      return this.probe();
    }
    if (this.audio) {
      await this.listener.accept(this.session, this.pending, this.requested, msg.source, this.sent);
      if (this.closed) return;
      this.mic = msg.mic;
      if (this.power) this.supply = monitorPower(msg.power);
      if (this.noise) {
        this.status = noiseStatus(msg.noise);
        this.sentNoise = "";
      }
      if (this.sound.enabled) this.sound.receive(this.listener, msg.sound, this.granted);
      if (this.video)
        this.viewer.accept(this.session, this.pending, this.watch, msg.camera, msg.image, this.sent);
    }
    this.pending = null;
    this.proof = now;
    this.deadline = now + 12000;
    this.update("connected", now - this.sent);
    if (this.noise) this.update("noise", { ...this.status, pending: !!this.queuedNoise });
    this.update("versions", versionNotice(this.relayRelease, this.peerRelease));
    this.update("audio", this.audio ? this.sound.status(this.listener, this.mic) : null);
    this.update("video", this.video ? this.viewer.status(now) : null);
    if (this.audio && (this.queuedNoise || this.requested !== this.listener.key || this.sound.needsUpdate(this.granted) ||
        this.video && this.watch !== this.viewer.key))
      return this.probe();
  }

  probe() {
    this.sent = Date.now();
    this.deadline = Math.min(this.deadline, this.sent + 10000);
    this.pending = encode(crypto.getRandomValues(new Uint8Array(32)));
    const data = { nonce: this.pending };
    if (this.audio) {
      this.requested = this.permit ? this.listener.key : "";
      data.permit = this.permit;
      data.listen = this.requested;
      const extra = [];
      if (this.sound.enabled) {
        this.offered = data.sound = this.sound.request(this.permit);
        extra.push(this.offered);
      }
      if (this.video) {
        this.watch = data.watch = this.permit ? this.viewer.key : "";
        extra.push(this.watch);
      }
      if (this.noise) {
        const change = this.queuedNoise;
        this.queuedNoise = null;
        this.sentNoise = data.noise = change && this.permit && change.revision === this.status?.revision &&
          this.sent >= change.at && this.sent - change.at < warningMs ? change.value : "";
        extra.push(this.sentNoise);
      }
      return this.send("probe", data, this.session, this.pending, this.permit, this.requested, ...extra);
    }
    return this.send("probe", data, this.session, this.pending);
  }

  tick(now) {
    if (this.closed) return;
    if (this.state !== "joined") {
      if (now >= this.deadline) this.close(this.state === "waiting" ? "declined" : "lost");
      return;
    }
    // A background tab may wake after a long gap with no pending probe.
    if (now < this.sent || now >= this.deadline) return this.close("timeout");
    if (!this.pending && now - this.sent >= probeMs) this.probe().catch(() => this.close("lost"));
  }
}
