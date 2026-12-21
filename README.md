# Baby Monitor

A personal Android baby monitor with a planned web viewer and self-hosted Raspberry Pi backend. See the [development plan](docs/development-plan.md) for milestones and privacy requirements.

## M1 · Monitor Standby

Use this prototype to test pairing between **two Android phones** through a Raspberry Pi. This is a separate APK from Monitor Check. It has no microphone permission. The camera scans QR codes. Keep both apps open for this test. There is no live media, background monitoring or audible warning yet.

1. Follow the [Pi installation guide](deploy/README.md) to start the service, configure HTTPS and display a five-minute setup QR in a private terminal.
2. On the bedroom phone, tap **Scan QR code**, scan the terminal and confirm the hostname. Tap **Start standby**.
3. Choose **Pair a subscriber**. On the second phone, scan the new code, check the hostname and tap **Request pairing**. The invitation expires after two minutes.
4. Compare all four groups of the subscriber fingerprint on both screens. Approve on the monitor only if they match. Both phones should show an authenticated peer.
5. Tap **Stop standby**. Check that the subscriber disconnects and cannot join again until the monitor starts locally. Start standby and reconnect without a new code. Then try **Revoke subscriber** and verify that the old approval no longer works.

The monitor stays enrolled after revocation. A revoked subscriber needs a fresh invitation. Keep enrollment codes, pairing screenshots, device data and hostnames private.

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

For the optional Android-to-Python integration test on Linux, run these commands from the repository root. The test starts an isolated HTTPS server on loopback with temporary keys. It exercises the real signed standby protocol without an external server.

```sh
python3 -m venv .venv
.venv/bin/python -m pip install -r server/requirements.txt
(cd server && ../.venv/bin/python -m unittest discover -s tests)
export BM_TEST_PYTHON="$PWD/.venv/bin/python"
cd android
./gradlew :standby:testDebugUnitTest --rerun-tasks
```
