# Baby Monitor

A personal Android baby monitor with a browser subscriber and self-hosted Raspberry Pi backend. See the [development plan](docs/development-plan.md) for milestones and privacy requirements.

## Sound detection test · v0.6

Start the microphone locally on one Android phone. Connect one receiver, either a browser or another Android phone. Choose a mode there. The loss alarm works independently of the listening mode.

| Mode | What happens |
| --- | --- |
| **Listen** | Hear live room audio. |
| **Alert only** | Get one short alert per sound event. The phone sends no room audio. |
| **Listen on sound** | Hear up to five seconds leading up to a trigger, followed by the sound and its quiet tail. Playback can run about five seconds behind live audio. |
| No mode selected | Check connection and microphone health. No room audio is sent. |

Any sustained sound can trigger the detector. It cannot identify crying. Video is still pending. **This is a test build. Do not rely on it to supervise a child.**

### Update from v0.3 through v0.5

Stop the current session. If you have the private test ZIP, copy it to your Pi login’s home directory and run this as your regular user.

```sh
python3 ~/BabyMonitor-0.6.zip
```

The updater installs the relay and browser from a temporary copy. It leaves the original checkout untouched. If you already have the v0.6 source, you can instead run `sudo make server web` in that checkout. Installing from an older checkout would downgrade the Pi.

Install the included APK over the existing Android app and refresh the paired browser. Check both say v0.6. You can skip intermediate versions. The update keeps the existing pairing and needs no new invitation, database migration or nginx change.

### Quick test with one install

1. **Start locally.** Tap **Start monitor**, allow the microphone and check the meter moves when you speak. Lock the phone. On the receiver tap **Connect**. Keep the receiver away from the monitor to avoid feedback. Keep a browser tab visible and the computer awake.
2. **Try Alert only.** Clap once, pause, then hum for a second near the monitor. Expect one alert for the hum and no room audio. In **Sound settings**, move the threshold left for quieter sounds or right to ignore more background noise. Apply a change and check the confirmed values.
3. **Try Listen on sound.** Stop alerts first on Android. Wait five quiet seconds, tap once, then hum a second later. You should hear the earlier tap followed by the hum. Let the room go quiet and check for **Waiting for sound** after playback catches up with the end of the event.
4. **Try live audio and recovery.** Choose **Listen**. In the browser tap **Test & arm alarm** and check for two short tones. Turn off Wi-Fi on the monitor while mobile data is available. Leave the receiver alone and check audio returns. Try the reverse switch.
5. **Trigger a loss.** Disable both networks on the monitor. Expect a warning and a repeating alarm about 15 seconds after the last good update. Click **Silence alarm**. The warning should remain. Restore Wi-Fi and check audio returns and the alarm arms again. A deliberate **Stop monitor** on the connected phone should end things quietly.

The detector starts each monitor session at −35 dBFS, 0.4 seconds of sustained sound and 10 seconds of quiet. The meter shows the peak digital input level. Moving the threshold toward zero requires louder sounds. Further sounds during the quiet countdown extend the event. The pre-trigger buffer exists only in memory during automatic listening. It starts empty when enabled and clears on interruption or stop.

Use **Start standby** to check the connection and loss alarm without opening the microphone. If modes are missing, check that the phone used **Start monitor**, both Pi components were updated and the receiver is current.

### Alarm behaviour

- The alarm starts off at each connection. Choose 10, 15, 30 or 60 seconds before arming. An armed subscriber continues checking through automatic retries and after **Stop listening**. The alarm never sounds on the bedroom phone.
- A missed reply produces a warning after five seconds. A broken connection can warn earlier. Muted or stalled capture can trigger an alarm even with fresh replies. Missing audio also counts during live listening or event playback. A quiet room alone should never set it off. If Android has a microphone privacy switch, test disabling and restoring access while the phone stays online.
- An acknowledged alarm remains silent for that interruption. If a failure clears on its own, the alarm stops automatically. Recovery needs a verified reply from the same run, a healthy microphone if enabled and fresh audio when playback is expected. An unconfirmed end stays visible until you disconnect. Confirmed Stop, confirmed revocation and manual **Disconnect** turn the alarm off.
- **Android receiver.** After connecting, check alarm volume, notification permission and Do Not Disturb exceptions. Choose sound, vibration or both in **Change settings**. Tap **Test alarm in 5 seconds** and lock the phone. Check that you actually hear or feel the test, then tap **Arm loss alarm**. Try a real interruption across Bedtime activation. The notification offers **Silence** during an alarm. The app cannot guarantee delivery or override system settings.
- **Browser receiver.** A suspended page, sleeping device, muted tab or blocked audio can prevent alerts. Confirm you hear the test. Closing or refreshing the tab ends the alarm.

The devices use the existing HTTPS site. Audio passes through the Pi in encrypted blocks only while requested. This version makes no recordings. Opening **Sound settings** requests level readings. The Pi can see those readings, settings and event timing. Closing the panel stops the readings.

### First enrollment and pairing

Upgrading from Monitor Standby v0.2? The new app installs separately. Follow the [one-time switch instructions](deploy/README.md#switch-from-monitor-standby-v02) to keep a rollback option.

1. Follow the [Pi installation guide](deploy/README.md) to start the service and configure HTTPS. For first enrollment, tap **Scan QR code** on the monitor and scan the setup code in the Pi terminal. Confirm the hostname.
2. On the monitor, tap **Start standby**, allow notifications, then tap **Pair a subscriber**. Leave the two-minute QR code on screen.
3. On a laptop, open the dedicated HTTPS site in a regular browser profile. Choose **Use Pi invitation** to copy the command, run it over SSH and paste the private result into the browser. Or choose **Scan QR with webcam** and hold up the phone. For an Android subscriber, scan the QR with the app and tap **Request pairing**.
4. Compare all four fingerprint groups. Tap **Codes match · Approve** on the monitor only if they match. Expect **Subscriber authenticated** on the monitor and **Connected** in the browser.
5. Lock the phone for five minutes. Leave the browser visible. Check that the last reply stays fresh. Unlock the phone and check **Verified while screen off** and **Reconnect attempts**. A successful uninterrupted run has a growing count of verified exchanges and zero retries.
6. Tap **Stop standby**. The browser should disconnect. Tap **Start standby** on the phone and **Connect** in the same browser profile. Reconnecting needs no new invitation.

While active, the app holds a partial wake lock and shows a silent notification with a Stop action. Stopping, a process kill or a reboot requires a new local start and a manual connection. See the [audio test](#quick-test-with-one-install) to try the microphone after pairing.

To change subscribers, choose **Revoke subscriber** on the monitor before pairing another device. This keeps the monitor enrolled. Clearing browser data or choosing **Forget this browser** removes the local key only. Keep invitations, fingerprints and hostnames private.

## M0 · Monitor Check

This standalone diagnostic app checks one phone at a time. It cannot yet connect two devices or monitor a baby. It needs no server, accounts, ADB or network access.

### Try the bedroom phone

1. Select **Monitor** and leave the test length at 30 seconds. Consider enabling Do Not Disturb to limit interruptions.
2. Tap **Start capture test**. Grant the requested permissions. Wait until the app says to lock the phone.
3. Lock the phone with the power button. Clap once about 10 seconds later. Leave the screen off for at least 30 seconds.
4. Unlock the phone and read the results. Repeat with the charger unplugged. A longer run can help expose background restrictions.

The app checks for sound above the selected threshold between seconds 6 and 14. Any loud sound can trigger it. It measures gaps in microphone processing and briefly opens the camera around second 15 to count frames and confirm closure. Android 8 and 9 lack the separate microphone silencing check. The app never saves the audio or frames.

### Try the receiving phone

1. Select **Subscriber**. Check alarm volume and notification settings. The test can play the system alarm sound.
2. Tap **Schedule test alarm** and lock the phone. Listen for the alarm after 20 seconds.
3. Return to the app and confirm whether you heard it. Check the screen and DND status at the time of the attempt.
4. Repeat with a longer delay that crosses an automatic Bedtime transition. Review the phone's alarm and DND exceptions if it stays silent.

Each test has a Stop action in the app and in its progress notification. The app keeps only the last summary for each role in local preferences. A successful test applies only to the conditions tested. Keep device details and real test results out of public issues.

## Build and test

Both modules use Kotlin and Android platform views. Use JDK 21, the Android SDK platform for API 37 and Build Tools 36.0.0. Set ANDROID_HOME to the SDK location or use Android Studio. The provisional minimum is Android 8.0 (API 26).

```sh
cd android
./gradlew :standby:testDebugUnitTest :standby:lintDebug :standby:assembleDebug
./gradlew :diagnostics:testDebugUnitTest :diagnostics:lintDebug :diagnostics:assembleDebug
```

On Windows use `gradlew.bat`. The APKs are in `android/standby/build/outputs/apk/debug/` and `android/diagnostics/build/outputs/apk/debug/`. Gradle and the simulated Android tests download dependencies on first use. Production signing credentials are unnecessary for this build.

For the optional Android-to-Python integration test on Linux, run these commands from the repository root. The test starts an isolated HTTPS server on loopback with temporary keys. It exercises pairing, on-demand audio, sound events, remote settings, microphone status, handoff, confirmed stop and revocation without an external server.

```sh
python3 -m venv .venv
.venv/bin/python -m pip install -r server/requirements.txt
(cd server && ../.venv/bin/python -m unittest discover -s tests)
export BM_TEST_PYTHON="$PWD/.venv/bin/python"
cd android
./gradlew :standby:testDebugUnitTest --rerun-tasks
```

For a quick check with Node.js 24, run `node server/tests/alarm.mjs` and `node server/tests/sound.mjs` from the repository root. The tests simulate twelve hours of interruptions and twelve hours of automatic listening with long quiet periods. They also check settings and repeated alerts.

For the optional browser test on Linux, install nginx and use the Python environment above. The test starts a separate nginx on loopback with a temporary certificate. It drives Chromium through terminal pairing, simulated webcam scanning, stop, rejoin, delayed replies, a relay restart, revocation, alarm acknowledgement, recovery, alert deduplication, sound settings and Web Audio playback of a synthetic signal. Set `NGINX_BIN` or `BROWSER_BIN` to override the test executables.

```sh
.venv/bin/python -m pip install playwright
.venv/bin/python -m playwright install chromium
PYTHONPATH=server .venv/bin/python server/tests/browser.py
```
