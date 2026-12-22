# Baby Monitor

Personal use · In progress · 22 December 2026

Use an Android phone in the bedroom. Listen or watch from an Android phone and, optionally, a laptop at the same time. The bedroom may have poor Wi-Fi and be out of hotspot range. Assume the monitor phone has mobile data. An internet connection is required for the first version.

## What a session looks like

1. **Start in the bedroom.** Open the Android app, select Monitor and tap Start. Prompt the user to enable Do Not Disturb (DND) and check exceptions such as alarms and calls. The monitor app itself makes no sound or vibration.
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
- **Pi** — a [native FastAPI/WebSocket service](../deploy/README.md) behind nginx and managed by systemd. The current relay supports authenticated standby. Use WebRTC for device-to-device media, with authenticated coturn relay fallback. Test both direct and relayed connections. No media storage on the Pi.
- **Pairing** — no public accounts. Each installation has its own identity. The monitor displays a temporary QR code. An Android phone or laptop webcam scans it. A browser can also use a private Pi terminal invitation. Consider letting the monitor scan a laptop code in a future APK. Require local approval, single-use pairing and individual revocation, including immediate disconnection.
- **Security review** — before exposing the service, specify how paired devices authenticate session setup, WebRTC fingerprints, controls and status. Reject replayed or unauthorized requests. Keep pairing secrets out of logs. Review the browser separately because the Pi supplies its executable code. Compromise of that host could affect the viewer even with encrypted transport.

## M0 diagnostic APK

The standalone diagnostic APK targets Android 17 (API 37), with a provisional minimum of Android 8.0 (API 26). Verify each role on the device that will run it. An installable APK alone does not establish that monitoring works while locked.

Run each role's tests independently on a single phone. No Pi, second phone or ADB required. Display the Android version, API level and test results locally. Keep audio and camera frames in memory only, discard them after processing and send nothing off the phone.

- **Monitor test.** Start while unlocked, then lock the phone. Clap once about ten seconds later. Check for a matching sound event, gaps in microphone processing and camera frames from a timed open/close cycle while locked. Repeat unplugged.
- **Microphone status.** On Android 10 and newer, check [whether Android silenced the input](https://developer.android.com/reference/android/media/AudioRecordingConfiguration#isClientSilenced()). On Android 8 and 9, mark this specific check unavailable. On every version, require a detected test sound before reporting success.
- **Subscriber test.** Schedule a test alert, lock the phone and confirm by hand whether it was audible. Repeat across automatic Bedtime activation. Distinguish an attempted alert from one the user heard.

## Milestones

**Current step.** Test automatic browser recovery when the locked monitor changes from Wi-Fi to mobile data and back. Leave the tab visible and check **Longest gap** and **Browser retries** alongside the phone’s **Reconnect attempts**. The next media step is on-demand audio with capture health and recovery. Detection, video and simultaneous subscribers follow.

The order and timing values are proposals. Update status and record Android versions, sanitized observations and remaining issues as work proceeds. Keep device identifiers and raw diagnostics private.

| ID | Status | Demonstration required |
| --- | --- | --- |
| M0 | Short Android 17 checks passed · Longer runs pending | On the actual phones, lock the monitor, verify microphone progress, open and close the camera while locked, and test subscriber alarms across automatic Bedtime activation. |
| M1 | [Phone and browser paired](../README.md) · Physical revocation test pending | Pair one Android or browser subscriber. Demonstrate local start/stop, authenticated standby and revocation. Reject an unknown device, expired QR code and previous session. |
| M2 | Screen-off standby tested · Browser recovery retest and audio pending | Listen on demand with screens locked. Switch Wi-Fi to mobile data, interrupt connectivity and silence the microphone independently. Verify warning, alarm, acknowledgement and recovery. |
| M3 | Planned | Adjust detection remotely. Verify notifications without audio, five-second pre-roll, repeated triggers and return to silence. |
| M4 | Planned | Add video to Android and the browser. Run two subscribers with different modes. Stop one without disturbing the other. Verify no unwanted media in standby. |
| M5 | Planned | Run overnight on the actual devices. Check lock, unplugging, incoming calls, automatic DND, Pi restart, relay fallback, network loss and phone reboot. Record missed alerts and recovery times. |

**Deferred.** Push-to-talk, disabled by default, with speaker volume control and protection against triggering the detector during playback. Offline hotspot operation and metered-data accounting are outside the first version.

## M1 test notes

- Android 17 and a browser completed pairing, rejoining and refusal after local stop. A connection dropped around screen lock in v0.2. The exact cause is unconfirmed.
- In v0.3 a user-started foreground service owns the connection independently of the activity. It counts verified exchanges while the screen is off, refreshes a timed CPU wake lock and retries an enrolled monitor after transport loss. A locked phone answered a manual browser reconnect after a timeout without needing to reconnect itself. The cause of the delay is still unknown.
- During the v0.3 Wi-Fi to mobile test, the monitor returned but the browser needed a manual connection. In v0.3.1 the monitor reacts to a change of default network. Each local Start creates a new in-memory identifier. The phone signs that identifier, a rising connection number and a fresh channel challenge. The relay and browser verify the handoff. Test this on physical devices in both directions.
- After a verified connection, the browser retries timeouts and transport loss within the same session. A reply that took five seconds or longer triggers another check. Only a fresh verified reply clears the warning. A new monitor session requires a manual connection. Stop, revocation, rejection, failed verification and the **Disconnect** button all end retries.
- The native installation uses an isolated Python environment, SQLite for public keys and an expiring bootstrap digest, and a single WebSocket worker bound to loopback. Only the HTTPS site needs to be public.
- The monitor enrolls through a private local terminal. The phone generates a signing key in Android Keystore. The subscriber pins the monitor key from its invitation. The monitor pins the approved subscriber key after an in-person fingerprint comparison.
- Standby tests use a fresh server challenge on each new connection and fresh signed probes every two seconds. The monitor verifies subscriber probes and the subscriber verifies replies. Only metadata and signed control messages travel through the Pi. The service remains trusted for availability, session metadata and control routing. This prototype does not implement WebRTC.
- Local tests cover two simulated clients over TLS, expired invitations, replay, rejection, rejoining and revocation. The browser test runs through nginx on loopback and exercises both a private invitation and a simulated webcam. Exercise revocation on the physical devices before treating M1 as complete.

## Implementation references

- Android [foreground services](https://developer.android.com/develop/background-work/services/fgs/service-types), [microphone sharing](https://developer.android.com/media/platform/sharing-audio-input) and [power management](https://developer.android.com/training/monitoring-device-state/doze-standby)
- Android [notification policy APIs](https://developer.android.com/reference/android/app/NotificationManager) and [Bedtime exceptions](https://support.google.com/android/answer/9069335?hl=en)
- [WebRTC security architecture](https://www.rfc-editor.org/rfc/rfc8827.html) and [TURN relay setup](https://webrtc.org/getting-started/turn-server)
