"""One local monitor run, two active listeners, independent saved pairings."""
import asyncio
from collections import Counter, deque
from dataclasses import dataclass
import json
import os
from pathlib import Path
import re
import time
from contextlib import suppress

from cryptography.hazmat.primitives.asymmetric.utils import decode_dss_signature, encode_dss_signature
from fastapi import FastAPI, HTTPException, Request, Response, WebSocket, WebSocketDisconnect
from fastapi.responses import FileResponse

from identity import Registry, decode, encode, nonce, public_key, state_path, verify

INVITATION_TTL = 120
AUDIO = "ima1"
SOUND = "gate1"
VIDEO = "jpg1"
POWER = "battery1"
NOISE = "white1"
RELEASE = "0.9"
PROTOCOL = "1"
BUSY = 4008
FRAME_SIZE = 348
LEASE = 5
MIC_STATES = {"ok", "unchecked", "starting", "muted", "stalled", "error"}
CAMERA_STATES = {"idle", "starting", "ok", "error"}


def field(msg, name):
    value = msg[name]
    if not isinstance(value, str) or len(value) > 160:
        raise ValueError
    return value


def detector_settings(values):
    if (len(values) != 3 or not re.fullmatch(r"-(?:[5-9]|[1-5][0-9]|60)", values[0])
            or values[1] not in {"200", "400", "800", "1200", "2000"}
            or values[2] not in {"2", "5", "10", "20", "30", "60"}):
        raise ValueError


def sound_request(value, listen, permit):
    parts = value.split(",")
    if len(parts) == 5:
        detector_settings(parts[2:])
    elif len(parts) != 2:
        raise ValueError
    mode, meter = parts[:2]
    if (mode not in {"idle", "live", "auto", "notify"} or meter not in {"0", "1"}
            or bool(listen) != (mode in {"live", "auto"}) or (not permit and value != "idle,0")):
        raise ValueError


def noise_request(value, permit):
    if not value:
        return
    if not permit or not re.fullmatch(r"(?:0|[1-9][0-9]{0,8}),(?:0,0|(?:[1-9][0-9]?|100),(?:0|15|30|60))", value):
        raise ValueError


def noise_report(value):
    mode, revision, volume, minutes, left = value.split(",")
    if mode not in {"on", "off", "error", "muted"} or volume == "0":
        raise ValueError
    noise_request(f"{revision},{volume},{minutes}", True)
    if not re.fullmatch(r"0|[1-9][0-9]?", left):
        raise ValueError
    if mode == "on" and minutes != "0":
        if not 1 <= int(left) <= int(minutes):
            raise ValueError
    elif left != "0":
        raise ValueError


def accepts_audio(request, report):
    parts = report.split(",")
    if len(parts) != 7:
        raise ValueError
    detector_settings(parts[:3])
    mode, meter = request.split(",")[:2]
    event, active, playing, level = parts[3:]
    if (not re.fullmatch(r"0|[1-9][0-9]{0,8}", event) or active not in {"0", "1"}
            or playing not in {"0", "1"} or (event == "0" and "1" in (active, playing))
            or (mode != "auto" and playing == "1") or (mode not in {"auto", "notify"} and event != "0")
            or not re.fullmatch(r"0|-(?:[1-9]|[1-8][0-9]|9[0-6])", level)
            or (meter == "0" and level != "-96")):
        raise ValueError
    return mode == "live" or playing == "1"


def allowed_origin(ws):
    # nginx overwrites this header with the dedicated site's fixed HTTPS origin.
    origins = ws.headers.getlist("origin")
    if not origins:  # Native Android client
        return True
    expected = ws.headers.getlist("x-standby-origin")
    return len(expected) == 1 and expected[0].startswith("https://") and origins == expected


async def receive(ws, *, media=False):
    packet = await ws.receive()
    if packet["type"] == "websocket.disconnect":
        raise WebSocketDisconnect
    if media and packet.get("bytes") is not None:
        if not 1 <= len(packet["bytes"]) <= 2048:
            raise ValueError
        return packet["bytes"]
    text = packet.get("text")
    if not text or len(text) > 2048:
        raise ValueError
    msg = json.loads(text)
    if not isinstance(msg, dict):
        raise ValueError
    # Web Crypto uses fixed-width r || s. Keep the existing DER wire format
    # for Android and the same signed messages for both subscribers.
    if "origin" in ws.headers and "signature" in msg:
        raw = decode(field(msg, "signature"))
        if len(raw) != 64:
            raise ValueError
        msg["signature"] = encode(encode_dss_signature(
            int.from_bytes(raw[:32], "big"), int.from_bytes(raw[32:], "big")))
    return msg


def outbound(ws, kind, **data):
    if "origin" in ws.headers and "signature" in data:
        r, s = decode_dss_signature(decode(data["signature"]))
        data["signature"] = encode(r.to_bytes(32, "big") + s.to_bytes(32, "big"))
    return dict(type=kind, **data)


async def send(ws, kind, **data):
    if ws is not None:
        with suppress(WebSocketDisconnect, OSError, RuntimeError, asyncio.TimeoutError):
            await asyncio.wait_for(ws.send_json(outbound(ws, kind, **data)), 3)


async def close(ws, code=1008):
    if ws is not None:
        with suppress(WebSocketDisconnect, OSError, RuntimeError, asyncio.TimeoutError):
            await asyncio.wait_for(ws.close(code), 3)


@dataclass(frozen=True)
class MonitorRun:
    """The monitor attests which local Start owns this fresh connection."""
    identifier: str
    sequence: int
    signature: str

    @classmethod
    def check(cls, auth, key, channel):
        if not {"run", "sequence", "runProof"}.intersection(auth):
            return None  # Older monitors can still connect and pair.
        run = field(auth, "run")
        order = field(auth, "sequence")
        proof = field(auth, "runProof")
        if len(decode(run)) != 32 or not re.fullmatch(r"0|[1-9][0-9]{0,9}", order):
            raise ValueError
        verify(key, proof, "run", run, order, channel)
        return cls(run, int(order), proof)

    def follows(self, previous):
        return (previous is not None and self.identifier == previous.identifier
                and self.sequence > previous.sequence)


class Rates:
    """Keep independent ten-second allowances for each slot and stream."""

    def __init__(self):
        self.start = time.monotonic()
        self.counts = Counter()

    def check(self, kind, slot=None, limit=40):
        now = time.monotonic()
        if now - self.start >= 10:
            self.start = now
            self.counts.clear()
        self.counts[kind, slot] += 1
        if self.counts[kind, slot] > limit:
            raise ValueError


class Viewer:
    """One approved connection, with its own grants and a single bounded writer."""

    def __init__(self, session, slot, ws, key=None):
        self.session = session
        self.slot = slot
        self.ws = ws
        self.key = key or session.trusted[slot]
        owner = session.owner.state
        self.audio = owner.audio and ws.state.audio
        self.sound = self.audio and owner.sound and ws.state.sound
        self.video = self.sound and owner.video and ws.state.video
        self.power = self.sound and getattr(owner, "power", False) and getattr(ws.state, "power", False)
        self.noise = self.sound and getattr(owner, "noise", False) and getattr(ws.state, "noise", False)
        self.noise_command = ""
        self.rates = Rates()
        self.pending_probe = None
        self.request = self.granted = self.answered = ""
        self.progress = 0
        self.permit = self.listen = self.watch = ""
        self.audio_until = self.video_until = 0
        self.sending = False
        self.sequence = self.next_part = 0
        self.controls = deque()
        self.blocks = deque(maxlen=6)
        self.picture = deque()
        self.wake = asyncio.Event()
        self.next_warning = 0
        self.finishing = False
        self.writer = asyncio.create_task(self.write())

    def congestion(self):
        now = time.monotonic()
        if self.session.multi and now >= self.next_warning:
            self.next_warning = now + 2
            self.session.background(self.session.notify("congested", self.slot, viewer=self))

    def control(self, kind, **fields):
        # Do not let a blocked receiver stall the other viewer or the monitor.
        if len(self.controls) >= 16:
            self.abort()
            self.session.background(close(self.ws, 1013))
            return
        self.controls.append(outbound(self.ws, kind, **fields))
        self.wake.set()

    async def write(self):
        try:
            while True:
                await self.wake.wait()
                if self.controls:
                    await asyncio.wait_for(self.ws.send_json(self.controls.popleft()), 2)
                elif self.finishing:
                    return
                elif self.blocks:
                    block = self.blocks.popleft()
                    if self.sending and time.monotonic() < self.audio_until:
                        await asyncio.wait_for(self.ws.send_bytes(block), .25)
                elif self.picture:
                    part = self.picture.popleft()
                    if time.monotonic() < self.video_until:
                        try:
                            await asyncio.wait_for(self.ws.send_bytes(part), .08)
                        except asyncio.TimeoutError:
                            self.picture.clear()
                            self.next_part = 0
                            self.congestion()
                else:
                    self.wake.clear()
        except (WebSocketDisconnect, OSError, RuntimeError, asyncio.TimeoutError):
            await close(self.ws, 1013)

    def stop_media(self):
        self.audio_until = self.video_until = 0
        self.blocks.clear()
        self.picture.clear()

    def abort(self):
        self.stop_media()
        self.finishing = True
        self.controls.clear()
        self.wake.set()
        self.writer.cancel()

    async def finish(self, kind=None, confirmation=None):
        if kind and not self.writer.done():
            # Flush signed replies before their terminal confirmation, never stale media.
            self.finishing = True
            self.control(kind, **(confirmation or {}))
            with suppress(asyncio.TimeoutError, asyncio.CancelledError):
                await asyncio.wait_for(self.writer, .5)
        self.abort()
        await close(self.ws, 1008 if kind else 1001)

    def frame(self, block):
        if self.audio and self.sending and time.monotonic() < self.audio_until:
            self.blocks.append(block)
            self.wake.set()

    def fragment(self, data):
        if not self.video or time.monotonic() >= self.video_until:
            return
        if not 12 <= len(data) <= 2011:
            raise ValueError
        index, total = data[1:3]
        count = int.from_bytes(data[3:7], "big")
        elapsed = int.from_bytes(data[7:11], "big")
        if (not 0 <= index < total <= 24 or not 1 <= count <= 256 or elapsed >= 5000
                or (index < total - 1 and len(data) != 2011)):
            raise ValueError
        if index == 0:
            if count <= self.sequence:
                return
            # At most one unfinished picture per viewer. A newer frame wins.
            if self.picture:
                self.picture.clear()
                self.congestion()
            self.sequence, self.next_part, self.header = count, 0, data[2:11]
        elif not self.next_part or self.header != data[2:11] or index != self.next_part:
            return
        self.next_part = (index + 1) % total
        self.picture.append(data)
        self.wake.set()

    async def probe(self, msg):
        self.rates.check("probe")
        if field(msg, "type") != "probe":
            raise ValueError
        challenge, signature = field(msg, "nonce"), field(msg, "signature")
        recent = self.session.recent.setdefault(self.key, deque(maxlen=256))
        if challenge in recent or not re.fullmatch(r"[A-Za-z0-9_-]{43}", challenge):
            raise ValueError
        details = {}
        if self.audio:
            permit, listen = field(msg, "permit"), field(msg, "listen")
            if self.pending_probe or permit != self.permit or (listen and not permit):
                raise ValueError
            if listen:
                public_key(listen)
            details = dict(permit=permit, listen=listen)
            extra = ()
            request = watch = ""
            if self.sound:
                request = field(msg, "sound")
                sound_request(request, listen, permit)
                details["sound"] = request
                extra = (request,)
            if self.video:
                watch = field(msg, "watch")
                if watch:
                    if not permit:
                        raise ValueError
                    public_key(watch)
                details["watch"] = watch
                extra += (watch,)
            if self.noise:
                command = field(msg, "noise")
                noise_request(command, permit)
                details["noise"] = command
                extra += (command,)
            verify(self.key, signature, "probe", self.session.id, challenge, permit, listen, *extra)
            self.noise_command = details.get("noise", "")
            if not listen or listen != self.listen or request != self.request:
                self.audio_until = 0
                self.blocks.clear()
            if self.watch != watch or not watch:
                self.video_until = 0
                self.picture.clear()
            self.listen, self.watch, self.request = listen, watch, request
        else:
            verify(self.key, signature, "probe", self.session.id, challenge)
        recent.append(challenge)
        self.pending_probe = challenge
        await self.session.notify("probe", self.slot, viewer=self,
                                  nonce=challenge, signature=signature, **details)

    def sound_event(self, msg):
        if not self.sound or field(msg, "nonce") != self.answered:
            return
        index, report, signature = (field(msg, name) for name in ("index", "sound", "signature"))
        if not self.answered or index != str(self.progress + 1):
            raise ValueError
        verify(self.session.key, signature, "sound", self.session.id, self.answered, index, report)
        self.progress += 1
        self.sending = accepts_audio(self.granted, report) and self.request == self.granted
        if not self.sending:
            self.blocks.clear()
        self.control("sound", nonce=self.answered, index=index, sound=report, signature=signature)

    def reply(self, msg):
        challenge = field(msg, "nonce")
        if challenge != self.pending_probe:
            return
        signature = field(msg, "signature")
        details = {}
        if self.audio:
            state, permit, source = (field(msg, name) for name in ("mic", "permit", "source"))
            if state not in MIC_STATES or len(decode(permit)) != 32:
                raise ValueError
            if source:
                if not self.listen or state not in {"ok", "unchecked"}:
                    raise ValueError
                public_key(source)
            details = dict(mic=state, permit=permit, source=source)
            extra = ()
            if self.sound:
                report = field(msg, "sound")
                extra = (self.request, report)
                details["sound"] = report
            if self.video:
                camera, image = field(msg, "camera"), field(msg, "image")
                if camera not in CAMERA_STATES:
                    raise ValueError
                if image:
                    if not self.watch or camera not in {"ok", "starting"}:
                        raise ValueError
                    public_key(image)
                details.update(camera=camera, image=image)
                extra += (self.watch, camera, image)
            if self.power:
                power = field(msg, "power")
                if power != "unknown" and not re.fullmatch(r"(?:0|[1-9][0-9]?|100),[01]", power):
                    raise ValueError
                details["power"] = power
                extra += (power,)
            if self.noise:
                status = field(msg, "noise")
                noise_report(status)
                details["noise"] = status
                extra += (self.noise_command, status)
            verify(self.session.key, signature, "reply", self.session.id, challenge,
                   self.listen, state, permit, source, *extra)
            self.sending = not self.sound or accepts_audio(self.request, report)
            self.granted = self.request
            self.answered = challenge
            self.progress = 0
            self.permit = permit
            # A new grant changes the receiver's keys. Old ciphertext must not follow it.
            self.blocks.clear()
            self.picture.clear()
            self.sequence = self.next_part = 0
            until = time.monotonic() + LEASE
            self.audio_until = until if source else 0
            self.video_until = until if details.get("image") else 0
        else:
            verify(self.session.key, signature, "reply", self.session.id, challenge)
        self.pending_probe = None
        self.control("reply", nonce=challenge, signature=signature, **details)


class Session:
    def __init__(self, db, owner, key, trusted, channel, run):
        self.db = db
        self.owner = owner
        self.key = key
        self.multi = owner.state.multi
        self.roster = self.multi and getattr(owner.state, "roster", False)
        self.peers = [None] * (2 if self.multi else 1)
        self.trusted = {i: k for i, k in enumerate(trusted[:len(self.peers)]) if k}
        if self.roster:
            self.trusted.update(db.additional())
        self.recent = {}
        self.rates = Rates()
        self.id = channel
        self.run = run
        self.ticket = None
        self.pipe = None
        self.pipe_expiry = None
        self.expires = 0
        self.candidate = None
        self.claim = None
        self.guest = None
        self.inviting = None
        self.writing = asyncio.Lock()
        self.tasks = set()
        self.ended = False

    def background(self, coroutine):
        task = asyncio.create_task(coroutine)
        self.tasks.add(task)
        task.add_done_callback(self.tasks.discard)

    async def notify(self, kind, slot=None, *, viewer=None, **data):
        async with self.writing:
            if self.ended or (viewer and self.peers[slot] is not viewer):
                return
            if self.multi and slot is not None:
                data["slot"] = str(slot)
            await send(self.owner, kind, **data)

    def target(self, msg):
        if not self.multi:
            return 0
        slot = field(msg, "slot")
        if slot not in ("0", "1"):
            raise ValueError
        return int(slot)

    def viewer(self, ws):
        return next((p for p in self.peers if p and p.ws is ws), None)

    def connected(self, key):
        return next((p for p in self.peers if p and p.key == key), None)

    def free_channel(self, number):
        # Older monitors tie the first two saved identities to fixed channels.
        if number < len(self.peers) and self.peers[number] is None:
            return number
        if self.roster and None in self.peers:
            return self.peers.index(None)
        return None

    def forward(self, data):
        if self.multi:
            if len(data) < 2 or data[0] not in (0, 1):
                raise ValueError
            slot, frame = data[0], data[1:]
        else:
            slot, frame = 0, data
        peer = self.peers[slot]
        # Distinguish even a 348-byte final fragment from encrypted audio.
        if frame[0] == 0x56 and (self.multi or self.owner.state.video):
            self.rates.check("video", slot, 1500)
            if peer:
                peer.fragment(frame)
            return
        if len(frame) != FRAME_SIZE:
            raise ValueError
        self.rates.check("audio", slot, 320)
        if peer:
            peer.frame(frame)

    def clear_ticket(self):
        self.ticket = None
        if self.pipe is not None:
            self.pipe_expiry.cancel()
            os.close(self.pipe)
            self.pipe = None
            self.db.path.with_name("invitation").unlink(missing_ok=True)

    def offer_local_copy(self):
        # Linux FIFO in the service's private state directory. One line sits
        # in a kernel pipe until read once, claimed, cancelled or expired.
        origin = self.owner.headers.get("x-standby-origin", "")
        site = re.fullmatch(r"https://([a-z0-9.-]+)(?::[0-9]{1,5})?", origin)
        if not site:
            return
        host = site.group(1)
        path = self.db.path.with_name("invitation")
        os.mkfifo(path, 0o600)
        self.pipe = os.open(path, os.O_RDWR | os.O_NONBLOCK | os.O_NOFOLLOW)
        self.pipe_expiry = asyncio.get_running_loop().call_later(INVITATION_TTL, self.clear_ticket)
        payload = f"BM1|subscriber|{host}|{self.ticket}|{self.key}\n"
        os.write(self.pipe, payload.encode("ascii"))

    def cancel_invite(self):
        guest = self.guest
        self.clear_ticket()
        self.candidate = self.guest = self.inviting = self.claim = None
        if guest:
            self.background(close(guest))

    def closure(self, msg, kind, suffix=""):
        if "signature" + suffix not in msg:
            return {}  # Earlier monitors cannot confirm a deliberate stop.
        challenge = field(msg, "nonce" + suffix)
        signature = field(msg, "signature" + suffix)
        if challenge and len(decode(challenge)) != 32:
            raise ValueError
        verify(self.key, signature, "close", kind, self.id, challenge)
        return dict(nonce=challenge, signature=signature)

    async def control(self, msg):
        kind = field(msg, "type")
        slot = self.target(msg) if kind in ("reply", "sound", "kick") else None
        self.rates.check("sound" if kind == "sound" else "control", slot)
        if kind == "invite":
            if self.guest or (not self.roster and len(self.trusted) >= len(self.peers)):
                await self.notify("cancelled")
                return
            self.clear_ticket()
            self.inviting = 0
            while self.inviting in self.trusted:
                self.inviting += 1
            self.ticket, self.expires = nonce(), time.monotonic() + INVITATION_TTL
            self.offer_local_copy()
            await self.notify("invite", ticket=self.ticket)
        elif kind == "cancel":
            self.cancel_invite()
            await self.notify("cancelled")
        elif kind == "approve":
            # A candidate can leave just as the owner taps Approve.
            if not self.guest or self.candidate != field(msg, "key"):
                return
            if time.monotonic() >= self.expires:
                self.cancel_invite()
                await self.notify("expired")
                return
            number, key, guest = self.inviting, self.candidate, self.guest
            channel = self.free_channel(number)
            # Two direct connections can fill the monitor even if the relay is idle.
            defer = self.roster and (channel is None or msg.get("full") == "1")
            if defer:
                if not guest.state.roster:
                    self.cancel_invite()
                    await self.notify("cancelled", reason="busy")
                    return
                signature = field(msg, "signature")
                verify(self.key, signature, "paired", key, self.claim)
            self.db.trust(key, number)
            self.trusted[number] = key
            self.candidate = self.guest = self.inviting = self.claim = None
            if defer:
                await self.notify("saved", number, key=key, full="1")
                await send(guest, "paired", signature=signature)
                await close(guest, 1000)
            else:
                await self.paired(channel, guest, key, saved=number if self.roster else None)
        elif kind in ("revoke", "kick"):
            if kind == "revoke":
                if self.roster:
                    number = self.number(msg)
                    key = field(msg, "key")
                    if self.trusted.get(number) != key:
                        return  # A late action must never remove a replacement.
                else:
                    number = self.target(msg)
                    key = self.trusted.get(number)
                peer = self.connected(key)
                confirmation = self.closure(msg, "revoked")
                self.db.trust(None, number, expected=key)
                self.trusted.pop(number, None)
                if peer:
                    self.peers[peer.slot] = None
                    peer.stop_media()
                    self.background(peer.finish("revoked", confirmation))
                await self.notify("revoked", number, **({"key": key} if self.roster else {}))
            elif (peer := self.peers[slot]):
                if self.roster and field(msg, "key") != peer.key:
                    return
                self.peers[slot] = None
                peer.abort()
                self.background(close(peer.ws, BUSY if msg.get("reason") == "busy" else 1008))
                await self.notify("left", slot)
        elif kind in ("sound", "reply"):
            peer = self.peers[slot]
            if peer:
                if kind == "sound":
                    peer.sound_event(msg)
                else:
                    peer.reply(msg)
        else:
            raise ValueError

    @staticmethod
    def number(msg):
        value = field(msg, "slot")
        if not re.fullmatch(r"0|[1-9][0-9]{0,9}", value):
            raise ValueError
        return int(value)

    async def paired(self, slot, ws, key=None, *, saved=None):
        binding = {}
        if self.run:
            binding = dict(run=self.run.identifier, sequence=str(self.run.sequence),
                           signature=self.run.signature)
        peer = self.peers[slot] = Viewer(self, slot, ws, key)
        if saved is not None:
            await self.notify("saved", saved, key=key, full="0")
        capability = {"audio": AUDIO} if peer.audio else {}
        if peer.sound:
            capability["sound"] = SOUND
        if peer.video:
            capability["video"] = VIDEO
        if peer.power:
            capability["power"] = POWER
        if peer.noise:
            capability["noise"] = NOISE
        # The owner must see joined before a fast subscriber's first probe.
        await self.notify("joined", slot, viewer=peer, key=peer.key,
                          peerRelease=ws.state.release, **capability)
        if self.peers[slot] is peer:
            peer.control("joined", session=self.id, key=self.key, peerRelease=self.owner.state.release,
                         **binding, **capability)

    async def join(self, ws, key, ticket):
        if key == self.key:
            raise ValueError
        if not ticket and key in self.trusted.values():
            if self.connected(key):
                raise ValueError
            number = next(i for i, k in self.trusted.items() if k == key)
            channel = self.free_channel(number)
            if channel is None:
                await close(ws, BUSY)
                return
            await self.paired(channel, ws, key)
        else:
            if (not self.ticket or ticket != self.ticket or time.monotonic() >= self.expires
                    or self.db.approved(key)):
                raise ValueError
            self.clear_ticket()
            self.candidate, self.guest, self.claim = key, ws, ticket
            await send(ws, "waiting")
            if ws is self.guest:
                flags = {"saveOnly": "1"} if self.roster and ws.state.roster else {}
                await self.notify("candidate", self.inviting, key=key, **flags)

    def finish(self, confirmations=None):
        # Detach everyone synchronously, before a replacement monitor can become ready.
        self.ended = True
        self.cancel_invite()
        peers, self.peers = self.peers, [None] * len(self.peers)
        for peer in peers:
            if peer:
                peer.stop_media()
        return asyncio.gather(*(peer.finish("ended", confirmations[i]) if confirmations else peer.finish()
                                for i, peer in enumerate(peers) if peer))


def create_app(path=None):
    path = Path(path or state_path())
    db = Registry(path)
    active = None
    interrupted = set()
    before_restart = set(db.subscribers()) | set(db.additional().values())

    # Remove a stale, empty FIFO after an unclean shutdown.
    endpoint = path.with_name("invitation")
    if endpoint.is_fifo():
        endpoint.unlink()
    app = FastAPI(docs_url=None, redoc_url=None, openapi_url=None)

    @app.get("/healthz")
    async def health():
        return {"ok": True}

    # Updates are independent of monitoring. A challenge is short-lived,
    # single-use and bound to this server process. Nothing enters a URL.
    challenges = {}
    apk = path.with_name("update.apk")

    @app.get("/v1/android/challenge")
    async def update_challenge():
        while len(challenges) >= 128:
            challenges.pop(next(iter(challenges)))
        token = nonce()
        challenges[token] = time.monotonic() + 30
        return {"nonce": token}

    @app.get("/v1/android/apk")
    async def update_apk(request: Request):
        token = request.headers.get("X-Update-Nonce", "")
        key = request.headers.get("X-Update-Key", "")
        try:
            if challenges.pop(token, 0) <= time.monotonic() or not key or not db.approved(key):
                raise ValueError
            verify(key, request.headers.get("X-Update-Proof", ""), "android-update", token)
        except ValueError:
            raise HTTPException(403) from None
        if not apk.is_file():
            return Response(status_code=204)
        return FileResponse(apk, media_type="application/vnd.android.package-archive",
                            headers={"Cache-Control": "private, no-store"})

    @app.websocket("/v1/standby")
    async def connect(ws: WebSocket):
        nonlocal active, interrupted, before_restart
        if not allowed_origin(ws) or ws.url.query:
            await ws.close()
            return
        await ws.accept()
        session = None
        close_code = 1008
        try:
            challenge, channel = nonce(), nonce()
            await send(ws, "challenge", nonce=challenge, channel=channel, release=RELEASE, protocol=PROTOCOL)
            auth = await asyncio.wait_for(receive(ws), 10)
            role, key, ticket = (field(auth, name) for name in ("role", "key", "ticket"))
            if field(auth, "type") != "auth" or role not in ("monitor", "subscriber"):
                raise ValueError
            if "origin" in ws.headers and role != "subscriber":
                raise ValueError
            if ticket and not re.fullmatch(r"[A-Za-z0-9_-]{43}", ticket):
                raise ValueError
            verify(key, field(auth, "signature"), "auth", role, challenge, ticket)
            # Versions are advisory. Media and pairing still require the existing proofs.
            release = field(auth, "release") if "release" in auth else ""
            if auth.get("protocol", PROTOCOL) != PROTOCOL or (release and not re.fullmatch(
                    r"[0-9]{1,3}(?:[.][0-9]{1,3}){1,2}", release)):
                raise ValueError
            ws.state.release = release
            ws.state.audio = auth.get("audio") == AUDIO
            ws.state.sound = auth.get("sound") == SOUND
            ws.state.video = auth.get("video") == VIDEO and ws.state.audio and ws.state.sound
            ws.state.multi = auth.get("multi") == "2"
            ws.state.roster = auth.get("roster") == "1"
            ws.state.power = auth.get("power") == POWER
            ws.state.noise = auth.get("noise") == NOISE
            if role == "monitor":
                run = MonitorRun.check(auth, key, channel)
                previous = active
                if previous:
                    if key != previous.key or ticket:
                        return
                    if not run or not run.follows(previous.run):
                        close_code = 1013
                        return
                db.authenticate_owner(key, ticket)
                trusted = db.subscribers()
                if previous:
                    retiring = previous.finish()
                interrupted = before_restart = set()
                active = session = Session(db, ws, key, trusted, channel, run)
                fields = dict(multi="2", key2=trusted[1] or "") if session.multi else {}
                # Keep the snapshot and ready ahead of any concurrent joins.
                async with session.writing:
                    if session.roster:
                        fields["roster"] = "1"
                        for number, saved in session.trusted.items():
                            if number >= 2:
                                await send(ws, "listener", slot=str(number), key=saved)
                    await send(ws, "ready", session=session.id, key=trusted[0] or "", **fields)
                if previous:
                    await asyncio.gather(retiring, close(previous.owner, 1001))
            else:
                session = active
                if session is None:
                    # An interrupted subscriber may come back before the monitor.
                    restarting = auth.get("resume") == "1" and key in before_restart
                    if not ticket and (key in interrupted or restarting):
                        close_code = 1013
                    return
                if not ticket and session.connected(key) and ws.state.audio:
                    close_code = 1013
                    return
                await session.join(ws, key, ticket)

            while active is session:
                if ws is session.guest:
                    # Wait for the owner's approval or the next message. Idle guests expire.
                    timeout = max(0.1, session.expires - time.monotonic())
                    try:
                        msg = await asyncio.wait_for(receive(ws), timeout)
                    except asyncio.TimeoutError:
                        if session.viewer(ws):
                            continue
                        raise
                else:
                    msg = await receive(ws, media=ws is session.owner and ws.state.audio)
                if active is not session:
                    break
                if isinstance(msg, bytes):
                    session.forward(msg)
                    continue
                if ws is session.owner:
                    if msg.get("type") == "stop":
                        confirmations = [session.closure(msg, "ended")]
                        if session.multi:
                            confirmations.append(session.closure(msg, "ended", "2"))
                        active = None
                        await session.finish(confirmations)
                        break
                    await session.control(msg)
                else:
                    peer = session.viewer(ws)
                    if not peer:
                        raise ValueError
                    await peer.probe(msg)
        except (ValueError, KeyError, TypeError, RecursionError, asyncio.TimeoutError,
                WebSocketDisconnect, OSError):
            pass
        finally:
            if session and ws is session.owner:
                if active is session:
                    active = None
                    interrupted = set(session.trusted.values())
                    await session.finish()
            elif session and (peer := session.viewer(ws)):
                session.peers[peer.slot] = None
                peer.abort()
                await session.notify("left", peer.slot)
            elif session and ws is session.guest:
                session.cancel_invite()
                await session.notify("cancelled")
            await close(ws, close_code)

    return app
