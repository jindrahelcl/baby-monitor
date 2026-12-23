// The listener owns these notifications. They never start a monitor, listen
// to the room, or change alarm state. Keep private details off the lock screen.
const hints = {
  test: "Desktop alerts are on. Keep the monitor tab open.",
  sound: "Sound detected. Click to open the monitor.",
  alarm: "Connection alarm. Check the monitor.",
};

export class DesktopAlerts {
  constructor(failed) {
    this.failed = failed;
    this.open = new Map();
    this.reset();
  }

  get supported() {
    return typeof globalThis.Notification === "function" && typeof Notification.requestPermission === "function";
  }

  get allowed() {
    return this.supported && Notification.permission === "granted";
  }

  close(kind) {
    const item = this.open.get(kind);
    this.open.delete(kind);
    if (item) try { item.close(); } catch { /* Already dismissed by the system. */ }
  }

  clear() {
    for (const kind of this.open.keys()) this.close(kind);
  }

  reset() {
    this.clear();
    this.lastEvent = 0;
    this.ringing = false;
    this.enabled = false;
  }

  show(kind, silent) {
    if (kind !== "test" && (!this.enabled || (!document.hidden && document.hasFocus()))) return;
    if (!this.allowed) return this.failed();
    this.close(kind);
    try {
      const item = new Notification("Baby Monitor", {
        body: hints[kind], tag: "monitor-" + kind, silent,
      });
      this.open.set(kind, item);
      item.onclick = () => {
        if (this.open.get(kind) !== item) return;
        window.focus();
        this.close(kind);
      };
      item.onclose = () => {
        if (this.open.get(kind) === item) this.open.delete(kind);
      };
      item.onerror = () => {
        if (this.open.get(kind) !== item) return;
        this.open.delete(kind);
        this.failed();
      };
    } catch { this.failed(); }
  }

  sound(sound) {
    if (!["notify", "auto"].includes(sound.mode)) this.close("sound");
    if (sound.event <= this.lastEvent) return;
    // Consume every event once, even in the foreground or if a reply is
    // repeated after reconnecting. Never re-send it on a visibility change.
    this.lastEvent = sound.event;
    if (sound.active && ["notify", "auto"].includes(sound.mode)) {
      this.show("sound", sound.mode === "notify" && !sound.blocked);
    }
  }

  alarm(value) {
    const ringing = !!value?.ringing;
    if (ringing && !this.ringing) this.show("alarm", !value.blocked);
    if (!ringing && this.ringing) this.close("alarm");
    this.ringing = ringing;
  }
}
