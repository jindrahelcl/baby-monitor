"""M1 standby only. Run a single worker. All authorization transitions precede I/O."""
import asyncio
from collections import deque
import json
import re
import time
from contextlib import suppress
from fastapi import FastAPI, WebSocket, WebSocketDisconnect

from identity import Registry, nonce, state_path, verify


def field(msg, name):
    value = msg[name]
    if not isinstance(value, str) or len(value) > 160:
        raise ValueError
    return value


async def receive(ws):
    packet = await ws.receive()
    if packet["type"] == "websocket.disconnect":
        raise WebSocketDisconnect
    text = packet.get("text")
    if not text or len(text) > 2048:
        raise ValueError
    msg = json.loads(text)
    if not isinstance(msg, dict):
        raise ValueError
    return msg


async def send(ws, kind, **data):
    if ws is None:
        return
    with suppress(WebSocketDisconnect, OSError, RuntimeError, asyncio.TimeoutError):
        await asyncio.wait_for(ws.send_json(dict(type=kind, **data)), 3)


async def close(ws, code=1008):
    if ws is not None:
        with suppress(WebSocketDisconnect, OSError, RuntimeError, asyncio.TimeoutError):
            await asyncio.wait_for(ws.close(code), 3)


class Session:
    def __init__(self, db, owner, key, subscriber):
        self.db = db
        self.owner = owner
        self.key = key
        self.trusted = subscriber
        self.id = nonce()
        self.ticket = None
        self.expires = 0
        self.candidate = None
        self.guest = None
        self.peer = None
        self.pending_probe = None
        self.recent = deque(maxlen=256)

    async def cancel_invite(self):
        guest = self.guest
        self.ticket = self.candidate = self.guest = None
        await close(guest)

    async def control(self, msg):
        kind = field(msg, "type")
        if kind == "invite" and not self.trusted and not self.guest:
            self.ticket, self.expires = nonce(), time.monotonic() + 120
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
            self.db.trust(None)
            old = self.peer
            self.peer = self.trusted = self.pending_probe = None
            await self.cancel_invite()
            await send(old, "revoked")
            await close(old)
            await send(self.owner, "revoked")
        elif kind == "reply":
            challenge = field(msg, "nonce")
            if self.peer and challenge == self.pending_probe:
                signature = field(msg, "signature")
                verify(self.key, signature, "reply", self.id, challenge)
                self.pending_probe = None
                await send(self.peer, "reply", nonce=challenge, signature=signature)
        else:
            raise ValueError

    async def paired(self):
        await send(self.peer, "joined", session=self.id, key=self.key)
        await send(self.owner, "joined", key=self.trusted)

    async def join(self, ws, key, ticket):
        if self.peer or key == self.key:
            raise ValueError
        if not self.trusted:
            if not self.ticket or ticket != self.ticket or time.monotonic() >= self.expires:
                raise ValueError
            self.ticket, self.candidate, self.guest = None, key, ws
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
        verify(self.trusted, signature, "probe", self.id, challenge)
        self.recent.append(challenge)
        self.pending_probe = challenge
        await send(self.owner, "probe", nonce=challenge, signature=signature)


def create_app(path=None):
    app = FastAPI(docs_url=None, redoc_url=None, openapi_url=None)
    db = Registry(path or state_path())
    active = None

    @app.get("/healthz")
    async def health():
        return {"ok": True}

    @app.websocket("/v1/standby")
    async def connect(ws: WebSocket):
        nonlocal active
        if "origin" in ws.headers or ws.url.query:
            await ws.close()
            return
        await ws.accept()
        session = None
        try:
            challenge = nonce()
            await send(ws, "challenge", nonce=challenge)
            auth = await asyncio.wait_for(receive(ws), 10)
            role, key, ticket = (field(auth, name) for name in ("role", "key", "ticket"))
            if field(auth, "type") != "auth" or role not in ("monitor", "subscriber"):
                raise ValueError
            if ticket and not re.fullmatch(r"[A-Za-z0-9_-]{43}", ticket):
                raise ValueError
            verify(key, field(auth, "signature"), "auth", role, challenge, ticket)
            if role == "monitor":
                if active:
                    raise ValueError
                trusted = db.authenticate_owner(key, ticket)
                active = session = Session(db, ws, key, trusted)
                await send(ws, "ready", session=session.id, key=trusted or "")
            else:
                session = active
                if session is None:
                    raise ValueError
                await session.join(ws, key, ticket)

            start, count = time.monotonic(), 0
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
                    msg = await receive(ws)
                if active is not session:
                    break
                if time.monotonic() - start > 10:
                    start, count = time.monotonic(), 0
                count += 1
                if count > 40:
                    raise ValueError
                if ws is session.owner:
                    if msg.get("type") == "stop":
                        active = None
                        await send(session.peer, "ended")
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
                await session.cancel_invite()
                await close(session.peer, 1001)
            elif session and ws is session.peer:
                session.peer = session.pending_probe = None
                await send(session.owner, "left")
            elif session and ws is session.guest:
                session.candidate = session.guest = None
                await send(session.owner, "cancelled")
            await close(ws)

    return app
