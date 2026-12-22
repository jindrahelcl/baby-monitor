"""Optional Linux integration test. Isolate nginx, Chromium and a synthetic phone on loopback."""
import asyncio
import hashlib
import os
from pathlib import Path
import ssl
import subprocess
import sys
import tempfile

import qrcode
from playwright.async_api import async_playwright, expect
from websockets.asyncio.client import connect
from websockets.exceptions import InvalidStatus

from fixture import certificate
from identity import Registry, decode, nonce, verify
from test_standby import Phone, read, send

ROOT = Path(__file__).resolve().parents[2]
SITE = "https://127.0.0.1:18443"
URL = "wss://127.0.0.1:18443/v1/standby"


def nginx_config(tmp):
    certificate(tmp)
    (tmp / "key.pem").rename(tmp / "privkey.pem")
    (tmp / "cert.pem").rename(tmp / "fullchain.pem")
    site = (ROOT / "deploy/nginx.conf.template").read_text()
    site = site.replace("listen 443", "listen 127.0.0.1:18443").replace(":8765", ":18765")
    site = site.replace("https://monitor.example.com", SITE)
    site = site.replace("wss://monitor.example.com", "wss://127.0.0.1:18443")
    site = site.replace("/etc/letsencrypt/live/monitor.example.com/", str(tmp) + "/")
    site = site.replace("monitor.example.com", "127.0.0.1")
    site = site.replace("/var/www/baby-monitor", f'"{ROOT / "web"}"')
    (tmp / "nginx.conf").write_text("""
        daemon off;
        master_process off;
        pid nginx.pid;
        error_log stderr;
        events {}
        http {
            types { text/html html; text/css css; text/javascript js; image/svg+xml svg; }
            client_body_temp_path body;
            proxy_temp_path proxy;
            fastcgi_temp_path fastcgi;
            uwsgi_temp_path uwsgi;
            scgi_temp_path scgi;
            access_log off;
    """ + site + "}\n")


async def webcam(page, text):
    # Simulate the camera only. Exercise the scanner on real video frames
    # without requesting camera access or loading any external images.
    qr = qrcode.QRCode()
    qr.add_data(text)
    qr.make()
    await page.evaluate("""matrix => {
        const canvas = document.createElement('canvas');
        const size = matrix.length * 8;
        canvas.width = size + 160;
        canvas.height = size;
        const ctx = canvas.getContext('2d');
        const draw = () => {
            ctx.fillStyle = 'white';
            ctx.fillRect(0, 0, canvas.width, size);
            ctx.fillStyle = 'black';
            matrix.forEach((row, y) => row.forEach((black, x) => {
                if (black) ctx.fillRect(80 + 8*x, 8*y, 8, 8);
            }));
        };
        navigator.mediaDevices.getUserMedia = async () => {
            const stream = canvas.captureStream(10);
            window.cameraTrack = stream.getVideoTracks()[0];
            draw();
            const timer = setInterval(() => {
                if (window.cameraTrack.readyState === 'ended') clearInterval(timer);
                else draw();
            }, 100);
            return stream;
        };
    }""", qr.get_matrix())


async def approve(page, phone, owner, session):
    key = (await read(phone, "candidate"))["key"]
    fingerprint = hashlib.sha256(decode(key)).hexdigest()[:16].upper()
    groups = " ".join(fingerprint[i:i+4] for i in range(0, 16, 4))
    await expect(page.locator("#fingerprint")).to_have_text(groups)
    await send(phone, "approve", key=key)
    await prove(page, phone, owner, session, key)
    return key


async def prove(page, phone, owner, session, key):
    assert (await read(phone, "joined"))["key"] == key
    await answer(page, phone, owner, session, key)


async def answer(page, phone, owner, session, key):
    probe = await read(phone, "probe")
    n = probe["nonce"]
    verify(key, probe["signature"], "probe", session, n)
    await send(phone, "reply", nonce=n, signature=owner.sign("reply", session, n))
    await expect(page.locator("#status")).to_have_text("Connected")


async def exercise(tmp, browser):
    owner = Phone()
    ticket = Registry(tmp / "devices.sqlite3").issue()
    context = ssl.create_default_context(cafile=str(tmp / "fullchain.pem"))

    async def open_socket(**kwargs):
        return await connect(URL, ssl=context, proxy=None,
                             additional_headers={"X-Standby-Origin": "https://other.invalid"}, **kwargs)

    async def start(ticket, run=None, sequence=0):
        phone = await open_socket()
        challenge = await read(phone, "challenge")
        auth = (owner.monitor_auth(challenge, run, sequence, ticket) if run
                else owner.auth("monitor", challenge["nonce"], ticket))
        await send(phone, "auth", **auth)
        return phone, (await read(phone, "ready"))["session"]

    page = await browser.new_page(ignore_https_errors=True)
    errors = []
    page.on("pageerror", lambda error: errors.append(type(error).__name__))
    response = await page.goto(SITE)
    assert response.status == 200 and "frame-ancestors 'none'" in response.headers["content-security-policy"]
    await expect(page.locator("#manual")).to_be_visible()
    try:
        await open_socket(origin="https://other.invalid")
        raise AssertionError("Unexpected origin accepted")
    except InvalidStatus as exc:
        assert exc.response.status_code == 403
    phone, session = await start(ticket)
    await send(phone, "invite")
    ticket = (await read(phone, "invite"))["ticket"]
    text = subprocess.check_output(["timeout", "2", "head", "-n1", str(tmp / "invitation")],
                                   text=True).strip()
    assert text == f"BM1|subscriber|127.0.0.1|{ticket}|{owner.key}"
    await page.click("#manual")
    await page.fill("#invitation", text.replace("127.0.0.1", "other.invalid"))
    await page.click("#request")
    await expect(page.locator("#notice")).to_be_visible()
    await page.fill("#invitation", text)
    await page.click("#request")
    key = await approve(page, phone, owner, session)
    assert not (tmp / "invitation").exists()
    assert await page.evaluate("""async () => {
        const { preferences } = await import('/standby.js');
        const binding = await (await preferences()).load();
        return binding.signer.extractable === false && !('ticket' in binding);
    }""")
    await send(phone, "stop")
    await expect(page.locator("#notice")).to_contain_text("Standby ended")
    await phone.close()
    await page.reload()
    await page.click("#connect")
    await expect(page.locator("#notice")).to_contain_text("declined")
    run = nonce()
    phone, session = await start("", run)
    await page.click("#connect")
    await prove(page, phone, owner, session, key)
    # A slow, valid reply should trigger a new check on the same socket.
    # Wait until we see that check before asserting the warning is still up.
    slow = (await read(phone, "probe"))["nonce"]
    await asyncio.sleep(5.2)
    await send(phone, "reply", nonce=slow, signature=owner.sign("reply", session, slow))
    fresh = await read(phone, "probe")
    await expect(page.locator("#status")).to_have_text("Delayed")
    n = fresh["nonce"]
    assert n != slow
    verify(key, fresh["signature"], "probe", session, n)
    await send(phone, "reply", nonce=n, signature=owner.sign("reply", session, n))
    await expect(page.locator("#status")).to_have_text("Connected")
    await expect(page.locator("#retries")).to_have_text("0")
    # Keep the phone's socket open while one check goes unanswered.
    missed = (await read(phone, "probe"))["nonce"]
    await expect(page.locator("#status")).to_have_text("Delayed", timeout=7000)
    await expect(page.locator("#status")).to_have_text("Reconnecting", timeout=10000)
    await read(phone, "left")
    # No click or new invitation. Neither a relay connection nor a late
    # answer to the old check may clear the warning.
    assert (await read(phone, "joined"))["key"] == key
    await send(phone, "reply", nonce=missed, signature=owner.sign("reply", session, missed))
    await expect(page.locator("#status")).to_have_text("Reconnecting")
    await answer(page, phone, owner, session, key)
    await expect(page.locator("#retries")).to_have_text("1")
    assert float((await page.locator("#gap").inner_text()).split()[0]) >= 12

    # Wi-Fi disappears. The first automatic browser retry happens before
    # the monitor has a working data connection. Leave the tab untouched.
    await phone.close()
    await expect(page.locator("#retries")).to_have_text("2")
    await asyncio.sleep(.4)
    await expect(page.locator("#status")).to_have_text("Reconnecting")
    previous = session
    phone, session = await start("", run, 1)
    assert previous != session
    await prove(page, phone, owner, session, key)
    await expect(page.locator("#retries")).to_have_text("3")

    # On a quick handoff the new connection arrives before the old one dies.
    previous = phone
    phone, session = await start("", run, 2)
    await expect(page.locator("#status")).to_have_text("Reconnecting")
    await prove(page, phone, owner, session, key)
    await previous.close()

    # If the monitor starts a new session during an interruption, automatic
    # recovery must stop. Joining the new session needs a user action.
    await phone.close()
    await expect(page.locator("#status")).to_have_text("Reconnecting")
    phone, session = await start("", nonce())
    await read(phone, "joined")
    await read(phone, "left")
    await expect(page.locator("#notice")).to_contain_text("different session")
    await page.click("#connect")
    await prove(page, phone, owner, session, key)
    await expect(page.locator("#retries")).to_have_text("0")
    await send(phone, "revoke")
    await read(phone, "revoked")
    await expect(page.locator("#notice")).to_contain_text("revoked")
    await page.reload()
    await send(phone, "invite")
    ticket = (await read(phone, "invite"))["ticket"]
    await webcam(page, f"BM1|subscriber|127.0.0.1|{ticket}|{owner.key}")
    await page.click("#scan")
    await expect(page.locator("#comparison")).to_be_visible(timeout=7000)
    key = await approve(page, phone, owner, session)
    assert await page.evaluate("window.cameraTrack.readyState === 'ended'")
    assert await page.evaluate("document.querySelector('video').srcObject === null")
    await page.click("#cancel")
    await read(phone, "left")
    await page.click("#connect")
    await prove(page, phone, owner, session, key)
    await phone.close()
    await expect(page.locator("#status")).to_have_text("Reconnecting")
    await page.click("#cancel")
    await expect(page.locator("#status")).to_have_text("Disconnected")
    # Cancellation during backoff must also prevent a background join.
    phone, session = await start("")
    try:
        await asyncio.wait_for(phone.recv(), 1.6)
        raise AssertionError("Unexpected join after disconnect")
    except asyncio.TimeoutError:
        pass
    await phone.close()
    await page.reload()
    await expect(page.locator("#connect")).to_be_visible()
    page.once("dialog", lambda dialog: asyncio.create_task(dialog.accept()))
    await page.click("#forget")
    await expect(page.locator("#manual")).to_be_visible()
    await page.reload()
    await expect(page.locator("#manual")).to_be_visible()
    assert not errors


async def main():
    with tempfile.TemporaryDirectory() as folder:
        tmp = Path(folder)
        nginx_config(tmp)
        processes = []
        try:
            processes.append(subprocess.Popen(
                [sys.executable, "-m", "uvicorn", "standby:create_app", "--factory", "--host",
                 "127.0.0.1", "--port", "18765", "--ws", "websockets-sansio", "--no-access-log",
                 "--log-level", "error", "--ws-max-size", "2048", "--ws-per-message-deflate", "false"],
                cwd=ROOT / "server", env={**os.environ, "STATE_DIRECTORY": folder}))
            processes.append(subprocess.Popen([os.environ.get("NGINX_BIN", "nginx"), "-p", folder,
                                               "-e", "stderr", "-c", str(tmp / "nginx.conf")]))
            async with async_playwright() as pw:
                browser = await pw.chromium.launch(
                    executable_path=os.environ.get("BROWSER_BIN"),
                    args=["--no-proxy-server"])
                assert all(p.poll() is None for p in processes)
                await exercise(tmp, browser)
                await browser.close()
        finally:
            for process in processes:
                process.terminate()
                process.wait(timeout=10)
    print("Browser standby test passed")


if __name__ == "__main__":
    asyncio.run(main())
