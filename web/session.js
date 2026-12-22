import { requireValid } from "./wire.js";

export const powerFormat = "battery1";

export function monitorPower(value) {
  if (value === "unknown") return null;
  requireValid(typeof value === "string" && /^(?:0|[1-9][0-9]?|100),[01]$/.test(value));
  const [percent, plugged] = value.split(",").map(Number);
  return { percent, plugged: !!plugged, low: !plugged && percent <= 20 };
}

// One in-memory summary per connection, including automatic retries. Keep no
// timestamps or events in browser storage, and never treat an attempt as heard.
export class SessionReport {
  constructor() {
    this.checks = this.longest = this.gaps = this.alarms = this.missed = this.recoveries = 0;
    this.worst = this.lastRecovery = this.unplugged = this.blocked = 0;
  }

  power(value) {
    if (!value) return false;
    const removed = this.supply?.plugged && !value.plugged;
    if (removed) this.unplugged++;
    const notify = removed || value.low && !this.supply?.low;
    this.supply = value;
    return !!notify;
  }

  observe(now, proof, alarm) {
    const fresh = proof != null && proof !== this.last;
    if (this.last != null) {
      const elapsed = (fresh ? proof : now) - this.last;
      this.longest = Math.max(this.longest, elapsed);
      if (elapsed >= 5000 && !this.gap) {
        this.gap = true;
        this.gaps++;
      }
      // A suspended tab can receive a new reply before the next timer tick.
      if (fresh && alarm.armed && this.armedAt != null && this.issue == null && !alarm.reason &&
          proof - Math.max(this.last, this.armedAt) >= alarm.delay) this.missed++;
    }
    if (fresh) {
      this.first ??= proof;
      this.last = proof;
      this.checks++;
      this.gap = false;
    }
    if (!alarm.armed) {
      this.armedAt = this.issue = null;
      this.blockedNow = false;
      return;
    }
    this.armedAt ??= now;
    const blocked = alarm.blocked || alarm.context?.state !== "running";
    if (blocked && !this.blockedNow) this.blocked++;
    this.blockedNow = blocked;
    if (alarm.reason) {
      if (this.issue == null) {
        this.issue = alarm.since;
        this.attempted = false;
      }
      if (alarm.attempted && !this.attempted) {
        this.alarms++;
        this.attempted = true;
      }
    } else if (this.issue != null) {
      this.lastRecovery = Math.max(0, now - this.issue);
      this.worst = Math.max(this.worst, this.lastRecovery);
      this.recoveries++;
      if (this.lastRecovery >= alarm.delay && !this.attempted) this.missed++;
      this.issue = null;
      if (this.attempted && alarm.recoveryCue) alarm.cue(true);
    }
  }

  summary(now, retries, alerts) {
    const duration = Math.max(0, Math.floor((now - this.first) / 1000));
    const pad = n => String(n).padStart(2, "0");
    const span = ms => (ms / 1000).toFixed(1) + " s";
    return [
      Math.floor(duration / 3600) + " h " + pad(Math.floor(duration / 60) % 60) + " min " + pad(duration % 60) + " s",
      this.checks + " verified replies · " + retries + " retries",
      "Reply gaps ≥5 s · " + this.gaps + " · Longest " + span(this.longest),
      "Loss alarms attempted · " + this.alarms,
      "Recoveries while armed · " + this.recoveries,
      "Last " + span(this.lastRecovery) + " · Longest " + span(this.worst),
      "Overdue without an alarm attempt · " + this.missed,
      "Alarm audio interruptions · " + this.blocked,
      "Sound alerts detected · " + alerts,
      "Charger removals · " + this.unplugged,
      "An attempt does not confirm that an alert was audible.",
    ].join("\n");
  }
}
