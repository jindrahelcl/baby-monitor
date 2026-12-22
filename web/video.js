import { decode, encode, message, requireValid } from "./wire.js";

export const videoFormat = "jpg1";
const algorithm = { name: "ECDH", namedCurve: "P-256" };
const maxAge = 2500;
const chunkSize = 2000;
const frameInterval = 200;

// Bound JPEG dimensions before handing compressed bytes to the browser.
// The phone sends baseline JPEG. Also allow extended and progressive SOF.
function checkSize(raw) {
  const view = new DataView(raw);
  requireValid(view.getUint16(0) === 0xffd8);
  let at = 2;
  while (at + 4 <= raw.byteLength) {
    requireValid(view.getUint8(at++) === 0xff);
    while (view.getUint8(at) === 0xff) ++at;
    const marker = view.getUint8(at++);
    const length = view.getUint16(at);
    requireValid(length >= 2 && at + length <= raw.byteLength && marker !== 0xda);
    if (marker >= 0xc0 && marker <= 0xc2) {
      requireValid(length >= 8);
      const height = view.getUint16(at + 3), width = view.getUint16(at + 5);
      requireValid(width && height && Math.max(width, height) <= 1280 && Math.min(width, height) <= 960);
      return;
    }
    at += length;
  }
  throw new Error("Missing JPEG dimensions");
}

// Video has its own ephemeral key and grant. Watching never selects an audio mode.
async function derive(pair, session, nonce, watch, image) {
  const peer = await crypto.subtle.importKey("spki", decode(image, 91), algorithm, false, []);
  const shared = await crypto.subtle.deriveBits({ name: "ECDH", public: peer }, pair.privateKey, 256);
  const secret = await crypto.subtle.importKey("raw", shared, "HKDF", false, ["deriveKey"]);
  new Uint8Array(shared).fill(0);
  return crypto.subtle.deriveKey({
    name: "HKDF", hash: "SHA-256", salt: decode(nonce, 32),
    info: message(videoFormat, session, watch, image),
  }, secret, { name: "AES-GCM", length: 256 }, false, ["decrypt"]);
}

export class Watcher {
  constructor(show) {
    this.show = show;
    this.key = "";
    this.clear();
  }

  async start() {
    const token = this.creating = Symbol();
    const pair = await crypto.subtle.generateKey(algorithm, false, ["deriveBits"]);
    const key = encode(await crypto.subtle.exportKey("spki", pair.publicKey));
    if (this.creating !== token) return;
    this.creating = null;
    this.pair = pair;
    this.key = key;
    this.since = Date.now();
  }

  stop() {
    this.creating = this.pair = null;
    this.key = "";
    this.clear();
  }

  blank() {
    if (this.until) this.show(null);
    this.until = 0;
  }

  // Cancel pending work on a transport change, keeping only the local choice.
  clear() {
    this.lease = this.partial = this.pending = null;
    this.camera = "idle";
    this.failed = false;
    this.next = 0;
    this.since = Date.now();
    this.blank();
  }

  accept(session, nonce, watch, camera, image, sent) {
    this.lease = this.partial = this.pending = null;
    if (!watch || watch !== this.key) return this.clear();
    this.camera = camera;
    if (!image) return this.blank();
    const lease = this.lease = { sent, count: 0 };
    // Let audio packets through even if this derivation or a JPEG decode is slow.
    lease.key = derive(this.pair, session, nonce, watch, image).catch(() => {
      if (this.lease === lease) this.failure();
      return null;
    });
  }

  failure() {
    this.failed = true;
    this.blank();
  }

  // The relay can discard video chunks under pressure. Keep only a contiguous
  // sequence from one frame and at most one complete frame awaiting decode.
  packet(data) {
    const lease = this.lease;
    if (!lease || data.byteLength <= 11 || data.byteLength > chunkSize + 11) return;
    const bytes = new Uint8Array(data);
    const [, index, total] = bytes;
    if (bytes[0] !== 0x56 || index >= total || total > 24 ||
        (index + 1 < total && bytes.length !== chunkSize + 11)) return;
    const header = new DataView(data, 3, 8);
    const count = header.getUint32(0), elapsed = header.getUint32(4);
    const now = Date.now();
    const age = now - lease.sent - elapsed;
    if (count <= lease.count || count > 256 || elapsed >= 5000 ||
        age < -100 || age > maxAge || now - lease.sent >= 5000) return;
    if (index === 0) {
      if (this.partial && count <= this.partial.count) return;
      this.partial = { count, elapsed, total, header, index: 0, bytes: new Uint8Array(total * chunkSize) };
    }
    const part = this.partial;
    if (!part || part.index !== index || part.count !== count || part.elapsed !== elapsed || part.total !== total) return;
    part.bytes.set(bytes.subarray(11), index * chunkSize);
    if (++part.index !== total) return;
    this.partial = null;
    lease.count = count;
    this.pending = {
      lease, header: part.header, bytes: part.bytes.subarray(0, index * chunkSize + bytes.length - 11),
      until: lease.sent + Math.min(elapsed + maxAge, 5000),
    };
    if (!this.busy) this.decodeNext();
  }

  async decodeNext() {
    this.busy = true;
    while (this.pending) {
      // A burst after a network stall should show the newest frame, without
      // spending the audio playback budget decoding a backlog of old frames.
      const wait = this.next - performance.now();
      if (wait > 0) await new Promise(resolve => setTimeout(resolve, wait));
      if (!this.pending) break;
      this.next = performance.now() + frameInterval;
      const { lease, header, bytes, until } = this.pending;
      this.pending = null;
      let raw, bitmap;
      try {
        const key = await lease.key;
        if (!key || this.lease !== lease || Date.now() >= until) continue;
        const iv = new Uint8Array(12);
        new DataView(iv.buffer).setUint32(8, header.getUint32(0));
        raw = await crypto.subtle.decrypt({ name: "AES-GCM", iv, additionalData: header }, key, bytes);
        if (this.lease !== lease || Date.now() >= until) continue;
        checkSize(raw);
        bitmap = await createImageBitmap(new Blob([raw], { type: "image/jpeg" }));
        requireValid(Math.max(bitmap.width, bitmap.height) <= 1280 && Math.min(bitmap.width, bitmap.height) <= 960);
        if (this.lease !== lease || Date.now() >= until) continue;
        this.failed = false;
        this.until = until;
        this.show(bitmap);
        bitmap = null; // The view owns this bitmap until the next frame or blank().
      } catch {
        if (this.lease === lease) this.failure();
      } finally {
        bitmap?.close();
        if (raw) new Uint8Array(raw).fill(0);
      }
    }
    this.busy = false;
  }

  status(now) {
    if (!this.key) return "off";
    if (this.until && now >= this.until) this.blank();
    if (this.camera === "error") return "error";
    if (this.failed) return "invalid";
    if (this.until) return "live";
    return now - this.since > maxAge ? "stale" : "starting";
  }
}
