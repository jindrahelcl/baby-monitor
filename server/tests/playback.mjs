// Simulate arrival times on the audio clock using the browser's real scheduler.
import assert from "node:assert/strict";
import { Listener } from "../../web/audio.js";

const listener = new Listener();
const node = { buffer: { duration: .04 }, playbackRate: {}, start(t) { this.at = t; } };

function play(arrival, seconds = 120) {
  let now = 0, gaps = 0, peak = 0;
  listener.clear();
  for (let i = 0; i < seconds * 25; ++i) {
    // WebSocket preserves order. Frames held behind a delay arrive together.
    now = Math.max(now, arrival(i * .04, i));
    const previous = listener.next;
    assert.ok(previous - now <= .68, "would drop an entire block");
    listener.schedule(node, now);
    if (previous && node.at > previous + 1e-6) gaps++;
    assert.ok(node.at >= now && node.at >= previous);
    assert.ok(node.playbackRate.value >= .97 && node.playbackRate.value <= 1.045);
    peak = Math.max(peak, node.at - now);
  }
  return { gaps, peak, lead: node.at - now };
}

const steady = play(t => t);
assert.equal(steady.gaps, 0);
assert.ok(Math.abs(steady.lead - .10) < 1e-6);
assert.equal(node.playbackRate.value, 1);
for (const delay of [.16, .24, .4, .52]) {
  const result = play((t, i) => t + (i % 50 === 25 ? delay : 0));
  assert.equal(result.gaps, 1, "only the first unanticipated stall should interrupt audio");
  assert.ok(result.peak >= delay && result.peak < .64);
}
const recovered = play((t, i) => t + (t < 60 && i % 50 === 25 ? .28 : 0));
assert.equal(recovered.gaps, 1);
assert.ok(recovered.peak > .35 && recovered.lead < .13);
assert.equal(play((t, i) => Math.floor(i / 8) * .32).gaps, 0);
for (const speed of [.97, 1.024]) {
  assert.equal(play((t, i) => t * speed + (i % 120 === 50 ? .2 : 0)).gaps, 1);
}

// Neither a new automatic listening event after silence nor a reconnect
// should inherit a previous session's extra delay.
listener.schedule(node, 200);
assert.ok(Math.abs(node.at - 200.1) < 1e-6);
listener.schedule(node, 200.4);
listener.clear();
listener.schedule(node, 201);
assert.ok(Math.abs(node.at - 201.1) < 1e-6);
assert.equal(node.playbackRate.value, 1);

listener.clear();
listener.context = { currentTime: 0 };
assert.equal(listener.diagnostics(false), "");
listener.diagnostics(true);
listener.schedule(node, 0);
listener.schedule(node, .04);
assert.match(listener.diagnostics(true), /playback gaps 0/);
listener.schedule(node, .35);
assert.match(listener.diagnostics(true), /playback gaps 1/);
assert.equal(listener.diagnostics(false), "");
assert.equal(listener.stats, null);
console.log("Steady audio, recurring stalls, burst delivery, recovery and clock drift passed.");
