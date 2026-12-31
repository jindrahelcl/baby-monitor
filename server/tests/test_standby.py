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
from urllib.error import HTTPError
from urllib.request import Request, urlopen
from contextlib import closing
from unittest.mock import patch

from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec
from cryptography.hazmat.primitives.asymmetric.utils import decode_dss_signature
import uvicorn
from websockets.asyncio.client import connect
from websockets.exceptions import ConnectionClosed, InvalidStatus

from identity import Registry, decode, encode, nonce
from standby import create_app, noise_report, noise_request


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


class WhiteNoiseTests(unittest.TestCase):
    def test_commands_require_a_permit_and_canonical_ranges(self):
        noise_request("", "")
        noise_request("0,1,15", "permit")
        noise_request("3,100,0", "permit")
        noise_request("4,0,0", "permit")
        with self.assertRaises(ValueError):
            noise_request("0,20,30", "")
        for value in ("0,0,15", "0,101,0", "0,20,5", "00,20,15", "1,20,30,0", "0,1,60\n"):
            with self.assertRaises(ValueError):
                noise_request(value, "permit")

    def test_status_matches_timer(self):
        noise_report("on,3,10,0,0")
        noise_report("on,4,50,60,1")
        noise_report("muted,5,50,30,0")
        for value in ("on,1,10,15,16", "off,2,10,15,1", "on,3,0,0,0", "on,4,10,60,0"):
            with self.assertRaises(ValueError):
                noise_report(value)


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

    async def test_version_info_is_advisory_for_older_peers(self):
        self.db.authenticate_owner(self.owner.key, self.db.issue())
        self.db.trust(self.sub.key)
        mon, challenge = await self.handshake()
        self.assertEqual((challenge["release"], challenge["protocol"]), ("0.9", "1"))
        await send(mon, "auth", **self.owner.auth("monitor", challenge["nonce"]), release="0.9")
        await read(mon, "ready")
        older = await self.login(self.sub)
        self.assertEqual((await read(mon, "joined"))["peerRelease"], "")
        self.assertEqual((await read(older, "joined"))["peerRelease"], "0.9")
        for extra in (dict(protocol="2"), dict(release="bad version")):
            ws, msg = await self.handshake()
            await send(ws, "auth", **Phone().auth("subscriber", msg["nonce"]), **extra)
            await self.denied(ws)

    async def test_private_android_update_checks_pairing_and_single_use_proof(self):
        def get(endpoint, headers):
            url = self.url.replace("ws:", "http:").replace("/standby", "/android/" + endpoint)
            try:
                with urlopen(Request(url, headers=headers), timeout=3) as response:
                    return response.status, response.read()
            except HTTPError as error:
                return error.code, b""

        async def proof(phone):
            status, data = await asyncio.to_thread(get, "challenge", {})
            self.assertEqual(status, 200)
            token = json.loads(data)["nonce"]
            return {"X-Update-Nonce": token, "X-Update-Key": phone.key,
                    "X-Update-Proof": phone.sign("android-update", token)}

        async def download(headers, expected):
            status, body = await asyncio.to_thread(get, "apk", headers)
            self.assertEqual(status, expected)
            if status == 200:
                self.assertEqual(body, b"synthetic release")

        self.db.authenticate_owner(self.owner.key, self.db.issue())
        self.db.trust(self.sub.key, 1)
        await download(await proof(self.owner), 204)
        self.path.with_name("update.apk").write_bytes(b"synthetic release")
        await download({}, 403)
        await download(await proof(Phone()), 403)
        wrong = await proof(self.sub)
        wrong["X-Update-Key"] = self.owner.key
        await download(wrong, 403)
        headers = await proof(self.owner)
        await download(headers, 200)
        await download(headers, 403)
        await download(await proof(self.sub), 200)
        old = await proof(self.sub)
        self.db.trust(None, 1)
        await download(old, 403)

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

    def test_existing_database_migrates_in_place_and_retains_slots(self):
        path = self.path.with_name("older.sqlite3")
        with closing(sqlite3.connect(path)) as db, db:
            db.execute("CREATE TABLE devices (id INTEGER PRIMARY KEY CHECK(id=1), "
                       "owner TEXT, subscriber TEXT, digest BLOB, expires INTEGER)")
            db.execute("INSERT INTO devices VALUES(1, ?, ?, NULL, NULL)", (self.owner.key, self.sub.key))
        inode = path.stat().st_ino
        registry = Registry(path)
        self.assertEqual(registry.authenticate_owner(self.owner.key, ""), self.sub.key)
        self.assertEqual(registry.subscribers(), (self.sub.key, None))
        with self.assertRaises(ValueError):
            registry.trust(self.sub.key, 1)
        second = Phone()
        registry.trust(second.key, 1)
        registry.trust(None, 0)
        self.assertEqual(Registry(path).subscribers(), (None, second.key))
        self.assertEqual(path.stat().st_ino, inode)
        # A local reset from an older checkout must clear the second pairing too.
        with closing(sqlite3.connect(path)) as db, db:
            db.execute("UPDATE devices SET owner=NULL, subscriber=NULL WHERE id=1")
        self.assertEqual(registry.subscribers(), (None, None))

    async def multi_monitor(self, ticket="", run=None, sequence=0, media=True, power=False):
        mon, challenge = await self.handshake()
        capabilities = dict(audio="ima1", sound="gate1", video="jpg1") if media else {}
        if power:
            capabilities["power"] = "battery1"
        await send(mon, "auth", **self.owner.monitor_auth(challenge, run or nonce(), sequence, ticket),
                   multi="2", **capabilities)
        ready = await read(mon, "ready")
        self.assertEqual(ready["multi"], "2")
        self.assertEqual((ready["key"], ready["key2"]), tuple(key or "" for key in self.db.subscribers()))
        self.session = ready["session"]
        return mon

    async def candidate(self, mon, phone, slot):
        await send(mon, "invite")
        ticket = (await read(mon, "invite"))["ticket"]
        guest = await self.login(phone, ticket=ticket)
        await read(guest, "waiting")
        self.assertEqual(await read(mon, "candidate"), dict(type="candidate", key=phone.key, slot=str(slot)))
        return guest

    async def approve(self, mon, guest, phone, slot):
        await send(mon, "approve", key=phone.key)
        self.assertEqual((await read(mon, "joined"))["slot"], str(slot))
        joined = await read(guest, "joined")
        self.assertNotIn("slot", joined)
        self.assertNotIn("video", joined)
        self.assertEqual(joined["key"], self.owner.key)

    async def test_individual_approval_rejection_and_revocation(self):
        first, second = self.sub, Phone()
        mon = await self.multi_monitor(self.db.issue(), media=False)
        a = await self.candidate(mon, first, 0)
        await self.approve(mon, a, first, 0)
        refused = await self.candidate(mon, second, 1)
        await send(mon, "cancel")
        await read(mon, "cancelled")
        await self.denied(refused)
        await self.denied(await self.login(second))
        await self.denied(await self.login(first))
        b = await self.candidate(mon, second, 1)
        # A pending approval must not block an already trusted device.
        n = nonce()
        await send(a, "probe", nonce=n, signature=first.sign("probe", self.session, n))
        self.assertEqual((await read(mon, "probe"))["slot"], "0")
        await send(mon, "reply", slot="0", nonce=n, signature=self.owner.sign("reply", self.session, n))
        await read(a, "reply")
        await self.approve(mon, b, second, 1)
        await self.denied(await self.login(Phone()))
        await send(mon, "invite")
        await read(mon, "cancelled")
        signature = self.owner.sign("close", "revoked", self.session, n)
        await send(mon, "revoke", slot="0", nonce=n, signature=signature)
        self.assertEqual((await read(mon, "revoked"))["slot"], "0")
        self.assertEqual((await read(a, "revoked"))["signature"], signature)
        await self.denied(a)
        await self.denied(await self.login(first))
        self.assertEqual(self.db.subscribers(), (None, second.key))
        replacement = Phone()
        c = await self.candidate(mon, replacement, 0)
        await self.approve(mon, c, replacement, 0)
        self.assertEqual(self.db.subscribers(), (replacement.key, second.key))
        await send(mon, "kick", slot="1")
        await self.denied(b)
        self.assertEqual((await read(mon, "left"))["slot"], "1")
        again = await self.login(second)
        await read(again, "joined")
        self.assertEqual((await read(mon, "joined"))["slot"], "1")
        await send(mon, "stop")
        await read(c, "ended")
        await read(again, "ended")

    async def test_older_monitor_uses_only_original_pairing(self):
        other = Phone()
        self.db.authenticate_owner(self.owner.key, self.db.issue())
        self.db.trust(self.sub.key)
        self.db.trust(other.key, 1)
        mon = await self.login(self.owner, "monitor")
        ready = await read(mon, "ready")
        self.assertEqual(ready["key"], self.sub.key)
        self.assertNotIn("multi", ready)
        self.assertNotIn("key2", ready)
        await self.denied(await self.login(other))
        first = await self.login(self.sub)
        await read(first, "joined")
        self.assertNotIn("slot", await read(mon, "joined"))
        await send(mon, "revoke")
        await read(mon, "revoked")
        self.assertEqual(self.db.subscribers(), (None, other.key))

    async def open_roster(self):
        mon, challenge = await self.handshake()
        await send(mon, "auth", **self.owner.monitor_auth(challenge, nonce(), 0), multi="2", roster="1")
        for number, key in self.db.additional().items():
            self.assertEqual(await read(mon, "listener"), dict(type="listener", slot=str(number), key=key))
        ready = await read(mon, "ready")
        self.assertEqual(ready["roster"], "1")
        self.session = ready["session"]
        return mon

    async def test_saved_listeners_do_not_consume_channels(self):
        self.db.authenticate_owner(self.owner.key, self.db.issue())
        phones = [self.sub, Phone(), Phone(), Phone()]
        for i in range(2):
            self.db.trust(phones[i].key, i)
        mon = await self.open_roster()
        guest = await self.candidate(mon, phones[2], 2)
        await send(mon, "approve", key=phones[2].key)
        self.assertEqual((await read(mon, "saved"))["slot"], "2")
        self.assertEqual((await read(mon, "joined"))["slot"], "0")
        await read(guest, "joined")
        a = await self.login(phones[0])
        self.assertEqual((await read(mon, "joined"))["slot"], "1")
        await read(a, "joined")
        busy = await self.login(phones[1])
        await busy.wait_closed()
        self.assertEqual(busy.close_code, 4008)

        # A full monitor signs a pairing receipt without starting a third stream.
        await send(mon, "invite")
        ticket = (await read(mon, "invite"))["ticket"]
        fourth, challenge = await self.open()
        key = phones[3].key
        await send(fourth, "auth", **phones[3].auth("subscriber", challenge, ticket), roster="1")
        await read(fourth, "waiting")
        self.assertEqual((await read(mon, "candidate"))["saveOnly"], "1")
        signature = self.owner.sign("paired", key, ticket)
        await send(mon, "approve", key=key, full="1", signature=signature)
        self.assertEqual((await read(mon, "saved"))["full"], "1")
        self.assertEqual((await read(fourth, "paired"))["signature"], signature)
        self.assertTrue(self.db.approved(key))
        self.assertEqual(self.db.subscribers(), (phones[0].key, phones[1].key))
        self.assertEqual(self.db.additional(), {2: phones[2].key, 3: key})
        await send(mon, "revoke", slot="1", key=phones[1].key)
        self.assertEqual((await read(mon, "revoked"))["slot"], "1")
        await send(mon, "revoke", slot="2", key=phones[2].key)
        self.assertEqual((await read(mon, "revoked"))["slot"], "2")
        await read(guest, "revoked")
        self.assertFalse(self.db.approved(phones[2].key))
        await self.denied(await self.login(phones[2]))
        # A delayed revocation for the old occupant cannot touch a new one.
        await send(mon, "revoke", slot="3", key=phones[2].key)
        for _ in range(2):
            now = await self.login(phones[3])
            self.assertEqual((await read(mon, "joined"))["slot"], "0")
            await read(now, "joined")
            await now.close()
            await read(mon, "left")
        n = nonce()
        await send(a, "probe", nonce=n, signature=phones[0].sign("probe", self.session, n))
        self.assertEqual((await read(mon, "probe"))["slot"], "1")
        await send(mon, "stop")
        await read(a, "ended")
        restarted = await self.open_roster()
        returning = await self.login(phones[3])
        self.assertEqual((await read(restarted, "joined"))["key"], key)
        await read(returning, "joined")

    async def test_many_saved_devices_survive_upgrade_and_reset_together(self):
        self.db.authenticate_owner(self.owner.key, self.db.issue())
        phones = [Phone() for _ in range(24)]
        for index, phone in enumerate(phones):
            self.db.trust(phone.key, index)
        with self.assertRaises(ValueError):
            self.db.trust(phones[17].key, 24)
        with self.assertRaises(ValueError):
            self.db.trust(None, 23, expected=phones[22].key)
        self.assertEqual(len(Registry(self.path).additional()), 22)
        old = await self.multi_monitor()
        await self.denied(await self.login(phones[-1]))
        await send(old, "stop")
        await old.wait_closed()
        mon = await self.open_roster()
        last = await self.login(phones[-1])
        self.assertEqual((await read(mon, "joined"))["key"], phones[-1].key)
        await read(last, "joined")
        await send(mon, "stop")
        await read(last, "ended")
        self.db.issue(reset_pairing=True)
        self.assertEqual(self.db.additional(), {})
        self.assertTrue(all(not self.db.approved(p.key) for p in phones))

    async def video_join(self, mon, slot):
        ws, challenge = await self.open()
        await send(ws, "auth", **self.devices[slot].auth("subscriber", challenge),
                   audio="ima1", sound="gate1", video="jpg1")
        joined = await read(mon, "joined")
        self.assertEqual((joined["slot"], joined["video"]), (str(slot), "jpg1"))
        self.assertEqual((await read(ws, "joined"))["video"], "jpg1")
        return ws

    async def dual(self):
        self.devices = self.sub, Phone()
        self.run_id = nonce()
        self.db.authenticate_owner(self.owner.key, self.db.issue())
        for slot, phone in enumerate(self.devices):
            self.db.trust(phone.key, slot)
        mon = await self.multi_monitor(run=self.run_id)
        return mon, await self.video_join(mon, 0), await self.video_join(mon, 1)

    async def video_probe(self, mon, sub, slot, permit, listen="", watch=""):
        n = nonce()
        mode = "live,0" if listen else "idle,0"
        await send(sub, "probe", nonce=n, permit=permit, listen=listen, sound=mode, watch=watch,
                   signature=self.devices[slot].sign("probe", self.session, n, permit, listen, mode, watch))
        probe = await read(mon, "probe")
        self.assertEqual((probe["slot"], probe["watch"], probe["nonce"]), (str(slot), watch, n))
        return probe

    async def video_reply(self, mon, sub, probe, camera=None):
        n, permit = probe["nonce"], nonce()
        listen, watch = probe["listen"], probe["watch"]
        camera = camera or ("ok" if watch else "idle")
        source = Phone().key if listen else ""
        image = Phone().key if watch and camera in ("ok", "starting") else ""
        report = "-35,400,10,0,0,0,-96"
        sig = self.owner.sign("reply", self.session, n, listen, "ok", permit, source,
                              probe["sound"], report, watch, camera, image)
        await send(mon, "reply", nonce=n, slot=probe["slot"], permit=permit, source=source,
                   mic="ok", sound=report, camera=camera, image=image, signature=sig)
        reply = await read(sub, "reply")
        self.assertEqual((reply["nonce"], reply["image"], reply["signature"]), (n, image, sig))
        self.assertNotIn("slot", reply)
        return permit

    async def grant(self, mon, sub, slot, permit="", listen="", watch="", camera=None):
        probe = await self.video_probe(mon, sub, slot, permit, listen, watch)
        return await self.video_reply(mon, sub, probe, camera)

    @staticmethod
    def fragment(counter=1, index=0, total=1, size=337):
        # The default deliberately matches the length of one audio packet.
        return bytes((0x56, index, total)) + counter.to_bytes(4, "big") + bytes(4 + size)

    async def test_independent_video_audio_and_stop_confirmations(self):
        mon, a, b = await self.dual()
        picture, audio = self.fragment(), bytes(348)
        for prefix in (b"\x00", b"\x01"):
            await mon.send(prefix + picture)
            await mon.send(prefix + audio)
        first = await self.grant(mon, a, 0)
        second = await self.grant(mon, b, 1)
        first = await self.grant(mon, a, 0, first, watch=Phone().key, camera="starting")
        second = await self.grant(mon, b, 1, second, listen=Phone().key)
        await mon.send(b"\x00" + audio)
        await mon.send(b"\x01" + picture)
        await mon.send(b"\x00" + picture)
        await mon.send(b"\x01" + audio)
        self.assertEqual(await asyncio.wait_for(a.recv(), 1), picture)
        self.assertEqual(await asyncio.wait_for(b.recv(), 1), audio)
        await mon.send(b"\x00" + picture)  # Do not replay a frame.
        for part in (self.fragment(2, 0, 2, 2000), self.fragment(2, 1, 2, 1)):
            await mon.send(b"\x00" + part)
            self.assertEqual(await asyncio.wait_for(a.recv(), 1), part)
        probes = []
        for slot, (sub, permit) in enumerate(((a, first), (b, second))):
            probe = await self.video_probe(mon, sub, slot, permit)
            await self.video_reply(mon, sub, probe)
            probes.append(probe["nonce"])
        sigs = [self.owner.sign("close", "ended", self.session, n) for n in probes]
        await send(mon, "stop", nonce=probes[0], signature=sigs[0], nonce2=probes[1], signature2=sigs[1])
        for sub, n, sig in zip((a, b), probes, sigs):
            self.assertEqual(await read(sub, "ended"), dict(type="ended", nonce=n, signature=sig))
            await self.denied(sub)

    async def test_watch_change_error_and_expiry_cut_only_video(self):
        mon, a, b = await self.dual()
        permit = await self.grant(mon, a, 0)
        first, next_watch, listen = Phone().key, Phone().key, Phone().key
        permit = await self.grant(mon, a, 0, permit, listen, first)
        probe = await self.video_probe(mon, a, 0, permit, listen, next_watch)
        await mon.send(b"\x00" + self.fragment())
        await mon.send(b"\x00" + bytes(348))
        self.assertEqual(await asyncio.wait_for(a.recv(), 1), bytes(348))
        permit = await self.video_reply(mon, a, probe, camera="error")
        await mon.send(b"\x00" + self.fragment())
        with patch("standby.LEASE", 0):
            permit = await self.grant(mon, a, 0, permit, watch=next_watch)
        await mon.send(b"\x00" + self.fragment())
        await self.grant(mon, a, 0, permit)
        await self.grant(mon, b, 1)

    async def test_invalid_watch_and_unsigned_change_remove_only_the_sender(self):
        mon, a, b = await self.dual()
        second = await self.grant(mon, b, 1)
        for permit, signed in (("", True), (second, True), (None, False)):
            if permit is None:
                permit = await self.grant(mon, a, 0)
            n, key = nonce(), Phone().key
            await send(a, "probe", nonce=n, permit=permit, listen="", sound="idle,0", watch=key,
                       signature=self.sub.sign("probe", self.session, n, permit, "", "idle,0", key if signed else ""))
            await self.denied(a)
            self.assertEqual((await read(mon, "left"))["slot"], "0")
            second = await self.grant(mon, b, 1, second)
            a = await self.video_join(mon, 0)

    async def test_monitor_handoff_drops_both_grants_and_preserves_pairings(self):
        mon, a, b = await self.dual()
        for slot, ws in enumerate((a, b)):
            permit = await self.grant(mon, ws, slot)
            await self.grant(mon, ws, slot, permit, Phone().key, Phone().key)
        new = await self.multi_monitor(run=self.run_id, sequence=1)
        for old in (mon, a, b):
            await self.denied(old)
        for slot in (1, 0):
            ws = await self.video_join(new, slot)
            await new.send(bytes([slot]) + self.fragment())
            await new.send(bytes([slot]) + bytes(348))
            await self.grant(new, ws, slot)

    async def test_restart_with_active_streams_requires_fresh_grants_for_both_viewers(self):
        mon, first, second = await self.dual()
        for slot, sub in enumerate((first, second)):
            permit = await self.grant(mon, sub, slot)
            await self.grant(mon, sub, slot, permit, Phone().key, Phone().key)
        # Terminate the live worker with the sockets open, like a Pi restart.
        old = self.session
        self.server.should_exit = True
        await asyncio.wait_for(self.task, 5)
        for ws in (first, second, mon):
            await self.denied(ws)
        await self.start_server()
        for phone in self.devices:
            ws, challenge = await self.open()
            await send(ws, "auth", **phone.auth("subscriber", challenge), resume="1", audio="ima1")
            await self.denied(ws)
            self.assertEqual(ws.close_code, 1013)
        mon = await self.multi_monitor(run=self.run_id, sequence=1)
        self.assertNotEqual(old, self.session)
        for slot in (1, 0):
            sub = await self.video_join(mon, slot)
            await mon.send(bytes([slot]) + self.fragment())
            await mon.send(bytes([slot]) + bytes(348))
            permit = await self.grant(mon, sub, slot)
            await self.grant(mon, sub, slot, permit, Phone().key, Phone().key)
            await mon.send(bytes([slot]) + bytes(348))
            self.assertEqual(await asyncio.wait_for(sub.recv(), 3), bytes(348))

    async def test_power_needs_negotiation_and_a_signed_in_range_value(self):
        self.devices = self.sub, Phone()
        self.db.authenticate_owner(self.owner.key, self.db.issue())
        for slot, device in enumerate(self.devices):
            self.db.trust(device.key, slot)
        for actual, signed in [("101,0", "101,0"), ("40,0", "40,1")]:
            mon = await self.multi_monitor(power=True)
            older = await self.video_join(mon, 1)
            await self.grant(mon, older, 1)
            sub, challenge = await self.open()
            await send(sub, "auth", **self.sub.auth("subscriber", challenge),
                       audio="ima1", sound="gate1", video="jpg1", power="battery1")
            for ws in (mon, sub):
                self.assertEqual((await read(ws, "joined"))["power"], "battery1")
            permit = ""
            for power in ("unknown", "75,1", "20,0", actual):
                probe = await self.video_probe(mon, sub, 0, permit)
                permit = nonce()
                report = "-35,400,10,0,0,0,-96"
                n = probe["nonce"]
                sig = self.owner.sign("reply", self.session, n, "", "ok", permit, "",
                                      "idle,0", report, "", "idle", "", signed if power == actual else power)
                await send(mon, "reply", nonce=n, slot="0", permit=permit, source="", mic="ok",
                           sound=report, camera="idle", image="", power=power, signature=sig)
                if power == actual:
                    await self.denied(sub)
                    await self.denied(mon)
                else:
                    self.assertEqual((await read(sub, "reply"))["power"], power)

    async def test_blocked_video_never_stalls_the_other_viewer_or_floods_warnings(self):
        from standby import WebSocket
        mon, a, b = await self.dual()
        for slot, ws in enumerate((a, b)):
            permit = await self.grant(mon, ws, slot)
            await self.grant(mon, ws, slot, permit, Phone().key, Phone().key)
        original = WebSocket.send_bytes
        entered = asyncio.Event()
        stalled = self.fragment(size=50)

        async def send_with_stall(ws, data):
            if data == stalled:
                entered.set()
                await asyncio.Event().wait()
            await original(ws, data)

        with patch.object(WebSocket, "send_bytes", send_with_stall):
            await mon.send(b"\x00" + stalled)
            await asyncio.wait_for(entered.wait(), 1)
            await mon.send(b"\x01" + self.fragment())
            await mon.send(b"\x01" + bytes(348))
            packets = [await asyncio.wait_for(b.recv(), 1) for _ in range(2)]
            self.assertCountEqual(packets, [self.fragment(), bytes(348)])
            self.assertEqual((await read(mon, "congested"))["slot"], "0")
            stalled = self.fragment(2, size=50)
            await mon.send(b"\x00" + stalled)
            await mon.send(b"\x00" + bytes(348))
            self.assertEqual(await asyncio.wait_for(a.recv(), 1), bytes(348))
            await b.close()
            self.assertEqual((await read(mon, "left"))["slot"], "1")

    async def test_queued_media_cannot_follow_a_new_grant_or_survive_revoke(self):
        from types import SimpleNamespace
        from standby import Session, Viewer

        class Sink:
            headers = {}
            state = SimpleNamespace(audio=True, sound=True, video=True, multi=True)

            def __init__(self):
                self.sent = asyncio.Queue()
                self.blocked = asyncio.Event()
                self.release = asyncio.Event()

            async def send_json(self, msg):
                if msg["type"] == "sound":
                    self.blocked.set()
                    await self.release.wait()
                await self.sent.put(msg["type"])

            async def send_bytes(self, data):
                await self.sent.put(data)

            async def close(self, code):
                await self.sent.put("closed")

        owner, slow = Sink(), Sink()
        self.db.authenticate_owner(self.owner.key, self.db.issue())
        self.db.trust(self.sub.key)
        session = Session(self.db, owner, self.owner.key, self.db.subscribers(), nonce(), None)
        peer = session.peers[0] = Viewer(session, 0, slow)
        self.addCleanup(peer.abort)
        peer.listen, peer.watch, peer.request = Phone().key, Phone().key, "live,0"

        def rotate():
            n = peer.pending_probe = nonce()
            permit, source, image = nonce(), Phone().key, Phone().key
            report = "-35,400,10,0,0,0,-96"
            sig = self.owner.sign("reply", session.id, n, peer.listen, "ok", permit, source,
                                  peer.request, report, peer.watch, "ok", image)
            peer.reply(dict(nonce=n, permit=permit, mic="ok", source=source, sound=report,
                            camera="ok", image=image, signature=sig))

        async def hold_and_enqueue():
            slow.release.clear()
            slow.blocked.clear()
            peer.control("sound")
            await asyncio.wait_for(slow.blocked.wait(), 1)
            peer.frame(bytes(348))
            peer.fragment(self.fragment(2))
            self.assertTrue(peer.blocks and peer.picture)

        async def expect(*items):
            for item in items:
                self.assertEqual(await asyncio.wait_for(slow.sent.get(), 1), item)

        rotate()
        await expect("reply")
        await hold_and_enqueue()
        rotate()
        peer.frame(b"n" * 348)
        peer.fragment(self.fragment(1))
        slow.release.set()
        await expect("sound", "reply", b"n" * 348, self.fragment(1))
        await hold_and_enqueue()
        await session.control(dict(type="revoke", slot="0"))
        slow.release.set()
        await expect("sound", "revoked", "closed")
        self.assertFalse(peer.blocks or peer.picture)
        self.assertIsNone(session.peers[0])
