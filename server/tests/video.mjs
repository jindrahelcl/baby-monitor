// Real Web Crypto and video reassembly with a controllably slow decoder.
// Chromium exercises the actual JPEG decoder and the on-screen controls.
import assert from "node:assert/strict";
import { decode, encode, message } from "../../web/wire.js";
import { Watcher } from "../../web/video.js";

const algorithm = { name: "ECDH", namedCurve: "P-256" };
let now = 100000;
Date.now = () => now;
const session = encode(crypto.getRandomValues(new Uint8Array(32)));
let frame, decoding, blocked;
const shown = [];
const viewer = new Watcher(next => {
  frame?.close();
  frame = next;
  if (frame) shown.push(frame.id);
});
globalThis.createImageBitmap = async blob => {
  const raw = new Uint8Array(await blob.arrayBuffer());
  const bitmap = decoding = {
    id: raw[17], width: 640, height: 480,
    close() { this.closed = true; },
  };
  await blocked;
  return bitmap;
};

async function grant() {
  const salt = crypto.getRandomValues(new Uint8Array(32));
  const phone = await crypto.subtle.generateKey(algorithm, false, ["deriveBits"]);
  const image = encode(await crypto.subtle.exportKey("spki", phone.publicKey));
  const peer = await crypto.subtle.importKey("spki", decode(viewer.key, 91), algorithm, false, []);
  const bits = await crypto.subtle.deriveBits({ name: "ECDH", public: peer }, phone.privateKey, 256);
  const secret = await crypto.subtle.importKey("raw", bits, "HKDF", false, ["deriveKey"]);
  const key = await crypto.subtle.deriveKey({
    name: "HKDF", hash: "SHA-256", salt, info: message("jpg1", session, viewer.key, image),
  }, secret, { name: "AES-GCM", length: 256 }, false, ["encrypt"]);
  viewer.accept(session, encode(salt), viewer.key, "ok", image, now);
  return async (count, id = count, oversized = false) => {
    // A JPEG marker sequence sufficient for the size check and mock decoder.
    const raw = new Uint8Array(4500);
    raw.set([255, 216, 255, 224, 0, 4, 0, 0, 255, 192, 0, 17, 8, 1, 224, 2, 128, id]);
    if (oversized) raw[15] = 100;
    const header = new Uint8Array(8), iv = new Uint8Array(12);
    new DataView(header.buffer).setUint32(0, count);
    iv.set(header.subarray(0, 4), 8);
    const data = new Uint8Array(await crypto.subtle.encrypt({
      name: "AES-GCM", iv, additionalData: header,
    }, key, raw));
    return [0, 1, 2].map(i => new Uint8Array([0x56, i, 3, ...header,
      ...data.subarray(i * 2000, (i + 1) * 2000)]).buffer);
  };
}

async function waitFor(test) {
  for (let n = 0; n < 300 && !test(); ++n) await new Promise(resolve => setTimeout(resolve, 10));
  assert.ok(test());
}

const send = packets => packets.forEach(packet => viewer.packet(packet));
assert.equal(viewer.status(now), "off");
await viewer.start();
const first = await grant();
const lost = await first(1);
send([lost[0], lost[2]]);
assert.equal(viewer.pending, null);
const next = await grant();
send(lost.slice(1)); // A prior grant's tail must not finish the old picture.
assert.equal(viewer.status(now), "starting");
const good = await next(1);
send(good);
await waitFor(() => !viewer.busy);
assert.equal(viewer.status(now), "live");
send(good);
assert.deepEqual(shown, [1]);

const damaged = await next(2);
new Uint8Array(damaged[2])[20] ^= 1;
send(damaged);
await waitFor(() => !viewer.busy);
assert.equal(viewer.status(now), "invalid");
assert.equal(frame, null);
send(await next(3, 3, true));
await waitFor(() => !viewer.busy);
assert.equal(decoding.id, 1); // Oversized dimensions rejected before decoding.

let resume;
blocked = new Promise(resolve => { resume = resolve; });
send(await next(4));
await waitFor(() => decoding.id === 4);
send(await next(5));
send(await next(6));
resume();
await waitFor(() => !viewer.busy);
assert.deepEqual(shown, [1, 4, 6]); // At most one frame awaiting decode.
now += 2600;
assert.equal(viewer.status(now), "stale");
assert.equal(frame, null);
send(await next(7)); // A late frame cannot revive the image.
assert.equal(viewer.busy, false);

const last = await grant();
blocked = new Promise(resolve => { resume = resolve; });
send(await last(1, 8));
await waitFor(() => decoding.id === 8);
viewer.stop();
resume();
await waitFor(() => !viewer.busy);
assert.equal(decoding.closed, true);
assert.equal(frame, null);
assert.equal(viewer.key, "");
assert.equal(viewer.status(now), "off");
console.log("Video renewal, dropped chunks, invalid frames, bounded decoding, freshness and stop passed.");
