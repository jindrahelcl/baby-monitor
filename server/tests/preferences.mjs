import assert from "node:assert/strict";
import { controls, release, versionNotice } from "../../web/standby.js";
import { Listener } from "../../web/audio.js";

const defaults = { volume: 100, delay: 15, power: true, recovery: false, desktop: false, dismissedTip: false, mode: null, name: "" };
assert.deepEqual(controls(), defaults);
assert.deepEqual(controls({ armed: true, watching: true, volume: -1, delay: 0, power: 0,
  recovery: "yes", mode: "unknown", name: {} }), defaults);
assert.deepEqual(controls({ name: "  Bed\u0000room  ", delay: 60, mode: "notify",
  volume: 37, power: false, recovery: true, desktop: true, dismissedTip: true, session: "discard" }),
  { name: "Bedroom", delay: 60, mode: "notify", volume: 37, power: false, recovery: true, desktop: true, dismissedTip: true });
assert.equal(controls({ name: "a".repeat(90) }).name.length, 32);
assert.equal(versionNotice(release, release), "");
assert.match(versionNotice(release, undefined), /Monitor/);
assert.match(versionNotice(undefined, release), /Pi/);
assert.match(versionNotice("0.8", release), /browser/);

const listener = new Listener();
listener.setVolume(37);
assert.equal(listener.volume, 37);
assert.equal(listener.context, undefined);
let gain;
listener.context = { currentTime: 0 };
listener.gain = { gain: { setTargetAtTime: value => { gain = value; } } };
listener.setVolume(23);
assert.equal(gain, .23);
for (const value of [-1, 0, NaN, 101, "70"]) assert.throws(() => listener.setVolume(value));
assert.equal(listener.volume, 23);
console.log("Preference validation, version warnings and listening volume passed.");
