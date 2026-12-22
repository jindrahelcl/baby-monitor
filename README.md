# Baby Monitor

A personal Android baby monitor with a browser subscriber and self-hosted Raspberry Pi backend. See the [development plan](docs/development-plan.md) for milestones and privacy requirements.

## Audio test · v0.4

Use one Android monitor and **one subscriber**, either a browser or another Android phone. This build adds live audio and automatic reconnection after a network change. It has **no alarms, sound detection or video**. Use it for testing only. Do not rely on it to supervise a child.

### Update an existing v0.3 or v0.3.1 installation

Stop the running session. In the Pi checkout, run `git pull --ff-only && sudo make server web`. Install v0.4 over the existing Android app and refresh the paired browser. The update keeps the existing pairing. No new invitation, database change or nginx change is needed.

### Quick test with one install

1. **Start locally.** On the bedroom phone tap **Start monitor**, allow the microphone and check that the meter moves when you speak. Lock the phone. Keep the subscriber in another room or use headphones to avoid feedback.
2. **Check audio.** In the paired browser or Android app tap **Connect**. It should stay quiet. Tap **Listen**, make a sound near the locked phone and check that you hear it. **Stop listening** should cut playback. The monitor keeps its microphone open locally.
3. **Switch networks.** Tap **Listen** again. With mobile data available, turn Wi-Fi off on the monitor, then back on after sound returns. Leave the subscriber alone. Check that sound resumes both times. The browser shows the longest gap between replies and the number of retries.
4. **Stop locally.** Tap **Stop monitor** or use Stop in the phone notification. Audio should stop. A new monitor session needs a new **Connect** and **Listen**.

To isolate a problem, try **Start standby** on the same build. This runs the connection test without opening the microphone. If **Listen** is missing, check that the phone used **Start monitor**, both Pi components were updated and the subscriber was refreshed.

The phone and subscriber use the existing HTTPS site. Audio passes through the Pi in encrypted blocks only while requested. This version makes no recordings. The sound meter shows local input on the monitor and received audio on the subscriber. A microphone warning or **No fresh audio** can appear even when the network is working. There is no audible warning.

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

For the optional Android-to-Python integration test on Linux, run these commands from the repository root. The test starts an isolated HTTPS server on loopback with temporary keys. It exercises pairing, on-demand audio, microphone status, handoff and revocation without an external server.

```sh
python3 -m venv .venv
.venv/bin/python -m pip install -r server/requirements.txt
(cd server && ../.venv/bin/python -m unittest discover -s tests)
export BM_TEST_PYTHON="$PWD/.venv/bin/python"
cd android
./gradlew :standby:testDebugUnitTest --rerun-tasks
```

For the optional browser test on Linux, install nginx and use the Python environment above. The test starts a separate nginx on loopback with a temporary certificate. It drives Chromium through terminal pairing, simulated webcam scanning, stop, rejoin, delayed replies, revocation and Web Audio playback of a synthetic signal. Set `NGINX_BIN` or `BROWSER_BIN` to override the test executables.

```sh
.venv/bin/python -m pip install playwright
.venv/bin/python -m playwright install chromium
PYTHONPATH=server .venv/bin/python server/tests/browser.py
```
