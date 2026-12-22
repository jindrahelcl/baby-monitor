// Exercise production alarm decisions and the report on an accelerated clock.
// This deliberately cannot establish physical alarm delivery.
import assert from "node:assert/strict";
import { LossAlarm } from "../../web/alarm.js";
import { monitorPower, SessionReport } from "../../web/session.js";

globalThis.AudioContext = class {
  state = "running";
  async resume() {}
  async close() {}
};

const epoch = 1800000000000;
const alarm = new LossAlarm();
const report = new SessionReport();
let proof = epoch, sound = epoch, rising = false, cues = 0;
const deadlines = [];
alarm.pulse = short => { if (short) cues++; };
await alarm.arm(15, epoch, true, { recovery: true });
function sample(now, proof, mic = "ok", playing = false, delivered = 0) {
  alarm.observe(now, proof, mic, playing, delivered, false);
  report.observe(now, proof, alarm);
}

for (let t = 0; t < 12 * 3600000; t += 250) {
  const phase = t % 3600000;
  const now = epoch + t;
  const offline = phase >= 600000 && phase < 628000;
  const muted = phase >= 1200000 && phase < 1221000;
  const stalled = phase >= 1800000 && phase < 1825000;
  const switching = phase >= 2400000 && phase < 2406000;
  const playing = phase < 3000000;
  if (!offline && !switching && t % 2000 === 0) proof = now;
  if (playing && !offline && !switching && !muted && !stalled) sound = now;
  sample(now, offline || switching ? null : proof, muted ? "muted" : "ok", playing, playing ? sound : 0);
  if (alarm.ringing && !rising) {
    deadlines.push(phase);
    if (offline) alarm.acknowledge();
  }
  rising = alarm.ringing;
}
assert.deepEqual(deadlines, Array(12).fill([613000, 1215000, 1814750]).flat());
assert.equal(report.gaps, 24);
assert.equal(report.longest, 30000);
assert.equal(report.worst, 30000);
assert.equal(report.recoveries, 48);
assert.equal(report.alarms, 36);
assert.equal(report.missed, 0);
assert.equal(cues, 36);
console.log("12 simulated hours: 36/36 alarm deadlines, 48 recoveries, longest 30 s, 0 missed attempts.");

// A background tab can miss an entire outage. A verified reply on return
// must not erase the evidence even when no alarm timer ran during the gap.
const after = epoch + 12 * 3600000;
sample(after, after);
sample(after + 20000, after + 20000);
assert.equal(report.missed, 1);
alarm.context.state = "suspended";
sample(after + 36000, null);
assert.ok(alarm.ringing && !alarm.attempted);
sample(after + 41000, after + 41000);
assert.equal(report.missed, 2);
assert.equal(report.blocked, 1);
assert.equal(report.alarms, 36);
assert.equal(cues, 36);
assert.ok(report.summary(after + 41000, 0, 0).includes("Overdue without an alarm attempt · 2"));
alarm.stop();

for (const value of ["", "04,1", "101,0", "33,2", "-1,1", "1", "82,1,1", null])
  assert.throws(() => monitorPower(value));
const readings = ["75,1", "71,0", "70,0", "unknown", "20,0", "19,0", "18,1", "20,0"];
assert.deepEqual(readings.map(value => report.power(monitorPower(value))),
  [false, true, false, false, true, false, false, true]);
assert.equal(report.unplugged, 2);
console.log("Suspended timer and blocked output recorded. Charger and low battery alerts deduplicated.");
