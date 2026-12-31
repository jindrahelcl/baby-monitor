# Baby Monitor

Personal use · In progress · 26 December 2026

Use an Android phone in the bedroom. Listen or watch from an Android phone and, optionally, a laptop at the same time. The bedroom may have poor Wi-Fi and be out of hotspot range. Assume the monitor phone has mobile data. Once paired, two Android phones should work on the same Wi-Fi even with the internet and Pi offline.

## What a session looks like

1. **Start in the bedroom.** On the enrolled phone, choose whether to allow video and tap **Start monitoring**. Prompt the user to enable Do Not Disturb (DND) and check exceptions such as alarms and calls. The monitor app itself makes no sound or vibration.
2. **Lock the screen.** Keep detecting sound while locked, unplugged or reconnecting. Show a persistent status notification and offer a black, minimal display when unlocked. Show connected devices and which streams each is receiving.
3. **Join from a trusted device.** Each subscriber chooses listening, video and alerts independently. Rejoining an active session requires no further action in the bedroom.
4. **Stop in the bedroom.** Close all streams, release the microphone and camera, discard buffered audio and invalidate the session. A deliberate stop should appear as such to connected subscribers. If they cannot confirm a stop, treat the loss as unexpected.

**Only someone at the monitor can start a session.** Pairing, a remote request, a phone reboot or a stale reconnect must never start capture. A network interruption leaves the locally started session running. Reconnect to that same session and restore the subscriber's previous choices.

## Sound and video

During a session the monitor processes microphone input locally. Audio and video travel only on demand. A sound event can request audio on behalf of a subscriber who chose sound-activated listening.

| Subscriber choice | What the monitor sends to that subscriber |
| --- | --- |
| Standby | Status and health updates |
| Notifications only | Status and sound events |
| Sound-activated listening | Audio from five seconds before the trigger through the configured period of silence |
| Listen continuously | Live audio until listening stops |
| Watch | Live video on demand, independent of the audio choice |

Keep the five-second audio buffer in RAM only. No snapshots, saved recordings or remote flashlight. Avoid replaying overlapping audio on repeated triggers. Stop sending each stream as soon as its subscriber no longer requests it.

**Shared detector settings.** Trusted subscribers can change the fixed volume threshold, minimum sound duration and silence timeout. Show a live level meter and draggable threshold while adjusting settings. Send level readings without streaming audio. Confirm the applied values from the monitor and show changes on both clients. No sound classification or automatic calibration needed.

**Video.** Reduce video quality before sacrificing audio on a weak connection. Prioritize fullscreen, picture-in-picture and viewer-side zoom. Remote camera switching, exposure, resolution and frame rate controls depend on hardware testing.

## Alerts and recovery

The Android subscriber is the primary alarm device. The browser is a complementary viewer. A sleeping laptop or suspended tab must not be required for phone alerts to work.

| Condition | Proposed initial behaviour |
| --- | --- |
| Healthy session | Monitor sends a heartbeat every 2 seconds, even in standby |
| No fresh heartbeat for 5 seconds | Show a connection warning |
| No fresh heartbeat for 15 seconds | Repeat audible alarm and vibration until acknowledged or recovered |
| Connection returns | Verify session identity and capture health before clearing the warning |
| Microphone silenced or detector stalled | Report a monitoring failure even if networking works |
| Camera fails during viewing | Warn the viewer and keep working audio available |

Measure time since the last fresh monitor update on the subscriber. A Pi response alone cannot establish that the phone is still listening. Check microphone capture progress, Android silencing signals where available and detector progress. Quiet samples alone do not indicate failure. Keep retrying after acknowledgement and keep the failure visible.

Make the loss delay and sound/vibration preferences configurable. Offer alerts for sound, disconnection, recovery, low monitor battery, charger removal and capture failure. No separate overheating alarm.

**Subscriber bedtime setup.** Guide the user through allowing alerts in Bedtime and DND modes. Provide a test alarm using the real alarm path. Check alarm volume and current interruption settings at startup and during monitoring. Warn when sound may be suppressed or settings cannot be verified. Test an automatic Bedtime transition with the screen locked. Do not rely on being able to read future schedules or on a warning being audible once DND is active.

## Proposed architecture and trust

- **Android** — one privately installed Kotlin APK with both roles. The current diagnostic and pairing prototypes have separate package names. Start the required foreground service while the app is visible. Test opening and releasing the camera on demand after locking the monitor.
- **Laptop** — a browser subscriber served over HTTPS by nginx on a Raspberry Pi. Serve only the web build output. Keep the Git checkout and private configuration outside the web root.
- **Public source** — support self-hosting with a configurable server address. Anyone can build a client. Only devices explicitly approved by the monitor may subscribe, change settings or receive status. Keep real deployment values out of the repository.
- **Pi** — a [native FastAPI/WebSocket service](../deploy/README.md) behind nginx and managed by systemd. The current relay supports authenticated standby and on-demand encrypted audio and video on the existing connection. Evaluate WebRTC for direct media with authenticated coturn relay fallback. Test both direct and relayed connections. No media storage on the Pi.
- **Pairing** — no public accounts. Each installation has its own identity. The monitor displays a temporary QR code. An Android phone or laptop webcam scans it. A browser can also use a private Pi terminal invitation. Consider letting the monitor scan a laptop code in a future APK. Require local approval, single-use pairing and individual revocation, including immediate disconnection.
- **Security review** — before exposing the service, specify how paired devices authenticate session setup, WebRTC fingerprints, controls and status. Reject replayed or unauthorized requests. Keep pairing secrets out of logs. Review the browser separately because the Pi supplies its executable code. Compromise of that host could affect the viewer even with encrypted transport.

## M0 diagnostic APK

The standalone diagnostic APK targets Android 17 (API 37), with a provisional minimum of Android 8.0 (API 26). Verify each role on the device that will run it. An installable APK alone does not establish that monitoring works while locked.

Run each role's tests independently on a single phone. No Pi, second phone or ADB required. Display the Android version, API level and test results locally. Keep audio and camera frames in memory only, discard them after processing and send nothing off the phone.

- **Monitor test.** Start while unlocked, then lock the phone. Clap once about ten seconds later. Check for a matching sound event, gaps in microphone processing and camera frames from a timed open/close cycle while locked. Repeat unplugged.
- **Microphone status.** On Android 10 and newer, check [whether Android silenced the input](https://developer.android.com/reference/android/media/AudioRecordingConfiguration#isClientSilenced()). On Android 8 and 9, mark this specific check unavailable. On every version, require a detected test sound before reporting success.
- **Subscriber test.** Schedule a test alert, lock the phone and confirm by hand whether it was audible. Repeat across automatic Bedtime activation. Distinguish an attempted alert from one the user heard.

## Milestones

**Current step.** Install v0.9, try the [everyday controls](../README.md#everyday-controls) and run the [short test](../README.md#try-the-overnight-checks). Keep the [two-receiver check](../README.md#check-the-camera-and-both-receivers) and the [physical overnight trial](#m5-overnight-checks) open.

The order and timing values are proposals. Update status and record Android versions, sanitized observations and remaining issues as work proceeds. Keep device identifiers and raw diagnostics private.

| ID | Status | Demonstration required |
| --- | --- | --- |
| M0 | Short Android 17 checks passed · Longer runs pending | On the actual phones, lock the monitor, verify microphone progress, open and close the camera while locked, and test subscriber alarms across automatic Bedtime activation. |
| M1 | [Phone and browser paired](../README.md) · Physical revocation test pending | Pair one Android or browser subscriber. Demonstrate local start/stop, authenticated standby and revocation. Reject an unknown device, expired QR code and previous session. |
| M2 | Audio, recovery and optional loss alarm in v0.5 · Physical tests pending | Listen on demand with screens locked. Switch Wi-Fi to mobile data, interrupt connectivity and silence the microphone independently. Verify warning, alarm, acknowledgement and recovery. |
| M3 | Sound detection and automatic listening in v0.6 · Physical tests pending | Adjust detection remotely. Verify notifications without audio, five-second pre-roll, repeated triggers and return to silence. |
| M4 | Video and two subscribers in v0.7 · Physical tests pending | Add video to Android and the browser. Run two subscribers with different modes. Stop one without disturbing the other. Verify no unwanted media in standby. |
| M5 | Automated checks in v0.8 · Physical trial pending | Run overnight on the actual devices. Check lock, unplugging, incoming calls, automatic DND, Pi restart, relay fallback, network loss and phone reboot. Record missed alerts and recovery times. |
| M6 | Everyday controls in v0.9 · Field trial completed | Restore preferences without starting media, identify and revoke subscribers, check mixed versions, inspect connection details and install a private update on Android. |
| M7 | Direct Wi-Fi in Android v0.9.1 · Device test pending | Start an already paired monitor and listener offline. Verify audio, video, the connection loss alarm, a simultaneous browser listener and fallback to the Pi. |
| M10 | Lakeside Android UI in v0.9.2 · Moved ahead of M8 and M9 · Device test pending | Use one local start, a per-session video choice, automatic sound and connection alarm on Connect, and a temporary live check. |

**Planned audio quality control.** Add a sample rate selector under **Sound settings**. Let the subscriber switch remotely between 8 kHz for lower bandwidth, 16 kHz by default and 24 kHz for higher fidelity without restarting the monitor. Verify each rate on Android, the Pi relay and the browser, and measure bandwidth during live listening.

**Deferred.** Push-to-talk, disabled by default, with speaker volume control and protection against triggering the detector during playback. Offline hotspot operation and metered-data accounting are outside the first version.

## M1 test notes

- Android 17 and a browser completed pairing, rejoining and refusal after local stop. A connection dropped around screen lock in v0.2. The exact cause is unconfirmed.
- In v0.3 a user-started foreground service owns the connection independently of the activity. It counts verified exchanges while the screen is off, refreshes a timed CPU wake lock and retries an enrolled monitor after transport loss. A locked phone answered a manual browser reconnect after a timeout without needing to reconnect itself. The cause of the delay is still unknown.
- During the v0.3 Wi-Fi to mobile test, the monitor returned but the browser needed a manual connection. In v0.3.1 the monitor reacts to a change of default network. Each local Start creates a new in-memory identifier. The phone signs that identifier, a rising connection number and a fresh channel challenge. The relay and browser verify the handoff. Test this on physical devices in both directions.
- After a verified connection, the browser retries timeouts and transport loss within the same session. A reply that took five seconds or longer triggers another check. Only a fresh verified reply clears the warning. A new monitor session requires a manual connection. Stop, revocation, rejection, failed verification and the **Disconnect** button all end retries.
- The native installation uses an isolated Python environment, SQLite for public keys and an expiring bootstrap digest, and a single WebSocket worker bound to loopback. Only the HTTPS site needs to be public.
- The monitor enrolls through a private local terminal. The phone generates a signing key in Android Keystore. The subscriber pins the monitor key from its invitation. The monitor pins the approved subscriber key after an in-person fingerprint comparison.
- In Android v0.6.1 a failed hostname lookup gets one more attempt on the current default network. If setup cannot reach the server before sending the code, the microphone stops and **Retry** keeps the original server and mode. The code stays in memory only. Cancel, expiry or sending the code ends the retry option. The relay enforces its original expiry. Physical verification is pending.
- Standby tests use a fresh server challenge on each new connection and fresh signed probes every two seconds. The monitor verifies subscriber probes and the subscriber verifies replies. In standby only metadata and signed control messages travel through the Pi. The service remains trusted for availability, session metadata and control routing. This prototype does not implement WebRTC.
- Local tests cover two simulated clients over TLS, expired invitations, replay, rejection, rejoining and revocation. The browser test runs through nginx on loopback and exercises both a private invitation and a simulated webcam. Exercise revocation on the physical devices before treating M1 as complete.

## M2 audio prototype

- **Start monitor** starts capture in a foreground service while the app is visible. The service keeps capture running locally through screen lock and transport changes. **Start standby** does not open the microphone. The control protocol has no command to open it.
- In the original manual flow both subscribers started with playback off. See M10 for Android defaults. After **Listen**, the monitor must verify a new signed request carrying its latest one-use challenge. It must arrive within five seconds. The monitor renews permission on each verified exchange, normally every two seconds. Stop listening cuts local playback immediately and clears the request on the next exchange. Missing renewals stop transmission even on an open socket.
- The monitor reports recent microphone progress, system mute and client silencing where Android exposes them. The subscriber separately checks incoming audio freshness. Neither a stream of zero samples nor a moving meter proves the room is audible. Test with a real sound.
- The Pi forwards encrypted 40 ms blocks on the existing secure WebSocket. The prototype uses mono 16 kHz IMA ADPCM, 25 packets of 348 bytes per second, about 31 MB per hour per leg before transport and control overhead. No recording is implemented. An outage can interrupt playback and late frames are discarded.
- Browser playback starts with 100 ms of buffering. The queue grows as needed up to 1.5 seconds including the next block. After 20 seconds without a comparable delay the extra reserve shrinks by 10 ms per second. Playback can slow by up to 3% or speed up by up to 4.5%. Both receivers skip packets that arrive more than 1.5 seconds late. Long outages can still cause gaps. Run `node server/tests/playback.mjs` to simulate bursts, stalls, clock drift and recovery.
- During live listening, **Connection details** (or `#debug`) shows elapsed time and cumulative counts of packet waits over 100, 300, 600 and 1000 ms. One wait can cross several thresholds. The browser clears these counters when listening stops, the link resets or you close **Connection details**.
- Device signatures bind the request, reply, channel, fresh probe, microphone state and ephemeral P-256 public keys. Each grant uses a fresh sender key. Both endpoints derive an AES-256-GCM key with ECDH and HKDF-SHA-256. The authenticated header contains a packet counter and elapsed time. The listener rejects duplicate, stale and invalid packets. This prototype has no independent security review. The browser depends on the integrity of the code served by the Pi.
- Reconnection discards the previous media keys and queued audio. The subscriber can restore its listening choice after verifying the same local run. A new local start needs manual connection and listening. The v0.5 relay allows the approved subscriber to retry after a service restart even if it reconnects first. No additional device state is saved.

## M2 loss alarm prototype

- Arm the alarm on the subscriber for a single session. Choose 10, 15, 30 or 60 seconds. A known disconnect warns immediately. Missing replies warn after five seconds. A muted, starting, failed or stalled microphone and gaps in requested audio have their own warning messages. The alarm counts one continuous interruption, even if the cause changes or a retry opens a new connection.
- When armed, the subscriber repeats a pair of tones about every 3.5 seconds by default. Android can also vibrate. Silencing leaves the warning visible and normal retries running. Only recovery clears that acknowledgement. The monitor confirms local Stop or revocation with the current channel and last answered probe. A terminal refusal or an unconfirmed end keeps an armed alarm active pending local dismissal.
- The Android subscriber checks alarm volume, interruption mode and notification access periodically. Its five-second delayed test uses the same output as an actual incident. Test the notification action, screen lock and Bedtime mode on hardware. Neither a successful audio request nor a reported setting proves audibility.
- The browser plays the test during arming. It needs to stay awake with tab and system audio enabled. Alarm playback runs independently of live audio. A sleeping laptop is unsuitable for this test.
- In v0.8 the receiver also supports charger and low battery alerts and an optional audible recovery cue.

## M3 sound detection prototype

- With a local microphone session and an approved receiver in **Alert only** or **Listen on sound**, the monitor compares the peak of each 40 ms block with a fixed threshold. The defaults are −35 dBFS for 400 ms and a ten-second quiet timeout. An input gap over 160 ms breaks the run. Since v0.9 the monitor restores the last applied detector values for the next session.
- Both clients negotiate detection alongside audio. The receiver requests a mode, optional level readings and any new settings on a verified probe. The monitor confirms the values it applied. A transition or a requested level update carries the channel, latest answered probe, an increasing sequence and the monitor’s signature. Such updates cannot extend a media grant or reset the connection alarm.
- In **Alert only** the receiver plays one short cue per event. Android uses the current sound and vibration choices. The room audio stays on the monitor. Opening the settings panel requests digital levels roughly twice a second. Levels, settings and event timing are visible to the Pi. No event history is stored on disk.
- **Listen on sound** keeps up to 125 recent blocks in memory on the monitor during a valid grant. On detection the monitor sends one buffered block per new block, so the onset is audible and playback can lag by five seconds. A new trigger extends the same playback cursor through overlapping intervals. Silence between events requires no audio traffic. Switching modes, losing the grant, a network change, muted capture and stopping all clear buffered audio.
- The receiver checks the microphone and connection even in a quiet room. It expects audio only while live listening or playing an event. Automatic recovery restores the chosen mode within the same verified run and leaves the settings meter off. Tests use synthetic audio. Check real microphone sensitivity, screen lock, background restrictions, audio latency and alarm audibility on the intended devices.

## M4 video and concurrent viewing

- **Start with video** enables camera access for one locally started session. The monitor waits for a verified viewer request before opening the camera. **Start monitor** keeps the audio-only behaviour. **Start standby** opens neither sensor.
- Keep the original subscriber in its existing slot. Independently approve and revoke a second subscriber. A missing slot stays empty until explicitly paired. Show per-device listening and viewing status on the monitor. Share the detector settings while keeping audio, video, playback history and alarm choices separate.
- A signed request carries an optional video public key. The signed reply includes camera status and a temporary sender key. Each subscriber has its own five-second grants, renewed through the existing two-second checks. The clients derive separate authenticated encryption keys for audio and video. The relay can see frame sizes, timing and status. It never needs the JPEG contents.
- Camera2 supplies one stream shared by active viewers, preferring the rear camera. Send up to four JPEG frames per second with the longer edge up to 480 pixels. Under congestion reduce the longer edge to 240 pixels and the rate to about 1.5 frames per second. Split encrypted frames into pieces of up to 2,000 bytes so audio and control messages can pass between them. Drop outdated or incomplete pictures and blank stale video. Camera failure leaves audio and alarms available.
- Each viewer can zoom to 4× and pan without changing the other viewer's picture. Fullscreen and picture-in-picture use local platform controls where available. Hiding a viewer outside picture-in-picture stops its video request. The last request ending releases the camera. Reconnecting within the same run requires fresh grants.
- Local tests use synthetic images and audio. They cover migration of an existing pairing, separate grants, stalled receivers, revocation, per-viewer stop, renewed connections, expired requests and invalid frames. They cannot establish actual lock-screen camera access, device rotation, battery use or reliable operation over mobile data. Test those on the phones before an overnight trial.

## M5 overnight checks

**Automated results.** Both the Android and browser alarm tests advance a simulated clock through 12 hours. Each recorded all 36 expected alarm attempts, 48 recoveries including 12 brief network switches, and a longest recovery of 30 seconds. The tests inject outages, a silenced microphone and stalled playback. Separate cases check paused timers, blocked audio and alarm setting changes. They cannot establish real alert delivery or battery life.

The relay tests restart a local server with two receivers. Chromium also reconnects through a local nginx installation. The Android app can also connect directly on one Wi-Fi network. Direct connections between different networks remain future work.

**Physical trial pending.** Use independent supervision throughout. First run the short test above. If you have an Android receiver, test with its screen locked. Keep the browser awake for browser tests.

| Trial | What to check |
| --- | --- |
| Lock and unplug | Listen for one unplug alert and reconnect the charger. Trigger a sound with the monitor locked. Verify listening and on-demand video. |
| Call and Bedtime | Take a call on the monitor. If it loses microphone access, expect a warning and an alarm after the delay. Repeat a network loss across scheduled DND on the receiver. Check actual sound or vibration. |
| Network and Pi | Switch Wi-Fi to mobile data and back. Try a longer outage, then separately run `sudo systemctl restart baby-monitor` on the Pi. Confirm both receivers recover after fresh verified replies and any requested audio returns. |
| Overnight | Leave the armed session running across the scheduled settings change. Check the report before disconnecting. Compare it with the interruptions and sounds you observed. |
| Reboot last | Reboot the monitor without pressing Stop. The receiver should alarm. The phone must stay stopped until a new local Start. Reconnect and re-arm for the new session. |

Keep a private note of the Android versions, alarm delay, interruption, expected and heard alerts, output warnings and recovery time. Record inaudible alerts separately from missing attempts. The in-memory **Session report** does not survive a receiver restart. A deliberate Stop ends monitoring quietly. An unexpected service shutdown no longer sends the same confirmation as a deliberate Stop.

## M6 everyday controls

- The monitor keeps one shared detector configuration. Receivers remember their alarm choices, listening volume and last used listening mode. A new connection always starts quietly. Recovery of a verified session keeps its current mode.
- Rename approved subscribers on the monitor. Check that renaming one leaves the second unchanged and revocation clears the old name before the slot is reused. Local names are for display. Keep comparing fingerprints when pairing.
- Version warnings identify an older relay or a different peer release. Legacy devices negotiate supported features as before. An explicit incompatible protocol stops connection before a setup code is sent.
- For the first upgrade, install v0.9 over the current app. Use a disconnected paired phone to check an empty update channel or a copy of the same version. Both should report no newer update. With a later [staged APK](../deploy/README.md#stage-an-android-update), verify Android asks for approval and preserves the pairing after installation.
- Automated checks cover legacy and mismatched versions, saved settings, private downloads, invalid and older packages, pairing and revocation. A real system installer and the physical overnight checks still need devices.

## M7 · Android on the same Wi-Fi

- Already paired phones use Android network service discovery on Wi-Fi. Each advertisement uses a random service name. Only an explicit local Start opens a listener. The receiving phone accepts a candidate address only on its own Wi-Fi subnet and binds the connection to that network.
- The paired monitor signs the fingerprint of its local TLS certificate. The subscriber checks the signature and pins that certificate for the handshake before sending its identity. Inside TLS the monitor challenges the subscriber and checks the saved approval. Probes, media grants and signed closure messages keep their existing checks. Discovery alone grants no access.
- Each viewer uses one route at a time. Both routes require a fresh proof of the same locally started session before resuming. Channel sequence numbers are checked separately on each path. Losing the Pi leaves a working direct connection in place. The browser continues to use the Pi.
- The [phone checks](../README.md#direct-wi-fi-between-paired-android-phones) cover Wi-Fi discovery and permissions. Automated tests use loopback TLS and synthetic audio and video. Real network isolation, lock-screen behavior and switching to mobile data still need physical testing.

## M10 · Lakeside on Android

The bedroom phone has one primary Start action. The video switch applies only to the next start. **Settings → Test connection** and initial enrollment leave both sensors off. The listener has a sound picker and a separate connection alarm. The Pi, web client and wire formats are unchanged.

- The listener waits for a verified reply before arming. If the monitor supports detection, the listener requests automatic listening. A test session has no audio. Automatic reconnects retain explicit choices, even if the user turned the alarm or audio off.
- A temporary live check ends on release, touch cancellation, focus loss, leaving the activity or losing the connection. A single accessibility click makes a five-second check. The previous mode resumes. A live check can interrupt the rolling buffer.
- Keep the header, status, controls and primary action in place when opening inline video. Full screen and picture-in-picture reuse the viewer. Hiding the app outside picture-in-picture stops video independently of the connection alarm.
- Check on phones before relying on the changes. Update in place, verify pairing, compare automatic and continuous listening, interrupt a press, test the connection alarm while locked and confirm that the next monitoring session starts with the camera off.


### v0.9.3 · More saved listeners

The monitor and Pi keep a stable number for each saved listener. Two audio and video channels serve whichever devices are connected. Both direct Wi-Fi and Pi connections count toward this limit. A new listener can verify and save a one-time approval while both channels are occupied. Existing devices keep their numbers, names and permissions.

On phones, start with the two existing pairings. Add a third listener, then disconnect one and connect the new one. Check that the other device stays connected. Try again with one direct Wi-Fi listener and one using the Pi.

### v0.9.4 · White noise

The running monitor owns one speaker and a timer. Playback starts only on an explicit local action or a fresh request from a paired listener. The optional `white1` capability adds a signed operation and confirmed state to the existing connection checks. A revision prevents an old control panel from reversing another user's change. Discard pending operations across reconnects. A connection test or pairing session has no speaker.

Check on phones with the screen locked. Start quietly, adjust volume from a second device and stop locally. Check both quiet and real room sounds with automatic listening enabled. Verify playback through a network switch and timer expiry. Confirm that stopping the monitor silences playback and a fresh session starts with it off.

## Implementation references

- Android [foreground services](https://developer.android.com/develop/background-work/services/fgs/service-types), [microphone sharing](https://developer.android.com/media/platform/sharing-audio-input) and [power management](https://developer.android.com/training/monitoring-device-state/doze-standby)
- Android [notification policy APIs](https://developer.android.com/reference/android/app/NotificationManager) and [Bedtime exceptions](https://support.google.com/android/answer/9069335?hl=en)
- [WebRTC security architecture](https://www.rfc-editor.org/rfc/rfc8827.html) and [TURN relay setup](https://webrtc.org/getting-started/turn-server)
