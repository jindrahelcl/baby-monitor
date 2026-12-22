# Baby Monitor

A personal Android baby monitor with a browser subscriber and self-hosted Raspberry Pi backend. See the [development plan](docs/development-plan.md) for milestones and privacy requirements.

## Audio and loss alarm test · v0.5

Use one Android monitor and **one subscriber**, either a browser or another Android phone. The optional alarm warns the subscriber if the monitor stops replying, its microphone becomes unavailable or requested audio stops arriving. It does not detect crying or other sounds. There is no video yet. **This is a test build. Do not rely on it to supervise a child.**

### Update from v0.3, v0.3.1 or v0.4

Stop any running session. In the Pi checkout, run the following command.

```sh
git pull --ff-only && sudo make server web
```

Install v0.5 over the existing Android app and refresh the paired browser. Check both say v0.5. You can skip intermediate versions. The update keeps the existing pairing and needs no new invitation, database migration or nginx change.

### Quick test with one install

1. **Start locally.** On the bedroom phone tap **Start monitor**, allow the microphone and check the meter moves when you speak. Lock the phone. Keep the receiver in another room to avoid feedback.
2. **Connect and listen.** In the paired browser tap **Connect**, then **Test & arm alarm**. You should hear two short tones. Tap **Listen** and make a sound near the locked phone. Check that you hear it. Leave the tab visible and the computer awake.
3. **Switch networks.** With mobile data available, turn Wi-Fi off on the monitor. Leave the browser alone. Check that sound resumes. A short gap should clear automatically. The browser shows the longest gap between replies and the number of retries.
4. **Trigger a loss.** Turn off both mobile data and Wi-Fi on the monitor. Leave the app running. Expect a warning and a repeating alarm about 15 seconds after the last good update. Click **Silence alarm**. The warning should remain. Restore Wi-Fi and check audio returns, the warning clears and the alarm arms again.
5. **Stop locally.** Tap **Stop monitor** on the connected phone. The subscriber should disconnect quietly. The next session requires a fresh **Connect** and a new choice of listening and alarm settings.

To isolate a problem, use **Start standby** on the same build. This tests the connection and loss alarm without opening the microphone. If **Listen** is missing, check that the phone used **Start monitor**, both Pi components were updated and the subscriber was refreshed.

### Alarm behaviour

- The alarm starts off at each connection. Choose 10, 15, 30 or 60 seconds before arming. An armed subscriber continues checking through automatic retries and after **Stop listening**. The alarm never sounds on the bedroom phone.
- A missed reply produces a warning after five seconds. A broken connection can warn earlier. Muted or stalled capture can trigger an alarm even with fresh replies. While listening, a gap in received audio also counts. A quiet room alone should never set it off. If Android has a microphone privacy switch, test disabling and restoring access while the phone stays online.
- An acknowledged alarm remains silent for that interruption. If a failure clears on its own, the alarm stops automatically. Recovery needs a verified reply from the same run, a healthy microphone if enabled and fresh audio if listening. An unconfirmed end stays visible until you disconnect. Confirmed Stop, confirmed revocation and manual **Disconnect** turn the alarm off.
- **Android receiver.** After connecting, check alarm volume, notification permission and Do Not Disturb exceptions. Choose sound, vibration or both in **Change settings**. Tap **Test alarm in 5 seconds** and lock the phone. Check that you actually hear or feel the test, then tap **Arm loss alarm**. Try a real interruption across Bedtime activation. The notification offers **Silence** during an alarm. The app cannot guarantee delivery or override system settings.
- **Browser receiver.** A suspended page, sleeping device, muted tab or blocked audio can prevent alerts. Confirm you hear the test. Closing or refreshing the tab ends the alarm.

The devices use the existing HTTPS site. Audio passes through the Pi in encrypted blocks only while requested. This version makes no recordings. The meter shows local input on the monitor and received audio on the subscriber.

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

For the optional Android-to-Python integration test on Linux, run these commands from the repository root. The test starts an isolated HTTPS server on loopback with temporary keys. It exercises pairing, on-demand audio, microphone status, handoff, confirmed stop and revocation without an external server.

```sh
python3 -m venv .venv
.venv/bin/python -m pip install -r server/requirements.txt
(cd server && ../.venv/bin/python -m unittest discover -s tests)
export BM_TEST_PYTHON="$PWD/.venv/bin/python"
cd android
./gradlew :standby:testDebugUnitTest --rerun-tasks
```

For a quick check of the browser alarm timer, run `node server/tests/alarm.mjs` with Node.js 24 from the repository root. It tests all delays and twelve hours of simulated interruptions without audio hardware.

For the optional browser test on Linux, install nginx and use the Python environment above. The test starts a separate nginx on loopback with a temporary certificate. It drives Chromium through terminal pairing, simulated webcam scanning, stop, rejoin, delayed replies, a relay restart, revocation, alarm acknowledgement, recovery and Web Audio playback of a synthetic signal. Set `NGINX_BIN` or `BROWSER_BIN` to override the test executables.

```sh
.venv/bin/python -m pip install playwright
.venv/bin/python -m playwright install chromium
PYTHONPATH=server .venv/bin/python server/tests/browser.py
```
