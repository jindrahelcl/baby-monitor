import { controls, invitation, Link, preferences, release, warningMs } from "./standby.js";
import { DesktopAlerts } from "./desktop.js";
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
  if (saved) return storage.remember(prefs).catch(() => notice("Couldn’t save preferences on this browser."));
}

const desktopButton = el("desktop-alerts");
const desktop = new DesktopAlerts(() => {
  setDesktop(false);
  desktopHelp("Desktop alerts couldn’t be shown. Check notification permissions for this site and your computer.");
});

function desktopHelp(message, chromeTip = false) {
  setText("desktop-note", message);
  el("chrome-tip").hidden = !chromeTip;
  el("desktop-help").hidden = false;
  if (!document.hidden) el("desktop-help").scrollIntoView({ block: "nearest" });
}

function setDesktop(enabled) {
  desktop.enabled = enabled;
  desktopButton.setAttribute("aria-checked", String(enabled));
  if (!enabled) desktop.clear();
  if (prefs.desktop !== enabled) remember({ desktop: enabled });
}

desktopButton.onclick = async () => {
  el("desktop-help").hidden = true;
  if (desktop.enabled) return setDesktop(false);
  const current = link;
  desktopButton.disabled = true;
  try {
    const result = desktop.allowed ? "granted" : await Notification.requestPermission();
    if (!current || current !== link) return;
    if (result !== "granted") {
      desktopHelp(result === "denied" ?
        "Desktop alerts are blocked. Allow notifications in this site’s browser settings, then try again." :
        "Desktop alerts are off. Allow notifications when you’re ready.");
      return;
    }
    setDesktop(true);
    const chrome = /Chrome\//.test(navigator.userAgent) && !/Edg\/|OPR\//.test(navigator.userAgent);
    desktopHelp("Check for a test notification. Use Alert only or Auto listen for room sounds. Turn on the connection alarm separately.",
      chrome && !prefs.dismissedTip);
    desktop.show("test", false);
  } catch {
    if (current === link) desktopHelp("Desktop alerts are unavailable in this browser.");
  } finally { desktopButton.disabled = false; }
};
el("active-site").textContent = location.hostname;
el("dismiss-help").onclick = () => {
  if (!el("chrome-tip").hidden) remember({ dismissedTip: true });
  el("desktop-help").hidden = true;
  desktop.close("test");
  desktopButton.focus({ preventScroll: true });
};

function nameLabel() {
  setText("label", prefs.name || (saved ? "Monitor phone" : "Browser setup"));
  el("monitor-name").value = prefs.name;
}
el("save-name").onclick = async () => {
  await remember({ name: el("monitor-name").value });
  nameLabel();
  el("manage").open = false;
  el("manage").querySelector("summary").focus();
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
  if (panel !== "metrics") {
    hideVideo();
    desktop.reset();
    desktopButton.hidden = el("desktop-help").hidden = true;
  } else {
    desktopButton.hidden = !desktop.supported;
    setDesktop(prefs.desktop && desktop.allowed);
  }
  for (const section of document.querySelectorAll("section")) section.hidden = section.id !== panel;
  document.body.dataset.panel = panel;
  document.body.classList.remove("sound-warning");
  el("connection").hidden = el("awake").hidden = panel !== "metrics";
  el("power").hidden = el("elapsed").hidden = el("level").hidden = true;
  el("status").textContent = status;
  el("title").textContent = title;
  el("detail").textContent = detail;
  el("cancel").hidden = !cancel;
  el("cancel").textContent = cancel;
  el("invitation").value = "";
  lens.hidden = panel !== "camera";
  notice();
  if (document.activeElement?.closest("[hidden]")) el("title").focus({ preventScroll: true });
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
    view("returning", "Disconnected", "Ready to connect",
      "Start the monitor on the phone, then connect here. Sound, video and the alarm start off.");
  } else {
    view("pair", "Not paired", "Pair this browser", "");
  }
  notice(message);
}

function terminal(message) {
  view("terminal", "Pairing", "Paste invitation",
    "While the phone shows the QR code, run this once over SSH on the Pi. Pair within two minutes.",
    "Cancel");
  notice(message);
  el("invitation").focus();
}

const failures = {
  busy: "Two listeners are connected. Try again when one disconnects.",
  incompatible: "Incompatible Pi version. Update the Pi and refresh this tab.",
  ended: "Monitor stopped.",
  away: "The phone didn’t reply. Check that the monitor is running and try again.",
  unavailable: "Sound detection is unavailable. Check the monitor and reconnect.",
  changed: "The monitor started a different session. Select Connect to join it.",
  revoked: "The monitor revoked this browser’s access. Pair again to reconnect.",
  invalid: "Couldn’t verify the monitor. Check the pairing on your phone.",
  timeout: "The phone didn’t reply in time. Check the monitor and try connecting again.",
  lost: "Connection lost. Check the network and start the monitor.",
};

function alarmPanel(value) {
  desktop.alarm(value);
  const { reason, blocked, ringing, silenced, recovered } = value || {};
  const unavailable = !value && document.body.dataset.panel !== "metrics";
  const state = !value ? "Off" : silenced ? "Silenced" : blocked ? "Blocked" : ringing ? "Ringing" : "On";
  let hint = "Warns you if the phone stops replying or audio fails.";
  if (unavailable) hint = "The alarm is off. You can turn it on once the phone reconnects.";
  else if (silenced) hint = document.body.dataset.panel === "interrupted" ?
    "This alarm is silent. Check the phone, then disconnect and start a new connection." :
    "Silenced until the problem clears. The alarm stays on for future interruptions.";
  else if (reason) hint = reason + (ringing ? ". Check the phone now." : ". Waiting for recovery.");
  else if (recovered) hint = "Recovered. The alarm is still on for this connection.";
  else if (value) hint = "Check that you heard both test tones.";
  if (blocked) hint = "Alarm audio blocked. Check this tab’s sound settings." + (reason ? " " + hint : "");

  setText("alarm-state", state);
  setText("alarm-hint", hint);
  el("loss").classList.toggle("alarm-warning", !!value?.warning);
  el("loss").classList.toggle("armed", !!value);
  el("alarm-actions").hidden = el("alarm-choices").hidden = unavailable;
  el("resume-alarm").hidden = !blocked || link.alarm.context?.state === "running";
  const justRang = ringing && el("silence").hidden;
  const moveFocus = !ringing && document.activeElement === el("silence");
  el("silence").hidden = !ringing;
  if (value && !el("delay").disabled) el("alarm-choices").open = false;
  el("delay").disabled = !!value;
  el("alarm-lock").hidden = !value;
  el("power-alert").disabled = el("recovery-alert").disabled = !!value;
  setText("arm", value ? "Turn off alarm" : "Test & turn on");
  el("arm").classList.toggle("secondary", !!value);
  if (justRang) {
    // A zoomed camera or expanded settings must never hide the silence action.
    if (document.fullscreenElement === el("viewer")) document.exitFullscreen().catch(() => {});
    el("tuning").open = false;
    el("white-noise").open = false;
    el("loss").scrollIntoView({ block: "nearest" });
  }
  if (moveFocus) el("arm").focus({ preventScroll: true });
}

function interruption(panel, status, title, detail) {
  hideVideo();
  el("power").hidden = el("audio").hidden = el("level").hidden = true;
  el("tuning").open = false;
  document.body.dataset.panel = panel;
  document.body.classList.remove("sound-warning");
  setText("status", status);
  setText("title", title);
  setText("detail", detail);
  setText("rtt", "—");
  el("audio-debug").hidden = true;
  el("elapsed").hidden = false;
  if (!link.alarm.armed) alarmPanel(null);
}

function connect(device, ticket = "") {
  noisePanel(null);
  view("pending", "Connecting", "Connecting…", "Waiting for the monitor.", "Cancel");
  const current = ++generation;
  let longest = 0;
  el("session-report").hidden = true;
  el("session-report").open = false;
  el("alarm-choices").open = false;
  el("power-choice").hidden = el("power").hidden = true;
  el("power-alert").checked = prefs.power;
  el("recovery-alert").checked = prefs.recovery;
  el("versions").hidden = true;
  el("audio-debug").hidden = true;
  debugPanel();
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
    } else if (state === "noise") {
      noisePanel(value);
    } else if (state === "power") {
      el("power-choice").hidden = el("power").hidden = !value;
      if (value) {
        const label = value.plugged ? "Plugged in" : value.low ? "Low battery" : "Unplugged";
        setText("monitor-power", value.percent + "% · " + label);
        el("power").classList.toggle("low", value.low);
        el("power").classList.toggle("plugged", value.plugged);
      }
    } else if (state === "waiting") {
      view("comparison", "Pairing", "Compare both screens",
        "Check all four groups on the phone. If they match, tap Codes match · Approve. Otherwise tap Reject.", "Cancel");
      el("fingerprint").textContent = device.fingerprint;
    } else if (state === "verifying") {
      view("pending", "Connecting", "Verifying monitor…", "Waiting for the phone to reply.", "Cancel");
    } else if (state === "connected" || state === "paired") {
      if (!saved) {
        saved = device;
        storage.save(device).catch(() => {
          if (saved === device) notice("Pairing only lasts in this tab. Allow site storage to reconnect later.");
        });
      }
      if (state === "paired") {
        link = null;
        home("Paired. Two listeners are connected. You can connect when one disconnects.");
        return;
      }
      if (document.body.dataset.panel !== "metrics") {
        nameLabel();
        view("metrics", "Connected", "Connected", "", "Disconnect");
        if (!link.alarm.armed) alarmPanel(null);
      }
      el("rtt").textContent = value + " ms";
      el("age").textContent = "Just now";
    } else if (state === "alarm") {
      alarmPanel(value);
    } else if (state === "alarmError") {
      notice("Couldn’t start the alarm. Check this tab’s sound settings.");
    } else if (state === "unconfirmed") {
      interruption("interrupted", "Disconnected", "Check the phone",
        value === "ended" ? "The connection ended. We couldn’t confirm that someone stopped the monitor." :
          failures[value] || "The connection ended unexpectedly. Check the monitor before reconnecting.");
    } else if (state === "playbackError") {
      notice("Couldn’t open audio. Check this tab’s sound settings and try again.");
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
        setText("title", "Standby only");
        setText("detail", "For room sound, choose Start monitor on the phone.");
        return;
      }
      const { warning, label, level, sound } = value;
      document.body.classList.toggle("sound-warning", warning);
      setText("title", warning ? "Check audio" : sound.mode === "idle" ? "Room sound is off" : label);
      setText("detail", warning ? label : "");
      const debug = link.listener.diagnostics(el("connection").open && value.sound.mode === "live");
      el("audio-debug").hidden = !debug;
      setText("audio-debug", debug);
      desktop.sound(sound);
      soundPanel(sound);
      el("level").hidden = !value.sound.expecting || warning;
      el("level").value = Math.max(0, 60 + 20 * Math.log10(Math.max(.001, level)));
    } else if (state === "retrying") {
      interruption("retrying", "Reconnecting", "Connection interrupted",
        "Trying to reconnect automatically. Check the phone if this continues.");
      setText("retries", String(value));
    } else if (state === "age") {
      recordGap(value);
      const age = value < 1000 ? "Just now" : Math.floor(value / 1000) + " s ago";
      setText("age", age);
      setText("elapsed", "Last reply · " + age);
      if (value >= warningMs && document.body.dataset.panel === "metrics") {
        interruption("stale", "Delayed", "Phone isn’t replying", "Still checking the connection…");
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
        "Invitation closed or expired. Tap Pair a listener again on the monitor.";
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
    "Hold the phone up to the camera. Fit the whole code inside the square.", "Cancel");
  stopCamera = scan(lens.querySelector("video"), pair, home);
};
el("arm").onclick = async () => {
  notice();
  if (el("arm").getAttribute("aria-disabled") === "true") return;
  el("arm").setAttribute("aria-disabled", "true");
  try {
    await link?.toggleAlarm(Number(el("delay").value), {
      power: el("power-alert").checked, recovery: el("recovery-alert").checked,
    });
  }
  finally { el("arm").removeAttribute("aria-disabled"); }
};
el("resume-alarm").onclick = async () => {
  const current = link;
  const context = current?.alarm.context;
  if (!context) return;
  try {
    await context.resume();
    if (link === current && context === current.alarm.context) current.tick();
  } catch {
    notice("Couldn’t enable the alarm sound. Check this tab’s sound settings.");
  }
};
el("silence").onclick = () => link?.acknowledge();
const modes = [
  ["listen", "live"],
  ["automatic", "auto"],
  ["notify", "notify"],
];

function setText(id, text) {
  if (el(id).textContent !== text) el(id).textContent = text;
}

let speaker;
function noisePanel(value) {
  const panel = el("white-noise");
  panel.hidden = !value;
  if (!value) {
    panel.open = false;
    speaker = null;
    return;
  }
  // Keep the user's unsaved edits through regular status renewals.
  if (speaker?.revision !== value.revision) {
    el("noise-volume").value = value.volume;
    setText("noise-level", value.volume + "%");
    el("noise-timer").value = value.minutes;
  }
  speaker = value;
  const playing = value.volume + "% · " + (value.minutes ? value.left + " min left" : "No timer");
  setText("noise-state", value.pending ? "Updating…" : value.playing ? playing :
    value.mode === "muted" ? "Phone muted" : value.mode === "error" ? "Playback stopped" : "Off");
  setText("noise-info", value.mode === "muted" ? "Turn up media volume on the bedroom phone and try again." :
    value.mode === "error" ? "Check the bedroom phone’s speaker and try again." : "");
  setText("noise-start", value.playing ? "Apply changes" : "Start white noise");
  el("noise-stop").hidden = !value.playing;
  for (const id of ["noise-volume", "noise-timer", "noise-start", "noise-stop"]) el(id).disabled = value.pending;
}

el("noise-volume").oninput = () => setText("noise-level", el("noise-volume").value + "%");
function setNoise(stop) {
  if (!speaker || !link?.setNoise(speaker.revision, stop ? 0 : Number(el("noise-volume").value),
      stop ? 0 : Number(el("noise-timer").value)))
    setText("noise-info", "Wait for a fresh monitor reply and try again.");
}
el("noise-start").onclick = () => setNoise(false);
el("noise-stop").onclick = () => setNoise(true);

function soundPanel(sound) {
  el("volume-row").hidden = !["live", "auto"].includes(sound.mode);
  for (const [id, mode] of modes) {
    const button = el(id);
    button.hidden = mode !== "live" && !sound.enabled;
    const pressed = String(sound.mode === mode);
    if (button.getAttribute("aria-pressed") !== pressed) button.setAttribute("aria-pressed", pressed);
  }
  el("tuning").hidden = !sound.enabled;
  const last = modes.find(([, mode]) => mode === prefs.mode);
  let note = last && !el(last[0]).hidden ? "Last used · " + el(last[0]).textContent.trim() :
    sound.enabled ? "Auto listen plays room audio when there’s noise. Alert only plays a chime." : "Tap Listen live to hear the room.";
  if (sound.mode === "live") note = "Tap Listen live again to stop.";
  if (sound.mode === "auto") note = "Includes up to 5 seconds before the noise. Tap again to stop.";
  if (sound.mode === "notify") note = "Alerts this session · " + sound.alerts + ". Tap Alert only again to stop.";
  if (desktop.enabled && sound.enabled && sound.mode === "idle") note = "Choose Alert only or Auto listen to get desktop alerts for sound.";
  setText("mode-note", note);
  if (!sound.enabled) return;
  const [threshold, duration, quiet] = sound.options;
  setText("applied", threshold + " dBFS · " + duration / 1000 + " s · " + quiet + " s");
  if (el("tuning").open) {
    el("room").value = sound.level;
    setText("room-peak", sound.level === -96 ? "Waiting for level…" :
      "Room level · " + sound.level + " dBFS");
    if (sound.pending) setText("confirmation", "Waiting for the monitor…");
    else if (el("confirmation").textContent === "Waiting for the monitor…")
      setText("confirmation", "Applied on the monitor");
  }
}

for (const [id, mode] of modes) {
  el(id).onclick = async () => {
    notice();
    if (link?.changing) return;
    for (const [target] of modes) el(target).setAttribute("aria-disabled", "true");
    try {
      const current = link;
      await current?.choose(mode);
      if (current && current === link && current.sound.mode === mode) remember({ mode });
    }
    finally { for (const [target] of modes) el(target).removeAttribute("aria-disabled"); }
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
  if (!confirm("Forget this pairing? To pair again, first remove this browser on the monitor phone.")) return;
  try {
    await storage.forget();
    saved = null;
    home();
  } catch {
    notice("Couldn’t remove the pairing. Clear this site’s data in your browser.");
  }
};
el("cancel").onclick = () => link ? link.close() : home();
el("watch").onclick = async () => {
  await link?.watch();
  if (!el("viewer").hidden) el("stop-video").focus({ preventScroll: true });
};
el("stop-video").onclick = () => {
  link?.stopWatching();
  el("watch").focus({ preventScroll: true });
};
const canWatch = () => !document.hidden || document.pictureInPictureElement === el("floating-view");
el("floating-view").addEventListener("leavepictureinpicture", () => {
  if (document.hidden) link?.stopWatching();
});
window.addEventListener("focus", () => {
  if (document.hidden) return;
  desktop.clear();
  if (desktop.enabled && !desktop.allowed) {
    setDesktop(false);
    desktopHelp("Desktop alerts are off because notification permission changed.");
  }
});
document.addEventListener("visibilitychange", () => {
  if (!canWatch()) link?.stopWatching();
  if (document.hidden) el("tuning").open = false;
  if (document.hidden && stopCamera) home("Scan cancelled when you left this tab.");
  if (!document.hidden) link?.tick();
});
window.addEventListener("pagehide", () => {
  generation++;
  desktop.reset();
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
