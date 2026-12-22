import { requireValid } from "./wire.js";

function optionsOK([threshold, duration, quiet]) {
  return Number.isInteger(threshold) && threshold >= -60 && threshold <= -5 &&
    [200, 400, 800, 1200, 2000].includes(duration) && [2, 5, 10, 20, 30, 60].includes(quiet);
}

export function parseReport(value, request) {
  requireValid(typeof value === "string" && value.length < 80);
  const fields = value.split(",").map(Number);
  requireValid(fields.length === 7 && fields.join(",") === value && optionsOK(fields));
  const [mode, meter] = request.split(",");
  const [, , , event, active, playing, level] = fields;
  requireValid(Number.isInteger(event) && event >= 0 && event < 1e9 && (!event || ["auto", "notify"].includes(mode)));
  requireValid((active === 0 || active === 1 && event > 0) && (playing === 0 || playing === 1 && mode === "auto" && event > 0));
  requireValid(Number.isInteger(level) && level >= -96 && level <= 0 && (level === -96 || meter === "1"));
  return { options: fields.slice(0, 3), event, active: !!active, playing: !!playing, level };
}

// One user choice survives a network handoff within the same verified run.
// A sound event cannot start a listener or create an audio context.
export class Sound {
  constructor() {
    this.mode = "idle";
    this.enabled = this.meter = this.playing = this.active = false;
    this.options = [-35, 400, 10];
    this.alerts = this.lastAlert = 0;
    this.level = -96;
  }

  joined(enabled, listener) {
    this.enabled = enabled;
    this.playing = this.active = false;
    this.level = -96;
    if (!enabled) {
      this.meter = false;
      this.pending = null;
      if (this.mode !== "live" || !listener.key) {
        this.stop();
        listener.stop();
      }
    }
  }

  stop() {
    this.mode = "idle";
    this.playing = this.active = this.blocked = false;
    this.chime?.close().catch(() => {});
    this.chime = null;
  }

  async select(mode, listener) {
    requireValid(mode === "live" || mode === "idle" || this.enabled && ["auto", "notify"].includes(mode));
    this.stop();
    listener.stop();
    if (mode === "notify") {
      const ctx = this.chime = new AudioContext();
      await ctx.resume();
      if (ctx !== this.chime) return;
      requireValid(ctx.state === "running");
    } else if (mode !== "idle") {
      await listener.start();
      if (!listener.key) return;
    }
    this.mode = mode;
  }

  request(permit) {
    if (!permit) return "idle,0";
    return [this.mode, Number(this.meter), ...(this.pending || [])].join(",");
  }

  needsUpdate(request) {
    if (!this.enabled) return false;
    const [mode, meter, ...options] = request.split(",");
    return mode !== this.mode || Number(meter) !== Number(this.meter) ||
      !!this.pending && this.pending.join(",") !== options.join(",");
  }

  // Verify a fresh reply from the phone before showing a setting as applied.
  receive(listener, value, request) {
    const report = parseReport(value, request);
    this.options = report.options;
    if (this.pending?.join(",") === report.options.join(",")) this.pending = null;
    this.level = this.meter ? report.level : -96;
    if (this.mode !== request.split(",")[0]) return;
    this.active = report.active;
    if (this.mode === "notify" && report.active && this.lastAlert < report.event) {
      this.lastAlert = report.event;
      this.alerts++;
      try { this.ping(); } catch { this.blocked = true; }
    }
    if (report.playing !== this.playing) {
      listener.last = listener.level = 0;
      listener.since = Date.now();
    }
    this.playing = report.playing;
  }

  ping() {
    const ctx = this.chime;
    requireValid(ctx?.state === "running");
    const tone = ctx.createOscillator(), gain = ctx.createGain();
    const t = ctx.currentTime + .02;
    tone.frequency.value = 880;
    gain.gain.setValueAtTime(0, t);
    gain.gain.linearRampToValueAtTime(.32, t + .015);
    gain.gain.exponentialRampToValueAtTime(.001, t + .55);
    tone.connect(gain).connect(ctx.destination);
    tone.onended = () => { tone.disconnect(); gain.disconnect(); };
    tone.start(t);
    tone.stop(t + .56);
  }

  get expecting() { return this.mode === "live" || this.mode === "auto" && this.playing; }

  status(listener, mic) {
    const state = listener.status(mic);
    if (mic === "ok" || mic === "unchecked") {
      if (this.mode === "notify") {
        state.label = this.active ? "Sound detected · Alert " + this.alerts : "Alerts only · " + this.alerts + " this session";
        if (this.chime?.state !== "running" || this.blocked) {
          state.label = "Alert sound blocked · Turn alerts off and on";
          state.warning = true;
        }
      } else if (this.mode === "auto" && !this.playing && listener.context?.state === "running") {
        state.label = "Waiting for sound";
        state.warning = false;
        state.level = 0;
      } else if (this.mode === "auto" && listener.last && !state.warning) {
        state.label = "Playing event · Up to 5 s behind";
      }
    }
    return { ...state, sound: this };
  }
}
