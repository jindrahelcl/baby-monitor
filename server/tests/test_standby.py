"""Integration checks with synthetic identities, temporary storage and real loopback sockets."""
import asyncio
import json
from pathlib import Path
import socket
import sqlite3
import stat
import subprocess
import tempfile
import unittest
from contextlib import closing
from unittest.mock import patch

from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec
from cryptography.hazmat.primitives.asymmetric.utils import decode_dss_signature
import uvicorn
from websockets.asyncio.client import connect
from websockets.exceptions import ConnectionClosed, InvalidStatus

from identity import Registry, decode, encode, nonce
from standby import create_app


class Phone:
    def __init__(self):
        self.private = ec.generate_private_key(ec.SECP256R1())
        self.key = encode(self.private.public_key().public_bytes(
            serialization.Encoding.DER, serialization.PublicFormat.SubjectPublicKeyInfo))

    def sign(self, *fields):
        return encode(self.private.sign("|".join(("BM1", *fields)).encode(), ec.ECDSA(hashes.SHA256())))

    def auth(self, role, nonce, ticket=""):
        return dict(role=role, key=self.key, ticket=ticket,
                    signature=self.sign("auth", role, nonce, ticket))

    def monitor_auth(self, challenge, run, sequence, ticket=""):
        order = str(sequence)
        return dict(**self.auth("monitor", challenge["nonce"], ticket), run=run, sequence=order,
                    runProof=self.sign("run", run, order, challenge["channel"]))


async def send(ws, kind, **data):
    await ws.send(json.dumps(dict(type=kind, **data)))


async def read(ws, kind, timeout=3):
    obj = json.loads(await asyncio.wait_for(ws.recv(), timeout))
    assert obj["type"] == kind, obj["type"]
    return obj


class Tests(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.path = Path(temp.name) / "devices.sqlite3"
        self.db = Registry(self.path)
        self.owner, self.sub = Phone(), Phone()
        await self.start_server()

    async def start_server(self):
        sock = socket.socket()
        sock.bind(("127.0.0.1", 0))
        self.url = f"ws://127.0.0.1:{sock.getsockname()[1]}/v1/standby"
        config = uvicorn.Config(create_app(self.path), ws="websockets-sansio", ws_max_size=2048,
                                log_level="error", lifespan="off")
        self.server = uvicorn.Server(config)
        self.task = asyncio.create_task(self.server.serve(sockets=[sock]))
        while not self.server.started:
            if self.task.done():
                return await self.task
            await asyncio.sleep(.01)
        self.sockets = []

    async def asyncTearDown(self):
        await self.stop_server()

    async def stop_server(self):
        await asyncio.gather(*(s.close() for s in self.sockets))
        self.server.should_exit = True
        await asyncio.wait_for(self.task, 5)

    async def handshake(self):
        ws = await connect(self.url, proxy=None, additional_headers={
            "X-Standby-Origin": "https://monitor.example.com"})
        self.sockets.append(ws)
        return ws, await read(ws, "challenge")

    async def open(self):
        ws, challenge = await self.handshake()
        return ws, challenge["nonce"]

    async def login(self, phone, role="subscriber", ticket=""):
        ws, challenge = await self.open()
        await send(ws, "auth", **phone.auth(role, challenge, ticket))
        return ws

    async def denied(self, ws):
        with self.assertRaises(ConnectionClosed):
            await asyncio.wait_for(ws.recv(), 2)

    async def ready(self):
        mon = await self.login(self.owner, "monitor", self.db.issue())
        self.session = (await read(mon, "ready"))["session"]
        return mon

    async def pair(self):
        mon = await self.ready()
        await send(mon, "invite")
        ticket = (await read(mon, "invite"))["ticket"]
        sub = await self.login(self.sub, ticket=ticket)
        await read(sub, "waiting")
        self.assertEqual((await read(mon, "candidate"))["key"], self.sub.key)
        await self.denied(await self.login(Phone(), ticket=ticket))
        await send(mon, "approve", key=self.sub.key)
        self.assertEqual((await read(sub, "joined"))["key"], self.owner.key)
        await read(mon, "joined")
        return mon, sub

    async def test_no_anonymous_or_remote_start(self):
        await self.denied(await self.login(Phone(), "monitor"))
        await self.denied(await self.login(self.sub))
        await self.ready()
        await self.denied(await self.login(Phone()))
        await self.denied(await self.login(Phone(), "monitor"))
        with self.assertRaises(ValueError):
            self.db.issue()

    async def test_reinstall_replaces_both_pairings_only_on_explicit_reset(self):
        await self.pair()
        await self.stop_server()
        with self.assertRaises(ValueError):
            self.db.issue()
        self.assertEqual(self.db.subscriber(), self.sub.key)
        inode = self.path.stat().st_ino
        ticket = self.db.issue(reset_pairing=True)
        self.assertEqual(self.path.stat().st_ino, inode)
        self.assertEqual(list(self.path.parent.iterdir()), [self.path])
        self.assertIsNone(self.db.subscriber())
        await self.start_server()
        await self.denied(await self.login(self.owner, "monitor"))
        replacement = Phone()
        monitor = await self.login(replacement, "monitor", ticket)
        await read(monitor, "ready")
        await self.denied(await self.login(self.sub))
        with self.assertRaises(ValueError):
            self.db.authenticate_owner(replacement.key, ticket)

    async def test_only_same_monitor_can_retry_while_old_socket_is_active(self):
        mon = await self.ready()
        for phone, ticket, code in ((Phone(), "", 1008), (self.owner, nonce(), 1008),
                                    (self.owner, "", 1013)):
            other = await self.login(phone, "monitor", ticket)
            await self.denied(other)
            self.assertEqual(other.close_code, code)
        # A retry cannot displace the active connection.
        await send(mon, "invite")
        await read(mon, "invite")
        await send(mon, "stop")
        await self.denied(mon)
        new = await self.login(self.owner, "monitor")
        self.assertNotEqual((await read(new, "ready"))["session"], self.session)

    async def test_authenticated_handoff_replaces_only_an_older_socket_of_same_run(self):
        run = nonce()

        async def resume(identifier, seq, ticket="", identity=None):
            ws, challenge = await self.handshake()
            payload = (identity or self.owner).monitor_auth(challenge, identifier, seq, ticket)
            await send(ws, "auth", **payload)
            return ws

        old = await resume(run, 0, self.db.issue())
        first = (await read(old, "ready"))["session"]
        for identifier, seq, identity, code in ((nonce(), 1, self.owner, 1013),
                                                (run, 0, self.owner, 1013),
                                                (run, 2, Phone(), 1008)):
            attempt = await resume(identifier, seq, identity=identity)
            await self.denied(attempt)
            self.assertEqual(attempt.close_code, code)
        other, challenge = await self.handshake()
        proof = self.owner.monitor_auth(challenge, run, 1)
        proof["sequence"] = "2"
        await send(other, "auth", **proof)
        await self.denied(other)
        self.assertEqual(other.close_code, 1008)
        await send(old, "invite")
        await read(old, "invite")
        new = await resume(run, 2)
        self.assertNotEqual((await read(new, "ready"))["session"], first)
        await self.denied(old)
        self.assertFalse((self.path.parent / "invitation").exists())
        await self.denied(await resume(run, 1))
        await send(new, "invite")
        await read(new, "invite")

    async def test_interrupted_monitor_and_deliberate_stop_are_distinct(self):
        mon, sub = await self.pair()
        await mon.close()
        await self.denied(sub)
        for device, ticket, code in ((self.sub, "", 1013), (Phone(), "", 1008),
                                     (self.sub, nonce(), 1008)):
            waiting = await self.login(device, ticket=ticket)
            await self.denied(waiting)
            self.assertEqual(waiting.close_code, code)
        mon = await self.login(self.owner, "monitor")
        await read(mon, "ready")
        await send(mon, "stop")
        await self.denied(mon)
        stopped = await self.login(self.sub)
        await self.denied(stopped)
        self.assertEqual(stopped.close_code, 1008)

    async def test_relay_restart_waits_only_for_a_paired_resume(self):
        await self.pair()
        await self.stop_server()
        await self.start_server()  # Same database, no live in-memory session.

        async def check(phone, expected, resume="1", ticket=""):
            ws, challenge = await self.open()
            await send(ws, "auth", **phone.auth("subscriber", challenge, ticket), resume=resume)
            await self.denied(ws)
            self.assertEqual(ws.close_code, expected)

        await check(self.sub, 1013)
        await check(Phone(), 1008)
        await check(self.sub, 1008, resume="")
        await check(self.sub, 1008, ticket=nonce())
        mon = await self.login(self.owner, "monitor")
        await read(mon, "ready")
        sub = await self.login(self.sub)
        await read(sub, "joined")
        await read(mon, "joined")
        await send(mon, "stop")
        await read(sub, "ended")
        await check(self.sub, 1008)

    async def test_expired_ticket_and_replay(self):
        ticket = self.db.issue()
        with closing(sqlite3.connect(self.path)) as db, db:
            db.execute("UPDATE devices SET expires=0")
        await self.denied(await self.login(self.owner, "monitor", ticket))
        ws, previous = await self.open()
        await ws.close()
        ws, _ = await self.open()
        await send(ws, "auth", **self.owner.auth("monitor", previous, self.db.issue()))
        await self.denied(ws)

    async def test_expired_qr(self):
        mon = await self.ready()
        with patch("standby.time", **{"monotonic.return_value": 0}):
            await send(mon, "invite")
            ticket = (await read(mon, "invite"))["ticket"]
        await self.denied(await self.login(self.sub, ticket=ticket))

    async def test_probe_revoke_and_persistence(self):
        mon, sub = await self.pair()
        n = nonce()
        await send(sub, "probe", nonce=n, signature=self.sub.sign("probe", self.session, n))
        self.assertEqual((await read(mon, "probe"))["nonce"], n)
        await send(mon, "reply", nonce=n, signature=self.owner.sign("reply", self.session, n))
        self.assertEqual((await read(sub, "reply"))["nonce"], n)
        self.assertEqual(Registry(self.path).authenticate_owner(self.owner.key, ""), self.sub.key)
        await send(mon, "revoke")
        await read(sub, "revoked")
        await self.denied(sub)
        await read(mon, "revoked")
        self.assertIsNone(self.db.authenticate_owner(self.owner.key, ""))
        await self.denied(await self.login(self.sub))

    async def test_stop_rejoin_and_reject_stale_session(self):
        mon, sub = await self.pair()
        await send(mon, "stop")
        await read(sub, "ended")
        await self.denied(await self.login(self.sub))
        new = await self.login(self.owner, "monitor")
        self.assertNotEqual((await read(new, "ready"))["session"], self.session)
        sub = await self.login(self.sub)
        await read(sub, "joined")
        n = nonce()
        await send(sub, "probe", nonce=n, signature=self.sub.sign("probe", self.session, n))
        await self.denied(sub)

    async def test_duplicate_probe(self):
        mon, sub = await self.pair()
        n = nonce()
        signature = self.sub.sign("probe", self.session, n)
        await send(sub, "probe", nonce=n, signature=signature)
        await read(mon, "probe")
        await send(sub, "probe", nonce=n, signature=signature)
        await self.denied(sub)

    async def test_guest_cannot_send_controls(self):
        mon = await self.ready()
        await send(mon, "invite")
        sub = await self.login(self.sub, ticket=(await read(mon, "invite"))["ticket"])
        await read(sub, "waiting")
        await send(sub, "approve", key=self.sub.key)
        await self.denied(sub)
        self.assertIsNone(self.db.authenticate_owner(self.owner.key, ""))

    async def test_private_invitation_lifetime(self):
        endpoint = self.path.with_name("invitation")

        def local():
            self.assertTrue(stat.S_ISFIFO(endpoint.stat().st_mode))
            self.assertEqual(stat.S_IMODE(endpoint.stat().st_mode), 0o600)
            return subprocess.check_output(["head", "-n1", str(endpoint)], timeout=2, text=True).strip()

        self.assertFalse(endpoint.exists())
        mon = await self.ready()
        await send(mon, "invite")
        ticket = (await read(mon, "invite"))["ticket"]
        self.assertEqual(local(), f"BM1|subscriber|monitor.example.com|{ticket}|{self.owner.key}")
        await send(mon, "cancel")
        await read(mon, "cancelled")
        self.assertFalse(endpoint.exists())
        await self.denied(await self.login(self.sub, ticket=ticket))
        await send(mon, "invite")
        ticket = (await read(mon, "invite"))["ticket"]
        sub = await self.login(self.sub, ticket=ticket)
        await read(sub, "waiting")
        self.assertFalse(endpoint.exists())

    async def test_unclaimed_invitation_cleanup(self):
        endpoint = self.path.with_name("invitation")
        mon = await self.ready()
        with patch("standby.INVITATION_TTL", 0.1):
            await send(mon, "invite")
            ticket = (await read(mon, "invite"))["ticket"]
        await asyncio.sleep(.2)
        self.assertFalse(endpoint.exists())
        await self.denied(await self.login(self.sub, ticket=ticket))
        await send(mon, "invite")
        await read(mon, "invite")
        self.assertTrue(endpoint.exists())
        await send(mon, "stop")
        await self.denied(mon)
        self.assertFalse(endpoint.exists())

    async def test_browser_origins_roles_and_query_parameters(self):
        origin = "https://monitor.example.com"
        headers = [("X-Standby-Origin", origin)]
        for value, extra in [(origin, []), ("null", headers), (origin, headers + [("Origin", origin)]),
                             ("http://monitor.example.com", headers), (origin + ".invalid", headers)]:
            with self.assertRaises(InvalidStatus):
                await connect(self.url, origin=value, additional_headers=extra, proxy=None)
        with self.assertRaises(InvalidStatus):
            await connect(self.url + "?token=bad", proxy=None)
        async with connect(self.url, origin=origin, additional_headers=headers, proxy=None) as ws:
            challenge = (await read(ws, "challenge"))["nonce"]
            auth = self.owner.auth("monitor", challenge, self.db.issue())
            r, s = decode_dss_signature(decode(auth["signature"]))
            auth["signature"] = encode(r.to_bytes(32, "big") + s.to_bytes(32, "big"))
            await send(ws, "auth", **auth)
            await self.denied(ws)
        await self.ready()

    async def paired_audio(self, sound=""):
        ticket = self.db.issue()
        self.db.authenticate_owner(self.owner.key, ticket)
        self.db.trust(self.sub.key)
        mon, n = await self.open()
        await send(mon, "auth", **self.owner.auth("monitor", n), audio="ima1", sound=sound)
        self.session = (await read(mon, "ready"))["session"]
        sub, n = await self.open()
        await send(sub, "auth", **self.sub.auth("subscriber", n), audio="ima1", sound=sound)
        self.assertEqual((await read(sub, "joined"))["audio"], "ima1")
        self.assertEqual((await read(mon, "joined"))["audio"], "ima1")
        self.permit = ""
        return mon, sub

    async def exchange(self, mon, sub, listen="", mic="ok"):
        n = nonce()
        await send(sub, "probe", nonce=n, permit=self.permit, listen=listen,
                   signature=self.sub.sign("probe", self.session, n, self.permit, listen))
        self.assertEqual((await read(mon, "probe"))["listen"], listen)
        self.permit = nonce()
        source = Phone().key if listen and mic == "ok" else ""
        await send(mon, "reply", nonce=n, permit=self.permit, source=source, mic=mic,
                   signature=self.owner.sign("reply", self.session, n, listen, mic, self.permit, source))
        self.assertEqual((await read(sub, "reply"))["source"], source)

    async def test_forward_only_during_authorized_lease(self):
        mon, sub = await self.paired_audio()
        frame = bytes(348)
        # Each following exchange would read an unexpected binary message
        # first if the relay leaked the previous frame.
        await mon.send(frame)
        await self.exchange(mon, sub)
        await mon.send(frame)
        key = Phone().key
        await self.exchange(mon, sub, key)
        for _ in range(50):
            await mon.send(frame)
            self.assertEqual(await asyncio.wait_for(sub.recv(), 1), frame)
        await self.exchange(mon, sub, key, "muted")
        await mon.send(frame)
        with patch("standby.LEASE", .05):
            await self.exchange(mon, sub, key)
        await asyncio.sleep(.1)
        await mon.send(frame)
        await self.exchange(mon, sub, key)
        await self.exchange(mon, sub)
        await mon.send(frame)
        await self.exchange(mon, sub, key)
        await send(mon, "revoke")
        await mon.send(frame)
        await read(sub, "revoked")
        await self.denied(sub)
        await read(mon, "revoked")

    async def test_listener_cannot_inject_audio(self):
        mon, sub = await self.paired_audio()
        await sub.send(bytes(348))
        await self.denied(sub)
        await read(mon, "left")

    async def test_legacy_monitor_cannot_stream(self):
        mon, sub = await self.pair()
        await mon.send(bytes(348))
        await self.denied(mon)
        await self.denied(sub)

    async def test_unsigned_listen_or_reused_permit_is_rejected(self):
        mon, sub = await self.paired_audio()
        await self.exchange(mon, sub)
        n = nonce()
        await send(sub, "probe", nonce=n, permit=self.permit, listen=Phone().key,
                   signature=self.sub.sign("probe", self.session, n, self.permit, ""))
        await self.denied(sub)
        await read(mon, "left")
        old = self.permit
        sub, n = await self.open()
        await send(sub, "auth", **self.sub.auth("subscriber", n), audio="ima1")
        await read(sub, "joined")
        await read(mon, "joined")
        n, key = nonce(), Phone().key
        await send(sub, "probe", nonce=n, permit=old, listen=key,
                   signature=self.sub.sign("probe", self.session, n, old, key))
        await self.denied(sub)
        await read(mon, "left")

    async def test_reject_oversized_audio(self):
        mon, sub = await self.paired_audio()
        await mon.send(bytes(349))
        await self.denied(mon)
        await self.denied(sub)

    async def test_forward_confirmation_only_for_the_active_monitor_channel(self):
        mon, sub = await self.pair()
        n = nonce()
        await send(sub, "probe", nonce=n, signature=self.sub.sign("probe", self.session, n))
        await read(mon, "probe")
        await send(mon, "reply", nonce=n, signature=self.owner.sign("reply", self.session, n))
        await read(sub, "reply")
        sig = self.owner.sign("close", "ended", self.session, n)
        await send(mon, "stop", nonce=n, signature=sig)
        self.assertEqual(await read(sub, "ended"), dict(type="ended", nonce=n, signature=sig))

    async def test_invalid_confirmation_does_not_send_an_ended_message(self):
        mon, sub = await self.pair()
        n = nonce()
        await send(mon, "stop", nonce=n, signature=self.owner.sign("close", "ended", nonce(), n))
        await self.denied(sub)
        await self.denied(mon)

    async def test_cannot_reuse_stop_as_revocation(self):
        mon, sub = await self.pair()
        n = nonce()
        sig = self.owner.sign("close", "ended", self.session, n)
        await send(mon, "revoke", nonce=n, signature=sig)
        await self.denied(sub)
        await self.denied(mon)
        self.assertEqual(self.db.authenticate_owner(self.owner.key, ""), self.sub.key)

    async def test_confirmed_revocation_is_forwarded(self):
        mon, sub = await self.pair()
        sig = self.owner.sign("close", "revoked", self.session, "")
        await send(mon, "revoke", nonce="", signature=sig)
        self.assertEqual(await read(sub, "revoked"), dict(type="revoked", nonce="", signature=sig))
        await self.denied(sub)
        await read(mon, "revoked")

    async def sound_exchange(self, mon, sub, request="idle,0", report="-35,400,10,0,0,0,-96", listen=""):
        n = nonce()
        await send(sub, "probe", nonce=n, permit=self.permit, listen=listen, sound=request,
                   signature=self.sub.sign("probe", self.session, n, self.permit, listen, request))
        self.assertEqual((await read(mon, "probe"))["sound"], request)
        self.permit = nonce()
        source = Phone().key if listen else ""
        await send(mon, "reply", nonce=n, permit=self.permit, source=source, mic="ok", sound=report,
                   signature=self.owner.sign("reply", self.session, n, listen, "ok", self.permit,
                                             source, request, report))
        self.assertEqual((await read(sub, "reply"))["sound"], report)
        return n

    async def test_auto_requires_event_and_current_lease(self):
        mon, sub = await self.paired_audio("gate1")
        await self.sound_exchange(mon, sub)
        n = await self.sound_exchange(mon, sub, "auto,0", listen=Phone().key)
        frame = bytes(348)
        await mon.send(frame)
        for i, playing in (("1", 1), ("2", 0)):
            report = f"-35,400,10,1,{playing},{playing},-96"
            await send(mon, "sound", nonce=n, index=i, sound=report,
                       signature=self.owner.sign("sound", self.session, n, i, report))
            self.assertEqual((await read(sub, "sound"))["sound"], report)
            await mon.send(frame)
            if playing:
                self.assertEqual(await asyncio.wait_for(sub.recv(), 1), frame)
        await self.sound_exchange(mon, sub)

    async def test_notification_and_meter_never_grant_audio(self):
        mon, sub = await self.paired_audio("gate1")
        await self.sound_exchange(mon, sub)
        n = await self.sound_exchange(mon, sub, "notify,1,-46,200,2", "-46,200,2,0,0,0,-40")
        report = "-46,200,2,1,1,0,-23"
        await mon.send(bytes(348))
        await send(mon, "sound", nonce=n, index="1", sound=report,
                   signature=self.owner.sign("sound", self.session, n, "1", report))
        self.assertEqual((await read(sub, "sound"))["sound"], report)
        await mon.send(bytes(348))
        await self.sound_exchange(mon, sub)

    async def test_monitor_must_confirm_the_requested_mode(self):
        mon, sub = await self.paired_audio("gate1")
        n, token = nonce(), nonce()
        await send(sub, "probe", nonce=n, permit="", listen="", sound="idle,0",
                   signature=self.sub.sign("probe", self.session, n, "", "", "idle,0"))
        await read(mon, "probe")
        report = "-35,400,10,0,0,0,-96"
        await send(mon, "reply", nonce=n, permit=token, source="", mic="ok", sound=report,
                   signature=self.owner.sign("reply", self.session, n, "", "ok", token, "", "notify,0", report))
        await self.denied(sub)

    async def test_settings_need_explicit_signed_authorization(self):
        mon, sub = await self.paired_audio("gate1")
        await self.sound_exchange(mon, sub)
        n = nonce()
        await send(sub, "probe", nonce=n, permit=self.permit, listen="", sound="idle,1,-28,400,5",
                   signature=self.sub.sign("probe", self.session, n, self.permit, "", "idle,1"))
        await self.denied(sub)
        await read(mon, "left")

    async def test_no_voice_key_in_notification_mode(self):
        mon, sub = await self.paired_audio("gate1")
        await self.sound_exchange(mon, sub)
        n, key = nonce(), Phone().key
        await send(sub, "probe", nonce=n, permit=self.permit, listen=key, sound="notify,0",
                   signature=self.sub.sign("probe", self.session, n, self.permit, key, "notify,0"))
        await self.denied(sub)
        await read(mon, "left")

    async def test_auto_playback_requires_an_event_id(self):
        mon, sub = await self.paired_audio("gate1")
        await self.sound_exchange(mon, sub)
        n = await self.sound_exchange(mon, sub, "auto,0", listen=Phone().key)
        report = "-35,400,10,0,0,1,-96"
        await send(mon, "sound", nonce=n, index="1", sound=report,
                   signature=self.owner.sign("sound", self.session, n, "1", report))
        await self.denied(sub)

    async def test_meter_updates_leave_room_for_heartbeat_replies(self):
        mon, sub = await self.paired_audio("gate1")
        await self.sound_exchange(mon, sub)
        for _ in range(8):
            n = await self.sound_exchange(mon, sub, "idle,1")
            for index in ("1", "2", "3", "4"):
                report = "-35,400,10,0,0,0,-39"
                await send(mon, "sound", nonce=n, index=index, sound=report,
                           signature=self.owner.sign("sound", self.session, n, index, report))
                self.assertEqual((await read(sub, "sound"))["index"], index)
        await self.sound_exchange(mon, sub)

    async def test_old_sound_updates_cannot_reopen_audio(self):
        mon, sub = await self.paired_audio("gate1")
        await self.sound_exchange(mon, sub)
        key = Phone().key
        old = await self.sound_exchange(mon, sub, "auto,0", listen=key)
        await self.sound_exchange(mon, sub, "auto,0", listen=key)
        report = "-35,400,10,1,1,1,-96"
        await send(mon, "sound", nonce=old, index="1", sound=report,
                   signature=self.owner.sign("sound", self.session, old, "1", report))
        await mon.send(bytes(348))
        await self.sound_exchange(mon, sub)
