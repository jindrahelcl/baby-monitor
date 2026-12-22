import { controls, invitation, Link, preferences, release, warningMs } from "./standby.js";
import { scan } from "./scanner.js";
import { hideVideo, showFrame, videoPanel } from "./viewer.js";

const el = id => document.getElementById(id);
const lens = document.querySelector(".lens");
let storage, saved, link, stopCamera;
let generation = 0;
let prefs = controls();
el("version").textContent = release;

function remember(change) {
  prefs = controls({ ...prefs, ...change });
  if (saved) storage.remember(prefs).catch(() => notice("Couldn’t save preferences on this browser."));
}

function nameLabel() {
  setText("label", prefs.name || "Browser subscriber");
  el("monitor-name").value = prefs.name;
}
el("save-name").onclick = () => {
  remember({ name: el("monitor-name").value });
  nameLabel();
  el("manage").open = false;
};
el("monitor-name").onkeydown = event => {
  if (event.key === "Enter") el("save-name").click();
};

function volume(value) {
  el("volume").value = value;
  setText("volume-value", value + "%");
  link?.listener.setVolume(value);
}
el("volume").oninput = () => {
  const value = Number(el("volume").value);
  volume(value);
  remember({ volume: value });
};

for (const id of ["delay", "power-alert", "recovery-alert"]) {
  el(id).onchange = () => remember({
    delay: Number(el("delay").value), power: el("power-alert").checked, recovery: el("recovery-alert").checked,
  });
}
function debugPanel() {
  const details = el("connection");
  details.open = location.hash === "#debug";
}
window.addEventListener("hashchange", debugPanel);

el("host").textContent = location.host;
el("command").textContent = "sudo -u baby-monitor timeout 2 head -n1 /var/lib/baby-monitor/invitation";

function notice(message = "") {
  el("notice").hidden = !message;
  el("notice").textContent = message;
}

function view(panel, status, title, detail, cancel = "") {
  if (panel !== "metrics") hideVideo();
  for (const section of document.querySelectorAll("section")) section.hidden = section.id !== panel;
  document.body.dataset.panel = panel;
  document.body.classList.remove("sound-warning");
  el("status").textContent = status;
  el("title").textContent = title;
  el("detail").textContent = detail;
  el("cancel").hidden = !cancel;
  el("cancel").textContent = cancel;
  el("invitation").value = "";
  lens.hidden = panel !== "camera";
  notice();
}

function home(message) {
  generation++;
  if (!saved) {
    prefs = controls();
    el("session-report").hidden = true;
    setText("session-totals", "");
  }
  el("manage").open = false;
  el("versions").hidden = true;
  nameLabel();
  stopCamera?.();
  stopCamera = null;
  if (saved) {
    view("returning", "Disconnected", "Browser paired",
      "Start the monitor on the phone, then connect here. You choose when to listen or watch.");
  } else {
    view("pair", "Not paired", "Pair this browser",
      "On the phone, tap Start monitor or Start with video, then Pair a subscriber. Leave the QR code on screen.");
  }
  notice(message);
}

function terminal(message) {
  view("terminal", "Pairing", "Use Pi invitation",
    "While the phone shows the QR code, run this once over SSH on the Pi. Pair within two minutes.",
    "Cancel");
  notice(message);
  el("invitation").focus();
}

const failures = {
  incompatible: "Incompatible Pi version. Update the Pi and refresh this tab.",
  ended: "Monitor stopped.",
  away: "The phone is offline. Try Connect once the monitor is running.",
  unavailable: "Sound detection is unavailable. Check the monitor and reconnect.",
  changed: "The monitor started a different session. Select Connect to join it.",
  revoked: "The monitor revoked this browser’s access.",
  invalid: "Couldn’t verify the monitor. Check the pairing on your phone.",
  timeout: "No fresh reply from the phone. Check the monitor and try connecting again.",
  lost: "Connection lost. Check the network and start the monitor.",
};

function alarmPanel(value) {
  const state = value?.text || "Loss alarm off";
  if (el("alarm-state").textContent !== state) el("alarm-state").textContent = state;
  el("loss").classList.toggle("alarm-warning", !!value?.warning);
  el("silence").hidden = !value?.ringing;
  if (value && !el("delay").disabled) el("alarm-choices").open = false;
  el("delay").disabled = !!value;
  el("power-alert").disabled = el("recovery-alert").disabled = !!value;
  const title = value ? "Turn off alarm" : "Test & arm alarm";
  if (el("arm").textContent !== title) el("arm").textContent = title;
  el("loss").hidden = !value && document.body.dataset.panel !== "metrics";
}

function connect(device, ticket = "") {
  view("pending", "Connecting", "Connecting…", "Waiting for the monitor.", "Cancel");
  const current = ++generation;
  let longest = 0;
  el("session-report").hidden = true;
  el("session-report").open = false;
  el("alarm-choices").open = false;
  el("power-choice").hidden = el("monitor-power").hidden = true;
  el("power-alert").checked = prefs.power;
  el("recovery-alert").checked = prefs.recovery;
  el("versions").hidden = true;
  el("audio-debug").hidden = true;
  debugPanel();
  // Move the preferred action only between sessions, never under a pointer.
  const row = document.querySelector(".modes");
  for (const [id] of modes) row.append(el(id));
  row.prepend(el(modes.find(([, mode]) => mode === prefs.mode)[0]));
  alarmPanel(null);
  el("tuning").open = false;
  el("confirmation").textContent = "";
  el("delay").value = prefs.delay;
  el("audio").hidden = true;
  el("gap").textContent = "—";
  el("retries").textContent = "0";
  function recordGap(ms) {
    if (ms <= longest) return;
    longest = ms;
    el("gap").textContent = (ms / 1000).toFixed(1) + " s";
  }
  function update(state, value) {
    if (current !== generation) {
      if (state === "frame") value?.close();
      return;
    }
    if (state === "versions") {
      el("versions").hidden = !value;
      setText("versions", value);
    } else if (state === "report") {
      el("session-report").hidden = false;
      setText("session-totals", value);
    } else if (state === "power") {
      el("power-choice").hidden = el("monitor-power").hidden = !value;
      if (value) {
        const label = value.plugged ? "Plugged in" : value.low ? "Low battery" : "Unplugged";
        setText("monitor-power", "Monitor battery " + value.percent + "% · " + label);
        el("monitor-power").classList.toggle("low", value.low);
      }
    } else if (state === "waiting") {
      view("comparison", "Pairing", "Compare both screens",
        "Check all four groups on the phone. If they match, tap Codes match · Approve. Otherwise tap Reject.", "Cancel");
      el("fingerprint").textContent = device.fingerprint;
    } else if (state === "verifying") {
      view("pending", "Connecting", "Verifying monitor…", "Waiting for a signed reply.", "Cancel");
    } else if (state === "connected") {
      if (!saved) {
        saved = device;
        storage.save(device).catch(() => {
          if (current === generation) notice("Pairing only lasts in this tab. Allow site storage to reconnect later.");
        });
      }
      if (document.body.dataset.panel !== "metrics") {
        view("metrics", "Connected", "Monitor connected",
          "Keep this tab visible and your device awake.", "Disconnect");
      }
      el("loss").hidden = false;
      el("rtt").textContent = value + " ms";
      el("age").textContent = "Just now";
    } else if (state === "alarm") {
      alarmPanel(value);
    } else if (state === "alarmError") {
      notice("Couldn’t start the alarm. Check this tab’s sound settings.");
    } else if (state === "unconfirmed") {
      el("monitor-power").hidden = true;
      hideVideo();
      el("tuning").open = false;
      document.body.dataset.panel = "interrupted";
      el("audio").hidden = true;
      el("status").textContent = "Disconnected";
      el("title").textContent = "Check the monitor";
      el("detail").textContent = failures[value] || "The session ended without confirmation. Disconnect and check the phone.";
      el("rtt").textContent = "—";
    } else if (state === "playbackError") {
      notice("Couldn’t open audio. Check this tab’s sound settings and try Listen again.");
    } else if (state === "videoError") {
      notice("Couldn’t open video. Check this browser and try again.");
    } else if (state === "frame") {
      if (!value || document.body.dataset.panel === "metrics" && canWatch()) showFrame(value);
      else value?.close();
    } else if (state === "video") {
      if (document.body.dataset.panel === "metrics") videoPanel(value, !el("audio").hidden);
    } else if (state === "audio") {
      if (document.body.dataset.panel !== "metrics") return;
      el("audio").hidden = !value;
      if (!value) {
        el("detail").textContent = "Standby only. For audio, use Start monitor on the phone and check the Pi update.";
        return;
      }
      const { warning, label, level } = value;
      if (warning !== document.body.classList.contains("sound-warning")) {
        document.body.classList.toggle("sound-warning", warning);
        el("title").textContent = warning ? "Check audio" : "Monitor connected";
        el("detail").textContent = warning ? "The phone is still replying." : "Keep this tab visible and your device awake.";
      }
      if (el("mic").textContent !== label) el("mic").textContent = label;
      const debug = link.listener.diagnostics(el("connection").open && value.sound.mode === "live");
      el("audio-debug").hidden = !debug;
      setText("audio-debug", debug);
      soundPanel(value.sound);
      el("level").hidden = !value.sound.expecting || warning;
      el("level").value = Math.max(0, 60 + 20 * Math.log10(Math.max(.001, level)));
    } else if (state === "retrying") {
      el("monitor-power").hidden = true;
      hideVideo();
      el("tuning").open = false;
      el("audio").hidden = true;
      document.body.dataset.panel = "retrying";
      el("loss").hidden = !link?.alarm.armed;
      el("status").textContent = "Reconnecting";
      el("title").textContent = "Connection interrupted";
      el("detail").textContent = "Retrying automatically. Waiting for a fresh reply from the phone.";
      el("rtt").textContent = "—";
      el("retries").textContent = String(value);
    } else if (state === "age") {
      recordGap(value);
      el("age").textContent = value < 1000 ? "Just now" : Math.floor(value / 1000) + " s ago";
      if (value >= warningMs && document.body.dataset.panel === "metrics") {
        el("monitor-power").hidden = true;
        hideVideo();
        el("audio").hidden = true;
        el("tuning").open = false;
        document.body.dataset.panel = "stale";
        el("loss").hidden = !link?.alarm.armed;
        el("status").textContent = "Delayed";
        el("title").textContent = "Reply overdue";
        el("detail").textContent = "No fresh reply for five seconds. Still checking…";
      }
    } else {
      link = null;
      if (state === "revoked") {
        saved = null;
        storage.forget().catch(() => notice("Clear this site’s data to remove the old pairing."));
      }
      let message = failures[state];
      if (state === "declined") message = saved ?
        "Connection declined. Check that the monitor is running, this browser is approved and no other tab is connected." :
        "Invitation closed or expired. Tap Pair a subscriber again on the monitor.";
      home(message);
    }
  }
  try {
    link = new Link(device, ticket, update);
    volume(prefs.volume);
  } catch {
    home(failures.lost);
  }
}

async function pair(text) {
  stopCamera?.();
  stopCamera = null;
  const current = ++generation;
  const manual = !el("terminal").hidden;
  el("invitation").value = "";
  try {
    const { ticket, device } = await invitation(text);
    if (current === generation) connect(device, ticket);
  } catch {
    if (current === generation) {
      const error = "Use a subscriber invitation from this server. Check that the entire code is included.";
      if (manual) terminal(error);
      else home(error);
    }
  }
}

el("manual").onclick = () => terminal();
el("copy").onclick = async () => {
  try {
    await navigator.clipboard.writeText(el("command").textContent);
    el("copy").textContent = "Copied";
    setTimeout(() => { el("copy").textContent = "Copy command"; }, 2000);
  } catch {
    notice("Select the command and copy it manually.");
  }
};
el("request").onclick = () => pair(el("invitation").value);
el("invitation").onkeydown = event => {
  if (event.key === "Enter") el("request").click();
};
el("scan").onclick = () => {
  view("camera", "Scanning", "Scan the QR code",
    "Hold the phone up to your webcam. Fit the entire QR code inside the square. Frames stay in this tab.", "Cancel");
  stopCamera = scan(lens.querySelector("video"), pair, home);
};
el("arm").onclick = async () => {
  notice();
  el("arm").disabled = true;
  try {
    await link?.toggleAlarm(Number(el("delay").value), {
      power: el("power-alert").checked, recovery: el("recovery-alert").checked,
    });
  }
  finally { el("arm").disabled = false; }
};
el("silence").onclick = () => link?.acknowledge();
const modes = [
  ["listen", "live", "Listen", "Stop listening"],
  ["automatic", "auto", "Listen on sound", "Stop auto"],
  ["notify", "notify", "Alert only", "Stop alerts"],
];

function setText(id, text) {
  if (el(id).textContent !== text) el(id).textContent = text;
}

function soundPanel(sound) {
  const preferred = sound.enabled ? prefs.mode : "live";
  el("volume-row").hidden = !["live", "auto"].includes(sound.mode);
  for (const [id, mode, start, stop] of modes) {
    const active = sound.mode === mode;
    el(id).hidden = mode !== "live" && !sound.enabled;
    el(id).classList.toggle("outline", !active && (mode !== preferred || sound.mode !== "idle"));
    el(id).setAttribute("aria-pressed", String(active));
    setText(id, active ? stop : start);
  }
  el("tuning").hidden = !sound.enabled;
  const note = sound.mode === "notify" ? "One chime per event. Room audio stays on the phone." :
    sound.mode === "auto" ? "Playback includes up to 5 seconds before the trigger." : "";
  el("mode-note").hidden = !note;
  setText("mode-note", note);
  if (!sound.enabled) return;
  const [threshold, duration, quiet] = sound.options;
  setText("applied", threshold + " dBFS · " + duration / 1000 + " s · " + quiet + " s");
  if (el("tuning").open) {
    el("room").value = sound.level;
    setText("room-peak", sound.level === -96 ? "Waiting for level…" :
      "Room peak " + sound.level + " dBFS · Slide left for quieter sounds");
    if (sound.pending) setText("confirmation", "Waiting for the monitor…");
    else if (el("confirmation").textContent === "Waiting for the monitor…")
      setText("confirmation", "Applied on the monitor");
  }
}

for (const [id, mode] of modes) {
  el(id).onclick = async () => {
    notice();
    for (const [target] of modes) el(target).disabled = true;
    try {
      const current = link;
      await current?.choose(mode);
      if (current && current === link && current.sound.mode === mode) remember({ mode });
    }
    finally { for (const [target] of modes) el(target).disabled = false; }
  };
}
el("tuning").ontoggle = () => {
  if (!link?.sound.enabled) return;
  if (el("tuning").open) {
    const [threshold, duration, quiet] = link.sound.pending || link.sound.options;
    el("threshold").value = threshold;
    el("duration").value = duration;
    el("quiet").value = quiet;
    el("threshold").oninput();
  }
  link.configure(el("tuning").open);
};
el("threshold").oninput = () => {
  setText("threshold-value", el("threshold").value + " dBFS");
  setText("confirmation", "");
};
el("duration").onchange = el("quiet").onchange = () => setText("confirmation", "");
el("apply-sound").onclick = () => {
  const values = ["threshold", "duration", "quiet"].map(id => Number(el(id).value));
  link?.configure(true, values);
};
el("connect").onclick = () => connect(saved);
el("forget").onclick = async () => {
  if (!confirm("Remove this browser’s key? Revoke the subscriber on the phone before pairing again.")) return;
  try {
    await storage.forget();
    saved = null;
    home();
  } catch {
    notice("Couldn’t remove the pairing. Clear this site’s data in your browser.");
  }
};
el("cancel").onclick = () => link ? link.close() : home();
el("watch").onclick = () => link?.watch();
el("stop-video").onclick = () => link?.stopWatching();
const canWatch = () => !document.hidden || document.pictureInPictureElement === el("floating-view");
el("floating-view").addEventListener("leavepictureinpicture", () => {
  if (document.hidden) link?.stopWatching();
});
document.addEventListener("visibilitychange", () => {
  if (!canWatch()) link?.stopWatching();
  if (document.hidden) el("tuning").open = false;
  if (document.hidden && stopCamera) home("Scan cancelled when you left this tab.");
  if (!document.hidden) link?.tick();
});
window.addEventListener("pagehide", () => {
  generation++;
  hideVideo();
  stopCamera?.();
  link?.close();
  link = null;
  el("invitation").value = "";
});
window.addEventListener("pageshow", event => {
  if (event.persisted) location.reload();
});

try {
  if (!isSecureContext || !crypto.subtle || location.protocol !== "https:") throw new Error();
  storage = await preferences();
  saved = await storage.load();
  if (saved) prefs = controls(await storage.controls());
  home();
} catch {
  view("unavailable", "Unavailable", "Browser unavailable",
    "Open this site over HTTPS in a current browser with site storage enabled.");
}
