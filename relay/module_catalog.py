"""Compatible module offers, never a remote instruction to activate them.

Two catalog sources:
- modules.json (unsigned, legacy): the packet is {"v": 1, body, sha256}.
- modules.signed.json (preferred when present): a locally signed envelope
  produced by tools/sign_catalog.py. The Ed25519 private key never lives
  on the relay; the relay can only include or exclude whole signed
  entries, never alter one. The packet keeps "v": 1 and the same body /
  sha256, and ADDS catalog_version, key_id and per-entry "sigs" — so an
  agent that predates signature support (<= 0.3.2) keeps working
  unchanged, while a verifying agent (0.3.4+) enforces the signatures
  and the monotonic catalog_version (anti-rollback). If the signed
  envelope is present but malformed, offer() fails closed (None):
  a broken signature chain must not silently downgrade to unsigned.
"""
import hashlib
import json
from pathlib import Path

CATALOG = Path(__file__).with_name("modules.json")
SIGNED = Path(__file__).with_name("modules.signed.json")


def _select(report, definitions):
    """Filter definitions for a device report; returns body-form dicts
    (without the relay-only min_api field) or None on bad input."""
    engines = report.get("module_engines")
    api = report.get("api_level")
    apps = report.get("launchable_apps")
    if not isinstance(engines, list) or type(api) is not int or not isinstance(apps, list):
        return None
    installed = {app for app in apps if isinstance(app, str)}
    available = []
    for item in definitions:
        if item["engine"] not in engines or api < item["min_api"]:
            continue
        if item["engine"] == "shelf":
            if "home" not in engines or not installed.intersection(item["packages"]):
                continue
        available.append({k: v for k, v in item.items() if k != "min_api"})
    return available


def _canonical(obj):
    return json.dumps(obj, ensure_ascii=False, separators=(",", ":"), sort_keys=True)


def _offer_signed(report):
    """Offer from the signed envelope, or None (also None when the file
    exists but is invalid — fail closed, no unsigned fallback)."""
    try:
        if SIGNED.stat().st_size > 262144:
            return None
        envelope = json.loads(SIGNED.read_text(encoding="utf-8"))
        if not isinstance(envelope, dict) or envelope.get("v") != 2:
            return None
        version = envelope.get("catalog_version")
        key_id = envelope.get("key_id")
        entries = envelope.get("entries")
        if type(version) is not int or version <= 0 or not isinstance(key_id, str) \
                or not isinstance(entries, list) or len(entries) > 24:
            return None
        definitions = []
        signed_by_id = {}
        for entry in entries:
            definition = entry["def"]
            body_json = entry["body_json"]
            sig = entry["sig"]
            if not isinstance(body_json, str) or not isinstance(sig, str):
                return None
            if _canonical({k: v for k, v in definition.items() if k != "min_api"}) != body_json:
                return None
            if definition["id"] in signed_by_id:
                return None
            definitions.append(definition)
            signed_by_id[definition["id"]] = (body_json, sig)
        available = _select(report, definitions)
        if available is None:
            return None
        body_parts = []
        sigs = []
        for item in available:
            body_json, sig = signed_by_id[item["id"]]
            body_parts.append(body_json)
            sigs.append(sig)
        body = "[" + ",".join(body_parts) + "]"
        raw = body.encode()
        if len(raw) > 32768:
            return None
        return body, hashlib.sha256(raw).hexdigest(), {
            "catalog_version": version, "key_id": key_id, "sigs": sigs}
    except (OSError, ValueError, TypeError, KeyError, RecursionError):
        return None


def offer(report, have=""):
    if not isinstance(report, dict) or report.get("module_api") != 1:
        return None
    if SIGNED.exists():
        got = _offer_signed(report)
        if got is None:
            return None
        body, checksum, extra = got
        if checksum == have:
            return None
        return {"v": 1, "body": body, "sha256": checksum, **extra}
    engines = report.get("module_engines")
    api = report.get("api_level")
    apps = report.get("launchable_apps")
    if not isinstance(engines, list) or type(api) is not int or not isinstance(apps, list):
        return None
    try:
        if CATALOG.stat().st_size > 65536:
            return None
        definitions = json.loads(CATALOG.read_text(encoding="utf-8"))
        if not isinstance(definitions, list) or len(definitions) > 24:
            return None
        available = _select(report, definitions)
        if available is None:
            return None
        body = _canonical(available)
        raw = body.encode()
        if len(raw) > 32768:
            return None
    except (OSError, ValueError, TypeError, KeyError, RecursionError):
        return None
    checksum = hashlib.sha256(raw).hexdigest()
    if checksum == have:
        return None
    return {"v": 1, "body": body, "sha256": checksum}
