# Standby, audio and loss alerts on Raspberry Pi OS

Use a dedicated DNS name, an existing nginx installation and a Certbot certificate. This prototype uses only HTTPS and secure WebSockets on TCP 443. Forward TCP 80 as well if your usual Certbot HTTP challenge needs it. Keep port 8765 on loopback. On-demand audio and video use the same WebSocket. The relay needs no UDP ports or TURN server.

## Install the service

Use a normal login on the Pi. Check the OS and Python first. The service needs Python 3.10 or later. A current 64-bit OS is preferred for prebuilt Python packages. Review the script before running it.

```sh
cat /etc/os-release
python3 --version
dpkg --print-architecture
sudo apt install git python3-venv curl
git clone https://github.com/jindrahelcl/baby-monitor.git
cd baby-monitor
./deploy/install-service
curl -fsS http://127.0.0.1:8765/healthz
```

The installer builds and tests a virtual environment as your login user. It then uses sudo to install a dedicated service account, a runtime under /opt/baby-monitor and a systemd unit. State lives under /var/lib/baby-monitor. It does not configure nginx or change DNS. For updates, run `git pull --ff-only` and repeat `./deploy/install-service` outside an active session. A restart ends standby. Previous runtime directories are retained for rollback.

## Update an existing installation to v0.9

Stop the session. For an installation using the supplied nginx template, run `git pull --ff-only && sudo make update` in the Pi checkout. The update reads the hostname from the dedicated nginx site, installs the relay and browser, and replaces that site with the latest template. If you have customized the site, use `sudo make server web` and review the nginx limits separately.

For the v0.9.3 pairing change on an existing v0.9 installation, `git pull && sudo make server web` is sufficient. Install the APK over the existing monitor app and refresh browser tabs. The relay keeps the original two approvals in place and adds a table for further devices on startup. Older monitors see their original pairings. Resetting the monitor clears every approval. See the [overnight checks](../README.md#try-the-overnight-checks) and [two-receiver test](../README.md#check-the-camera-and-both-receivers).

For v0.9.4 white noise controls, stop monitoring and run `git pull && sudo make server web` on an existing v0.9 Pi. Install the update over both Android apps and refresh browser listeners. Existing approvals still work. The monitor can play white noise locally without a relay update.

## Stage an Android update

The first upgrade to v0.9 uses the existing APK installation method. Later, place a trusted release APK or single-APK ZIP on the Pi. From the checkout, pass its path to the update command.

```sh
git pull --ff-only
sudo make update APK="$HOME/BabyMonitor-0.9-Android.zip"
```

This example stages v0.9. Substitute the next release filename when available. Run `sudo make android-update APK="$HOME/BabyMonitor-0.9-Android.zip"` to replace only the update without restarting the relay. Without the APK argument, a normal update leaves the staged file alone. The Pi keeps one file at `/var/lib/baby-monitor/update.apk` outside the web root.

On a disconnected paired phone, tap **Settings → Check for updates**. This downloads the package over HTTPS from the saved server. If it is newer and matches the installed app, tap **Install**. Android may ask you to allow installation from Baby Monitor. Return to the app and tap **Install** again. The existing app and its pairings stay in place.

## Install or update the browser subscriber

On an existing installation, pull and preview as your normal user. Run the install target with sudo from a trusted checkout.

```sh
git pull --ff-only
make -n install HOST=monitor.example.com
sudo make install HOST=monitor.example.com
```

This restarts standby and replaces the nginx site from the template. Use `sudo make server`, `sudo make web` or `sudo make nginx HOST=monitor.example.com` to update just one part. The `deploy` target remains an alias for `install`.

Copy the public assets from the repository root. Repeat this step on updates. Keep the checkout and all private state outside the web root.

```sh
sudo install -d -m 755 /var/www/baby-monitor
sudo install -m 644 web/* /var/www/baby-monitor/
```

For an existing M1 service with matching Python requirements, update the relay manually with the commands below. The restart ends standby and keeps enrollment. Apply the updated nginx template as well. If the certificate and site symlink already exist, skip those two steps.

```sh
sudo install -m 644 server/identity.py server/standby.py /opt/baby-monitor/venv/
sudo systemctl restart baby-monitor
```

## Connect nginx

Set the DNS record to reach your router before requesting a certificate. From the repository root, set HOST to your dedicated lowercase hostname. Use the certificate paths reported by Certbot if they differ from the template. Skip certificate issuance if you already have an appropriate certificate. Do not overwrite another site's configuration.

```sh
HOST=monitor.example.com
sudo certbot certonly --nginx -d "$HOST"
SITE=$(mktemp)
sed "s/monitor.example.com/$HOST/g" deploy/nginx.conf.template > "$SITE"
sudo install -m 644 "$SITE" /etc/nginx/sites-available/baby-monitor
rm "$SITE"
sudo ln -s /etc/nginx/sites-available/baby-monitor /etc/nginx/sites-enabled/baby-monitor
sudo nginx -t && sudo systemctl reload nginx
curl -fsS "https://$HOST/healthz"
```

Use a dedicated site name and check the response from mobile data as well as home Wi-Fi. The expected body is `{"ok":true}`. If the public name works only on mobile data, check router NAT loopback or use local DNS pointing that name at the Pi. The site root should show **Baby Monitor**. The template overwrites the upstream X-Standby-Origin header with the exact allowed browser origin. Keep this directive when adapting a site. If needed, disable this site by unlinking only its symlink in sites-enabled and testing nginx before reload.

## Enroll one monitor

Run this in a private terminal on the Pi, using the same HOST value. Make the terminal wide enough for a QR code. Do not share the code or terminal output.

```sh
sudo -u baby-monitor /opt/baby-monitor/venv/bin/python -B /opt/baby-monitor/venv/identity.py "$HOST"
```

Scan the setup code in Baby Monitor and check the displayed host before tapping **Set up monitor**. The ticket is valid for five minutes. Running the command again before enrollment invalidates the previous ticket. Once a monitor is enrolled, this command refuses to replace it.

## After uninstalling the monitor app

Uninstalling erases the phone's enrollment. To replace it, run this in the updated Pi checkout.

```sh
sudo make reset-pairing
```

This stops the relay, clears the monitor enrollment and every subscriber in place, prints a fresh setup QR code and starts the relay again. It creates no backup. The command reads the hostname from the dedicated nginx site. For a custom site, supply `HOST=monitor.example.com`.

Scan the QR code on the phone and tap **Set up monitor**. In the browser select **Manage monitor** → **Forget this browser** and pair again. Normal app updates keep the pairing.

## Switch from Monitor Standby v0.2

Baby Monitor v0.3 has its own app identity and needs a new enrollment. Install it alongside Monitor Standby. For an existing browser-capable Pi, stop standby in the old app and run this once from the updated checkout.

```sh
sudo make server web switch-monitor HOST=monitor.example.com
```

This updates the relay and browser, stops the relay, moves the existing private state directory to `/var/lib/baby-monitor.previous`, starts with fresh state and displays the setup QR. An existing backup blocks a second switch. If the code expires before enrollment, run `sudo make enroll HOST=monitor.example.com`.

Scan the terminal QR in **Baby Monitor** and tap **Set up monitor**. Pair the browser again. A separate browser profile keeps the old browser pairing available for rollback. To reuse the same profile, select **Forget this browser** first. This deletes the previous local key.

To undo the switch, run `sudo make restore-monitor`. It saves the new state in `/var/lib/baby-monitor.replaced` and restores the previous state. Use the old app and its original browser profile. A forgotten browser needs revocation and pairing again.

## Pair a browser without a webcam

Open the site in the browser. If the invitation is not already open, tap **Settings → Pair a listener** on the monitor. While the QR code is visible, run `sudo make invite` from the checkout or run this command once in a private Pi terminal.

```sh
sudo -u baby-monitor timeout 2 head -n1 /var/lib/baby-monitor/invitation
```

Paste the entire line into **Use Pi invitation** and click **Request pairing**. Compare all four fingerprint groups before approving on the phone. The command reads the same invitation from a private Linux named pipe. It cannot start a session, issue a new ticket or approve a browser. The pipe holds one line in memory. If you need another copy, cancel the invitation on the phone and create a fresh one. Keep the terminal and clipboard private.

## Trust boundaries

In v0.9 only an enrolled monitor or approved subscriber that answers a fresh one-use challenge can download the staged APK. No active monitoring session is needed. The phone checks the package ID, signer, increasing version code and minimum Android version before opening the system installer. A version label in the standby handshake is advisory and never grants device access.

In v0.8 a microphone-enabled monitor can include battery percentage and charger status in a signed reply to a paired receiver. Both peers must support the feature. These readings are visible to the Pi. The relay does not store them. Each receiver keeps its session report in memory only.

- One server process handles one active monitor and up to two simultaneous listeners. SQLite stores the public keys of all approved devices and a digest of a pending setup ticket. No unattended registration is available.
- The server sends a fresh challenge per WebSocket. Both clients prove possession of a P-256 signing key. The subscriber invitation expires after two minutes or a single claim. Verify the subscriber key fingerprint in person before approving it.
- Both devices verify signed standby probes bound to a fresh session and a subscriber nonce. HTTPS protects the transport. The Pi sees session metadata, manages availability and can interrupt a session. A heartbeat confirms only that the app responded. It cannot verify media or alarm delivery.
- Starting with v0.4 the paired subscriber can request audio when the user has locally enabled the microphone. The relay forwards fixed-size encrypted packets to that subscriber while signed requests and replies are current. The relay stores no media and needs no additional ports. The Pi still knows when listening occurs and supplies the browser code.
- A v0.3.1 or later monitor can replace a stale connection from the same local Start. Each new connection gets a fresh challenge and channel. Only a later connection from that monitor with proof of the same running session may take over. When the phone is temporarily offline, the Pi tells only the previously approved, authenticated subscriber to retry. Stop and revocation end automatic recovery.
- In v0.5 an armed subscriber checks a monitor confirmation bound to the current channel and last answered probe before accepting a quiet Stop or revocation. After a relay restart, the already approved subscriber can ask to keep retrying while waiting for the phone. No client can create or restart a monitor session this way.
- In v0.6 the paired subscriber can request sound alerts, automatic listening and level readings. The relay sees the selected mode, detector settings, event timing and requested readings. It forwards encrypted audio only for live listening or triggered playback under a current grant. No additional services or stored event history are required.
- In v0.7 a locally video-enabled monitor can also respond to fresh signed requests for live video. Each subscriber has separate media grants and queues. The Pi can observe requests, timing, sizes and camera status. It drops queued pictures under pressure and clears media on grant changes, disconnects and revocation.
- The browser stores a non-exportable signing key and the monitor binding in IndexedDB after the first verified reply. When both connections are occupied, it instead verifies the monitor's approval bound to this browser and the one-use invitation before saving. It keeps local control preferences and the chosen name in the same store. Anyone with access to that browser profile can use the pairing. The Pi serves the browser code and must be trusted. The browser has no third-party network dependencies.
- The QR decoder is [jsQR 1.4.0](https://github.com/cozmo/jsQR), bundled locally under the [Apache 2.0 license](../web/jsQR-LICENSE.txt). The minified script uses the npm package's `dist/jsQR.js` with Terser 5.44.1, `-c -m --format ascii_only` and an attribution header.
- This is a prototype. Do not use it to supervise a child. Do not enable frame-level request logging, publish setup codes or include production data in bug reports. Alarm delivery still needs physical testing. Locked camera operation and overnight reliability still need physical testing.
