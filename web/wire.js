export const encode = bytes => btoa(String.fromCharCode(...new Uint8Array(bytes)))
  .replaceAll("+", "-").replaceAll("/", "_").replace(/=+$/, "");

export function requireValid(value) {
  if (!value) throw new Error("Invalid standby message");
}

export function decode(text, size) {
  requireValid(typeof text === "string" && /^[A-Za-z0-9_-]+$/.test(text));
  const bytes = Uint8Array.from(atob(text.replaceAll("-", "+").replaceAll("_", "/")),
    ch => ch.charCodeAt(0));
  requireValid(bytes.length === size && encode(bytes) === text);
  return bytes;
}

export const message = (...parts) => new TextEncoder().encode(["BM1", ...parts].join("|"));
