#!/usr/bin/env python3
"""Sign the TV Agent module catalog (relay/modules.json) LOCALLY.

Trust model (Kimi review P0.3): the relay must not be the root of trust.
The Ed25519 private key lives ONLY on the owner's build machine
(default: ~/.tv-agent-signing/catalog-signing.key, mode 0600). It is
never copied to the relay, never committed, never printed. The relay
receives only the finished signed envelope (relay/modules.signed.json)
and the agent carries the public key embedded in the APK.

Why per-entry signatures: relay/module_catalog.py FILTERS definitions
per device (engine, min_api, installed apps) and never modifies entry
content. One signature over a whole body cannot survive filtering, so
each body-form entry (the definition without the relay-only "min_api"
filter field) is signed individually. The relay may only include or
exclude whole signed entries; any content change breaks the signature.

Signed payload per entry (UTF-8):
    "tv-agent-catalog-v2\n" + <catalog_version decimal> + "\n" + <entry body_json bytes>
where body_json is the canonical serialization the relay already uses
(json.dumps(..., ensure_ascii=False, separators=(",", ":"), sort_keys=True)).

Ed25519 below is the RFC 8032 reference implementation (public domain),
vendored so this tool has zero third-party dependencies.

Usage:
    sign_catalog.py genkey [--key PATH] [--pub PATH]
    sign_catalog.py sign --version N [--catalog relay/modules.json]
                         [--out relay/modules.signed.json] [--key PATH]
    sign_catalog.py verify [--signed relay/modules.signed.json]
"""
import argparse
import base64
import hashlib
import json
import os
import sys
from pathlib import Path

# ---- RFC 8032 reference Ed25519 (public domain) ----
b = 256
q = 2**255 - 19
l = 2**252 + 27742317777372353535851937790883648493


def _H(m):
    return hashlib.sha512(m).digest()


def _inv(x):
    return pow(x, q - 2, q)


d = -121665 * _inv(121666) % q
I = pow(2, (q - 1) // 4, q)


def _xrecover(y):
    xx = (y * y - 1) * _inv(d * y * y + 1)
    x = pow(xx, (q + 3) // 8, q)
    if (x * x - xx) % q != 0:
        x = (x * I) % q
    if x % 2 != 0:
        x = q - x
    return x


_By = 4 * _inv(5) % q
_B = [_xrecover(_By) % q, _By]


def _edwards(P, Q):
    x1, y1 = P
    x2, y2 = Q
    denom = _inv(1 + d * x1 * x2 * y1 * y2)
    x3 = (x1 * y2 + x2 * y1) * denom
    denom2 = _inv(1 - d * x1 * x2 * y1 * y2)
    y3 = (y1 * y2 + x1 * x2) * denom2
    return [x3 % q, y3 % q]


def _scalarmult(P, e):
    if e == 0:
        return [0, 1]
    Q = _scalarmult(P, e // 2)
    Q = _edwards(Q, Q)
    if e & 1:
        Q = _edwards(Q, P)
    return Q


def _encodeint(y):
    bits = [(y >> i) & 1 for i in range(b)]
    return bytes(sum(bits[i * 8 + j] << j for j in range(8)) for i in range(b // 8))


def _encodepoint(P):
    x, y = P
    bits = [(y >> i) & 1 for i in range(b - 1)] + [x & 1]
    return bytes(sum(bits[i * 8 + j] << j for j in range(8)) for i in range(b // 8))


def _bit(h, i):
    return (h[i // 8] >> (i % 8)) & 1


def _secret_expand(seed):
    h = _H(seed)
    a = 2**(b - 2) + sum(2**i * _bit(h, i) for i in range(3, b - 2))
    return h, a


def ed_publickey(seed32):
    _, a = _secret_expand(seed32)
    return _encodepoint(_scalarmult(_B, a))


def ed_sign(msg, seed32, pub32):
    h, a = _secret_expand(seed32)
    r = _Hint(h[b // 8:b // 4] + msg)
    R = _scalarmult(_B, r)
    S = (r + _Hint(_encodepoint(R) + pub32 + msg) * a) % l
    return _encodepoint(R) + _encodeint(S)


def _Hint(m):
    h = _H(m)
    return sum(2**i * _bit(h, i) for i in range(2 * b))


def _decodeint(s):
    return sum(2**i * _bit(s, i) for i in range(0, b))


def _decodepoint(s):
    y = sum(2**i * _bit(s, i) for i in range(0, b - 1))
    x = _xrecover(y)
    if x & 1 != _bit(s, b - 1):
        x = q - x
    P = [x, y]
    if not _isoncurve(P):
        raise ValueError("point not on curve")
    return P


def _isoncurve(P):
    x, y = P
    return (-x * x + y * y - 1 - d * x * x * y * y) % q == 0


def ed_checkvalid(sig, msg, pub32):
    if len(sig) != b // 4:
        raise ValueError("bad signature length")
    if len(pub32) != b // 8:
        raise ValueError("bad public key length")
    R = _decodepoint(sig[0:b // 8])
    A = _decodepoint(pub32)
    S = _decodeint(sig[b // 8:b // 4])
    if S >= l:
        return False
    h = _Hint(sig[0:b // 8] + pub32 + msg)
    return _scalarmult(_B, S) == _edwards(R, _scalarmult(A, h))


# ---- catalog signing ----

HEADER = b"tv-agent-catalog-v2\n"


def canonical(obj):
    return json.dumps(obj, ensure_ascii=False, separators=(",", ":"), sort_keys=True)


def body_form(definition):
    return {k: v for k, v in definition.items() if k != "min_api"}


def payload(version, body_json):
    return HEADER + str(version).encode() + b"\n" + body_json.encode("utf-8")


def key_id(pub32):
    return "ed25519-" + hashlib.sha256(pub32).hexdigest()[:16]


def cmd_genkey(args):
    key_path = Path(args.key)
    pub_path = Path(args.pub)
    if key_path.exists():
        print(f"refusing to overwrite existing key: {key_path}", file=sys.stderr)
        return 1
    key_path.parent.mkdir(parents=True, exist_ok=True)
    seed = os.urandom(32)
    fd = os.open(key_path, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
    with os.fdopen(fd, "wb") as f:
        f.write(seed)
    pub = ed_publickey(seed)
    pub_path.write_text(json.dumps({
        "key_id": key_id(pub),
        "public_key_hex": pub.hex(),
        "public_key_base64": base64.b64encode(pub).decode(),
    }, indent=1) + "\n")
    print("key_id:", key_id(pub))
    print("public_key_hex:", pub.hex())
    print("private key written to", key_path, "(mode 0600, value not shown)")
    return 0


def load_key(args):
    seed = Path(args.key).read_bytes()
    if len(seed) != 32:
        raise SystemExit(f"private key must be 32 bytes: {args.key}")
    return seed, ed_publickey(seed)


def cmd_sign(args):
    seed, pub = load_key(args)
    definitions = json.loads(Path(args.catalog).read_text(encoding="utf-8"))
    if not isinstance(definitions, list) or len(definitions) > 24:
        raise SystemExit("catalog must be a list of at most 24 definitions")
    entries = []
    for definition in definitions:
        body_json = canonical(body_form(definition))
        sig = ed_sign(payload(args.version, body_json), seed, pub)
        if not ed_checkvalid(sig, payload(args.version, body_json), pub):
            raise SystemExit("internal self-check failed")
        entries.append({
            "def": definition,
            "body_json": body_json,
            "sig": base64.b64encode(sig).decode(),
        })
    envelope = {
        "v": 2,
        "catalog_version": args.version,
        "key_id": key_id(pub),
        "entries": entries,
    }
    Path(args.out).write_text(json.dumps(envelope, ensure_ascii=False, indent=1) + "\n",
                               encoding="utf-8")
    print(f"signed {len(entries)} entries, catalog_version={args.version}, "
          f"key_id={key_id(pub)} -> {args.out}")
    return 0


def cmd_verify(args):
    envelope = json.loads(Path(args.signed).read_text(encoding="utf-8"))
    pub = bytes.fromhex(json.loads(Path(args.pub).read_text())["public_key_hex"])
    if envelope.get("key_id") != key_id(pub):
        print("key_id mismatch", file=sys.stderr)
        return 1
    version = envelope["catalog_version"]
    for entry in envelope["entries"]:
        body_json = entry["body_json"]
        if canonical(body_form(entry["def"])) != body_json:
            print("body_json does not match def", file=sys.stderr)
            return 1
        sig = base64.b64decode(entry["sig"])
        if not ed_checkvalid(sig, payload(version, body_json), pub):
            print("BAD signature for", entry["def"].get("id"), file=sys.stderr)
            return 1
    print(f"all {len(envelope['entries'])} signatures valid, "
          f"catalog_version={version}, key_id={envelope['key_id']}")
    return 0


def main():
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("--key", default=str(Path.home() / ".tv-agent-signing" / "catalog-signing.key"))
    ap.add_argument("--pub", default=str(Path.home() / ".tv-agent-signing" / "catalog-signing.pub.json"))
    sub = ap.add_subparsers(dest="cmd", required=True)
    sub.add_parser("genkey")
    s = sub.add_parser("sign")
    s.add_argument("--version", type=int, required=True)
    s.add_argument("--catalog", default="relay/modules.json")
    s.add_argument("--out", default="relay/modules.signed.json")
    v = sub.add_parser("verify")
    v.add_argument("--signed", default="relay/modules.signed.json")
    args = ap.parse_args()
    if args.cmd == "genkey":
        return cmd_genkey(args)
    if args.cmd == "sign":
        return cmd_sign(args)
    return cmd_verify(args)


if __name__ == "__main__":
    raise SystemExit(main())
