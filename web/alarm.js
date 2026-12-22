// The alarm belongs to a single user-initiated connection, not a socket.
// A browser alarm only works while the page and its audio context can run.
export class LossAlarm {
  constructor() {
    this.nodes = new Set();
    this.armed = false;
  }

  async arm(seconds, proof, microphone, { power = true, recovery = false } = {}) {
    if (this.armed || ![10, 15, 30, 60].includes(seconds)) return;
    const context = this.context = new AudioContext();
    try {
      await context.resume();
      if (context !== this.context) return;
      if (context.state !== "running") throw new Error();
      this.delay = seconds * 1000;
      this.mic = microphone;
      this.powerCue = power;
      this.recoveryCue = recovery;
      this.attempted = false;
      this.lastReply = proof;
      this.lastAudio = null;
      this.since = null;
      this.reason = "";
      this.next = 0;
      this.blocked = this.acknowledged = this.ringing = this.recovered = false;
      this.pulse(); // Test the exact sound immediately, during the user gesture.
      this.armed = true;
    } catch {
      this.stop();
      throw new Error("Cannot start alarm");
    }
  }

  cue(short = false) {
    if (!this.armed || this.ringing || this.context?.state !== "running") return;
    try { this.pulse(short); } catch { this.blocked = true; }
  }

  pulse(short = false) {
    const ctx = this.context;
    const start = ctx.currentTime + .02;
    for (const [offset, hz] of (short ? [[0, 740]] : [[0, 740], [.4, 988]])) {
      const t = start + offset;
      const oscillator = ctx.createOscillator();
      const gain = ctx.createGain();
      oscillator.frequency.value = hz;
      gain.gain.setValueAtTime(0, t);
      gain.gain.linearRampToValueAtTime(.32, t + .015);
      gain.gain.setValueAtTime(.32, t + .28);
      gain.gain.linearRampToValueAtTime(0, t + .30);
      oscillator.connect(gain).connect(ctx.destination);
      this.nodes.add(oscillator);
      oscillator.onended = () => {
        this.nodes.delete(oscillator);
        oscillator.disconnect();
        gain.disconnect();
      };
      oscillator.start(t);
      oscillator.stop(t + .31);
    }
  }

  quiet() {
    this.ringing = false;
    for (const node of this.nodes) {
      node.stop();
      node.disconnect();
    }
    this.nodes.clear();
  }

  acknowledge() {
    if (!this.ringing) return;
    this.acknowledged = true;
    this.quiet();
  }

  stop() {
    this.quiet();
    this.armed = false;
    this.context?.close().catch(() => {});
    this.context = null;
  }

  observe(now, proof, mic, listening, delivered, terminal) {
    if (!this.armed) return null;
    if (proof != null) this.lastReply = proof;
    if (!listening) this.lastAudio = null;
    else if (delivered) this.lastAudio = delivered;
    else this.lastAudio ??= now;

    let reason = "", since = now;
    if (terminal || proof == null || now - proof >= 5000 || now < proof) {
      reason = terminal ? "Monitoring ended unexpectedly" : "No fresh monitor reply";
      since = this.lastReply;
    } else if (this.mic && !["ok", "unchecked"].includes(mic)) {
      reason = "Microphone unavailable";
    } else if (listening && (!delivered || now - delivered >= 1500)) {
      reason = "No fresh audio";
      since = this.lastAudio;
    }
    if (!reason) {
      if (this.reason) {
        this.recovered = true;
        this.quiet();
      }
      this.since = null;
      this.reason = "";
      this.attempted = false;
      this.acknowledged = false;
      this.next = 0;
    } else {
      this.since ??= since;
      if (now < this.since) this.since = now - this.delay;
      if (this.reason || reason !== "No fresh audio" || now - this.since >= 1500) {
        this.reason = reason;
        this.recovered = false;
      }
      if (!this.acknowledged && now - this.since >= this.delay) {
        this.ringing = true;
        if (now >= this.next && this.context.state === "running") {
          this.next = now + 3500;
          this.attempted = true;
          try { this.pulse(); } catch { this.blocked = true; }
        }
      }
    }
    const blocked = this.context.state !== "running" || this.blocked;
    const state = this.acknowledged ? "Silenced until recovery" :
      this.ringing ? "Alarm" : this.recovered ? "Recovered · Alarm armed" : "Alarm armed";
    const text = [this.reason, state, blocked ? "Alarm audio blocked" : ""].filter(Boolean).join(" · ");
    return { text, ringing: this.ringing, warning: !!(blocked || this.reason) };
  }
}
