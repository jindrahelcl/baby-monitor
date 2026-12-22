// Exercise the real subscriber state over long quiet stretches without a device.
import assert from "node:assert/strict";
import { LossAlarm } from "../../web/alarm.js";
import { parseReport, Sound } from "../../web/sound.js";

globalThis.AudioContext = class {
  state = "running";
  async resume() {}
  async close() {}
};

const listener = {
  async start() { this.key = "synthetic"; },
  stop() { this.key = ""; this.last = 0; },
};
const choice = new Sound();
choice.joined(true, listener);
choice.pending = [-42, 800, 5];
choice.meter = true;
assert.equal(choice.request(""), "idle,0");
const offer = choice.request("permit");
assert.equal(offer, "idle,1,-42,800,5");
choice.receive(listener, "-35,400,10,0,0,0,-38", "idle,1");
assert.ok(choice.pending);
choice.receive(listener, "-42,800,5,0,0,0,-40", offer);
assert.equal(choice.pending, null);
assert.equal(choice.needsUpdate(offer), false);
choice.meter = false;
assert.ok(choice.needsUpdate(offer));
assert.throws(() => parseReport("-42,800,5,0,0,0,-20", "idle,0"));
assert.throws(() => parseReport("-42,800,5,0,0,1,-96", "auto,0"));
assert.throws(() => parseReport("-42,800,5,1,1,1,-96", "notify,0"));

let chimes = 0;
choice.ping = () => ++chimes;
await choice.select("notify", listener);
for (let event = 1; event <= 100; ++event) {
  const update = "-42,800,5," + event + ",1,0,-96";
  choice.receive(listener, update, "notify,0");
  if (event % 5 === 0) choice.joined(true, listener);
  choice.receive(listener, update, "notify,0");
  assert.equal(chimes, event);
  assert.equal(choice.expecting, false);
  assert.equal(listener.key, "");
}

await choice.select("auto", listener);
const alarm = new LossAlarm();
let pulses = 0;
alarm.pulse = () => ++pulses;
const start = 100000;
await alarm.arm(15, start, true);
// One 20-second playback per hour. All other time is silent.
let proof = start;
for (let t = 0; t < 12 * 3600000; t += 250) {
  const now = start + t;
  const phase = t % 3600000;
  const playing = phase >= 30000 && phase < 50000;
  if (t % 2000 === 0) {
    proof = now;
    const event = 101 + Math.floor(t / 3600000);
    const state = playing ? ",1,1,-96" : ",0,0,-96";
    choice.receive(listener, "-42,800,5," + event + state, "auto,0");
  }
  assert.equal(choice.expecting, playing);
  if (playing) listener.last = now;
  const status = alarm.observe(now, proof, "ok", choice.expecting, listener.last);
  assert.equal(status.warning, false);
}
assert.equal(pulses, 1); // The arming test only.
// A real stream interruption must still trigger the alarm.
choice.receive(listener, "-42,800,5,113,1,1,-96", "auto,0");
const end = start + 12 * 3600000;
for (let t = 0; t <= 15000; t += 250) {
  const status = alarm.observe(end + t, end + t, "ok", choice.expecting, listener.last);
  assert.equal(status.ringing, t === 15000);
}
assert.equal(pulses, 2);
assert.equal(chimes, 100);
alarm.stop();
choice.stop();
console.log("Sound settings, 100 alerts, 12 simulated hours and interrupted playback passed.");
