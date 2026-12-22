// The camera opens only on an explicit click. Decode inside this tab.
export function scan(video, accept, cancel) {
  let stopped = false;
  let timer;
  const deadline = setTimeout(() => cancel("Scan timed out. Try again or use a Pi invitation."), 90000);

  function stop() {
    stopped = true;
    clearTimeout(deadline);
    clearTimeout(timer);
    video.srcObject?.getTracks().forEach(track => track.stop());
    video.srcObject = null;
  }

  async function start() {
    const stream = await navigator.mediaDevices.getUserMedia({
      audio: false, video: { width: { ideal: 1280 }, height: { ideal: 720 } },
    });
    if (stopped) return stream.getTracks().forEach(track => track.stop());
    video.srcObject = stream;
    await video.play();
    if (stopped) return;
    const canvas = document.createElement("canvas");
    const ctx = canvas.getContext("2d", { willReadFrequently: true });
    const side = Math.min(video.videoWidth, video.videoHeight);
    canvas.width = canvas.height = Math.min(side, 800);

    function readFrame() {
      if (stopped) return;
      try {
        ctx.drawImage(video, (video.videoWidth - side) / 2, (video.videoHeight - side) / 2,
          side, side, 0, 0, canvas.width, canvas.height);
        const frame = ctx.getImageData(0, 0, canvas.width, canvas.height);
        const code = window.jsQR(frame.data, frame.width, frame.height, { inversionAttempts: "dontInvert" });
        if (code) return accept(code.data);
        timer = setTimeout(readFrame, 180);
      } catch {
        cancel("Couldn’t read the camera. Use a Pi invitation instead.");
      }
    }
    readFrame();
  }

  start().catch(() => {
    if (!stopped) cancel("Camera unavailable. Allow camera access or use a Pi invitation.");
  });
  return stop;
}
