"""One private installation. Store public keys and a short-lived setup token digest."""
import argparse
import base64
import hashlib
import os
from pathlib import Path
import re
import secrets
import sqlite3
import sys
import time
from contextlib import closing

from cryptography.exceptions import InvalidSignature, UnsupportedAlgorithm
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec


def encode(data):
    return base64.urlsafe_b64encode(data).rstrip(b"=").decode("ascii")


def nonce():
    return encode(secrets.token_bytes(32))


def decode(value):
    if not isinstance(value, str) or not re.fullmatch(r"[a-zA-Z0-9_-]{1,160}", value):
        raise ValueError
    data = base64.urlsafe_b64decode(value + "=" * (-len(value) % 4))
    if encode(data) != value:
        raise ValueError
    return data


def verify(public, signature, *fields):
    der = decode(public)
    if len(der) != 91:
        raise ValueError
    try:
        key = serialization.load_der_public_key(der)
    except UnsupportedAlgorithm:
        raise ValueError from None
    if not isinstance(key, ec.EllipticCurvePublicKey) or not isinstance(key.curve, ec.SECP256R1):
        raise ValueError
    if key.public_bytes(serialization.Encoding.DER, serialization.PublicFormat.SubjectPublicKeyInfo) != der:
        raise ValueError
    try:
        key.verify(decode(signature), "|".join(("BM1", *fields)).encode("ascii"),
                   ec.ECDSA(hashes.SHA256()))
    except InvalidSignature:
        raise ValueError from None


def state_path():
    root = Path(os.environ.get("STATE_DIRECTORY", "/var/lib/baby-monitor"))
    return root / "devices.sqlite3"


class Registry:
    def __init__(self, path):
        self.path = path
        with closing(sqlite3.connect(path)) as db, db:
            db.execute("CREATE TABLE IF NOT EXISTS devices (id INTEGER PRIMARY KEY CHECK(id=1), "
                       "owner TEXT, subscriber TEXT, digest BLOB, expires INTEGER)")
            db.execute("INSERT OR IGNORE INTO devices(id) VALUES(1)")

    def issue(self, *, reset_pairing=False):
        token = nonce()
        with closing(sqlite3.connect(self.path)) as db, db:
            if reset_pairing:
                # The local reset and the new setup ticket commit together.
                db.execute("UPDATE devices SET owner=NULL, subscriber=NULL WHERE id=1")
            result = db.execute("UPDATE devices SET digest=?, expires=? WHERE owner IS NULL",
                                (hashlib.sha256(token.encode()).digest(), int(time.time()) + 300))
            if not result.rowcount:
                raise ValueError("Monitor already enrolled. Setup cannot replace it.")
        return token

    def authenticate_owner(self, key, ticket):
        with closing(sqlite3.connect(self.path)) as db, db:
            db.execute("BEGIN IMMEDIATE")
            owner, subscriber, digest, expires = db.execute(
                "SELECT owner, subscriber, digest, expires FROM devices").fetchone()
            if owner is None:
                if not digest or expires <= time.time() or not secrets.compare_digest(
                        digest, hashlib.sha256(ticket.encode()).digest()):
                    raise ValueError
                db.execute("UPDATE devices SET owner=?, digest=NULL, expires=NULL", (key,))
            elif owner != key or ticket:
                raise ValueError
            return subscriber

    def subscriber(self):
        with closing(sqlite3.connect(self.path)) as db:
            return db.execute("SELECT subscriber FROM devices WHERE id=1").fetchone()[0]

    def trust(self, key):
        with closing(sqlite3.connect(self.path)) as db, db:
            db.execute("UPDATE devices SET subscriber=?", (key,))


if __name__ == "__main__":
    import qrcode
    os.umask(0o077)
    parser = argparse.ArgumentParser(description="Enroll the first monitor. Run on the Pi.")
    parser.add_argument("hostname", help="Dedicated HTTPS hostname without a scheme, port or path")
    parser.add_argument("--reset-pairing", action="store_true",
                        help="Clear the monitor and subscriber before enrollment. Stop the relay first.")
    args = parser.parse_args()
    host = args.hostname.lower()
    if not re.fullmatch(r"(?=.{1,253}$)(?:[a-z0-9][a-z0-9-]{0,62}\.)+[a-z]{2,63}", host):
        parser.error("Use a fully qualified hostname")
    try:
        ticket = Registry(state_path()).issue(reset_pairing=args.reset_pairing)
    except ValueError as exc:
        parser.error(str(exc))
    qr = qrcode.QRCode(border=4)
    qr.add_data(f"BM1|monitor|{host}|{ticket}")
    print("Private setup QR. Scan on the monitor within five minutes and tap Start monitor or Start standby.")
    qr.print_ascii(tty=sys.stdout.isatty(), invert=True)
