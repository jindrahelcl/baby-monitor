"""Optional Linux integration test. Isolate nginx, Chromium and a synthetic phone on loopback."""
import asyncio
import base64
import hashlib
import os
from pathlib import Path
import ssl
import struct
import subprocess
import sys
import tempfile

import qrcode
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec
from cryptography.hazmat.primitives.ciphers.aead import AESGCM
from cryptography.hazmat.primitives.kdf.hkdf import HKDF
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


async def playback_clock(page):
    # Simulate five minutes with a slow output clock, without waiting five
    # minutes or depending on the machine's actual audio driver.
    assert await page.evaluate("""async () => {
        const { Listener } = await import("/audio.js");
        const listener = new Listener();
        const node = { buffer: { duration: .04 }, playbackRate: {}, start(t) { this.at = t; } };
        for (const speed of [1, .97]) {
            listener.clear();
            for (let i = 0; i < 7500; i++) {
                const now = i * .04 * speed;
                if (listener.next - now > .32) return false;
                listener.schedule(node, now);
                if (node.at < now || !(node.playbackRate.value >= 1 && node.playbackRate.value <= 1.045))
                    return false;
                if (speed === 1 && node.playbackRate.value !== 1) return false;
            }
        }
        listener.clear();
        return listener.next === 0 && listener.catchUp === 0;
    }""")


async def wait_for_audio(page, collection, count, timeout=5):
    # Poll from the test driver. In-page wait_for_function uses eval, which
    # the production Content Security Policy can block on subsequent polls.
    async def ready():
        while await page.evaluate("name => window[name].length", collection) < count:
            await asyncio.sleep(.04)
    await asyncio.wait_for(ready(), timeout)


async def audio_check(page, start, owner, key):
    # The browser must feed the actual Web Audio path with decoded samples.
    await page.evaluate("""() => {
        window.played = [];
        const original = AudioBufferSourceNode.prototype.start;
        AudioBufferSourceNode.prototype.start = function(...args) {
            const b = this.buffer;
            const pcm = b.getChannelData(0);
            window.played.push([b.sampleRate, b.length, pcm[0] * 32768, pcm[1] * 32768]);
            return original.apply(this, args);
        };
    }""")
    run = nonce()
    phone, session = await start("", run, audio=True)
    await page.click("#connect")
    permit = ""
    answered = ""

    async def reply(listening=False, state="ok", *, late=False, pending=None, stopped=False):
        nonlocal permit, answered
        probe = pending or await read(phone, "probe")
        n, listen = probe["nonce"], probe["listen"]
        answered = n
        assert bool(listen) == listening and probe["permit"] == permit
        verify(key, probe["signature"], "probe", session, n, permit, listen)
        permit = nonce()
        sender = Phone() if listen and state == "ok" else None
        source = sender.key if sender else ""
        await send(phone, "reply", nonce=n, permit=permit, mic=state, source=source,
                   signature=owner.sign("reply", session, n, listen, state, permit, source))
        if not sender:
            return
        if late:
            # Even authentic audio can be too late to play after a stall.
            await asyncio.sleep(1.7)
        peer = serialization.load_der_public_key(decode(listen))
        secret = sender.private.exchange(ec.ECDH(), peer)
        info = "|".join(("BM1", "ima1", session, listen, source)).encode()
        aes = AESGCM(HKDF(hashes.SHA256(), 32, decode(n), info).derive(secret))
        # Fixed test waveform, low nibble first. Step 337 with code 4 gives +379.
        block = struct.pack("<hBB", -2048, 40, 0) + bytes.fromhex("3433b4bb") * 80
        for seq in range(1, 5):
            header = struct.pack(">II", seq, (seq - 1) * 40)
            frame = header + aes.encrypt(bytes(8) + header[:4], block, header)
            await phone.send(frame)
            await phone.send(frame)  # Duplicates must never reach playback.
            await asyncio.sleep(.04)
        if not stopped:
            await expect(page.locator("#detail" if late else "#title")).to_have_text("Audio stopped arriving" if late else "Listening live")

    assert (await read(phone, "joined"))["audio"] == "ima1"
    await reply()
    await expect(page.locator("#listen")).to_have_attribute("aria-pressed", "false")
    await page.select_option("#delay", "10")
    await page.click("#arm")
    await expect(page.locator("#alarm-state")).to_have_text("On")
    await phone.send(bytes(348))
    assert await page.evaluate("window.played.length") == 0
    # Hold a standby probe in flight across the click. It cannot grant
    # audio. Answer it, then require a fresh request with listening enabled.
    pending = await read(phone, "probe")
    await page.click("#listen")
    await expect(page.locator("#listen")).to_have_attribute("aria-pressed", "true")
    debug = page.locator("#audio-debug")
    await expect(debug).to_be_hidden()
    await expect(page.locator("#retries")).to_be_hidden()
    await page.click("#connection summary")
    await expect(page.locator("#retries")).to_be_visible()
    await page.locator("#volume").fill("38")
    await expect(page.locator("#volume-value")).to_have_text("38%")
    await reply(pending=pending)
    await reply(True, late=True)
    assert await page.evaluate("window.played.length") == 0
    await reply(True)
    await wait_for_audio(page, "played", 4)
    assert await page.evaluate("window.played") == [[16000, 640, -2048, -1669]] * 4
    # Eight late frames and four duplicates were delivered but discarded.
    await expect(debug).to_contain_text("In 16 (avg")
    await expect(debug).to_contain_text("dropped 12 (8 late, 0 full)")
    await expect(debug).to_contain_text("playback gaps")
    await expect(debug).to_contain_text(">1000ms=")
    await page.click("#connection summary")
    await expect(debug).to_be_hidden()
    await page.evaluate("location.hash = 'debug'")
    await expect(debug).to_be_visible()
    await page.evaluate("location.hash = ''")
    await expect(debug).to_be_hidden()
    await expect(page.locator("#detail")).to_have_text("Audio stopped arriving", timeout=3500)
    await expect(page.locator("#title")).to_have_text("Check audio")
    await reply(True, "muted")
    await expect(page.locator("#detail")).to_contain_text("silenced")
    await expect(page.locator("#alarm-hint")).to_contain_text("Microphone unavailable")
    for _ in range(5):
        await reply(True, "muted")
    await expect(page.locator("#silence")).to_be_visible(timeout=3000)
    await expect(page.locator("#status")).to_have_text("Connected")
    await reply(True)
    await expect(page.locator("#silence")).to_be_hidden()
    await expect(page.locator("#alarm-hint")).to_contain_text("Recovered")
    await wait_for_audio(page, "played", 8)
    await expect(page.locator("#title")).to_have_text("Listening live")
    previous = phone
    phone, session = await start("", run, 1, audio=True)
    permit = ""
    await read(phone, "joined")
    await reply()
    await reply(True)
    await wait_for_audio(page, "played", 12)
    # Stop while the previous Listen renewal is outstanding. Even valid
    # packets from that request must not reach the speaker after the click.
    pending = await read(phone, "probe", timeout=5)
    await page.click("#listen")
    await expect(page.locator("#listen")).to_have_attribute("aria-pressed", "false")
    await reply(True, pending=pending, stopped=True)
    await reply()
    await previous.close()
    await phone.send(bytes(348))
    await expect(page.locator("#listen")).to_have_attribute("aria-pressed", "false")
    await expect(page.locator("#title")).to_have_text("Room sound is off")
    assert await page.evaluate("window.played.length") == 12
    await send(phone, "stop", nonce=answered, signature=owner.sign("close", "ended", session, answered))
    await expect(page.locator("#notice")).to_contain_text("Monitor stopped")
    await phone.close()


async def track_tones(page):
    await page.evaluate("""() => {
        window.tones = [];
        const original = OscillatorNode.prototype.start;
        OscillatorNode.prototype.start = function(...args) {
            window.toneContext = this.context;
            window.tones.push(this.frequency.value);
            return original.apply(this, args);
        };
    }""")


async def simulate_desktop(page):
    # Headless Chromium has no desktop notification service. Capture requests
    # at the platform boundary and suspend the repeating timer while hidden.
    await page.evaluate("""() => {
        window.messages = [];
        window.Notification = class {
            static permission = 'default';
            static async requestPermission() {
                this.permission = window.permissionChoice;
                return this.permission;
            }
            constructor(title, options) {
                this.tag = options.tag;
                this.closed = false;
                window.messages.push(this);
            }
            close() { this.closed = true; }
        };
        window.hiddenTest = hidden => {
            Object.defineProperty(document, 'hidden', { configurable: true, value: hidden });
            document.dispatchEvent(new Event('visibilitychange'));
            if (!hidden) window.dispatchEvent(new Event('focus'));
        };
        const interval = window.setInterval;
        window.setInterval = (callback, ms, ...args) =>
            interval(() => { if (!document.hidden) callback(...args); }, ms);
    }""")


async def enable_desktop(page):
    switch = page.locator("#desktop-alerts")
    await expect(switch).to_have_attribute("aria-checked", "false")
    await page.evaluate("window.permissionChoice = 'denied'")
    await switch.click()
    await expect(page.locator("#desktop-note")).to_contain_text("blocked")
    await expect(switch).to_have_attribute("aria-checked", "false")
    await page.evaluate("window.permissionChoice = 'granted'")
    await switch.click()
    await expect(switch).to_have_attribute("aria-checked", "true")
    await expect(page.locator("#chrome-tip")).to_be_visible()
    await page.click("#dismiss-help")
    await switch.click()
    await switch.click()
    await expect(page.locator("#chrome-tip")).to_be_hidden()
    await page.click("#dismiss-help")
    assert await page.evaluate("messages.every(item => item.closed && item.tag === 'monitor-test') && messages.length === 2")
    await page.evaluate("messages.length = 0")


async def mode_layout(page):
    return await page.evaluate("""() => ['main', '.picture', '.modes', '#loss'].map(selector => {
        const {x, y, width, height} = document.querySelector(selector).getBoundingClientRect();
        return [x + scrollX, y + scrollY, width, height];
    })""")


async def noise_check(page, start, owner, key):
    """Signed controls work with the listener idle and never request audio."""
    phone, session = await start("", nonce(), audio=True, sound=True, noise=True)
    await page.click("#connect")
    assert (await read(phone, "joined"))["noise"] == "white1"
    permit = ""
    status = "off,0,20,30,0"

    async def exchange(command="", result=None):
        nonlocal status, permit
        for _ in range(3):
            msg = await read(phone, "probe", timeout=5)
            n, change = msg["nonce"], msg["noise"]
            assert msg["permit"] == permit and msg["listen"] == "" and msg["sound"] == "idle,0"
            verify(key, msg["signature"], "probe", session, n, permit, "", "idle,0", change)
            assert change in ("", command)
            if change == command and result:
                status = result
            permit = nonce()
            report = "-35,400,10,0,0,0,-96"
            await send(phone, "reply", nonce=n, permit=permit, mic="ok", source="", sound=report,
                       noise=status, signature=owner.sign("reply", session, n, "", "ok", permit, "",
                                                         "idle,0", report, change, status))
            if change == command:
                return n
        raise AssertionError("Missing white noise command")

    await exchange()
    await page.click("#white-noise summary")
    await expect(page.locator("#noise-state")).to_have_text("Off")
    await page.locator("#noise-volume").fill("25")
    await page.select_option("#noise-timer", "15")
    await exchange()
    await expect(page.locator("#noise-volume")).to_have_value("25")
    await page.click("#noise-start")
    await exchange("0,25,15", "on,1,25,15,15")
    await expect(page.locator("#noise-state")).to_contain_text("15 min left")
    await page.select_option("#noise-timer", "0")
    await page.click("#noise-start")
    await exchange("1,25,0", "on,2,25,0,0")
    await expect(page.locator("#noise-state")).to_contain_text("No timer")
    await page.click("#noise-stop")
    last = await exchange("2,0,0", "off,3,25,0,0")
    await expect(page.locator("#noise-state")).to_have_text("Off")
    await send(phone, "stop", nonce=last, signature=owner.sign("close", "ended", session, last))
    await expect(page.locator("#notice")).to_contain_text("Monitor stopped")
    await phone.close()


async def detection_check(page, start, owner, key):
    """Drive the subscriber with a synthetic monitor and real protocol messages."""
    await track_tones(page)
    await simulate_desktop(page)
    await page.evaluate("window.played = []")
    run = nonce()
    phone, session = await start("", run, audio=True, sound=True)
    await page.click("#connect")
    assert (await read(phone, "joined"))["sound"] == "gate1"
    permit = ""
    options = "-35,400,10"
    last = ""
    index = 0

    async def exchange(expected):
        nonlocal permit, options, last, index
        # A regular renewal can already be in flight when the button is tapped.
        for _ in range(3):
            msg = await read(phone, "probe", timeout=5)
            n, listen, choice = msg["nonce"], msg["listen"], msg["sound"]
            assert msg["permit"] == permit
            verify(key, msg["signature"], "probe", session, n, permit, listen, choice)
            mode, meter, *settings = choice.split(",")
            assert bool(listen) == (mode in ("live", "auto"))
            if settings:
                options = ",".join(settings)
            level = "-44" if meter == "1" else "-96"
            report = f"{options},0,0,0,{level}"
            sender = Phone() if listen else None
            source = sender.key if sender else ""
            permit = nonce()
            last, index = n, 0
            await send(phone, "reply", nonce=n, permit=permit, mic="ok", source=source, sound=report,
                       signature=owner.sign("reply", session, n, listen, "ok", permit, source, choice, report))
            if choice == expected:
                return sender, listen
        raise AssertionError("Expected sound mode was not requested")

    async def event(value):
        nonlocal index
        index += 1
        report = f"{options},{value}"
        await send(phone, "sound", nonce=last, index=str(index), sound=report,
                   signature=owner.sign("sound", session, last, str(index), report))

    await exchange("idle,0")
    await expect(page.locator("#white-noise")).to_be_hidden()
    await expect(page.locator("#automatic")).to_be_visible()
    await enable_desktop(page)
    await page.click("#tuning summary")
    await exchange("idle,1")
    await expect(page.locator("#room-peak")).to_contain_text("-44 dBFS")
    await event("0,0,0,-28")
    await expect(page.locator("#room-peak")).to_contain_text("-28 dBFS")
    await page.locator("#threshold").fill("-42")
    await page.select_option("#duration", "800")
    await page.select_option("#quiet", "5")
    await page.click("#apply-sound")
    await expect(page.locator("#confirmation")).to_contain_text("Waiting")
    await expect(page.locator("#applied")).to_contain_text("-35")
    await exchange("idle,1,-42,800,5")
    await expect(page.locator("#confirmation")).to_contain_text("Applied")
    await expect(page.locator("#applied")).to_contain_text("-42 dBFS · 0.8 s · 5 s")
    await page.click("#tuning summary")
    await exchange("idle,0")
    idle_layout = await mode_layout(page)
    await page.click("#notify")
    await expect(page.locator("#notify")).to_have_attribute("aria-pressed", "true")
    await expect(page.locator("#volume")).to_be_hidden()
    await exchange("notify,0")
    assert await mode_layout(page) == idle_layout
    await page.evaluate("hiddenTest(true)")
    # Two full renewals without the repeating page timer. The phone must
    # still be detecting sound, without sending any room audio.
    await exchange("notify,0")
    await exchange("notify,0")
    await event("1,1,0,-96")
    await expect(page.locator("#title")).to_contain_text("Sound detected")
    await event("1,1,0,-96")
    await event("1,0,0,-96")
    await expect(page.locator("#title")).to_contain_text("Alerts only")
    assert await page.evaluate("window.tones") == [880]
    assert await page.evaluate("messages.map(item => item.tag)") == ["monitor-sound"]
    await event("2,1,0,-96")
    await expect(page.locator("#mode-note")).to_contain_text("Alerts this session · 2")
    assert await page.evaluate("window.tones") == [880, 880]
    assert await page.evaluate("window.played.length") == 0
    assert await page.evaluate("messages.map(item => item.tag)") == ["monitor-sound"] * 2
    await page.evaluate("hiddenTest(false)")
    assert await page.evaluate("messages.every(item => item.closed)")
    # Change networks with the level meter open. Rejoin with alerts, but
    # drop the meter subscription and do not replay the same event.
    await page.click("#tuning summary")
    await exchange("notify,1")
    await phone.close()
    await expect(page.locator("#status")).to_have_text("Reconnecting")
    assert not await page.locator("#tuning").evaluate("panel => panel.open")
    phone, session = await start("", run, 1, audio=True, sound=True)
    assert (await read(phone, "joined", timeout=10))["sound"] == "gate1"
    permit = ""
    await exchange("idle,0")
    await exchange("notify,0")
    await page.evaluate("hiddenTest(true)")
    await event("2,1,0,-96")
    await expect(page.locator("#mode-note")).to_contain_text("Alerts this session · 2")
    assert await page.evaluate("window.tones") == [880, 880]
    assert await page.evaluate("messages.length") == 2
    await page.evaluate("hiddenTest(false)")
    await page.click("#automatic")
    await expect(page.locator("#automatic")).to_have_attribute("aria-pressed", "true")
    await expect(page.locator("#notify")).to_have_attribute("aria-pressed", "false")
    await expect(page.locator("#volume")).to_be_visible()
    await exchange("auto,0")
    await expect(page.locator("#title")).to_have_text("Waiting for sound")
    assert await mode_layout(page) == idle_layout
    await page.click("#arm")
    await expect(page.locator("#alarm-state")).to_have_text("On")
    # Keep quiet longer than the 1.5 s playback warning while renewing the lease.
    sender, listen = await exchange("auto,0")
    await expect(page.locator("#title")).to_have_text("Waiting for sound")
    await expect(page.locator("#alarm-state")).to_have_text("On")
    assert await page.evaluate("window.played.length") == 0
    await page.evaluate("hiddenTest(true)")
    await event("3,1,1,-96")
    peer = serialization.load_der_public_key(decode(listen))
    secret = sender.private.exchange(ec.ECDH(), peer)
    info = "|".join(("BM1", "ima1", session, listen, sender.key)).encode()
    aes = AESGCM(HKDF(hashes.SHA256(), 32, decode(last), info).derive(secret))
    header = struct.pack(">II", 1, 0)
    block = struct.pack("<hBB", 1024, 0, 0) + bytes(320)
    frame = header + aes.encrypt(bytes(8) + header[:4], block, header)
    await phone.send(frame)
    await wait_for_audio(page, "played", 1, timeout=3)
    assert await page.evaluate("window.played.length") == 1
    assert await page.evaluate("messages.map(item => item.tag)") == ["monitor-sound"] * 3
    await page.evaluate("hiddenTest(false)")
    await expect(page.locator("#title")).to_contain_text("Playing audio")
    await event("3,0,0,-96")
    await expect(page.locator("#title")).to_have_text("Waiting for sound")
    await page.click("#automatic")
    await exchange("idle,0")
    await expect(page.locator("#title")).to_have_text("Room sound is off")
    await send(phone, "stop", nonce=last, signature=owner.sign("close", "ended", session, last))
    await expect(page.locator("#notice")).to_contain_text("Monitor stopped")
    await phone.close()


async def video_check(page, start, open_socket, owner, key):
    # A real, synthetic JPEG large enough to exercise multi-chunk delivery.
    jpeg = base64.b64decode(await page.evaluate("""() => {
        const c = document.createElement('canvas');
        c.width = 320; c.height = 240;
        const ctx = c.getContext('2d');
        ctx.fillStyle = 'red'; ctx.fillRect(0, 0, c.width, c.height);
        ctx.fillStyle = 'blue';
        for (let i = 0; i < 40; i++) ctx.fillRect(8*i, 0, 4, 104);
        return c.toDataURL('image/jpeg', .91).split(',')[1];
    }"""))
    assert 2000 < len(jpeg) < 47984
    run = nonce()
    phone, session = await start("", run, audio=True, sound=True, video=True)
    # Keep a second subscriber attached. It must not receive the first's
    # video, grants, or sound even though both negotiated the same formats.
    await send(phone, "invite")
    ticket = (await read(phone, "invite"))["ticket"]
    other, guest = Phone(), await open_socket()
    challenge = await read(guest, "challenge")
    await send(guest, "auth", **other.auth("subscriber", challenge["nonce"], ticket),
               audio="ima1", sound="gate1", video="jpg1")
    await read(guest, "waiting")
    assert (await read(phone, "candidate"))["slot"] == "1"
    await send(phone, "approve", key=other.key)
    assert (await read(phone, "joined"))["slot"] == "1"
    assert (await read(guest, "joined"))["video"] == "jpg1"
    await page.click("#connect")
    joined = await read(phone, "joined")
    assert joined["key"] == key and joined["slot"] == "0" and joined["video"] == "jpg1"
    assert joined["power"] == "battery1"
    supply = "71,1"
    permit = ""
    report = "-35,400,10,0,0,0,-96"

    def cipher(sender, receiver, n, format_name):
        peer = serialization.load_der_public_key(decode(receiver))
        secret = sender.private.exchange(ec.ECDH(), peer)
        info = "|".join(("BM1", format_name, session, receiver, sender.key)).encode()
        return AESGCM(HKDF(hashes.SHA256(), 32, decode(n), info).derive(secret))

    async def exchange(camera="idle", listening=False, retry=True):
        nonlocal permit
        probe = await read(phone, "probe", timeout=5)
        n, listen, choice, watch = (probe[k] for k in ("nonce", "listen", "sound", "watch"))
        assert probe["slot"] == "0" and probe["permit"] == permit
        # A periodic probe may already be in flight when the user clicks.
        matches = bool(watch) == (camera != "idle") and bool(listen) == listening
        assert matches or retry and permit
        assert choice == ("live,0" if listen else "idle,0")
        state = camera if matches else ("ok" if watch else "idle")
        verify(key, probe["signature"], "probe", session, n, permit, listen, choice, watch)
        audio, video = Phone(), Phone()
        source = audio.key if listen else ""
        image = video.key if state in ("ok", "starting") else ""
        if listen and watch:
            assert listen != watch
        permit = nonce()
        await send(phone, "reply", slot="0", nonce=n, permit=permit, mic="ok", source=source,
                   sound=report, camera=state, image=image, power=supply,
                   signature=owner.sign("reply", session, n, listen, "ok", permit, source,
                                        choice, report, watch, state, image, supply))
        if not matches:
            return await exchange(camera, listening, retry=False)
        if listen:
            header = struct.pack(">II", 1, 0)
            samples = struct.pack("<hBB", 1024, 0, 0) + bytes(320)
            aes = cipher(audio, listen, n, "ima1")
            await phone.send(b"\x00" + header + aes.encrypt(bytes(8) + header[:4], samples, header))
        return n, cipher(video, watch, n, "jpg1") if image else None

    async def frame(aes, count=1, payload=jpeg):
        header = struct.pack(">II", count, 0)
        encrypted = aes.encrypt(bytes(8) + header[:4], payload, header)
        total = (len(encrypted) + 1999) // 2000
        for i in range(total):
            prefix = bytes([0, 0x56, i, total])
            await phone.send(prefix + header + encrypted[2000*i:2000*(i+1)])

    async def red():
        return await page.locator("#camera-view").evaluate(
            "c => c.getContext('2d').getImageData(160, 120, 1, 1).data[0]")

    status = page.locator("#camera-status")

    async def controls():
        await expect(status).to_have_text("Live video")
        assert await red() > 225
        await page.click("#zoom-in")
        await expect(page.locator("#zoom-level")).to_have_text("1.5×")
        await page.locator("#camera-view").press("ArrowLeft")
        if await page.locator("#fullscreen").is_visible():
            await page.click("#fullscreen")
            await expect(page.locator("#fullscreen")).to_have_attribute("aria-pressed", "true")
            await page.click("#fullscreen")
            await expect(page.locator("#fullscreen")).to_have_attribute("aria-pressed", "false")
        if await page.locator("#pip").is_visible():
            await page.click("#pip")
            await expect(page.locator("#pip")).to_have_attribute("aria-pressed", "true")

    await exchange()
    await expect(page.locator("#monitor-power")).to_have_text("71% · Plugged in")
    await expect(page.locator("#versions")).to_be_hidden()
    await check_layout(page)
    await expect(page.locator(".modes button")).to_have_text(["Listen live", "Auto listen", "Alert only"])
    await expect(page.locator("#title")).to_have_text("Room sound is off")
    await expect(page.locator("#desktop-alerts")).to_have_attribute("aria-checked", "true")
    await page.click("#desktop-alerts")
    await expect(page.locator("#mode-note")).to_contain_text("Last used · Auto listen")
    await expect(page.locator('.modes [aria-pressed="true"]')).to_have_count(0)
    await expect(page.locator("#automatic")).to_have_attribute("aria-pressed", "false")
    await expect(page.locator("#volume")).to_have_value("38")
    await expect(page.locator("#alarm-state")).to_have_text("Off")
    await expect(page.locator("#viewer")).to_be_hidden()
    await page.click("#watch")
    await expect(page.locator("#watch")).to_be_hidden()
    await expect(page.locator("#stop-video")).to_be_visible()
    _, video = await exchange("starting")
    await frame(video)
    checking = asyncio.create_task(controls())
    while not checking.done():
        _, video = await exchange("ok")
        if not checking.done():
            await frame(video)
    await checking
    # Keep renewing with a healthy camera but withhold frames. Never leave a
    # frozen picture on screen or misreport a healthy control link as lost.
    await expect(status).to_have_text("No fresh video")
    assert await red() < 30
    assert await page.evaluate("!document.pictureInPictureElement && !document.querySelector('#floating-view').srcObject")
    await expect(page.locator("#status")).to_have_text("Connected")
    # 11 bytes of header, 321 bytes of plaintext, 16 bytes of tag. This is
    # exactly one audio packet's length; the first byte must disambiguate.
    _, video = await exchange("ok")
    await frame(video, payload=bytes(321))
    await expect(status).to_have_text("Cannot display video")
    await frame(video, 2)
    await expect(status).to_have_text("Live video")
    await page.click("#arm")
    await expect(page.locator("#alarm-state")).to_have_text("On")
    await page.click("#alarm-choices summary")
    await expect(page.locator("#power-alert")).to_be_disabled()
    await page.evaluate("window.played.length = window.tones.length = 0")
    supply = "69,0"
    await page.click("#listen")
    _, video = await exchange("ok", listening=True)
    await frame(video)
    await wait_for_audio(page, "played", 1)
    await expect(status).to_have_text("Live video")
    await expect(page.locator("#monitor-power")).to_have_text("69% · Unplugged")
    await expect(page.locator("#power-alert")).to_be_visible()
    await page.click("#alarm-choices summary")
    assert await page.evaluate("window.tones") == [740, 988]
    await exchange("error", listening=True)
    await expect(status).to_have_text("Camera unavailable")
    assert await page.evaluate("window.tones") == [740, 988]
    supply = "20,0"
    assert await red() < 30
    await expect(page.locator("#alarm-state")).to_contain_text("On")
    await page.click("#stop-video")
    await exchange(listening=True)
    await expect(page.locator("#monitor-power")).to_have_text("20% · Low battery")
    assert await page.evaluate("window.tones") == [740, 988, 740, 988]
    await expect(page.locator("#viewer")).to_be_hidden()
    await page.click("#watch")
    _, video = await exchange("ok", listening=True)
    await frame(video)
    await expect(status).to_have_text("Live video")
    await send(phone, "revoke", slot="1")
    await read(phone, "revoked")
    await read(guest, "revoked")  # No unexpected media queued for this viewer.
    await guest.close()
    # A transport handoff erases the picture immediately. Resume both modes
    # only after the same monitor has proved continuity and issued a permit.
    await phone.close()
    await expect(page.locator("#status")).to_have_text("Reconnecting")
    assert await red() < 30
    phone, session = await start("", run, 1, audio=True, sound=True, video=True)
    assert (await read(phone, "joined", timeout=10))["key"] == key
    permit = ""
    await exchange()
    _, video = await exchange("ok", listening=True)
    await frame(video)
    await expect(status).to_have_text("Live video")
    await page.evaluate("""() => {
        Object.defineProperty(document, 'hidden', { value: true, configurable: true });
        document.dispatchEvent(new Event('visibilitychange'));
        delete document.hidden;
        document.dispatchEvent(new Event('visibilitychange'));
    }""")
    last, _ = await exchange(listening=True)
    await expect(page.locator("#viewer")).to_be_hidden()
    assert await red() < 30
    await send(phone, "stop", nonce=last, signature=owner.sign("close", "ended", session, last))
    await expect(page.locator("#notice")).to_contain_text("Monitor stopped")
    await expect(page.locator("#power")).to_be_hidden()
    await expect(page.locator("#connection")).to_be_hidden()
    await page.click("#session-report summary")
    await expect(page.locator("#session-totals")).to_contain_text("Charger removals · 1")
    await phone.close()


async def check_layout(page):
    original = page.viewport_size
    for width, height in [(320, 680), (390, 844), (768, 1024), (1366, 768)]:
        await page.set_viewport_size({"width": width, "height": height})
        assert await page.evaluate("document.documentElement.scrollWidth <= innerWidth")
        await expect(page.locator("#scene")).to_be_in_viewport()
        if await page.locator("#audio").is_visible():
            await expect(page.locator("#arm")).to_be_in_viewport(ratio=1)
            await expect(page.locator("#watch")).to_be_in_viewport(ratio=1)
    await page.set_viewport_size(original)


async def full_monitor_pairing(tmp, page, owner, open_socket):
    """Keep both streams occupied while pairing and reloading a browser."""
    db = Registry(tmp / "devices.sqlite3")
    for i, key in enumerate(db.subscribers()):
        if key:
            db.trust(None, i)
    first, second = Phone(), Phone()
    db.trust(first.key, 0)
    db.trust(second.key, 1)
    monitor = await open_socket()
    auth = owner.auth("monitor", (await read(monitor, "challenge"))["nonce"])
    await send(monitor, "auth", **auth, multi="2", roster="1")
    session = (await read(monitor, "ready"))["session"]
    peers = []
    for phone in (first, second):
        guest = await open_socket()
        await send(guest, "auth", **phone.auth("subscriber", (await read(guest, "challenge"))["nonce"]))
        await read(monitor, "joined")
        await read(guest, "joined")
        peers.append(guest)
    await send(monitor, "invite")
    ticket = (await read(monitor, "invite"))["ticket"]
    await page.click("#manual")
    await page.fill("#invitation", f"BM1|subscriber|127.0.0.1|{ticket}|{owner.key}")
    await page.click("#request")
    candidate = await read(monitor, "candidate")
    assert candidate["slot"] == "2" and candidate["saveOnly"] == "1"
    key = candidate["key"]
    await send(monitor, "approve", key=key, full="1", signature=owner.sign("paired", key, ticket))
    await read(monitor, "saved")
    await expect(page.locator("#notice")).to_contain_text("Paired. Two listeners")
    await page.reload()
    await page.click("#connect")
    await expect(page.locator("#notice")).to_contain_text("Two listeners are connected")
    await peers[0].close()
    await read(monitor, "left")
    await page.click("#connect")
    assert (await read(monitor, "joined"))["key"] == key
    probe = await read(monitor, "probe")
    n = probe["nonce"]
    verify(key, probe["signature"], "probe", session, n)
    await send(monitor, "reply", slot="0", nonce=n, signature=owner.sign("reply", session, n))
    await expect(page.locator("#status")).to_have_text("Connected")
    await send(monitor, "stop")
    await read(peers[1], "ended")
    await monitor.close()


async def exercise(tmp, browser, restart_relay):
    owner = Phone()
    ticket = Registry(tmp / "devices.sqlite3").issue()
    context = ssl.create_default_context(cafile=str(tmp / "fullchain.pem"))

    async def open_socket(**kwargs):
        return await connect(URL, ssl=context, proxy=None,
                             additional_headers={"X-Standby-Origin": "https://other.invalid"}, **kwargs)

    async def start(ticket, run=None, sequence=0, audio=False, sound=False, video=False, noise=False):
        phone = await open_socket()
        challenge = await read(phone, "challenge")
        auth = (owner.monitor_auth(challenge, run, sequence, ticket) if run
                else owner.auth("monitor", challenge["nonce"], ticket))
        if audio:
            auth["audio"] = "ima1"
        if sound:
            auth["sound"] = "gate1"
        if noise:
            auth["noise"] = "white1"
        if video:
            auth.update(video="jpg1", multi="2", power="battery1", release="0.9", protocol="1")
        await send(phone, "auth", **auth)
        return phone, (await read(phone, "ready"))["session"]

    page = await browser.new_page(ignore_https_errors=True)
    errors = []
    page.on("pageerror", lambda error: errors.append(type(error).__name__))
    response = await page.goto(SITE)
    assert response.status == 200 and "frame-ancestors 'none'" in response.headers["content-security-policy"]
    await expect(page.locator("#manual")).to_be_visible()
    await check_layout(page)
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
    await expect(page.locator("#notice")).to_contain_text("Monitor stopped")
    await phone.close()
    await page.click("#manage summary")
    await page.fill("#monitor-name", "  Bedroom  ")
    await page.click("#save-name")
    await expect(page.locator("#label")).to_have_text("Bedroom")
    await page.reload()
    await expect(page.locator("#label")).to_have_text("Bedroom")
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
    await expect(page.locator("#elapsed")).to_be_visible()
    await expect(page.locator("#alarm-state")).to_have_text("Off")
    await expect(page.locator("#arm")).to_be_hidden()
    n = fresh["nonce"]
    assert n != slow
    verify(key, fresh["signature"], "probe", session, n)
    await send(phone, "reply", nonce=n, signature=owner.sign("reply", session, n))
    await expect(page.locator("#status")).to_have_text("Connected")
    await expect(page.locator("#retries")).to_have_text("0")
    await expect(page.locator("#versions")).to_contain_text("Monitor version differs")
    await expect(page.locator("#gap")).to_be_hidden()
    await page.click("#connection summary")
    await expect(page.locator("#gap")).to_be_visible()
    await track_tones(page)
    await expect(page.locator("#alarm-state")).to_have_text("Off")
    assert await page.locator("#delay").input_value() == "15"
    await page.select_option("#delay", "10")
    await page.click("#arm")
    await expect(page.locator("#alarm-state")).to_have_text("On")
    assert await page.evaluate("window.tones") == [740, 988]
    # The alarm can be blocked even while the phone is connected. Restore
    # its actual output context without losing the armed delay or session.
    await page.evaluate("window.toneContext.suspend()")
    await expect(page.locator("#alarm-state")).to_have_text("Blocked")
    await page.click("#resume-alarm")
    await expect(page.locator("#alarm-state")).to_have_text("On")
    await expect(page.locator("#resume-alarm")).to_be_hidden()
    assert await page.evaluate("window.toneContext.state") == "running"
    # Keep the phone's socket open while one check goes unanswered.
    missed = (await read(phone, "probe"))["nonce"]
    await expect(page.locator("#status")).to_have_text("Delayed", timeout=7000)
    await expect(page.locator("#silence")).to_be_hidden()
    await expect(page.locator("#silence")).to_be_visible(timeout=8000)
    await expect(page.locator("#alarm-state")).to_have_text("Ringing")
    await expect(page.locator("#arm")).to_have_text("Turn off alarm")
    await expect(page.locator("#status")).to_have_text("Reconnecting", timeout=10000)
    await read(phone, "left")
    # No click or new invitation. Neither a relay connection nor a late
    # answer to the old check may clear the warning.
    assert (await read(phone, "joined"))["key"] == key
    await send(phone, "reply", nonce=missed, signature=owner.sign("reply", session, missed))
    await expect(page.locator("#status")).to_have_text("Reconnecting")
    await wait_for_audio(page, "tones", 6)
    await page.click("#silence")
    await expect(page.locator("#alarm-state")).to_have_text("Silenced")
    await expect(page.locator("#alarm-hint")).to_contain_text("Silenced until")
    await expect(page.locator("#arm")).to_be_focused()
    await answer(page, phone, owner, session, key)
    await expect(page.locator("#retries")).to_have_text("1")
    await expect(page.locator("#alarm-hint")).to_contain_text("Recovered")
    await page.click("#arm")
    await expect(page.locator("#alarm-state")).to_have_text("Off")
    assert float((await page.locator("#gap").inner_text()).split()[0]) >= 12
    await expect(page.locator("#session-totals")).to_contain_text("Loss alarms attempted · 1")
    await expect(page.locator("#session-totals")).to_contain_text("Overdue without an alarm attempt · 0")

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

    # Restart the actual relay with the paired browser still connected.
    # Let the browser arrive first, then bring back the same monitor run.
    await page.click("#arm")
    await expect(page.locator("#alarm-state")).to_have_text("On")
    await restart_relay()
    await expect(page.locator("#status")).to_have_text("Reconnecting")
    retries = await page.locator("#retries").inner_text()
    await expect(page.locator("#retries")).not_to_have_text(retries, timeout=8000)
    await asyncio.sleep(.4)
    await expect(page.locator("#status")).to_have_text("Reconnecting")
    await phone.close()
    phone, session = await start("", run, 3)
    assert (await read(phone, "joined", timeout=12))["key"] == key
    await answer(page, phone, owner, session, key)
    await expect(page.locator("#alarm-hint")).to_contain_text("Recovered")
    await page.click("#arm")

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
    await expect(page.locator("#delay")).to_have_value("10")
    await expect(page.locator("#alarm-state")).to_have_text("Off")
    await send(phone, "revoke")
    await read(phone, "revoked")
    await expect(page.locator("#notice")).to_contain_text("revoked")
    await page.reload()
    await expect(page.locator("#label")).to_have_text("Browser setup")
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
    await playback_clock(page)
    await audio_check(page, start, owner, key)
    await noise_check(page, start, owner, key)
    await detection_check(page, start, owner, key)
    await video_check(page, start, open_socket, owner, key)
    phone, session = await start("", nonce())
    await page.click("#connect")
    await prove(page, phone, owner, session, key)
    await page.click("#arm")
    await expect(page.locator("#alarm-state")).to_have_text("On")
    await page.click("#desktop-alerts")
    await page.click("#dismiss-help")
    await page.evaluate("hiddenTest(true)")
    await send(phone, "stop")
    await expect(page.locator("#alarm-hint")).to_contain_text("Monitoring ended unexpectedly")
    await expect(page.locator("#alarm-state")).to_have_text("Ringing", timeout=14000)
    assert await page.evaluate("messages.filter(item => item.tag === 'monitor-alarm').length") == 1
    await page.evaluate("hiddenTest(false)")
    await page.click("#cancel")
    await phone.close()
    page.once("dialog", lambda dialog: asyncio.create_task(dialog.accept()))
    await page.click("#manage summary")
    await page.click("#forget")
    await expect(page.locator("#manual")).to_be_visible()
    await page.reload()
    await expect(page.locator("#manual")).to_be_visible()
    await full_monitor_pairing(tmp, page, owner, open_socket)
    assert not errors


async def main():
    with tempfile.TemporaryDirectory() as folder:
        tmp = Path(folder)
        nginx_config(tmp)
        processes = []

        def launch_relay():
            return subprocess.Popen(
                [sys.executable, "-m", "uvicorn", "standby:create_app", "--factory", "--host",
                 "127.0.0.1", "--port", "18765", "--ws", "websockets-sansio", "--no-access-log",
                 "--log-level", "error", "--ws-max-size", "2048", "--ws-per-message-deflate", "false"],
                cwd=ROOT / "server", env={**os.environ, "STATE_DIRECTORY": folder})

        async def restart_relay():
            processes[0].terminate()
            processes[0].wait(timeout=10)
            processes[0] = launch_relay()
            for _ in range(200):
                assert processes[0].poll() is None
                try:
                    _, writer = await asyncio.open_connection("127.0.0.1", 18765)
                except OSError:
                    await asyncio.sleep(.05)
                    continue
                writer.close()
                await writer.wait_closed()
                return
            raise TimeoutError("Relay did not restart")

        try:
            processes.append(launch_relay())
            processes.append(subprocess.Popen([os.environ.get("NGINX_BIN", "nginx"), "-p", folder,
                                               "-e", "stderr", "-c", str(tmp / "nginx.conf")]))
            async with async_playwright() as pw:
                browser = await pw.chromium.launch(
                    executable_path=os.environ.get("BROWSER_BIN"),
                    args=["--no-proxy-server"])
                assert all(p.poll() is None for p in processes)
                await exercise(tmp, browser, restart_relay)
                await browser.close()
        finally:
            for process in processes:
                process.terminate()
                process.wait(timeout=10)
    print("Browser standby, audio, video, sound detection and alarm tests passed")


if __name__ == "__main__":
    asyncio.run(main())
