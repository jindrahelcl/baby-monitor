"""Loopback-only HTTPS fixture for the optional Android client integration test."""
import base64
from datetime import datetime, timedelta, timezone
from ipaddress import ip_address
from pathlib import Path
import socket
import sys
import tempfile

import uvicorn
from cryptography import x509
from cryptography.hazmat.primitives import hashes, serialization as fmt
from cryptography.hazmat.primitives.asymmetric import ec

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from identity import Registry
from standby import create_app


def certificate(directory):
    key = ec.generate_private_key(ec.SECP256R1())
    name = x509.Name([x509.NameAttribute(x509.NameOID.COMMON_NAME, "Loopback test")])
    now = datetime.now(timezone.utc)
    cert = (x509.CertificateBuilder().subject_name(name).issuer_name(name)
            .not_valid_before(now - timedelta(minutes=1)).not_valid_after(now + timedelta(minutes=10))
            .public_key(key.public_key()).serial_number(x509.random_serial_number())
            .add_extension(x509.SubjectAlternativeName([x509.IPAddress(ip_address("127.0.0.1"))]), False)
            .sign(key, hashes.SHA256()))
    (directory / "cert.pem").write_bytes(cert.public_bytes(fmt.Encoding.PEM))
    (directory / "key.pem").write_bytes(key.private_bytes(
        fmt.Encoding.PEM, fmt.PrivateFormat.PKCS8, fmt.NoEncryption()))
    return base64.b64encode(cert.public_bytes(fmt.Encoding.DER)).decode("ascii")


if __name__ == "__main__":
    with tempfile.TemporaryDirectory() as state, socket.socket() as sock:
        sock.bind(("127.0.0.1", 0))
        root = Path(state)
        db = root / "devices.sqlite3"
        ticket = Registry(db).issue()
        (root / "update.apk").write_bytes(b"synthetic release")
        cert = certificate(root)

        class TestServer(uvicorn.Server):
            async def startup(self, sockets=None):
                await super().startup(sockets)
                print(sock.getsockname()[1], ticket, cert, flush=True)

        config = uvicorn.Config(create_app(db), ws="websockets-sansio", log_level="error",
                                ssl_certfile=str(root / "cert.pem"), ssl_keyfile=str(root / "key.pem"))
        TestServer(config).run(sockets=[sock])
