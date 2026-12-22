// Only decoded pixels reach the view. Zoom, panning and the optional floating
// player all use the same local canvas, without additional camera requests.
const el = id => document.getElementById(id);
const panel = el("viewer");
const canvas = el("camera-view");
const floating = el("floating-view");
const levels = [1, 1.5, 2, 3, 4];
let frame, zoom = 0, x = .5, y = .5, drag;

const pip = () => document.pictureInPictureElement === floating;
const full = () => document.fullscreenElement === panel;
const clamp = (v, min, max) => Math.max(min, Math.min(v, max));
const text = (id, value) => {
  if (el(id).textContent !== value) el(id).textContent = value;
};

function tip(problem = "") {
  const label = problem || (zoom ? "Drag the image or use the arrow keys to pan." : "");
  text("view-tip", label);
  el("view-tip").hidden = !label;
}

function draw() {
  const ctx = canvas.getContext("2d", { alpha: false });
  if (!frame) {
    ctx.fillStyle = "#071014";
    ctx.fillRect(0, 0, canvas.width, canvas.height);
    return;
  }
  const scale = levels[zoom], edge = .5 / scale;
  x = clamp(x, edge, 1 - edge);
  y = clamp(y, edge, 1 - edge);
  const { width, height } = frame;
  if (canvas.width !== width) canvas.width = width;
  if (canvas.height !== height) canvas.height = height;
  ctx.drawImage(frame, (x - edge) * width, (y - edge) * height, width / scale, height / scale,
    0, 0, width, height);
}

function controls() {
  el("zoom-in").disabled = !frame || zoom === levels.length - 1;
  el("zoom-out").disabled = !frame || !zoom;
  text("zoom-level", levels[zoom] + "×");
  canvas.classList.toggle("zoomed", !!zoom);
  canvas.tabIndex = zoom ? 0 : -1;
  el("fullscreen").hidden = !document.fullscreenEnabled || !panel.requestFullscreen;
  el("fullscreen").setAttribute("aria-pressed", String(full()));
  el("pip").hidden = !document.pictureInPictureEnabled || !floating.requestPictureInPicture || !canvas.captureStream;
  el("pip").disabled = !frame;
  el("pip").setAttribute("aria-pressed", String(pip()));
}

function closeFloating() {
  if (!floating.srcObject) return;
  if (pip()) document.exitPictureInPicture().catch(() => {});
  floating.srcObject.getTracks().forEach(track => track.stop());
  floating.srcObject = null;
}

export function showFrame(next) {
  const changed = !!frame !== !!next;
  frame?.close();
  frame = next;
  draw();
  if (!frame) closeFloating();
  if (changed) controls();
}

export function hideVideo() {
  if (frame) showFrame(null);
  if (full()) document.exitFullscreen().catch(() => {});
  panel.hidden = el("watch").hidden = el("camera-warning").hidden = true;
  el("scene").hidden = false;
  zoom = 0;
  x = y = .5;
  drag = null;
  tip();
}

export function videoPanel(state, audio) {
  if (!state || state === "off") {
    if (!panel.hidden) hideVideo();
    el("watch").hidden = !state;
    el("watch").setAttribute("aria-pressed", "false");
    text("watch-label", "Watch video");
    el("camera-warning").hidden = !!state || !audio;
    if (!state && audio) text("camera-warning", typeof createImageBitmap === "function" ?
      "For video, choose Start with video on the monitor." : "Video is unavailable in this browser.");
    return;
  }
  const opening = panel.hidden;
  el("watch").hidden = panel.hidden = false;
  el("scene").hidden = el("camera-warning").hidden = true;
  el("watch").setAttribute("aria-pressed", "true");
  text("watch-label", "Stop watching");
  const labels = {
    live: "Live video", starting: "Waiting for video…", error: "Camera unavailable",
    stale: "No fresh video", invalid: "Cannot display video",
  };
  panel.dataset.state = ["live", "starting"].includes(state) ? state : "warning";
  text("camera-status", labels[state]);
  if (opening) controls();
}

function resize(step) {
  zoom = clamp(zoom + step, 0, levels.length - 1);
  draw();
  controls();
  tip();
}

el("zoom-in").onclick = () => resize(1);
el("zoom-out").onclick = () => resize(-1);
canvas.onpointerdown = event => {
  if (!zoom || !frame) return;
  const rect = canvas.getBoundingClientRect();
  const scale = Math.min(rect.width / canvas.width, rect.height / canvas.height) * levels[zoom];
  drag = { id: event.pointerId, x, y, left: event.clientX, top: event.clientY, scale };
  canvas.setPointerCapture(event.pointerId);
};
canvas.onpointermove = event => {
  if (!drag || drag.id !== event.pointerId || !zoom || !frame) return;
  x = drag.x + (drag.left - event.clientX) / (canvas.width * drag.scale);
  y = drag.y + (drag.top - event.clientY) / (canvas.height * drag.scale);
  draw();
};
canvas.onlostpointercapture = () => { drag = null; };
canvas.onkeydown = event => {
  if (!zoom || !frame) return;
  const step = .2 / levels[zoom];
  if (event.key === "ArrowLeft") x -= step;
  else if (event.key === "ArrowRight") x += step;
  else if (event.key === "ArrowUp") y -= step;
  else if (event.key === "ArrowDown") y += step;
  else return;
  event.preventDefault();
  draw();
};

el("fullscreen").onclick = async () => {
  try {
    if (full()) await document.exitFullscreen();
    else await panel.requestFullscreen();
    tip();
  } catch { tip("Fullscreen is unavailable in this tab."); }
};
document.addEventListener("fullscreenchange", controls);

el("pip").onclick = async () => {
  if (pip()) return closeFloating();
  if (!frame || floating.srcObject) return;
  try {
    const stream = canvas.captureStream(8);
    floating.srcObject = stream;
    draw();
    await floating.play();
    if (!frame || floating.srcObject !== stream) return;
    await floating.requestPictureInPicture();
    if (!frame || floating.srcObject !== stream) closeFloating();
    else tip();
  } catch {
    closeFloating();
    tip("Picture-in-picture is unavailable in this tab.");
  }
};
floating.addEventListener("enterpictureinpicture", controls);
floating.addEventListener("leavepictureinpicture", () => { closeFloating(); controls(); });
