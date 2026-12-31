# Baby Monitor

A personal Android baby monitor with a browser subscriber and self-hosted Raspberry Pi backend. See the [development plan](docs/development-plan.md) for milestones and privacy requirements.

## Lakeside · Android v0.9.4

The Pi registers one Android phone as the bedroom monitor. You can save as many listeners as you need. **Two can connect at once**, including direct Wi-Fi and Pi connections combined. Each listener controls its own sound, video and connection alarm. They share sound detection settings.

1. On the bedroom phone, tap **Start monitoring**. The microphone stays on when you lock the screen. To allow video, turn on **Allow video on request** before starting. The camera opens only when a paired listener requests video. Every new start defaults to audio only.
2. On the listening phone, tap **Connect**. After the first verified reply, **Listen on sound** and the **connection alarm** turn on. A quiet room shows **Waiting for sound**. Check the alarm delay and any warnings.
3. **Hold to listen** gives you live audio while you press. Let go to return to the selected mode. Tap the sound row for continuous audio, other modes or listening volume. **Watch video** replaces the lake in place. Tap **Hide** to stop watching.
4. **Disconnect** ends listening and the alarm on one phone. **Stop monitoring** ends the session for everyone. Confirm on screen. The notification also offers a direct stop action.

The browser starts with audio, video and the connection alarm off. Use its own controls to choose a mode and turn on the alarm.

| Android | Browser | What happens |
| --- | --- | --- |
| Listen on sound | Auto listen | Plays up to five seconds leading up to a trigger, the sound and its quiet tail. Playback can be about five seconds behind. |
| Live audio | Listen live | Plays room audio continuously. |
| Alerts only | Alert only | Gives one short cue per event. No room audio is sent. |
| Audio off | No mode selected | Checks the connection and microphone. No room audio is sent. |

Any sustained sound can trigger the detector. It cannot identify crying. **This is a test build. Do not rely on it to supervise a child.**

### White noise

After **Start monitoring**, tap **White noise** on the bedroom phone, a connected listening phone or the browser. Choose a volume and **15 minutes**, **30 minutes**, **1 hour** or **No timer**. Tap **Start white noise**. The first setting is 20% for 30 minutes. This changes only the white noise level. The bedroom phone's media volume also affects how loud it sounds.

The bedroom phone generates the sound locally. Everyone sees the same settings. Changing just the volume keeps the original timer. Disconnecting a listener or losing Wi-Fi leaves playback running. **Stop white noise** ends only the sound. **Stop monitoring** ends both. A new session always starts silent.

Start low. Check **Listen on sound** in a quiet room and again while speaking. The phone can pick up its own speaker even with echo cancellation. If it triggers continuously or makes other sounds difficult to hear, lower the white noise level or stop it. The detector threshold and alarm settings stay unchanged.

### Direct Wi-Fi between paired Android phones

Install v0.9.4 **over** the installed app. You can update one phone at a time. Both phones need at least v0.9.1 for direct Wi-Fi. Keep the existing pairing. Allow local network access if Android asks. Tap **Start monitoring** on one phone and **Connect** on the other.

- **Direct Wi-Fi** means this listener exchanges sound, video and status with the monitor over the local network. Once paired, the phones can start and reconnect with the Pi and internet offline. The monitor still tries to reach the Pi so a browser or another remote listener can join.
- **Via Pi** means the app used the usual connection. This is expected on separate networks, with an older app, or when Wi-Fi blocks communication between devices. The app checks Wi-Fi on a new connection and during retries. A working Pi session stays on the Pi until the next connection.
- Initial pairing, browser access and in-app updates still use the Pi. Local discovery needs a shared IPv4 subnet and support for multicast DNS. Some guest networks isolate devices.

For a short offline check, turn off both phones’ mobile data and use Wi-Fi with its internet connection unplugged. Start a fresh session. Check **Direct Wi-Fi**, listen, lock the monitor, and verify a deliberate stop ends the connection. For a separate fallback check, restore internet access, connect directly again, then switch the listener to mobile data. Check for **Via Pi** and verify that the previous listening mode and any armed alarm return.

### Update an existing installation

For white noise control via the Pi or to pair a third device, update the Pi and the bedroom phone. Stop monitoring first. For an existing v0.9 installation, run this from the Pi checkout. The command keeps your nginx configuration and pairings.

```sh
git pull && sudo make server web
```

Install v0.9.4 over the existing app on both phones and refresh any browser listeners. An older listener can still connect without white noise controls. Local playback needs only the new bedroom app. Direct Wi-Fi control works with two updated phones even before the Pi is updated. See the [deployment instructions](deploy/README.md) for older installations.

For just the browser redesign on a working v0.9 installation, run `git pull && sudo make web` in the Pi checkout. Reload the browser between sessions. The Android app, Pi service and pairings stay as they are.

### Phone settings

- **Sound settings** on the connected listener shows the room level and lets you change the shared threshold and timing. The monitor remembers confirmed changes. The listening volume slider affects only room audio on this phone.
- **Connection alarm** lets you change the delay, turn the alarm off for this session or check alarm settings. The next manual connection turns the alarm back on. Automatic retries preserve your choices, including audio off and alarm off.
- **Paired listeners** on the running monitor lets you check who is connected, rename a device or revoke it. On a disconnected listener, use **Name this monitor**. Names stay on the device where you enter them.
- **Test connection** on an idle monitor starts a session without opening the microphone or camera. Connect a listener to try the alarm. Choose **End test** before starting a normal session.
- **Connection details** includes the current version, route and retry counters. **Session report** on the listener shows totals for this run. The browser also reports playback gaps and packet waits in its details panel.
- **Check for updates** on a disconnected paired phone fetches a [private update staged on the Pi](deploy/README.md#stage-an-android-update). Confirm installation in Android.

### Desktop alerts while working

Connect the browser, switch on **Desktop alerts**, allow notifications and check that a test appears on your computer. Choose **Alert only** for a chime without streaming room audio, or **Auto listen** for playback when the phone detects sound. The separate **Connection loss alarm** can also send a notification when it rings. Opening a notification brings you back to the monitor. Dismissing it leaves the alarm alone.

Keep the tab open and the computer awake. Other tabs and programs can cover the monitor. In Chrome, add the site under **Settings → Performance → Always keep these sites active**. The browser keeps this list private. **Got it** dismisses the tip on this browser. The desktop alert preference is remembered, but a new session still starts with sound and the connection alarm off.

Test from another tab with a second person present. The phone should trigger one notification for each new sound event. A frozen tab, sleeping computer or suppressed system notifications can still delay or prevent alerts. These alerts come from the open page without a push service.

### Try the overnight checks

1. Tap **Start monitoring**, connect a receiver and lock the monitor. Check the battery reading on the receiver.
2. Check that the connection alarm is on. Test its output as described below. Unplug the monitor briefly. Expect one alert and a change to **Unplugged**. Plug it in again.
3. Switch the monitor offline for longer than the selected alarm delay. Listen for the repeated alarm. Restore the network and wait for a fresh reply. Open **Session report** on the receiver to check the recovery time.

The report counts loss alarm attempts, long reply gaps, recovered interruptions and cases where an alarm was due but never attempted. Only a person can confirm what was audible. The totals stay in memory through retries. Read them before starting another connection, refreshing the browser or closing the app. See the [full trial checklist](docs/development-plan.md#m5-overnight-checks).

### Check the camera and both receivers

1. On the monitor, turn on **Allow video on request**, then tap **Start monitoring**. Connect the paired browser. Check the camera stays off until you click **Watch video**, including with the monitor locked.
2. Try zoom and drag to pan. Check fullscreen and picture-in-picture where available. Hide the tab without picture-in-picture and check the camera closes. Check that listening can continue.
3. On the monitor, choose **Settings → Pair a listener**. Scan the new code on the second receiver and compare the four groups before approving. You can also use two separate browser profiles with their own invitations.
4. Choose live audio on one receiver and watch silently on the other. Change the sound threshold and verify both show the new value. Watch on both, stop video on one and then disconnect it. Check the other still has a fresh picture.
5. Stop the last video request and check the camera closes. Verify **Stop monitoring** ends both connections. Test **Listeners** → device name → **Revoke** only on a device you plan to pair again.

### Quick test with one install

1. **Start locally.** Tap **Start monitoring**, allow the microphone and check the meter moves when you speak. Lock the phone. On the receiver tap **Connect**. Keep the receiver away from the monitor to avoid feedback. Keep a browser tab visible and the computer awake.
2. **Try Alerts only.** Choose **Alerts only** on Android or **Alert only** in the browser. Clap once, pause, then hum for a second near the monitor. Expect one alert for the hum and no room audio. In **Sound settings**, move the threshold left for quieter sounds or right to ignore more background noise. Apply a change and check the confirmed values.
3. **Try automatic listening.** Choose **Auto listen** in the browser. On Android tap the sound row and choose **Listen on sound**. Wait five quiet seconds, tap once, then hum a second later. You should hear the earlier tap followed by the hum. Let the room go quiet and check for **Waiting for sound** after playback catches up with the end of the event.
4. **Try live audio and recovery.** Choose **Listen live** in the browser or **Live audio** on Android. In the browser tap **Test & turn on** under **Connection loss alarm** and check for two short tones. Turn off Wi-Fi on the monitor while mobile data is available. Leave the receiver alone and check audio returns. Try the reverse switch.
5. **Trigger a loss.** Disable both networks on the monitor. Expect a warning and a repeating alarm about 15 seconds after the last good update. Click **Silence this alarm**. The warning should remain. Restore Wi-Fi and check audio returns and the alarm arms again. A deliberate **Stop monitoring** on the connected phone should end things quietly.

The detector defaults to −35 dBFS, 0.4 seconds of sustained sound and 10 seconds of quiet. Starting with v0.9 the monitor restores your last applied values. The meter shows the peak digital input level. Moving the threshold toward zero requires louder sounds. Further sounds during the quiet countdown extend the event. The pre-trigger buffer exists only in memory during automatic listening. It starts empty when enabled and clears on interruption or stop.

Use **Settings → Test connection** to check the connection and loss alarm without opening the microphone. If modes are missing, check that the phone used **Start monitoring**, both Pi components were updated and the receiver is current.

### Alarm behaviour

- Android turns the alarm on when you connect. In a browser, turn it on explicitly. Choose 10, 15, 30 or 60 seconds. An armed subscriber continues checking through automatic retries and after you stop listening. The alarm never sounds on the bedroom phone.
- A missed reply produces a warning after five seconds. A broken connection can warn earlier. Muted or stalled capture can trigger an alarm even with fresh replies. Missing audio also counts during live listening or event playback. A quiet room alone should never set it off. If Android has a microphone privacy switch, test disabling and restoring access while the phone stays online.
- An acknowledged alarm remains silent for that interruption. If a failure clears on its own, the alarm stops automatically. Recovery needs a verified reply from the same run, a healthy microphone if enabled and fresh audio when playback is expected. An unconfirmed end stays visible until you disconnect. Confirmed Stop, confirmed revocation and manual **Disconnect** turn the alarm off.
- **Android receiver.** After connecting, check alarm volume, notification permission and Do Not Disturb exceptions. In **Connection alarm → Alarm settings**, choose sound, vibration or both. To test before monitoring, use a connection test. Turn off **Alarm for this session**, reopen **Connection alarm**, tap **Test alarm in 5 seconds** and lock the phone. Check that you hear or feel the test. Turn the session alarm back on after the test or make a fresh connection. Try a real interruption across Bedtime activation. The notification offers **Silence** during an alarm. The app cannot guarantee delivery or override system settings.
- **Browser receiver.** Under **Connection loss alarm**, choose a delay and tap **Test & turn on**. Check that you hear both tones and the status changes to **On**. **Silence this alarm** quiets the current interruption. **Turn off alarm** disables further warnings on this connection. A suspended page, sleeping device, muted tab or blocked audio can prevent alerts. If **Enable alarm sound** appears, use it to resume playback. Closing or refreshing the tab ends the alarm.
- **Power and recovery.** With v0.8 or later on all devices, a monitor using its microphone reports its battery level and charger status. By default an armed receiver alerts once when the monitor is unplugged or its unplugged battery reaches 20% or less. A single short cue after a loss alarm clears is optional and starts off. Change these options before arming.

Audio and video use encrypted blocks and travel only while requested. This version makes no recordings. Opening **Sound settings** requests level readings. On a relayed connection the Pi can see those readings, settings, event timing and white noise controls. Closing the panel stops the readings.

### First enrollment and pairing

Upgrading from Monitor Standby v0.2? The new app installs separately. Follow the [one-time switch instructions](deploy/README.md#switch-from-monitor-standby-v02) to keep a rollback option.

1. Follow the [Pi installation guide](deploy/README.md) to start the service and configure HTTPS. For first enrollment, tap **Scan QR code** on the monitor and scan the setup code in the Pi terminal. Check the hostname and tap **Set up monitor**.
2. Allow notifications. The monitor shows a two-minute QR code with the microphone and camera off. For an already enrolled phone, use **Settings → Pair a listener**.
3. On a laptop, open the dedicated HTTPS site in a regular browser profile. Choose **Paste invitation from Pi** to copy the command, run it over SSH and paste the private result into the browser. Or choose **Scan QR code** and hold up the phone. For an Android subscriber, scan the QR with the app and tap **Request pairing**.
4. Compare all four code groups. Tap **Codes match · Approve** on the monitor only if they match. If two listeners are already connected, a new listener can save its pairing and connect later. Both current listeners stay connected.
5. If you paired from the idle screen, tap **Done**, then **Start monitoring**. On the listening phone or browser, tap **Connect**. If the monitor was already running, it keeps running.

While active, the app holds a partial wake lock and shows a silent notification with a Stop action. Stopping, a process kill or a reboot requires a new local start and a manual connection. See the [audio test](#quick-test-with-one-install) to try the microphone after pairing.

Choose **Settings → Pair a listener** for each additional device. When two listeners are connected, tap **Disconnect** on one before connecting another. To remove access permanently, tap **Listeners** on the running monitor, choose the device, check the number and fingerprint, then confirm **Revoke**. Other pairings stay active. Clearing browser data or choosing **Manage monitor** → **Forget this browser** removes the local pairing and preferences. You can also remove the old pairing on the monitor. Keep invitations, fingerprints and hostnames private.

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

For the optional Android-to-Python integration test on Linux, run these commands from the repository root. The test starts an isolated HTTPS server on loopback with temporary keys. It exercises pairing, on-demand audio, sound events, remote settings, microphone status, handoff, confirmed stop and revocation. A second test pairs two receivers, delivers a synthetic JPEG and checks independent video and audio through the relay.

```sh
python3 -m venv .venv
.venv/bin/python -m pip install -r server/requirements.txt
(cd server && ../.venv/bin/python -m unittest discover -s tests)
export BM_TEST_PYTHON="$PWD/.venv/bin/python"
cd android
./gradlew :standby:testDebugUnitTest --rerun-tasks
```

For a quick check with Node.js 24, run `node server/tests/preferences.mjs`, `node server/tests/overnight.mjs`, `node server/tests/alarm.mjs` and `node server/tests/sound.mjs` from the repository root. They simulate twelve hours of interruptions and twelve hours of automatic listening with long quiet periods. They also check missed alarm attempts, power alerts, settings and repeated alerts.

Run `node server/tests/video.mjs` for video reassembly, decoder backpressure and expiry, and `node server/tests/playback.mjs` for audio timing.

For the optional browser test on Linux, install nginx and use the Python environment above. The test starts a separate nginx on loopback with a temporary certificate. It drives Chromium through terminal pairing, simulated webcam scanning, stop, rejoin, delayed replies, a relay restart, revocation, alarm acknowledgement, recovery, alert deduplication, sound settings and Web Audio playback of a synthetic signal. It simulates a hidden tab with the repeating page timer stopped and checks calls to the desktop notification API. Real desktop delivery needs a separate manual check. It also checks encrypted video, zoom, fullscreen and picture-in-picture where available, a camera failure and two concurrent subscribers. Set `NGINX_BIN` or `BROWSER_BIN` to override the test executables.

```sh
.venv/bin/python -m pip install playwright
.venv/bin/python -m playwright install chromium
PYTHONPATH=server .venv/bin/python server/tests/browser.py
```
