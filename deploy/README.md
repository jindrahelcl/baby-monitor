# Standby on Raspberry Pi OS

Use a dedicated DNS name, an existing nginx installation and a Certbot certificate. This prototype uses only HTTPS and secure WebSockets on TCP 443. Forward TCP 80 as well if your usual Certbot HTTP challenge needs it. Keep port 8765 on loopback. No TURN server, camera stream or media UDP ports are involved at this stage.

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

Use a dedicated site name and check the response from mobile data as well as home Wi-Fi. The expected body is `{"ok":true}`. If the public name works only on mobile data, check router NAT loopback or use local DNS pointing that name at the Pi. The default site root returns 404 by design. If needed, disable this site by unlinking only its symlink in sites-enabled and testing nginx before reload.

## Enroll one monitor

Run this in a private terminal on the Pi, using the same HOST value. Make the terminal wide enough for a QR code. Do not share the code or terminal output.

```sh
sudo -u baby-monitor /opt/baby-monitor/venv/bin/python -B /opt/baby-monitor/venv/identity.py "$HOST"
```

Scan the setup code in the Android standby app and check the displayed host before starting. The ticket is valid for five minutes. Running the command again before enrollment invalidates the previous ticket. Once a monitor is enrolled, this command refuses to replace it.

Only the monitor can approve or revoke the subscriber. If the monitor is lost or its key is erased, stop the service and move the private database aside from a trusted Pi login before starting fresh. This deliberately invalidates **all** existing pairings. Never put that database in the checkout.

## Trust boundaries

- One service worker handles one active monitor and one subscriber. SQLite stores device public keys and a digest of a pending setup ticket. No unattended registration is available.
- The server sends a fresh challenge per WebSocket. Both Android clients prove possession of a P-256 signing key. The subscriber invitation expires after two minutes or a single claim. Verify the subscriber key fingerprint in person before approving it.
- Both phones verify signed standby probes bound to a fresh session and a subscriber nonce. HTTPS protects the transport. The Pi sees session metadata, manages availability and can interrupt a session. A heartbeat proves a responding app, not working media or a working alarm.
- This is a prototype. Do not use it to supervise a child. Do not enable frame-level request logging, publish setup codes or include production data in bug reports. The browser, media, unattended background operation and automatic recovery are future milestones.
