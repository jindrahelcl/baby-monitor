// Fast simulated subscriber clock. Chromium separately tests real Web Audio and the transport.
import assert from "node:assert/strict";
import { LossAlarm } from "../../web/alarm.js";

globalThis.AudioContext = class {
  state = "running";
  async resume() {}
  async close() {}
};

async function checkDelay(seconds) {
  const ms = seconds * 1000;
  let pulses = 0;
  const alarm = new LossAlarm();
  alarm.pulse = () => ++pulses;
  assert.equal(alarm.observe(2, null, null, false, 0), null);
  const t = 50000;
  await alarm.arm(seconds, t, true);
  assert.equal(pulses, 1);
  const sample = (n, proof = t, mic = "ok", listen = false, last = 0) =>
    alarm.observe(t + n, proof, mic, listen, last);
  assert.equal(sample(4999).warning, false);
  assert.equal(sample(5000).warning, true);
  assert.equal(sample(ms - 1, null).ringing, false);
  assert.equal(sample(ms, null).ringing, true);
  assert.equal(pulses, 2);
  assert.equal(sample(ms + 3499, null).ringing, true);
  assert.equal(pulses, 2);
  assert.equal(sample(ms + 3500, null).ringing, true);
  assert.equal(pulses, 3);

  // A changing failure is still the same incident. Listening requires
  // both a fresh reply and actual audio before acknowledgement clears.
  alarm.acknowledge();
  for (const state of ["starting", "muted", "stalled", "error", null]) {
    const status = sample(ms + 8000, t + ms + 8000, state);
    assert.ok(status.warning && !status.ringing && status.text.includes("Silenced"));
  }
  assert.equal(pulses, 3);
  assert.equal(sample(ms + 9000, t + ms + 9000, "ok", true).warning, true);
  const a = ms + 9100;
  assert.equal(sample(a, t + a, "ok", true, t + a).warning, false);
  assert.equal(sample(a + 1499, t + a, "ok", true, t + a).warning, false);
  assert.equal(sample(a + 1500, t + a, "ok", true, t + a).warning, true);
  assert.equal(sample(a + ms - 1, t + a + ms - 1, "ok", true, t + a).ringing, false);
  assert.equal(sample(a + ms, t + a + ms, "ok", true, t + a).ringing, true);
  assert.equal(pulses, 4);
  const b = a + ms + 10;
  assert.ok(sample(b, t + b, "unchecked", true, t + b).text.includes("Recovered"));
  assert.equal(sample(b + 1, t + b, "muted").warning, true);
  assert.equal(sample(b + ms, t + b + ms, "error").ringing, false);
  assert.equal(sample(b + ms + 1, t + b + ms, "error").ringing, true);
  assert.equal(pulses, 5);
  alarm.context.state = "suspended";
  assert.ok(sample(b + ms + 2, t + b + ms + 2).text.includes("blocked"));
  alarm.stop();
  assert.equal(sample(b + ms + 3, null), null);
}

async function checkLongSession() {
  const alarm = new LossAlarm();
  const epoch = 1_800_000_000_000;
  let pulses = 0, proof = epoch, sound = epoch, ringing = false;
  alarm.pulse = () => ++pulses;
  await alarm.arm(15, epoch, true);
  const alarms = [];
  for (let t = 0; t < 12 * 3600000; t += 250) {
    // Every simulated hour has three incidents, a short switch and ten minutes of standby.
    const now = epoch + t, phase = t % 3600000;
    const offline = phase >= 600000 && phase < 628000;
    const muted = phase >= 1200000 && phase < 1221000;
    const missing = phase >= 1800000 && phase < 1825000;
    const switching = phase >= 2400000 && phase < 2406000;
    const listening = phase < 3000000;
    if (!offline && !switching && t % 2000 === 0) proof = now;
    if (listening && !offline && !switching && !muted && !missing) sound = now;
    const result = alarm.observe(now, offline || switching ? null : proof, muted ? "muted" : "ok",
      listening, listening ? sound : null);
    if (result.ringing && !ringing) {
      alarms.push(phase);
      if (offline) alarm.acknowledge();
    }
    if (phase > 613000 && offline) assert.ok(!result.ringing && result.text.includes("Silenced"));
    if (!offline && !muted && !missing && !switching) assert.ok(!result.warning);
    ringing = result.ringing;
  }
  // Last reply at 598 s, first mute at 1200 s, last audio at 1799.75 s.
  assert.deepEqual(alarms, Array(12).fill([613000, 1215000, 1814750]).flat());
  assert.equal(pulses, 1 + 12 * (1 + 2 + 3));
  alarm.stop();
}

for (const seconds of [10, 15, 30, 60]) await checkDelay(seconds);
await checkLongSession();
console.log("All alarm delays and 12 simulated hours passed.");
