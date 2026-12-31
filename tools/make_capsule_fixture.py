"""Generate disposable interop data for CapsuleTest.crossImplementationFixture.
Run with Python and the cryptography package. No device keys are used.
"""
import base64
import hashlib
import json
import os
from pathlib import Path
import time

from cryptography.hazmat.primitives.asymmetric.x25519 import X25519PrivateKey
from cryptography.hazmat.primitives.ciphers.aead import ChaCha20Poly1305


def b64(data):
    return base64.b64encode(data).decode("ascii")


def dump(data):
    return json.dumps(data, separators=(",", ":"))


receiver = X25519PrivateKey.generate()
sender = X25519PrivateKey.generate()
aad = b"tv-agent-capsule-v1"
now = int(time.time() * 1000)
plain = dump(dict(kind="play", payload={"url": "https://video.invalid/fixture"},
                  created_at=now, expires_at=now + 60000, nonce=b64(os.urandom(16))))
iv = os.urandom(12)
key = hashlib.sha256(sender.exchange(receiver.public_key()) + aad).digest()
ct = ChaCha20Poly1305(key).encrypt(iv, plain.encode(), aad)
envelope = dict(v=1, eph=b64(sender.public_key().public_bytes_raw()), nonce=b64(iv), ct=b64(ct))
fixture = dict(now_ms=now + 500, tv_priv_b64=b64(receiver.private_bytes_raw()),
               tv_pub_b64=b64(receiver.public_key().public_bytes_raw()),
               blob_b64=b64(dump(envelope).encode()), expected_plaintext_json=plain)
with Path("fixture.json").open("x", encoding="utf-8") as out:
    out.write(dump(fixture))
