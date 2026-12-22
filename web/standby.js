const algorithm = { name: "ECDSA", namedCurve: "P-256" };
const signing = { name: "ECDSA", hash: "SHA-256" };
const encode = bytes => btoa(String.fromCharCode(...new Uint8Array(bytes)))
  .replaceAll("+", "-").replaceAll("/", "_").replace(/=+$/, "");

function requireValid(value) {
  if (!value) throw new Error("Invalid standby message");
}

function decode(text, size) {
  requireValid(typeof text === "string" && /^[A-Za-z0-9_-]+$/.test(text));
  const bytes = Uint8Array.from(atob(text.replaceAll("-", "+").replaceAll("_", "/")),
    ch => ch.charCodeAt(0));
  requireValid(bytes.length === size && encode(bytes) === text);
  return bytes;
}

const message = (...parts) => new TextEncoder().encode(["BM1", ...parts].join("|"));

export async function invitation(text) {
  requireValid(text.length <= 500);
  const fields = text.trim().split("|");
  const [version, role, host, ticket, owner] = fields;
  requireValid(fields.length === 5 && version === "BM1" && role === "subscriber");
  requireValid(host === location.hostname);
  decode(ticket, 32);
  const monitor = await crypto.subtle.importKey("spki", decode(owner, 91), algorithm, false, ["verify"]);
  const pair = await crypto.subtle.generateKey(algorithm, false, ["sign", "verify"]);
  const key = encode(await crypto.subtle.exportKey("spki", pair.publicKey));
  const hash = await crypto.subtle.digest("SHA-256", decode(key, 91));
  const fingerprint = Array.from(new Uint8Array(hash, 0, 8), n => n.toString(16).padStart(2, "0"))
    .join("").toUpperCase().match(/.{4}/g).join(" ");
  return { ticket, device: { owner, monitor, key, fingerprint, signer: pair.privateKey } };
}

// One binding per browser profile. Store CryptoKeys directly. Never store an invitation.
export function preferences() {
  return new Promise((resolve, reject) => {
    const request = indexedDB.open("monitor-standby", 1);
    request.onerror = () => reject(request.error);
    request.onupgradeneeded = () => request.result.createObjectStore("pairing");
    request.onsuccess = () => {
      const db = request.result;
      const run = (mode, task) => new Promise((done, fail) => {
        const tx = db.transaction("pairing", mode);
        const op = task(tx.objectStore("pairing"));
        tx.oncomplete = () => done(op.result);
        tx.onabort = () => fail(tx.error);
      });
      resolve({
        load: () => run("readonly", store => store.get("device")),
        save: device => run("readwrite", store => store.put(device, "device")),
        forget: () => run("readwrite", store => store.delete("device")),
      });
    };
  });
}

// Keep asynchronous Web Crypto operations in wire order. A closed link
// cannot publish status or send messages after a later attempt starts.
export class Link {
  constructor(device, ticket, update) {
    this.device = device;
    this.ticket = ticket;
    this.update = update;
    this.state = "opening";
    this.deadline = Date.now() + 20000;
    this.socket = new WebSocket(`wss://${location.host}/v1/standby`);
    let queue = Promise.resolve();
    this.socket.onmessage = event => {
      queue = queue.then(() => {
        if (this.closed) return;
        requireValid(typeof event.data === "string" && event.data.length <= 2048);
        return this.receive(JSON.parse(event.data));
      }).catch(() => this.close("invalid"));
    };
    this.socket.onclose = event => {
      queue.then(() => this.close(event.code === 1008 ? "declined" : "lost"));
    };
    this.timer = setInterval(() => this.tick(), 250);
  }

  close(reason = "disconnected") {
    if (this.closed) return;
    this.closed = true;
    clearInterval(this.timer);
    this.socket.close();
    this.update(reason);
  }

  async send(type, fields, ...parts) {
    const bytes = await crypto.subtle.sign(signing, this.device.signer, message(type, ...parts));
    if (this.closed) return;
    this.socket.send(JSON.stringify({ type, ...fields, signature: encode(bytes) }));
  }

  async receive(msg) {
    if (this.state === "opening") {
      requireValid(msg.type === "challenge");
      decode(msg.nonce, 32);
      const ticket = this.ticket;
      this.ticket = "";
      this.state = ticket ? "pairing" : "returning";
      return this.send("auth", { role: "subscriber", key: this.device.key, ticket },
        "subscriber", msg.nonce, ticket);
    }
    if (msg.type === "waiting" && this.state === "pairing") {
      this.state = "waiting";
      this.deadline = Date.now() + 120000;
      this.update("waiting");
      return;
    }
    if (msg.type === "joined" && ["waiting", "returning"].includes(this.state)) {
      requireValid(msg.key === this.device.owner);
      decode(msg.session, 32);
      this.session = msg.session;
      this.state = "joined";
      this.update("verifying");
      return this.probe();
    }
    requireValid(this.state === "joined");
    if (msg.type === "ended" || msg.type === "revoked") return this.close(msg.type);
    requireValid(msg.type === "reply" && this.pending && msg.nonce === this.pending);
    const valid = await crypto.subtle.verify(signing, this.device.monitor, decode(msg.signature, 64),
      message("reply", this.session, this.pending));
    if (this.closed) return;
    requireValid(valid);
    const now = Date.now();
    if (now < this.sent || now >= this.deadline) return this.close("timeout");
    this.pending = null;
    this.proof = now;
    this.update("connected", now - this.sent);
  }

  probe() {
    this.sent = Date.now();
    this.deadline = this.sent + 10000;
    this.pending = encode(crypto.getRandomValues(new Uint8Array(32)));
    return this.send("probe", { nonce: this.pending }, this.session, this.pending);
  }

  tick() {
    if (this.closed) return;
    const now = Date.now();
    if (this.state !== "joined") {
      if (now >= this.deadline) this.close(this.state === "waiting" ? "declined" : "lost");
      return;
    }
    // A background tab may wake after a long gap with no pending probe.
    if (now < this.sent || (this.pending && now >= this.deadline) ||
        (this.proof && now - this.proof >= 12000)) return this.close("timeout");
    if (this.proof) this.update("age", now - this.proof);
    if (!this.pending && now - this.sent >= 2000) this.probe().catch(() => this.close("lost"));
  }
}
