"""Standby and on-demand encrypted audio. Run a single worker. All authorization transitions precede I/O."""
import asyncio
from collections import deque
from dataclasses import dataclass
import json
import os
from pathlib import Path
import re
import time
from contextlib import suppress

from cryptography.hazmat.primitives.asymmetric.utils import decode_dss_signature, encode_dss_signature
from fastapi import FastAPI, WebSocket, WebSocketDisconnect

from identity import Registry, decode, encode, nonce, state_path, verify

INVITATION_TTL = 120
AUDIO = "ima1"
SOUND = "gate1"
FRAME_SIZE = 348
LEASE = 5
MIC_STATES = {"ok", "unchecked", "starting", "muted", "stalled", "error"}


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
        if len(packet["bytes"]) != FRAME_SIZE:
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


async def send(ws, kind, **data):
    if ws is None:
        return
    if "origin" in ws.headers and "signature" in data:
        r, s = decode_dss_signature(decode(data["signature"]))
        data["signature"] = encode(r.to_bytes(32, "big") + s.to_bytes(32, "big"))
    with suppress(WebSocketDisconnect, OSError, RuntimeError, asyncio.TimeoutError):
        await asyncio.wait_for(ws.send_json(dict(type=kind, **data)), 3)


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


class Session:
    def __init__(self, db, owner, key, subscriber, channel, run):
        self.db = db
        self.owner = owner
        self.key = key
        self.trusted = subscriber
        self.id = channel
        self.run = run
        self.ticket = None
        self.pipe = None
        self.pipe_expiry = None
        self.expires = 0
        self.candidate = None
        self.guest = None
        self.peer = None
        self.pending_probe = None
        self.recent = deque(maxlen=256)
        self.reset_audio()

    def reset_audio(self):
        self.audio = self.sound = self.sending = False
        self.request = self.granted = self.answered = ""
        self.progress = 0
        self.permit = self.listen = ""
        self.audio_until = 0

    async def forward(self, frame):
        # Drop packets in flight at Stop/leave, and limit how long a slow
        # listener can block the monitor's control channel.
        if self.peer and self.audio and self.sending and time.monotonic() < self.audio_until:
            with suppress(WebSocketDisconnect, OSError, RuntimeError, asyncio.TimeoutError):
                await asyncio.wait_for(self.peer.send_bytes(frame), .25)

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

    async def cancel_invite(self):
        guest = self.guest
        self.clear_ticket()
        self.candidate = self.guest = None
        await close(guest)

    def closure(self, msg, kind):
        if "signature" not in msg:
            return {}  # Earlier monitors cannot confirm a deliberate stop.
        challenge = field(msg, "nonce")
        signature = field(msg, "signature")
        if challenge and len(decode(challenge)) != 32:
            raise ValueError
        verify(self.key, signature, "close", kind, self.id, challenge)
        return dict(nonce=challenge, signature=signature)

    async def control(self, msg):
        kind = field(msg, "type")
        if kind == "invite" and not self.trusted and not self.guest:
            self.clear_ticket()
            self.ticket, self.expires = nonce(), time.monotonic() + INVITATION_TTL
            self.offer_local_copy()
            await send(self.owner, "invite", ticket=self.ticket)
        elif kind == "cancel":
            await self.cancel_invite()
            await send(self.owner, "cancelled")
        elif kind == "approve" and self.guest and self.candidate == field(msg, "key"):
            if time.monotonic() >= self.expires:
                await self.cancel_invite()
                await send(self.owner, "expired")
                return
            self.db.trust(self.candidate)
            self.trusted, self.peer = self.candidate, self.guest
            self.candidate = self.guest = None
            await self.paired()
        elif kind == "revoke":
            confirmation = self.closure(msg, "revoked")
            self.db.trust(None)
            old = self.peer
            self.peer = self.trusted = self.pending_probe = None
            self.reset_audio()
            await self.cancel_invite()
            await send(old, "revoked", **confirmation)
            await close(old)
            await send(self.owner, "revoked")
        elif kind == "sound":
            if not self.peer or not self.sound or field(msg, "nonce") != self.answered:
                return
            index, report, signature = (field(msg, name) for name in ("index", "sound", "signature"))
            if not self.answered or index != str(self.progress + 1):
                raise ValueError
            verify(self.key, signature, "sound", self.id, self.answered, index, report)
            self.progress += 1
            allow = accepts_audio(self.granted, report)
            self.sending = allow and self.request == self.granted
            await send(self.peer, "sound", nonce=self.answered, index=index, sound=report, signature=signature)
        elif kind == "reply":
            challenge = field(msg, "nonce")
            if self.peer and challenge == self.pending_probe:
                signature = field(msg, "signature")
                details = {}
                if self.audio:
                    state, permit, source = (field(msg, name) for name in ("mic", "permit", "source"))
                    if state not in MIC_STATES or len(decode(permit)) != 32:
                        raise ValueError
                    if source and (not self.listen or state not in {"ok", "unchecked"}
                                   or len(decode(source)) != 91):
                        raise ValueError
                    details = dict(mic=state, permit=permit, source=source)
                    extra = ()
                    if self.sound:
                        report = field(msg, "sound")
                        extra = (self.request, report)
                        details["sound"] = report
                    verify(self.key, signature, "reply", self.id, challenge, self.listen, state, permit, source, *extra)
                    self.sending = not self.sound or accepts_audio(self.request, report)
                    self.granted = self.request
                    self.answered = challenge
                    self.progress = 0
                    self.permit = permit
                    self.audio_until = time.monotonic() + LEASE if source else 0
                else:
                    verify(self.key, signature, "reply", self.id, challenge)
                self.pending_probe = None
                await send(self.peer, "reply", nonce=challenge, signature=signature, **details)
        else:
            raise ValueError

    async def paired(self):
        binding = {}
        if self.run:
            binding = dict(run=self.run.identifier, sequence=str(self.run.sequence),
                           signature=self.run.signature)
        self.reset_audio()
        self.audio = self.owner.state.audio and self.peer.state.audio
        capability = {"audio": AUDIO} if self.audio else {}
        self.sound = self.audio and self.owner.state.sound and self.peer.state.sound
        if self.sound:
            capability["sound"] = SOUND
        # The owner must see joined before a fast subscriber's first probe.
        await send(self.owner, "joined", key=self.trusted, **capability)
        await send(self.peer, "joined", session=self.id, key=self.key, **binding, **capability)

    async def join(self, ws, key, ticket):
        if self.peer or key == self.key:
            raise ValueError
        if not self.trusted:
            if not self.ticket or ticket != self.ticket or time.monotonic() >= self.expires:
                raise ValueError
            self.clear_ticket()
            self.candidate, self.guest = key, ws
            await send(self.owner, "candidate", key=key)
            await send(ws, "waiting")
        elif self.trusted == key and not ticket:
            self.peer = ws
            await self.paired()
        else:
            raise ValueError

    async def probe(self, msg):
        if field(msg, "type") != "probe":
            raise ValueError
        challenge, signature = field(msg, "nonce"), field(msg, "signature")
        if challenge in self.recent or not re.fullmatch(r"[A-Za-z0-9_-]{43}", challenge):
            raise ValueError
        details = {}
        if self.audio:
            permit, listen = field(msg, "permit"), field(msg, "listen")
            if self.pending_probe or permit != self.permit or (listen and (not permit or len(decode(listen)) != 91)):
                raise ValueError
            details = dict(permit=permit, listen=listen)
            extra = ()
            if self.sound:
                request = field(msg, "sound")
                sound_request(request, listen, permit)
                details["sound"] = request
                extra = (request,)
            verify(self.trusted, signature, "probe", self.id, challenge, permit, listen, *extra)
            if not listen or listen != self.listen:
                self.audio_until = 0
            self.listen = listen
            self.request = details.get("sound", "")
        else:
            verify(self.trusted, signature, "probe", self.id, challenge)
        self.recent.append(challenge)
        self.pending_probe = challenge
        await send(self.owner, "probe", nonce=challenge, signature=signature, **details)


def create_app(path=None):
    path = Path(path or state_path())
    db = Registry(path)
    active = None
    interrupted_peer = None
    before_restart = db.subscriber()

    # Remove a stale, empty FIFO after an unclean shutdown.
    endpoint = path.with_name("invitation")
    if endpoint.is_fifo():
        endpoint.unlink()
    app = FastAPI(docs_url=None, redoc_url=None, openapi_url=None)

    @app.get("/healthz")
    async def health():
        return {"ok": True}

    @app.websocket("/v1/standby")
    async def connect(ws: WebSocket):
        nonlocal active, interrupted_peer, before_restart
        if not allowed_origin(ws) or ws.url.query:
            await ws.close()
            return
        await ws.accept()
        session = None
        close_code = 1008
        try:
            challenge, channel = nonce(), nonce()
            await send(ws, "challenge", nonce=challenge, channel=channel)
            auth = await asyncio.wait_for(receive(ws), 10)
            role, key, ticket = (field(auth, name) for name in ("role", "key", "ticket"))
            if field(auth, "type") != "auth" or role not in ("monitor", "subscriber"):
                raise ValueError
            if "origin" in ws.headers and role != "subscriber":
                raise ValueError
            if ticket and not re.fullmatch(r"[A-Za-z0-9_-]{43}", ticket):
                raise ValueError
            verify(key, field(auth, "signature"), "auth", role, challenge, ticket)
            ws.state.audio = auth.get("audio") == AUDIO
            ws.state.sound = auth.get("sound") == SOUND
            if role == "monitor":
                run = MonitorRun.check(auth, key, channel)
                previous = active
                if previous:
                    if key != previous.key or ticket:
                        return
                    # Only a later connection from this very same local Start
                    # may replace a socket the Pi still sees on the old network.
                    if not run or not run.follows(previous.run):
                        close_code = 1013
                        return
                trusted = db.authenticate_owner(key, ticket)
                if previous:
                    previous.clear_ticket()
                interrupted_peer = before_restart = None
                active = session = Session(db, ws, key, trusted, channel, run)
                await send(ws, "ready", session=session.id, key=trusted or "")
                if previous:
                    await asyncio.gather(close(previous.peer, 1001), close(previous.owner, 1001))
            else:
                session = active
                if session is None:
                    # During startup a previously paired subscriber may arrive
                    # first. The resume hint affects only the retry code. It
                    # grants no session and expires on the first monitor login.
                    restarting = auth.get("resume") == "1" and key == before_restart
                    if not ticket and (key == interrupted_peer or restarting):
                        close_code = 1013
                    return
                if session.peer and key == session.trusted and not ticket and ws.state.audio:
                    # An interrupted subscriber may race its old socket.
                    close_code = 1013
                    return
                await session.join(ws, key, ticket)

            start, count, frames, events = time.monotonic(), 0, 0, 0
            while active is session:
                if ws is session.guest:
                    # Wait for the owner's approval or the next message. Idle guests expire.
                    timeout = max(0.1, session.expires - time.monotonic())
                    try:
                        msg = await asyncio.wait_for(receive(ws), timeout)
                    except asyncio.TimeoutError:
                        if ws is session.peer:
                            continue
                        raise
                else:
                    msg = await receive(ws, media=ws is session.owner and ws.state.audio)
                if active is not session:
                    break
                if time.monotonic() - start > 10:
                    start, count, frames, events = time.monotonic(), 0, 0, 0
                if isinstance(msg, bytes):
                    frames += 1
                    if frames > 320:
                        raise ValueError
                    await session.forward(msg)
                    continue
                # Level updates and sound transitions have their own budget
                # so an open settings panel cannot crowd out heartbeat replies.
                if ws is session.owner and session.sound and msg.get("type") == "sound":
                    events += 1
                    if events > 40:
                        raise ValueError
                    await session.control(msg)
                    continue
                count += 1
                if count > 40:
                    raise ValueError
                if ws is session.owner:
                    if msg.get("type") == "stop":
                        confirmation = session.closure(msg, "ended")
                        active = None
                        await send(session.peer, "ended", **confirmation)
                        break
                    await session.control(msg)
                elif ws is session.peer:
                    await session.probe(msg)
                else:
                    raise ValueError
        except (ValueError, KeyError, TypeError, RecursionError, asyncio.TimeoutError,
                WebSocketDisconnect, OSError):
            pass
        finally:
            if session and ws is session.owner:
                if active is session:
                    active = None
                    # Explicit Stop already removed the active session above.
                    interrupted_peer = session.trusted
                await session.cancel_invite()
                await close(session.peer, 1001)
            elif session and ws is session.peer:
                session.peer = session.pending_probe = None
                session.reset_audio()
                await send(session.owner, "left")
            elif session and ws is session.guest:
                session.candidate = session.guest = None
                await send(session.owner, "cancelled")
            await close(ws, close_code)

    return app
