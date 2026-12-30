#!/usr/bin/env python3
"""TV Agent relay: WSS/WS endpoint for TV agents + HTTP API for Muse.

One process, aiohttp only. Device registry in devices.json (token per device).
No offline queue: a command to an offline device returns device_offline.

Protocol (JSON):
  agent -> relay : {"type":"hello","device_id":...,"name":...,"model":...,"token":...}
  relay -> agent : {"type":"hello_ok"} | {"type":"error","error":"bad_token"}
  agent -> relay : {"type":"ping"}            relay -> agent: {"type":"pong"}
  relay -> agent : {"id":...,"action":...,"args":{...}}
  agent -> relay : {"id":...,"ok":true,"result":{...}} | {"id":...,"ok":false,"error":...}

HTTP API:
  GET  /devices           -> {"protocol_version":"1.1","devices":[{...,health}]}
  POST /cmd {device, action, args, cmd_id?, ttl_ms?} -> agent reply verbatim
                           (waits, timeout); journaled, idempotent by cmd_id
  GET  /cmd_status/<cmd_id> -> journal record for a command (protocol 1.1)
  POST /capsule {device, blob, ttl_ms?, cmd_id?} -> one-shot delivery of an
                           opaque encrypted intent capsule to an online
                           agent as action capsule.deliver (relay 0.3.4);
                           journaled like /cmd, blob never stored or logged
  POST /admin/token {device_id, name} -> {device_id, token}  (CLI/local use)
  GET /devices and POST /cmd require header X-Api-Key matching the
  RELAY_API_KEY environment variable; missing/wrong key -> 401.
  Guest keys (guests.json) additionally carry optional command scopes
  and an expiry (relay 0.3.5): a guest whose scopes list does not cover
  an action's scope gets 403 scope_denied, an expired guest gets 403
  guest_expired, and every journal record names its caller (master or
  guest:<name>); denials are journaled with status denied. Guests
  without a scopes field keep the legacy all-scopes behaviour.
  The agent WebSocket path (/ws) is unchanged and uses per-device tokens.

Self-update (see PROTOCOL.md "Self-update"):
  GET  /agent/update.json  header X-Device-Token (any registered device)
                           -> published manifest or 404 no_update_published
  GET  /agent/app.apk      same token -> published APK file
  POST /admin/publish_update  X-Api-Key; multipart (file, versionCode,
                           versionName) or raw APK body + query params;
                           stores APK + manifest atomically in update/
  GET  /d/<slug>/app-tv1.apk  one-time transition delivery: unguessable
                           slug path (stored in update/transition.slug),
                           no headers; serves the same published APK.
  Agent WS messages {"type":"event","name":...,"data":{...}} are logged.

Screenshots (ui.shot, agent 0.2.9+):
  POST /agent/shot         header X-Device-Token -> stores the JPEG body
                           as that device's last shot in shots/<device_id>.jpg
  GET  /api/shot/<device_id>  X-Api-Key -> image/jpeg, or 404 no_shot
Run:  .venv/bin/python relay.py --port 8765
"""
import argparse, asyncio, base64, collections, hashlib, html, io, json, os, re, secrets, sys, time, uuid, zipfile
import urllib.request as _urlreq
from aiohttp import web
from memory_gate import MemoryGate, error as memory_error
from module_catalog import offer as module_offer

BASE = os.path.dirname(os.path.abspath(__file__))

# SeasonVar catalog service (module "seasonvar", agent 0.4.1): a separate
# server-side process holding the seasonvar.ru session (guest, or the
# owner's Premium account once he connects it there). The relay proxies
# seasonvar.* data commands to it; the TV never sees the site or cookies.
SEASONVAR_URL = os.environ.get("SEASONVAR_URL", "http://seasonvar:8891")


def seasonvar_api(path, params=None, timeout=30):
    """One blocking GET to the SeasonVar service; returns parsed JSON or
    raises. Runs in a thread via asyncio.to_thread at call sites."""
    url = SEASONVAR_URL.rstrip("/") + path
    if params:
        url += "?" + "&".join(
            "%s=%s" % (re_quote(k), re_quote(str(v)))
            for k, v in params.items() if v is not None)
    req = _urlreq.Request(url, headers={"User-Agent": "tv-relay-seasonvar/1"})
    try:
        with _urlreq.urlopen(req, timeout=timeout) as r:
            return json.loads(r.read().decode("utf-8", "replace"))
    except Exception as e:
        # The service answers errors as JSON too (e.g. 403
        # session_required for /api/resume as guest): surface its body
        # instead of masking it as a transport failure.
        body = getattr(e, "read", None)
        if body is not None:
            try:
                data = json.loads(body().decode("utf-8", "replace"))
                if isinstance(data, dict):
                    data.setdefault("_status", getattr(e, "code", 502))
                    return data
            except Exception:
                pass
        raise


def re_quote(s):
    import urllib.parse as _up
    return _up.quote(s, safe="")


REGISTRY = os.path.join(BASE, "devices.json")
GUESTS_FILE = os.path.join(BASE, "guests.json")


_guests_cache = (None, None, None, [])


def atomic_write_bytes(path, data: bytes):
    tmp = path + ".tmp"
    with open(tmp, "wb") as f:
        f.write(data)
        f.flush()
        os.fsync(f.fileno())
    os.replace(tmp, path)


def atomic_write_json(path, obj, indent=1):
    raw = json.dumps(obj, indent=indent, ensure_ascii=False).encode("utf-8")
    atomic_write_bytes(path, raw)


DEVICE_ID_RE = re.compile(r"^[a-zA-Z0-9][a-zA-Z0-9._-]{0,63}$")


def is_valid_device_id(did):
    return isinstance(did, str) and bool(DEVICE_ID_RE.fullmatch(did)) and ".." not in did


def safe_shot_path(device_id):
    if not is_valid_device_id(device_id):
        return None
    root = os.path.realpath(SHOTS_DIR)
    candidate = os.path.realpath(os.path.join(root, device_id + ".jpg"))
    if not candidate.startswith(root + os.sep):
        return None
    return candidate


def load_guests():
    global _guests_cache
    try:
        st = os.stat(GUESTS_FILE)
        key = (GUESTS_FILE, st.st_mtime_ns, st.st_size)
        if _guests_cache[:3] == key:
            return _guests_cache[3]
        with open(GUESTS_FILE) as f:
            data = json.load(f)
        result = data if isinstance(data, list) else []
        _guests_cache = (*key, result)
        return result
    except Exception:
        return []


def save_guests(guests):
    global _guests_cache
    atomic_write_json(GUESTS_FILE, guests, indent=1)
    _guests_cache = (None, None, None, [])


def find_guest(key):
    """Guest entry for a raw API key, or None. Keys are stored as sha256
    hashes only; revoked or expired entries do not authenticate."""
    guest, _state = lookup_guest(key)
    return guest


def lookup_guest(key):
    """Resolve a raw API key to (guest, state): state is "ok" for a live
    guest, "expired" when the key matches an entry whose expires_at has
    passed (the middleware answers 403 guest_expired, not a bare 401, so
    the caller can tell a dead key from a wrong one), and (None, None)
    for unknown or revoked keys. guests.json is re-read on every call,
    so edits (new guest, revocation, expiry, scopes) take effect on the
    next request without a relay restart."""
    if not key:
        return None, None
    digest = hashlib.sha256(key.encode()).hexdigest()
    for g in load_guests():
        if g.get("revoked"):
            continue
        if secrets.compare_digest(digest, str(g.get("sha256") or "")):
            exp = g.get("expires_at")
            if exp and time.time() > exp:
                return g, "expired"
            return g, "ok"
    return None, None


def guest_allows(guest, device_id):
    devices = (guest or {}).get("devices") or []
    return "*" in devices or device_id in devices


# ---------- guest command scopes (relay 0.3.5, P0-3) ----------
# Fixed scope dictionary. Every protocol action maps to exactly one
# scope; admin actions are master-only and no guest scope grants them.
SCOPES = ("volume", "media", "launch", "navigation", "input",
          "observe", "screenshot", "capsule")

ACTION_SCOPES = {
    "volume.set": "volume", "volume.up": "volume",
    "volume.down": "volume", "volume.mute": "volume",
    "media.status": "media", "media.play": "media", "media.stop": "media",
    "media.play_pause": "media", "media.next": "media", "media.prev": "media",
    "app.launch": "launch", "app.youtube_search": "launch",
    "key.home": "navigation", "key.back": "navigation",
    "key.dpad": "navigation",
    "nav.up": "navigation", "nav.down": "navigation",
    "nav.left": "navigation", "nav.right": "navigation",
    "nav.ok": "navigation", "nav.tap": "navigation",
    "ui.click": "navigation", "ui.scroll": "navigation",
    "screen.off": "navigation",
    "home.show": "navigation", "home.move": "navigation",
    "ui.type": "input", "input.text": "input",
    "device.state": "observe", "device.apps": "observe",
    "ui.tree": "observe",
    "knowledge.read": "observe", "knowledge.finish": "observe",
    "home.status": "observe",
    "seasonvar.status": "observe", "seasonvar.updates": "observe",
    "seasonvar.search": "observe", "seasonvar.card": "observe",
    "seasonvar.catalog": "observe", "seasonvar.filters": "observe",
    "seasonvar.soon": "observe",
    "seasonvar.resume": "observe", "seasonvar.play": "media",
    "ui.shot": "screenshot", "screen.shot": "screenshot",
    "device.screenshot": "screenshot",
    "capsule.deliver": "capsule",
    # Admin: agent self-update and on-device module management are the
    # owner's own operations; knowledge.append writes the device memory.
    "knowledge.append": "admin",
    "home.enable": "admin", "home.disable": "admin",
    "home.set_layout": "admin", "home.get_layout": "admin",
    "home.request_role": "admin",
    "media.enable": "admin", "media.disable": "admin",
}

ADMIN_PREFIXES = ("update.", "module.")


def scope_for_action(action):
    """Scope name for a protocol action, "admin" for master-only
    actions, or None for an action the relay does not know (guests are
    denied unknown actions fail-closed; the master key is not limited
    by scopes at all)."""
    if action.startswith(ADMIN_PREFIXES):
        return "admin"
    return ACTION_SCOPES.get(action)


def guest_scopes(guest):
    """The guest's scope list, or None for a legacy entry without the
    scopes field (legacy semantics: every scope, exactly as before
    relay 0.3.5 — existing guests do not change behaviour)."""
    scopes = (guest or {}).get("scopes")
    return scopes if isinstance(scopes, list) else None


def guest_allows_scope(guest, scope):
    if scope == "admin":
        return False
    scopes = guest_scopes(guest)
    if scopes is None:
        # Legacy guest: no scopes field. The pre-0.3.5 model had no
        # separate screenshot flag in code — the screenshot was bounded
        # by device scope alone — so legacy keeps every scope; an
        # explicit screenshot/can_screenshot=false in the entry is
        # still honoured if an operator ever set one.
        if scope == "screenshot" and (guest.get("screenshot") is False
                                      or guest.get("can_screenshot") is False):
            return False
        return True
    return scope in scopes


def caller_name(guest):
    """Journal identity of the caller: "master" or "guest:<name>"
    (falling back to a hash prefix for unnamed legacy entries)."""
    if guest is None:
        return "master"
    name = guest.get("name")
    if name:
        return "guest:" + str(name)
    return "guest:" + str(guest.get("sha256") or "")[:8]


PAIRINGS_FILE = os.path.join(BASE, "pairings.json")
PAIRING_TTL = 600
MAX_PAIRINGS = 64
MAX_PAIR_CAPS_BYTES = 32 * 1024
MAX_JSON_BODY = 256 * 1024
MAX_SHOT_BODY = 8 * 1024 * 1024
EVENTS_LOG_MAX_BYTES = 2 * 1024 * 1024
MAX_EVENT_LINE_BYTES = 4096


def prune_pairings(pairings, now=None):
    now = time.time() if now is None else now
    dead = []
    for k, rec in pairings.items():
        if not isinstance(rec, dict):
            dead.append(k)
            continue
        age = now - float(rec.get("created_at") or 0)
        if age > PAIRING_TTL or (rec.get("delivered") and age > 60):
            dead.append(k)
    for k in dead:
        pairings.pop(k, None)
    return bool(dead)


def load_pairings():
    try:
        with open(PAIRINGS_FILE) as f:
            data = json.load(f)
        return data if isinstance(data, dict) else {}
    except Exception:
        return {}


def save_pairings(pairings):
    atomic_write_json(PAIRINGS_FILE, pairings, indent=1)


class RateLimiter:
    def __init__(self, max_keys=1024):
        self.buckets = {}
        self.max_keys = max_keys

    def allow(self, bucket, key, limit, window_s=60.0):
        now = time.monotonic()
        bkey = (bucket, key)
        if len(self.buckets) >= self.max_keys and bkey not in self.buckets:
            stale = [k for k, q in self.buckets.items() if not q or now - q[-1] > window_s]
            for k in stale:
                self.buckets.pop(k, None)
            if len(self.buckets) >= self.max_keys:
                self.buckets.pop(next(iter(self.buckets)))
        q = self.buckets.get(bkey)
        if q is None:
            q = collections.deque()
            self.buckets[bkey] = q
        while q and now - q[0] > window_s:
            q.popleft()
        if len(q) >= limit:
            return False
        q.append(now)
        return True


def client_ip(request):
    xff = request.headers.get("X-Forwarded-For") or ""
    if xff:
        return xff.split(",")[0].strip()[:64]
    return (request.remote or "unknown")[:64]


async def read_bytes_capped(request, limit):
    cl = request.content_length
    if cl is not None and cl > limit:
        raise web.HTTPRequestEntityTooLarge(max_size=limit, actual_size=cl)
    chunks = []
    total = 0
    async for chunk in request.content.iter_chunked(65536):
        total += len(chunk)
        if total > limit:
            raise web.HTTPRequestEntityTooLarge(max_size=limit, actual_size=total)
        chunks.append(chunk)
    return b"".join(chunks)


async def read_json_capped(request, limit=MAX_JSON_BODY):
    raw = await read_bytes_capped(request, limit)
    return json.loads(raw.decode("utf-8"))


def _clean_log_field(value, max_len=80):
    s = re.sub(r"[\x00-\x1f\x7f]+", " ", str(value or ""))
    return s[:max_len]


def log_event_line(line):
    clean = re.sub(r"[\r\n]+", " ", line)[:MAX_EVENT_LINE_BYTES]
    print(clean, flush=True)
    try:
        if os.path.exists(EVENTS_LOG) and os.path.getsize(EVENTS_LOG) > EVENTS_LOG_MAX_BYTES:
            os.replace(EVENTS_LOG, EVENTS_LOG + ".1")
        with open(EVENTS_LOG, "a") as f:
            f.write(clean + "\n")
    except Exception:
        pass


PAYLOAD_FILE = os.path.join(BASE, "payload.json")
UPDATE_DIR = os.path.join(BASE, "update")
SHOTS_DIR = os.path.join(BASE, "shots")
EVENTS_LOG = os.path.join(BASE, "update-events.log")
CMD_TIMEOUT = 15.0
SHOT_CMD_TIMEOUT = 30.0
UPDATE_CMD_TIMEOUT = 60.0
PROTOCOL_VERSION = "1.1"
COMMANDS_LOG = os.path.join(BASE, "commands.jsonl")
COMMANDS_KEEP = 2000
CAPSULE_MAX_BLOB_BYTES = 16 * 1024      # decoded blob limit for POST /capsule
CAPSULE_MAX_TTL_MS = 300000             # 5 minutes, matches the in-capsule expiry cap

def build_profile(report):
    """Server-side device profile, derived ONLY from the agent's raw self-report.
    The agent stays a thin executor; all adaptation logic lives here, on the
    server, so it can evolve without ever updating the APK on the TVs.
    No brand branching and no external model databases (stage 2)."""
    if not isinstance(report, dict):
        return None
    api = report.get("api_level") or 0
    apps = report.get("launchable_apps") or []
    streams = report.get("audio_streams") or []
    screen = report.get("screen") or {}
    width = screen.get("width") or 0
    health = report.get("a11y")
    a11y = (bool(health.get("service_connected") and health.get("control_ok"))
            if isinstance(health, dict) else bool(report.get("accessibility_enabled")))
    actions = ["device.state", "device.apps", "app.launch", "app.youtube_search",
               "media.status", "update.check",
               "knowledge.read", "knowledge.append"]
    if isinstance(report.get("capsule_pubkey"), str) and report.get("capsule_pubkey"):
        actions += ["capsule.deliver"]
    enabled = report.get("active_modules")
    if report.get("module_api") != 1 or (isinstance(enabled, list) and "media" in enabled):
        actions += ["media.play", "media.stop"]
    if report.get("module_api") == 1:
        actions += ["home.status"]
        if isinstance(enabled, list) and "home" in enabled:
            actions += ["home.show", "home.move", "home.get_layout",
                        "home.set_layout", "home.request_role"]
        if isinstance(enabled, list) and "seasonvar" in enabled:
            actions += ["seasonvar.status", "seasonvar.updates",
                        "seasonvar.search", "seasonvar.card",
                        "seasonvar.catalog", "seasonvar.filters",
                        "seasonvar.soon",
                        "seasonvar.play", "seasonvar.resume"]
    if "music" in streams:
        actions += ["volume.set", "volume.up", "volume.down", "volume.mute",
                    "media.play_pause", "media.next", "media.prev"]
    if a11y:
        actions += ["key.home", "key.back"]
        if api >= 28:
            actions += ["screen.off"]
        actions += ["ui.tree", "ui.click", "ui.scroll", "ui.type",
                    "nav.up", "nav.down", "nav.left", "nav.right",
                    "nav.ok", "nav.tap"]
        if api >= 30:
            actions += ["ui.shot"]
    return {
        "supported_actions": actions,
        "volume_stream": "music" if "music" in streams else None,
        "needs_accessibility_for": ["key.home", "key.back", "screen.off",
                                    "ui.tree", "ui.click", "ui.scroll", "ui.type", "ui.shot",
                                    "nav.up", "nav.down", "nav.left", "nav.right", "nav.ok", "nav.tap"],
        "accessibility_ok": a11y,
        "screen_class": "uhd" if width >= 3840 else ("fhd" if width >= 1920 else "hd" if width >= 1280 else "sd"),
        "youtube_search_via_deeplink": True,
        "youtube_app_installed": "com.google.android.youtube.tv" in apps or "com.google.android.youtube" in apps,
        "launchable_app_count": len(apps),
    }

def device_health(entry, online):
    """Protocol 1.1 device health, derived ONLY from the stored self-report
    (capabilities/profile the agent already sends in hello / device.state)
    plus the live connection state. The relay stops equating "socket open"
    with "device is controllable": an online device whose accessibility
    service is down is degraded, with the affected primitives named."""
    profile = entry.get("profile")
    caps = entry.get("capabilities")
    if profile is None and isinstance(caps, dict):
        profile = build_profile(caps)
    actions = None
    if isinstance(profile, dict) and isinstance(profile.get("supported_actions"), list):
        actions = set(profile["supported_actions"])

    def prim(names):
        if not online:
            return "unavailable"
        if actions is None:
            return "unknown"
        return "available" if any(n in actions for n in names) else "unavailable"

    if not online:
        accessibility = "unavailable"
    elif not isinstance(profile, dict):
        accessibility = "unknown"
    else:
        accessibility = "available" if profile.get("accessibility_ok") else "unavailable"
    primitives = {
        "accessibility": accessibility,
        "screenshot": prim(["ui.shot"]),
        "home_keys": prim(["key.home", "key.back"]),
        "navigation": prim(["nav.ok", "ui.tree", "ui.click"]),
        "media": prim(["media.status", "media.play"]),
        "volume": prim(["volume.set", "volume.up"]),
    }
    # Capsule support (agent 0.3.5+) is an optional primitive: it is only
    # reported for devices whose self-report carries a capsule key, and it
    # never degrades health — older agents simply do not offer it.
    if isinstance(caps, dict):
        cstate = caps.get("capabilities_state")
        if isinstance(caps.get("capsule_pubkey"), str) and caps.get("capsule_pubkey"):
            primitives["capsule"] = "available" if online else "unavailable"
        elif isinstance(cstate, dict) and "capsule" in cstate:
            primitives["capsule"] = ("available" if online and cstate.get("capsule") == "available"
                                     else "unavailable")
    reasons = []
    if not online:
        reasons.append("device_offline")
    else:
        for name, state in primitives.items():
            if state == "unavailable" and name != "capsule":
                reasons.append(name + "_unavailable")
    state = "offline" if not online else ("degraded" if reasons else "ready")
    return {"state": state, "reasons": reasons, "primitives": primitives}


class CommandJournal:
    """Protocol 1.1 command lifecycle: an in-memory index plus an append-only
    commands.jsonl next to relay.py (trimmed to the last COMMANDS_KEEP
    records). One record per (device, cmd_id): a repeated POST with the same
    cmd_id never executes twice — the caller gets the recorded outcome, or
    waits on the same in-flight execution. There is deliberately NO offline
    queue: a command to an offline device is journaled as expired at once."""

    def __init__(self, path):
        self.path = path
        self.records = {}    # (device, cmd_id) -> record dict
        self.inflight = {}   # (device, cmd_id) -> asyncio.Future[(status, body, ctype)]
        self._line_count = 0
        self._load()

    def _load(self):
        try:
            with open(self.path) as f:
                all_lines = f.readlines()
            self._line_count = len(all_lines)
            lines = all_lines[-COMMANDS_KEEP:]
        except Exception:
            return
        for line in lines:
            try:
                rec = json.loads(line)
            except Exception:
                continue
            if isinstance(rec, dict) and rec.get("cmd_id") and rec.get("device"):
                rec.setdefault("response", None)
                rec.setdefault("caller", None)
                self.records[(rec["device"], rec["cmd_id"])] = rec

    def get(self, device, cmd_id):
        return self.records.get((device, cmd_id))

    def find(self, cmd_id):
        return [r for (d, c), r in self.records.items() if c == cmd_id]

    def begin(self, device, cmd_id, action, caller="master"):
        rec = {"cmd_id": cmd_id, "device": device, "action": action,
               "caller": caller,
               "status": "accepted", "ts_start": round(time.time(), 3),
               "ts_end": None, "error": None, "response": None}
        self.records[(device, cmd_id)] = rec
        return rec

    def finish(self, rec, status, error, response):
        rec["status"] = status
        rec["error"] = error
        rec["ts_end"] = round(time.time(), 3)
        rec["response"] = response
        line = json.dumps({k: rec.get(k) for k in
                           ("cmd_id", "device", "action", "caller", "status",
                            "ts_start", "ts_end", "error")}, ensure_ascii=False)
        try:
            with open(self.path, "a") as f:
                f.write(line + "\n")
            self._line_count += 1
            if self._line_count > COMMANDS_KEEP:
                with open(self.path) as f:
                    lines = f.readlines()
                kept = lines[-COMMANDS_KEEP:]
                atomic_write_bytes(self.path, "".join(kept).encode("utf-8"))
                self._line_count = len(kept)
        except Exception:
            pass


def current_payload():
    """Server's payload decision for agents: {version, url, sha256} or None.
    Payload is DATA (UX description / module config), never a silent APK swap —
    Android cannot reinstall the client APK without the owner."""
    if os.path.exists(PAYLOAD_FILE):
        try:
            with open(PAYLOAD_FILE) as f:
                p = json.load(f)
            if all(k in p for k in ("version", "url", "sha256")):
                return p
        except Exception:
            pass
    return None

def load_registry():
    if os.path.exists(REGISTRY):
        with open(REGISTRY) as f: return json.load(f)
    return {}

def save_registry(reg):
    atomic_write_json(REGISTRY, reg, indent=2)

class Relay:
    def __init__(self):
        self.registry = load_registry()          # device_id -> {name, model, token, last_seen}
        self.conns = {}                          # device_id -> ws
        self.memory = MemoryGate()
        self.guarded = set(os.environ.get("TV_MEMORY_REQUIRED", "").split(","))
        config = os.path.join(BASE, "memory_required.json")
        if os.path.exists(config):
            with open(config) as f:
                self.guarded.update(json.load(f))
        self.pending = {}                        # cmd id -> Future
        self.journal = CommandJournal(COMMANDS_LOG)
        self.limiter = RateLimiter()

    async def ws_handler(self, request):
        ws = web.WebSocketResponse(heartbeat=30)
        await ws.prepare(request)
        device_id = None
        module_client = False
        try:
            async for msg in ws:
                if msg.type != web.WSMsgType.TEXT:
                    continue
                try: data = json.loads(msg.data)
                except Exception: continue
                mtype = data.get("type")
                if mtype == "hello":
                    device_id = str(data.get("device_id") or "")
                    token = str(data.get("token") or "")
                    entry = self.registry.get(device_id)
                    if (not is_valid_device_id(device_id) or entry is None
                            or not token
                            or not secrets.compare_digest(token, str(entry.get("token") or ""))):
                        await ws.send_json({"type": "error", "error": "bad_token"})
                        await ws.close(); return ws
                    entry["name"] = data.get("name") or entry.get("name")
                    entry["model"] = data.get("model") or entry.get("model")
                    if isinstance(data.get("capabilities"), dict):
                        entry["capabilities"] = data["capabilities"]
                        entry["profile"] = build_profile(data["capabilities"])
                    entry["last_seen"] = time.time()
                    save_registry(self.registry)
                    old_ws = self.conns.get(device_id)
                    self.conns[device_id] = ws
                    if old_ws is not None and old_ws is not ws and not old_ws.closed:
                        await old_ws.close(code=1000, message=b"replaced")
                    reply = {"type": "hello_ok", "device_id": device_id,
                             "protocol_version": PROTOCOL_VERSION}
                    report = data.get("capabilities")
                    module_client = isinstance(report, dict) and report.get("module_api") == 1
                    if module_client:
                        catalog = module_offer(report, data.get("module_hash"))
                        if catalog:
                            reply["module_catalog"] = catalog
                    payload = current_payload()
                    if payload:
                        reply["payload"] = payload
                    await ws.send_json(reply)
                elif mtype == "ping":
                    pong = {"type": "pong"}
                    if self.conns.get(device_id) is ws:
                        entry = self.registry[device_id]
                        entry["last_seen"] = time.time()
                        if module_client:
                            report = entry.get("capabilities")
                            if not isinstance(report, dict):
                                report = {}
                                entry["capabilities"] = report
                            apps = data.get("launchable_apps")
                            if (isinstance(apps, list) and len(apps) <= 1024
                                    and all(isinstance(s, str) and len(s) <= 255 for s in apps)
                                    and apps != report.get("launchable_apps")):
                                report["launchable_apps"] = apps
                                entry["profile"] = build_profile(report)
                            active = data.get("active_modules")
                            if (isinstance(active, list) and len(active) <= 26
                                    and all(isinstance(s, str) and len(s) <= 40 for s in active)
                                    and active != report.get("active_modules")):
                                report["active_modules"] = active
                                entry["profile"] = build_profile(report)
                            catalog = module_offer(report, data.get("module_hash"))
                            if catalog:
                                pong["module_catalog"] = catalog
                    await ws.send_json(pong)
                elif mtype == "event":
                    # Require an authenticated hello before logging device events.
                    if not device_id or self.conns.get(device_id) is not ws:
                        continue
                    payload_data = data.get("data")
                    if not isinstance(payload_data, dict):
                        payload_data = {}
                    line = "%s event device=%s name=%s data=%s" % (
                        time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime()),
                        device_id, _clean_log_field(data.get("name"), 80),
                        json.dumps(payload_data, ensure_ascii=False))
                    log_event_line(line)
                elif "id" in data and "ok" in data:
                    item = self.pending.get(str(data["id"]))
                    if item and item[0] is ws and not item[1].done():
                        item[1].set_result(data)
        finally:
            if device_id and self.conns.get(device_id) is ws:
                del self.conns[device_id]
            if device_id in self.registry:
                self.registry[device_id]["last_seen"] = time.time(); save_registry(self.registry)
        return ws

    async def devices_handler(self, request):
        guest = request.get("guest")
        out = []
        for did, e in sorted(self.registry.items()):
            if guest is not None and not guest_allows(guest, did):
                continue
            online = did in self.conns
            out.append({"device_id": did, "name": e.get("name"), "model": e.get("model"),
                        "online": online, "last_seen": e.get("last_seen"),
                        "capabilities": e.get("capabilities"), "profile": e.get("profile"),
                        "health": device_health(e, online)})
            if did in self.guarded:
                out[-1]["memory_policy"] = {"required": True, "start": "knowledge.read",
                    "header": "X-TV-Session", "finish": "knowledge.finish"}
        return web.json_response({"protocol_version": PROTOCOL_VERSION, "devices": out})

    async def cmd_status_handler(self, request):
        cmd_id = request.match_info.get("cmd_id") or ""
        guest = request.get("guest")
        for rec in self.journal.find(cmd_id):
            if guest is not None and not guest_allows(guest, rec.get("device")):
                continue
            return web.json_response({"ok": True, "protocol_version": PROTOCOL_VERSION,
                "command": {k: rec.get(k) for k in
                            ("cmd_id", "device", "action", "caller", "status",
                             "ts_start", "ts_end", "error")}})
        return web.json_response({"ok": False, "error": "unknown_cmd_id"}, status=404)

    async def cmd_handler(self, request):
        try: body = await read_json_capped(request, MAX_JSON_BODY)
        except Exception: return web.json_response({"ok": False, "error": "bad_json"}, status=400)
        if not isinstance(body, dict) or not isinstance(body.get("args", {}), dict):
            return web.json_response({"ok": False, "error": "bad_command"}, status=400)
        device, action, args = body.get("device"), body.get("action"), body.get("args", {})
        if not isinstance(device,str) or not isinstance(action,str):
            return web.json_response({"ok": False, "error": "bad_command"}, status=400)
        if not device or not action:
            return web.json_response({"ok": False, "error": "device_and_action_required"}, status=400)
        cmd_id = body.get("cmd_id")
        if cmd_id is not None and (not isinstance(cmd_id, str)
                                   or not cmd_id or len(cmd_id) > 128):
            return web.json_response({"ok": False, "error": "bad_command"}, status=400)
        ttl_ms = body.get("ttl_ms")
        if ttl_ms is not None and (isinstance(ttl_ms, bool) or not isinstance(ttl_ms, int)
                                   or ttl_ms < 0 or ttl_ms > 60000):
            return web.json_response({"ok": False, "error": "bad_command"}, status=400)
        guest = request.get("guest")
        caller = caller_name(guest)
        if not cmd_id:
            cmd_id = uuid.uuid4().hex
        if guest is not None and self.journal.get(device, cmd_id) is None:
            if not guest_allows(guest, device):
                return self._journal_denied(
                    device, cmd_id, action, caller, "out_of_scope",
                    {"ok": False, "error": "out_of_scope"})
            scope = scope_for_action(action)
            if not guest_allows_scope(guest, scope):
                return self._journal_denied(
                    device, cmd_id, action, caller, "scope_denied",
                    {"ok": False, "error": "scope_denied",
                     "scope": scope or "unknown", "action": action})
        async def runner():
            return await self._execute_cmd(request, device, action, args, body, ttl_ms)
        return await self._journaled(device, cmd_id, action, runner, caller)

    def _journal_denied(self, device, cmd_id, action, caller, error, body, status=403):
        """Audit a refused /cmd or /capsule attempt (relay 0.3.5): the
        journal shows denials next to executions, with the caller named.
        The refusal response is stored, so a repeat with the same cmd_id
        replays the same refusal instead of executing."""
        resp = web.json_response(body, status=status)
        payload = resp.body if isinstance(resp.body, bytes) else (resp.body or b"")
        rec = self.journal.begin(device, cmd_id, action, caller)
        self.journal.finish(rec, "denied", error,
                            (status, payload, "application/json"))
        return resp

    async def _journaled(self, device, cmd_id, action, runner, caller="master"):
        """Protocol 1.1 journal + idempotency wrapper shared by /cmd and
        /capsule: a repeated POST with the same cmd_id for the same device
        never executes twice. A completed execution replays its recorded
        response; an in-flight one is awaited on the same future."""
        key = (device, cmd_id)
        rec = self.journal.get(device, cmd_id)
        if rec is not None:
            fut = self.journal.inflight.get(key)
            if fut is not None:
                status, payload, ctype = await fut
                return web.Response(body=payload, status=status, content_type=ctype)
            if rec.get("response") is not None:
                status, payload, ctype = rec["response"]
                return web.Response(body=payload, status=status, content_type=ctype)
            return web.json_response({"ok": rec["status"] == "executed",
                "cmd_id": cmd_id, "status": rec["status"], "error": rec.get("error")})
        rec = self.journal.begin(device, cmd_id, action, caller)
        fut = asyncio.get_running_loop().create_future()
        self.journal.inflight[key] = fut
        try:
            resp, outcome, error = await runner()
            payload = resp.body if isinstance(resp.body, bytes) else (resp.body or b"")
            stored = (resp.status, payload, resp.content_type or "application/json")
            self.journal.finish(rec, outcome, error, stored)
            if not fut.done():
                fut.set_result(stored)
            return web.Response(body=payload, status=resp.status,
                                  content_type=stored[2],
                                  headers={k: v for k, v in resp.headers.items()
                                           if k.lower() == "cache-control"})
        except asyncio.CancelledError:
            if not fut.done():
                fut.cancel()
            self.journal.finish(rec, "failed", "cancelled", None)
            raise
        finally:
            self.journal.inflight.pop(key, None)

    async def capsule_handler(self, request):
        """POST /capsule — one-shot blind mailbox for encrypted intent
        capsules (relay 0.3.4). The blob is opaque end-to-end ciphertext:
        the relay never decodes, inspects or logs it, holds it only in
        memory for this single synchronous delivery attempt, and drops it
        whatever the outcome. There is no store-and-forward: an offline
        device or an expired TTL ends the capsule as journal status
        expired, exactly like an offline /cmd in protocol 1.1."""
        try: body = await read_json_capped(request, MAX_JSON_BODY)
        except Exception: return web.json_response({"ok": False, "error": "bad_json"}, status=400)
        if not isinstance(body, dict):
            return web.json_response({"ok": False, "error": "bad_capsule"}, status=400)
        device, blob = body.get("device"), body.get("blob")
        if not isinstance(device, str) or not device:
            return web.json_response({"ok": False, "error": "device_and_blob_required"}, status=400)
        if not isinstance(blob, str) or not blob:
            return web.json_response({"ok": False, "error": "device_and_blob_required"}, status=400)
        if len(blob) > 4 * ((CAPSULE_MAX_BLOB_BYTES + 2) // 3) + 64:
            return web.json_response({"ok": False, "error": "capsule_too_large"}, status=400)
        try:
            raw = base64.b64decode(blob, validate=True)
        except Exception:
            return web.json_response({"ok": False, "error": "bad_capsule"}, status=400)
        if len(raw) > CAPSULE_MAX_BLOB_BYTES:
            return web.json_response({"ok": False, "error": "capsule_too_large"}, status=400)
        cmd_id = body.get("cmd_id")
        if cmd_id is not None and (not isinstance(cmd_id, str)
                                   or not cmd_id or len(cmd_id) > 128):
            return web.json_response({"ok": False, "error": "bad_command"}, status=400)
        ttl_ms = body.get("ttl_ms")
        if ttl_ms is not None and (isinstance(ttl_ms, bool) or not isinstance(ttl_ms, int)
                                   or ttl_ms < 0 or ttl_ms > CAPSULE_MAX_TTL_MS):
            return web.json_response({"ok": False, "error": "bad_command"}, status=400)
        guest = request.get("guest")
        caller = caller_name(guest)
        if not cmd_id:
            cmd_id = uuid.uuid4().hex
        if guest is not None and self.journal.get(device, cmd_id) is None:
            if not guest_allows(guest, device):
                return self._journal_denied(
                    device, cmd_id, "capsule.deliver", caller, "out_of_scope",
                    {"ok": False, "error": "out_of_scope"})
            if not guest_allows_scope(guest, "capsule"):
                return self._journal_denied(
                    device, cmd_id, "capsule.deliver", caller, "scope_denied",
                    {"ok": False, "error": "scope_denied",
                     "scope": "capsule", "action": "capsule.deliver"})
        async def runner():
            return await self._execute_capsule(device, blob, ttl_ms)
        return await self._journaled(device, cmd_id, "capsule.deliver", runner, caller)

    async def _execute_capsule(self, device, blob, ttl_ms):
        """One delivery attempt of a capsule via the existing exchange
        mechanism; the blob is a local variable of this call and ceases
        to exist on return — delivered, refused or expired alike."""
        if device not in self.registry:
            return (web.json_response({"ok": False, "error": "unknown_device"}, status=404),
                    "failed", "unknown_device")
        ws = self.conns.get(device)
        if ws is None or ws.closed:
            return (web.json_response({"ok": False, "error": "device_offline", "device": device}),
                    "expired", "device_offline")
        override = (ttl_ms / 1000.0) if ttl_ms else None
        try:
            reply = await self.exchange(device, ws, "capsule.deliver", {"blob": blob},
                                        timeout_override=override)
            ok = isinstance(reply, dict) and reply.get("ok") is True
            return (web.json_response(reply), "executed" if ok else "failed",
                    None if ok else (reply.get("error") if isinstance(reply, dict) else "agent_error"))
        except asyncio.TimeoutError:
            if ttl_ms:
                return (web.json_response({"ok": False, "error": "ttl_expired"}, status=504),
                        "expired", "ttl_expired")
            return (web.json_response({"ok": False, "error": "agent_timeout"}, status=504),
                    "timeout", "agent_timeout")
        except ConnectionError:
            return (web.json_response({"ok": False, "error": "device_disconnected"}, status=503),
                    "failed", "device_disconnected")

    async def _execute_seasonvar(self, request, device, ws, action, args, body, send):
        """seasonvar.* data commands are executed RELAY-side by the
        SeasonVar catalog service (the TV module only renders screens and
        keeps its own state; seasonvar.resume still goes to the device
        because the resume state lives on the TV). Read commands
        (status/updates/search/card) read a public catalog through the
        service — they neither touch the TV nor its memory, so the
        memory gate does not apply. seasonvar.play is a real device
        mutation: the fresh direct file URL is resolved by the service
        and then handed to the device as an ordinary media.play THROUGH
        the memory gate, exactly like a caller-issued media.play."""
        def done(payload, ok=True, error=None):
            return (web.json_response(payload),
                    "executed" if ok else "failed", error)

        def svc_fail(data):
            """The service answers failures as JSON {ok: false, error}
            (surfaced by seasonvar_api with _status). Until 0.4.9 the
            read branches below never looked at it and wrapped the
            empty result as ok:true — a service outage read as an
            empty catalog. Play checked it from the start; every
            branch now does."""
            if isinstance(data, dict) and data.get("ok") is False:
                err = data.get("error") or "seasonvar_error"
                return done({"ok": False, "error": err},
                            ok=False, error=err)
            return None
        if action in ("seasonvar.enable", "seasonvar.disable"):
            return done({"ok": False, "error": "module_error: owner_choice_required"},
                        ok=False, error="module_error: owner_choice_required")
        try:
            if action == "seasonvar.status":
                health = await asyncio.to_thread(
                    seasonvar_api, "/api/health", None, 10)
                caps = (self.registry.get(device) or {}).get("capabilities") or {}
                active = caps.get("active_modules") or []
                # Honest service state (0.4.9): "up" only when the
                # health reply itself says ok — previously the field
                # was hardcoded and a dead service reported "up".
                svc_ok = isinstance(health, dict) and health.get("ok") is not False
                result = {
                    "module": "seasonvar",
                    "session": health.get("session", "guest"),
                    "enabled": "seasonvar" in active,
                    "service": "up" if svc_ok else "down"}
                if not svc_ok:
                    result["service_error"] = health.get("error") or "seasonvar_error"
                if health.get("premium_until"):
                    result["premium_until"] = health["premium_until"]
                return done({"ok": True, "result": result})
            if action == "seasonvar.updates":
                data = await asyncio.to_thread(seasonvar_api, "/api/updates")
                fail = svc_fail(data)
                if fail:
                    return fail
                return done({"ok": True, "result": {"items": data.get("items", [])}})
            if action == "seasonvar.soon":
                data = await asyncio.to_thread(seasonvar_api, "/api/soon")
                fail = svc_fail(data)
                if fail:
                    return fail
                return done({"ok": True, "result": {"items": data.get("items", [])}})
            if action == "seasonvar.search":
                q = str(args.get("q") or "").strip()
                if not q:
                    return done({"ok": False, "error": "q_required"},
                                ok=False, error="q_required")
                data = await asyncio.to_thread(seasonvar_api, "/api/search", {"q": q})
                fail = svc_fail(data)
                if fail:
                    return fail
                return done({"ok": True, "result": {"items": data.get("items", [])}})
            if action == "seasonvar.card":
                # Now via /api/card (DESIGN-NEW.md §4.3): the service's
                # card is the old /api/serial card plus flat serialinfo
                # meta, so keeping it under "serial" (and adding "card")
                # makes the result a superset of the previous form.
                url = str(args.get("url") or "")
                if not url:
                    return done({"ok": False, "error": "url_required"},
                                ok=False, error="url_required")
                params = {"url": url}
                if args.get("page_id") is not None:
                    params["page_id"] = args.get("page_id")
                data = await asyncio.to_thread(seasonvar_api, "/api/card", params)
                fail = svc_fail(data)
                if fail:
                    return fail
                card = data.get("card")
                return done({"ok": True, "result": {"serial": card, "card": card}})
            if action == "seasonvar.filters":
                data = await asyncio.to_thread(seasonvar_api, "/api/filters")
                fail = svc_fail(data)
                if fail:
                    return fail
                return done({"ok": True, "result": {"filters": data.get("filters")}})
            if action == "seasonvar.catalog":
                params = {}
                for k in ("origin", "country", "genre", "year", "sort", "page"):
                    v = args.get(k)
                    if v is not None and str(v) != "":
                        params[k] = str(v)
                for k in ("fhd", "hd", "subs"):
                    if args.get(k):
                        params[k] = "1"
                data = await asyncio.to_thread(
                    seasonvar_api, "/api/catalog", params, 90)
                fail = svc_fail(data)
                if fail:
                    return fail
                return done({"ok": True, "result": {"catalog": data.get("catalog")}})
            if action == "seasonvar.play":
                url = str(args.get("url") or "")
                if not url:
                    return done({"ok": False, "error": "url_required"},
                                ok=False, error="url_required")
                data = await asyncio.to_thread(
                    seasonvar_api, "/api/play",
                    {"url": url, "translation": args.get("translation"),
                     "episode": args.get("episode")}, 45)
                if data.get("ok") is False:
                    svc_error = data.get("error") or "seasonvar_error"
                    return done({"ok": False, "error": svc_error},
                                ok=False, error=svc_error)
                play = data.get("play") or {}
                file_url = play.get("file")
                if file_url and file_url.startswith("//"):
                    # Protocol-relative CDN URL: a browser resolves it
                    # against the page scheme, the TV player cannot —
                    # it died with media_error what=1 (2026-12-29).
                    file_url = "https:" + file_url
                if not file_url:
                    return done({"ok": False, "error": "seasonvar_unresolved"},
                                ok=False, error="seasonvar_unresolved")
                # Player contract (0.4.6, resolve queue 0.4.7): until
                # 0.4.5 this door sent media.play with ONLY the file
                # url — no progress_key, so the player recorded no
                # position and resume over the relay road could never
                # work (Vol's live report). Compose the same extras
                # the TV UI passes: OSD title and the shared progress
                # key "sv|<url>|<translation>|<ep>" (the player
                # self-resumes from its own store), with the canonical
                # translation/episode taken from the play reply. The
                # next-episode queue is NOT resolved here any more:
                # a file link baked in advance expires before the
                # transition (secureMark rotates). Instead the player
                # gets next_resolve_urls — this relay's own public
                # /agent/seasonvar/play door for every remaining
                # episode — and resolves the fresh file itself at the
                # moment of transition (one retry on its side).
                ep_no = play.get("episode_index") or 0
                if not ep_no:
                    try:
                        ep_no = int(args.get("episode") or 1)
                    except (TypeError, ValueError):
                        ep_no = 1
                tr_key = play.get("translation")
                if tr_key is None:
                    tr_key = args.get("translation")
                tr_key = "0" if tr_key is None else str(tr_key)
                serial_title = play.get("serial_title") or ""
                ep_title = play.get("title") or ""
                media_args = {
                    "url": file_url,
                    "title": (serial_title + " — " + ep_title).strip(" —"),
                    "progress_key": "sv|%s|%s|%s" % (url, tr_key, ep_no),
                    # Player OSD facts (0.4.9): the voice label and
                    # the episode's subtitle track, when the site
                    # names them — the player shows them in its OSD.
                    "translation_label": play.get("translation_label") or "",
                    "subtitle": play.get("subtitle") or "",
                }
                total = play.get("episodes_total") or 0
                # Season vs series finale (0.4.9): next_final used to
                # be set whenever the queue ended at the season's last
                # episode, so the player announced «последняя серия»
                # at every season boundary. It is a SERIES finale
                # only when this season is the serial's last one (or
                # the site names no season list at all); a mere season
                # end goes out as next_season_final.
                season_no = play.get("season_number")
                seasons_total = play.get("seasons_total")
                last_is_series_final = (
                    not seasons_total or not season_no
                    or season_no >= seasons_total)
                if ep_no and total:
                    next_numbers = list(range(ep_no + 1, total + 1))
                    if next_numbers:
                        host = getattr(request, "host", "") or ""
                        if host:
                            media_args["next_resolve_urls"] = [
                                "https://%s/agent/seasonvar/play?url=%s"
                                "&translation=%s&episode=%s" % (
                                    host, re_quote(url), re_quote(tr_key), n)
                                for n in next_numbers]
                            media_args["next_titles"] = [
                                (serial_title + " — " + str(n) + " серия").strip(" —")
                                for n in next_numbers]
                            media_args["next_keys"] = [
                                "sv|%s|%s|%s" % (url, tr_key, n)
                                for n in next_numbers]
                            # The last queued episode ends this season.
                            if last_is_series_final:
                                media_args["next_final"] = True
                            else:
                                media_args["next_season_final"] = True
                        # No Host — no queue can be composed (0.5.0,
                        # Qwen audit): before this, the titles/keys
                        # and the finale flags went out anyway, and
                        # the player, holding an empty queue, announced
                        # «последняя серия» while episodes remained.
                        # With no queue the flags stay unset and the
                        # player honestly says the next episode is
                        # not prepared.
                    elif ep_no == total:
                        if last_is_series_final:
                            media_args["next_final"] = True
                        else:
                            media_args["next_season_final"] = True
                media_body = dict(body)
                media_body["action"] = "media.play"
                media_body["args"] = media_args
                if device in self.guarded:
                    resp = await self.memory.handle(
                        request, device, ws, media_body, send)
                    try:
                        payload = json.loads(resp.body or b"{}")
                    except Exception:
                        payload = {}
                    ok = isinstance(payload, dict) and payload.get("ok") is True
                    if ok and isinstance(payload.get("result"), dict):
                        payload["result"] = dict(
                            payload["result"], seasonvar={
                                "title": play.get("title"),
                                "serial_title": play.get("serial_title"),
                                "translation": play.get("translation"),
                                "session": play.get("session")})
                        resp = web.json_response(payload)
                    return (resp, "executed" if ok else "failed",
                            None if ok else payload.get("error"))
                reply = await send("media.play", media_args)
                ok = isinstance(reply, dict) and reply.get("ok") is True
                if ok and isinstance(reply.get("result"), dict):
                    reply = dict(reply)
                    reply["result"] = dict(reply["result"], seasonvar={
                        "title": play.get("title"),
                        "serial_title": play.get("serial_title"),
                        "translation": play.get("translation"),
                        "session": play.get("session")})
                return done(reply, ok=ok,
                            error=None if ok else (reply.get("error") if isinstance(reply, dict) else "agent_error"))
            return done({"ok": False, "error": "unknown_action"},
                        ok=False, error="unknown_action")
        except Exception as e:
            return done({"ok": False, "error": "seasonvar_unavailable: %s" % type(e).__name__},
                        ok=False, error="seasonvar_unavailable")

    async def _execute_cmd(self, request, device, action, args, body, ttl_ms):
        """Run one command once; return (response, journal_status, error).
        No offline queue by design: an offline device is expired at once."""
        if device not in self.registry:
            return (web.json_response({"ok": False, "error": "unknown_device"}, status=404),
                    "failed", "unknown_device")
        ws = self.conns.get(device)
        if ws is None or ws.closed:
            return (web.json_response({"ok": False, "error": "device_offline", "device": device}),
                    "expired", "device_offline")
        override = (ttl_ms / 1000.0) if ttl_ms else None
        async def send(name, params):
            return await self.exchange(device, ws, name, params, timeout_override=override)
        if action.startswith("seasonvar.") and action != "seasonvar.resume":
            return await self._execute_seasonvar(
                request, device, ws, action, args, body, send)
        try:
            if device in self.guarded:
                resp = await self.memory.handle(request, device, ws, body, send)
                try:
                    payload = json.loads(resp.body or b"{}")
                except Exception:
                    payload = {}
                ok = isinstance(payload, dict) and payload.get("ok") is True
                return resp, ("executed" if ok else "failed"), (None if ok else payload.get("error"))
            reply = await send(action, args)
            ok = isinstance(reply, dict) and reply.get("ok") is True
            return (web.json_response(reply), "executed" if ok else "failed",
                    None if ok else (reply.get("error") if isinstance(reply, dict) else "agent_error"))
        except asyncio.TimeoutError:
            if ttl_ms:
                return (web.json_response({"ok": False, "error": "ttl_expired"}, status=504),
                        "expired", "ttl_expired")
            return (web.json_response({"ok": False, "error": "agent_timeout"}, status=504),
                    "timeout", "agent_timeout")
        except ConnectionError:
            return (web.json_response({"ok": False, "error": "device_disconnected"}, status=503),
                    "failed", "device_disconnected")

    async def exchange(self, device, ws, action, args, timeout_override=None):
        if ws is not self.conns.get(device) or ws.closed:
            raise ConnectionError()
        cid = uuid.uuid4().hex
        fut = asyncio.get_running_loop().create_future()
        self.pending[cid] = (ws, fut)
        # update.check includes a full APK download on the agent side.
        timeout = timeout_override if timeout_override is not None else (
            UPDATE_CMD_TIMEOUT if action == "update.check" else (
                SHOT_CMD_TIMEOUT if action == "ui.shot" else CMD_TIMEOUT))
        try:
            await ws.send_json({"id": cid, "action": action, "args": args})
            reply = await asyncio.wait_for(fut, timeout=timeout)
        finally:
            self.pending.pop(cid, None)
        # Live profile sync: a device.state reply carries the agent's full
        # current self-report, so rebuild the stored profile from it. The
        # hello-time profile otherwise goes stale whenever device state
        # changes without a reconnect — above all the accessibility toggle
        # the owner performs after each agent update.
        if action == "device.state" and isinstance(reply, dict) and reply.get("ok"):
            caps = (reply.get("result") or {}).get("capabilities")
            if isinstance(caps, dict):
                entry = self.registry.get(device)
                if entry is not None:
                    entry["capabilities"] = caps
                    entry["profile"] = build_profile(caps)
                    save_registry(self.registry)
        return reply

    # ---------- self-update ----------

    def _device_auth(self, request):
        """X-Device-Token must match ANY registered device's token."""
        given = request.headers.get("X-Device-Token") or ""
        if not given:
            return False
        return any(secrets.compare_digest(given, str(e.get("token") or ""))
                   for e in self.registry.values())

    def _device_id_for_token(self, request):
        """Resolve X-Device-Token to its registered device_id, or None."""
        given = request.headers.get("X-Device-Token") or ""
        if not given:
            return None
        for did, e in self.registry.items():
            if secrets.compare_digest(given, str(e.get("token") or "")):
                return did
        return None

    # ---------- pairing (agent 0.2.13+) ----------

    async def pair_request_handler(self, request):
        """An unconfigured agent announces a 6-digit pairing code and its
        self-report. Unauthenticated by design: the code alone grants
        nothing — an operator must approve that exact code out-of-band
        before any token exists."""
        if not self.limiter.allow("pair_req", client_ip(request), 20, 60.0):
            return web.json_response({"ok": False, "error": "rate_limited"}, status=429)
        try: body = await read_json_capped(request, MAX_JSON_BODY)
        except web.HTTPRequestEntityTooLarge:
            return web.json_response({"ok": False, "error": "payload_too_large"}, status=413)
        except Exception: return web.json_response({"ok": False, "error": "bad_json"}, status=400)
        if not isinstance(body, dict):
            return web.json_response({"ok": False, "error": "bad_json"}, status=400)
        code = str(body.get("code") or "")
        if not (code.isdigit() and len(code) == 6):
            return web.json_response({"ok": False, "error": "bad_code"}, status=400)
        caps = body.get("capabilities")
        if caps is None:
            caps = {}
        if not isinstance(caps, dict) or len(json.dumps(caps).encode("utf-8")) > MAX_PAIR_CAPS_BYTES:
            return web.json_response({"ok": False, "error": "bad_capabilities"}, status=400)
        pair_secret = body.get("pair_secret")
        secret_hash = None
        if pair_secret is not None:
            if not isinstance(pair_secret, str) or len(pair_secret) < 16 or len(pair_secret) > 128:
                return web.json_response({"ok": False, "error": "bad_pair_secret"}, status=400)
            secret_hash = hashlib.sha256(pair_secret.encode("utf-8")).hexdigest()
        pairings = load_pairings()
        now = time.time()
        prune_pairings(pairings, now)
        if code in pairings:
            return web.json_response({"ok": False, "error": "code_in_use"}, status=409)
        if len(pairings) >= MAX_PAIRINGS:
            save_pairings(pairings)
            return web.json_response({"ok": False, "error": "too_many_pairings"}, status=429)
        rec = {"capabilities": caps, "created_at": now, "status": "pending",
               "device_id": None, "token": None, "delivered": False}
        if secret_hash is not None:
            rec["pair_secret_sha256"] = secret_hash
        pairings[code] = rec
        save_pairings(pairings)
        return web.json_response({"ok": True, "expires_in": PAIRING_TTL})

    async def approve_pairing_handler(self, request):
        """Operator approval, in-process (master key only — the middleware
        enforces it). Mutates the live registry and disconnects any old
        socket for the same device_id so token rotation takes effect at once."""
        try: body = await read_json_capped(request, MAX_JSON_BODY)
        except Exception: return web.json_response({"ok": False, "error": "bad_json"}, status=400)
        code = str(body.get("code") or "")
        device_id = str(body.get("device_id") or "")
        if not is_valid_device_id(device_id):
            return web.json_response({"ok": False, "error": "invalid_device_id"}, status=400)
        pairings = load_pairings()
        now = time.time()
        pruned = prune_pairings(pairings, now)
        rec = pairings.get(code)
        if rec is None or rec.get("status") != "pending" \
                or now - float(rec.get("created_at") or 0) > PAIRING_TTL:
            if pruned:
                save_pairings(pairings)
            return web.json_response({"ok": False, "error": "no_pending_pairing"}, status=404)
        existing = dict(self.registry.get(device_id) or {})
        tok = secrets.token_urlsafe(24)
        existing["name"] = body.get("name") or existing.get("name") or device_id
        existing["model"] = (rec.get("capabilities") or {}).get("model") or existing.get("model")
        existing["token"] = tok
        existing.setdefault("last_seen", None)
        self.registry[device_id] = existing
        save_registry(self.registry)
        old_ws = self.conns.pop(device_id, None)
        if old_ws is not None and not old_ws.closed:
            await old_ws.close(code=1000, message=b"token_rotated")
        rec["status"] = "approved"
        rec["device_id"] = device_id
        rec["token"] = tok
        save_pairings(pairings)
        return web.json_response({"ok": True, "device_id": device_id, "approved": code})

    async def pair_poll_handler(self, request):
        """Agent polls for the operator's decision. The token is handed
        over exactly once; if pair_secret was supplied on request it must
        match on poll. The record is scrubbed on delivery."""
        if not self.limiter.allow("pair_poll", client_ip(request), 60, 60.0):
            return web.json_response({"status": "rate_limited"}, status=429)
        try: body = await read_json_capped(request, MAX_JSON_BODY)
        except Exception: return web.json_response({"ok": False, "error": "bad_json"}, status=400)
        if not isinstance(body, dict):
            return web.json_response({"ok": False, "error": "bad_json"}, status=400)
        code = str(body.get("code") or "")
        if not (code.isdigit() and len(code) == 6):
            return web.json_response({"status": "unknown"})
        pairings = load_pairings()
        now = time.time()
        pruned = prune_pairings(pairings, now)
        rec = pairings.get(code)
        if rec is None or now - float(rec.get("created_at") or 0) > PAIRING_TTL:
            if pruned:
                save_pairings(pairings)
            return web.json_response({"status": "unknown"})
        expected_hash = rec.get("pair_secret_sha256")
        if expected_hash:
            given_secret = body.get("pair_secret")
            if (not isinstance(given_secret, str)
                    or not secrets.compare_digest(
                        hashlib.sha256(given_secret.encode("utf-8")).hexdigest(),
                        str(expected_hash))):
                return web.json_response({"status": "unknown"})
        if rec.get("status") == "approved" and not rec.get("delivered"):
            token = rec.get("token")
            rec["delivered"] = True
            rec["token"] = None
            save_pairings(pairings)
            return web.json_response({"status": "approved",
                                      "device_id": rec.get("device_id"),
                                      "token": token})
        if rec.get("status") == "approved":
            return web.json_response({"status": "unknown"})
        if pruned:
            save_pairings(pairings)
        return web.json_response({"status": "pending"})

    async def pair_qr_handler(self, request):
        """QR module matrix for the pairing code, so the agent can draw
        the QR on the TV screen without carrying a QR library itself."""
        if not self.limiter.allow("pair_qr", client_ip(request), 30, 60.0):
            return web.json_response({"error": "rate_limited"}, status=429)
        code = request.query.get("code") or ""
        if not (code.isdigit() and len(code) == 6):
            return web.json_response({"error": "bad_code"}, status=400)
        try:
            import qrcode
        except Exception:
            return web.json_response({"error": "qr_unavailable"}, status=501)
        base = os.environ.get("RELAY_PUBLIC_BASE") or "https://tv.89.58.60.97.sslip.io"
        qr = qrcode.QRCode(border=0)
        qr.add_data(base + "/pair/" + code)
        qr.make(fit=True)
        rows = ["".join("1" if cell else "0" for cell in row) for row in qr.get_matrix()]
        return web.json_response({"size": len(rows), "modules": rows})

    async def pair_page_handler(self, request):
        """Human page behind the QR. Informational only: approval happens
        on the server side, this page connects nothing."""
        code = request.match_info.get("code") or ""
        if not (code.isdigit() and len(code) == 6):
            return web.Response(text="Invalid pairing code", status=400,
                                content_type="text/plain",
                                headers={"X-Content-Type-Options": "nosniff"})
        rec = load_pairings().get(code)
        if rec and time.time() - float(rec.get("created_at") or 0) > PAIRING_TTL:
            rec = None
        model = ""
        if rec:
            raw = str((rec.get("capabilities") or {}).get("model") or "")
            model = "".join(ch for ch in raw if ch.isalnum() or ch in " -_")
        state = ("не найден или истёк" if not rec else
                 "подтверждён" if rec.get("status") == "approved"
                 else "ожидает подтверждения оператора")
        safe_code = html.escape(code, quote=True)
        safe_model = html.escape(model or "—", quote=True)
        page = ("<!doctype html><meta charset='utf-8'><title>TV Agent pairing</title>"
                "<body style='font-family:sans-serif;max-width:34em;margin:3em auto;padding:0 1em'>"
                "<h1>TV Agent — сопряжение</h1>"
                f"<p>Код: <b>{safe_code}</b></p><p>Устройство: {safe_model}</p>"
                f"<p>Состояние: {state}.</p>"
                "<p>Подтверждение выполняет оператор сервера. Эта страница ничего не подключает сама.</p></body>")
        return web.Response(
            text=page,
            content_type="text/html",
            headers={
                "X-Content-Type-Options": "nosniff",
                "Content-Security-Policy": "default-src 'none'; style-src 'unsafe-inline'",
            },
        )

    # ---------- screenshots (ui.shot) ----------

    async def agent_shot_handler(self, request):
        """Agent uploads a JPEG screenshot of its screen. Authenticated
        by the device token; the shot is stored as that device's last
        shot, atomically replacing the previous one."""
        device_id = self._device_id_for_token(request)
        if device_id is None:
            return web.json_response({"error": "unauthorized"}, status=401)
        path = safe_shot_path(device_id)
        if path is None:
            return web.json_response({"ok": False, "error": "invalid_device_id"}, status=400)
        body = await read_bytes_capped(request, MAX_SHOT_BODY)
        if not body:
            return web.json_response({"ok": False, "error": "empty_shot"}, status=400)
        if not body.startswith(b"\xff\xd8\xff"):
            return web.json_response({"ok": False, "error": "invalid_jpeg"}, status=400)
        os.makedirs(SHOTS_DIR, exist_ok=True)
        atomic_write_bytes(path, body)
        print("%s shot device=%s size=%s" % (
            time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime()), device_id, len(body)), flush=True)
        return web.json_response({"ok": True, "size": len(body)})

    async def api_shot_handler(self, request):
        """Operator fetches a device's last screenshot (X-Api-Key via
        the middleware). 404 no_shot until the agent uploads one."""
        device_id = request.match_info.get("device_id") or ""
        path = safe_shot_path(device_id)
        if path is None:
            return web.json_response({"error": "invalid_device_id"}, status=400)
        guest = request.get("guest")
        if guest is not None and not guest_allows(guest, device_id):
            return web.json_response({"error": "out_of_scope"}, status=403)
        if guest is not None and not guest_allows_scope(guest, "screenshot"):
            return web.json_response({"error": "scope_denied", "scope": "screenshot"},
                                     status=403)
        if device_id in self.guarded and not self.memory.valid(
                device_id, request.headers.get("X-Api-Key",""),
                request.headers.get("X-TV-Session"), self.conns.get(device_id)):
            return memory_error("knowledge_read_required",next_action="knowledge.read")
        if device_id not in self.registry or not os.path.exists(path):
            return web.json_response({"error": "no_shot"}, status=404)
        resp = web.FileResponse(path)
        resp.content_type = "image/jpeg"
        resp.headers["X-Content-Type-Options"] = "nosniff"
        return resp

    async def winter_handler(self, request):
        if not self._device_auth(request):
            return web.json_response({"error": "unauthorized"}, status=401)
        name = request.match_info["name"]
        allowed = {"index.json"} | {f"snow_{n:02d}.webp" for n in range(1, 21)}
        if name not in allowed:
            raise web.HTTPNotFound()
        path = os.path.join(BASE, "home_winter", name)
        if not os.path.isfile(path):
            raise web.HTTPNotFound()
        response = web.FileResponse(path)
        response.content_type = "application/json" if name.endswith(".json") else "image/webp"
        response.headers["Cache-Control"] = "private, no-store"
        return response

    async def seasonvar_agent_handler(self, request):
        """Device-token data door for the TV's own SeasonVar module UI
        (same auth pattern as /agent/update.json): the module renders
        catalog screens from the server-side service and never talks to
        seasonvar.ru itself. kind in {status, resume, updates, search,
        serial, card, cardmeta, catalog, filters, play, top, soon}."""
        if not self._device_auth(request):
            return web.json_response({"error": "unauthorized"}, status=401)
        kind = request.match_info["kind"]

        def svc_error(data):
            """Service failure JSON -> honest ok:false reply (0.4.9;
            play/top/resume checked this from the start, the other
            kinds wrapped failures as empty ok:true results)."""
            if isinstance(data, dict) and data.get("ok") is False:
                return web.json_response(
                    {"ok": False,
                     "error": data.get("error") or "seasonvar_error"},
                    status=int(data.get("_status", 502)))
            return None
        try:
            if kind == "status":
                data = await asyncio.to_thread(seasonvar_api, "/api/health", None, 10)
                fail = svc_error(data)
                if fail:
                    return fail
                out = {"ok": True, "session": data.get("session", "guest")}
                if data.get("premium_until"):
                    out["premium_until"] = data["premium_until"]
                return web.json_response(out)
            if kind == "resume":
                data = await asyncio.to_thread(seasonvar_api, "/api/resume")
                if not data.get("ok"):
                    return web.json_response(
                        {"ok": False, "error": data.get("error", "session_required")},
                        status=int(data.get("_status", 403)))
                return web.json_response({"ok": True, "resume": data.get("resume")})
            if kind == "updates":
                data = await asyncio.to_thread(seasonvar_api, "/api/updates")
                fail = svc_error(data)
                if fail:
                    return fail
                return web.json_response({"ok": True, "items": data.get("items", [])})
            if kind == "soon":
                data = await asyncio.to_thread(seasonvar_api, "/api/soon")
                fail = svc_error(data)
                if fail:
                    return fail
                return web.json_response({"ok": True, "items": data.get("items", [])})
            if kind == "search":
                q = request.query.get("q", "").strip()
                if not q:
                    return web.json_response({"ok": False, "error": "q_required"}, status=400)
                data = await asyncio.to_thread(seasonvar_api, "/api/search", {"q": q})
                fail = svc_error(data)
                if fail:
                    return fail
                return web.json_response({"ok": True, "items": data.get("items", [])})
            if kind == "serial":
                url = request.query.get("url", "")
                if not url:
                    return web.json_response({"ok": False, "error": "url_required"}, status=400)
                data = await asyncio.to_thread(seasonvar_api, "/api/serial", {"url": url})
                fail = svc_error(data)
                if fail:
                    return fail
                return web.json_response({"ok": True, "serial": data.get("serial")})
            if kind == "card":
                params = {}
                for k in ("page_id", "url"):
                    v = request.query.get(k)
                    if v:
                        params[k] = v
                data = await asyncio.to_thread(seasonvar_api, "/api/card", params)
                fail = svc_error(data)
                if fail:
                    return fail
                return web.json_response({"ok": True, "card": data.get("card")})
            if kind == "cardmeta":
                data = await asyncio.to_thread(
                    seasonvar_api, "/api/cardmeta",
                    {"ids": request.query.get("ids", "")})
                fail = svc_error(data)
                if fail:
                    return fail
                return web.json_response({"ok": True, "items": data.get("items", {})})
            if kind == "filters":
                data = await asyncio.to_thread(seasonvar_api, "/api/filters")
                fail = svc_error(data)
                if fail:
                    return fail
                return web.json_response({"ok": True, "filters": data.get("filters")})
            if kind == "catalog":
                params = {}
                for k in ("origin", "country", "genre", "year", "sort", "page",
                          "fhd", "hd", "subs"):
                    v = request.query.get(k)
                    if v:
                        params[k] = v
                data = await asyncio.to_thread(
                    seasonvar_api, "/api/catalog", params, 90)
                fail = svc_error(data)
                if fail:
                    return fail
                return web.json_response({"ok": True, "catalog": data.get("catalog")})
            if kind == "play":
                url = request.query.get("url", "")
                if not url:
                    return web.json_response({"ok": False, "error": "url_required"}, status=400)
                params = {"url": url}
                for k in ("translation", "episode"):
                    v = request.query.get(k)
                    if v:
                        params[k] = v
                # 45 s, the command door's budget (0.5.0, Qwen audit
                # #4): this door is what the player's next-episode
                # resolve actually calls, and it used the 30 s
                # default while the service behind it may spend
                # 15+15 s fetching the season page and playlist.
                data = await asyncio.to_thread(seasonvar_api, "/api/play", params, 45)
                if data.get("ok") is False:
                    return web.json_response(
                        {"ok": False, "error": data.get("error") or "seasonvar_error"},
                        status=int(data.get("_status", 502)))
                return web.json_response({"ok": True, "play": data.get("play")})
            if kind == "top":
                period = request.query.get("period") or "day"
                if period not in ("day", "week", "month"):
                    period = "day"
                top_params = {"period": period}
                quality = request.query.get("quality")
                if quality in ("fhd", "hd", "subs"):
                    top_params["quality"] = quality
                data = await asyncio.to_thread(
                    seasonvar_api, "/api/top", top_params)
                if data.get("ok") is False:
                    return web.json_response(
                        {"ok": False, "error": data.get("error") or "seasonvar_error"},
                        status=int(data.get("_status", 502)))
                return web.json_response(
                    {"ok": True, "period": data.get("period", period),
                     "items": data.get("items", [])})
            raise web.HTTPNotFound()
        except web.HTTPException:
            raise
        except Exception as e:
            return web.json_response(
                {"ok": False, "error": "seasonvar_unavailable: %s" % type(e).__name__},
                status=502)

    async def update_manifest_handler(self, request):
        if not self._device_auth(request):
            return web.json_response({"error": "unauthorized"}, status=401)
        path = os.path.join(UPDATE_DIR, "update.json")
        if not os.path.exists(path):
            return web.json_response({"error": "no_update_published"}, status=404)
        try:
            with open(path) as f: manifest = json.load(f)
        except Exception:
            return web.json_response({"error": "no_update_published"}, status=404)
        return web.json_response(manifest)

    async def update_apk_handler(self, request):
        if not self._device_auth(request):
            return web.json_response({"error": "unauthorized"}, status=401)
        path = os.path.join(UPDATE_DIR, "app.apk")
        if not os.path.exists(path):
            return web.json_response({"error": "no_update_published"}, status=404)
        resp = web.FileResponse(path)
        resp.content_type = "application/vnd.android.package-archive"
        return resp

    async def transition_apk_handler(self, request):
        """One-time transition delivery: unguessable slug path, no headers.
        The slug lives in update/transition.slug (server-side only); the
        route serves the currently published update APK. Remove the slug
        file to retire the channel."""
        slug = request.match_info.get("slug") or ""
        slug_file = os.path.join(UPDATE_DIR, "transition.slug")
        expected = ""
        try:
            with open(slug_file) as f: expected = f.read().strip()
        except Exception:
            pass
        if not expected or not secrets.compare_digest(slug, expected):
            return web.json_response({"error": "not_found"}, status=404)
        path = os.path.join(UPDATE_DIR, "app.apk")
        if not os.path.exists(path):
            return web.json_response({"error": "no_update_published"}, status=404)
        resp = web.FileResponse(path)
        resp.content_type = "application/vnd.android.package-archive"
        return resp

    async def publish_update_handler(self, request):
        apk_bytes = None
        version_code = 0
        version_name = ""
        try:
            if (request.content_type or "").startswith("multipart/"):
                reader = await request.multipart()
                async for part in reader:
                    if part.name in ("file", "apk"):
                        apk_bytes = await part.read()
                    elif part.name == "versionCode":
                        version_code = int((await part.text()).strip() or 0)
                    elif part.name == "versionName":
                        version_name = (await part.text()).strip()
            else:
                apk_bytes = await request.read()
                version_code = int(request.query.get("versionCode") or 0)
                version_name = request.query.get("versionName") or ""
        except Exception:
            import traceback; traceback.print_exc()
            return web.json_response({"ok": False, "error": "bad_publish_request"}, status=400)
        if not apk_bytes:
            return web.json_response({"ok": False, "error": "apk_required"}, status=400)
        if version_code <= 0:
            return web.json_response({"ok": False, "error": "version_code_required"}, status=400)
        try:
            with zipfile.ZipFile(io.BytesIO(apk_bytes)) as zf:
                names = set(zf.namelist())
            if "AndroidManifest.xml" not in names or "classes.dex" not in names:
                return web.json_response({"ok": False, "error": "invalid_apk"}, status=400)
        except zipfile.BadZipFile:
            return web.json_response({"ok": False, "error": "invalid_apk"}, status=400)
        sha = hashlib.sha256(apk_bytes).hexdigest()
        manifest = {"versionCode": version_code, "versionName": version_name,
                    "sha256": sha, "size": len(apk_bytes),
                    "apk_url": "/agent/app.apk",
                    "published_at": time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime())}
        os.makedirs(UPDATE_DIR, exist_ok=True)
        # Atomic publish: APK file first, manifest last (agents key on it).
        atomic_write_bytes(os.path.join(UPDATE_DIR, "app.apk"), apk_bytes)
        atomic_write_json(os.path.join(UPDATE_DIR, "update.json"), manifest, indent=2)
        print("%s publish_update versionCode=%s versionName=%s sha256=%s size=%s" % (
            manifest["published_at"], version_code, version_name, sha, len(apk_bytes)), flush=True)
        return web.json_response({"ok": True, **manifest})

    async def healthz_handler(self, request):
        return web.json_response({
            "ok": True,
            "protocol_version": PROTOCOL_VERSION,
            "devices_online": len(self.conns),
        })

    async def token_handler(self, request):
        try: body = await read_json_capped(request, MAX_JSON_BODY)
        except Exception: return web.json_response({"ok": False, "error": "bad_json"}, status=400)
        did = body.get("device_id")
        if not is_valid_device_id(did):
            return web.json_response({"ok": False, "error": "invalid_device_id"}, status=400)
        existing = dict(self.registry.get(did) or {})
        token = secrets.token_urlsafe(24)
        existing["name"] = body.get("name") or existing.get("name") or did
        existing["model"] = body.get("model") or existing.get("model")
        existing["token"] = token
        existing.setdefault("last_seen", None)
        self.registry[did] = existing
        save_registry(self.registry)
        old_ws = self.conns.pop(did, None)
        if old_ws is not None and not old_ws.closed:
            await old_ws.close(code=1000, message=b"token_rotated")
        return web.json_response({"device_id": did, "token": token})

@web.middleware
async def api_key_middleware(request, handler):
    """HTTP API auth. The master key (env RELAY_API_KEY) has full access,
    including /admin/*. Scoped guest keys (guests.json, managed with
    --new-guest / --revoke-guest) authenticate /devices, /cmd and
    /api/shot/* only, and only within their device scope; handlers enforce
    the device and command scopes via request["guest"] (None means
    master). A guest key past its expires_at is answered 403
    guest_expired (and the attempt is journaled as denied on /cmd and
    /capsule), so a dead key is distinguishable from a wrong one.
    Fail closed. All /admin/* paths (including /admin/token) require
    the master key. The /ws agent path uses per-device tokens."""
    if request.path in ("/devices", "/cmd", "/capsule") \
            or request.path.startswith("/api/shot/") \
            or request.path.startswith("/cmd_status/") \
            or request.path.startswith("/admin/"):
        master = os.environ.get("RELAY_API_KEY") or ""
        given = request.headers.get("X-Api-Key") or ""
        if master and secrets.compare_digest(given, master):
            request["guest"] = None
            return await handler(request)
        if request.path.startswith("/admin/"):
            return web.json_response({"ok": False, "error": "unauthorized"}, status=401)
        guest, state = lookup_guest(given)
        if state == "expired":
            body = {"ok": False, "error": "guest_expired"}
            relay = request.app.get("relay")
            if relay is not None and request.path in ("/cmd", "/capsule"):
                try:
                    data = await read_json_capped(request, MAX_JSON_BODY)
                    device = data.get("device")
                    cmd_id = data.get("cmd_id") or uuid.uuid4().hex
                    action = ("capsule.deliver" if request.path == "/capsule"
                              else data.get("action"))
                    if isinstance(device, str) and device and isinstance(action, str) \
                            and relay.journal.get(device, cmd_id) is None:
                        return relay._journal_denied(
                            device, cmd_id, action, caller_name(guest),
                            "guest_expired", body)
                except Exception:
                    pass
            return web.json_response(body, status=403)
        if guest is None:
            return web.json_response({"ok": False, "error": "unauthorized"}, status=401)
        request["guest"] = guest
    try:
        return await handler(request)
    except web.HTTPRequestEntityTooLarge:
        return web.json_response({"ok": False, "error": "payload_too_large"}, status=413)

def make_app():
    r = Relay()
    # client_max_size: APK uploads for publish_update exceed aiohttp's 1 MiB default.
    app = web.Application(middlewares=[api_key_middleware], client_max_size=64 * 1024 * 1024)
    app["relay"] = r
    app.router.add_get("/healthz", r.healthz_handler)
    app.router.add_get("/ws", r.ws_handler)
    app.router.add_get("/devices", r.devices_handler)
    app.router.add_post("/cmd", r.cmd_handler)
    app.router.add_post("/capsule", r.capsule_handler)
    app.router.add_get("/cmd_status/{cmd_id}", r.cmd_status_handler)
    app.router.add_post("/admin/token", r.token_handler)
    app.router.add_get("/agent/update.json", r.update_manifest_handler)
    app.router.add_get("/agent/app.apk", r.update_apk_handler)
    app.router.add_get("/agent/home/winter/{name}", r.winter_handler)
    app.router.add_get("/agent/seasonvar/{kind}", r.seasonvar_agent_handler)
    app.router.add_post("/agent/shot", r.agent_shot_handler)
    app.router.add_post("/agent/pair/request", r.pair_request_handler)
    app.router.add_post("/agent/pair/poll", r.pair_poll_handler)
    app.router.add_get("/agent/pair/qr", r.pair_qr_handler)
    app.router.add_get("/pair/{code}", r.pair_page_handler)
    app.router.add_get("/api/shot/{device_id}", r.api_shot_handler)
    app.router.add_post("/admin/publish_update", r.publish_update_handler)
    app.router.add_post("/admin/approve_pairing", r.approve_pairing_handler)
    app.router.add_get("/d/{slug}/app-tv1.apk", r.transition_apk_handler)
    return app

if __name__ == "__main__":
    ap = argparse.ArgumentParser()
    ap.add_argument("--host", default="127.0.0.1")
    ap.add_argument("--port", type=int, default=8765)
    ap.add_argument("--new-token", metavar="DEVICE_ID", help="generate token for device and exit")
    ap.add_argument("--new-guest", metavar="NAME", help="create a scoped guest API key and exit")
    ap.add_argument("--guest-devices", default="*", help="comma-separated device ids for --new-guest (default: *)")
    ap.add_argument("--guest-days", type=int, default=0, help="expiry in days for --new-guest (0 = no expiry)")
    ap.add_argument("--guest-hours", type=int, default=0, help="expiry in hours for --new-guest (added to --guest-days)")
    ap.add_argument("--guest-scopes", default="", help="comma-separated command scopes for --new-guest "
                        "(volume,media,launch,navigation,input,observe,screenshot,capsule); "
                        "empty = legacy guest with all scopes")
    ap.add_argument("--list-guests", action="store_true", help="list guest keys (names/scopes only) and exit")
    ap.add_argument("--revoke-guest", metavar="NAME", help="revoke a guest key by name and exit")
    ap.add_argument("--list-pairings", action="store_true", help="list pairing requests and exit")
    ap.add_argument("--approve-pairing", metavar="CODE", help="approve a pairing code and exit")
    ap.add_argument("--device-id", metavar="ID", help="device id for --approve-pairing")
    ap.add_argument("--name", metavar="NAME", help="device name for --approve-pairing")
    a = ap.parse_args()
    if a.list_pairings:
        now = time.time()
        out = []
        for code, rec in sorted(load_pairings().items()):
            out.append({"code": code, "status": rec.get("status"),
                        "model": (rec.get("capabilities") or {}).get("model"),
                        "age_s": int(now - rec.get("created_at", now))})
        print(json.dumps(out, indent=1))
        sys.exit(0)
    if a.approve_pairing:
        pairings = load_pairings()
        rec = pairings.get(a.approve_pairing)
        if rec is None or rec.get("status") != "pending":
            print(json.dumps({"ok": False, "error": "no_pending_pairing"}))
            sys.exit(1)
        if not is_valid_device_id(a.device_id):
            print(json.dumps({"ok": False, "error": "invalid_device_id"}))
            sys.exit(1)
        reg = load_registry()
        tok = secrets.token_urlsafe(24)
        existing = dict(reg.get(a.device_id) or {})
        existing["name"] = a.name or existing.get("name") or a.device_id
        existing["model"] = (rec.get("capabilities") or {}).get("model") or existing.get("model")
        existing["token"] = tok
        existing.setdefault("last_seen", None)
        reg[a.device_id] = existing
        save_registry(reg)
        rec["status"] = "approved"
        rec["device_id"] = a.device_id
        rec["token"] = tok
        save_pairings(pairings)
        print(json.dumps({"ok": True, "device_id": a.device_id, "approved": a.approve_pairing}))
        sys.exit(0)
    if a.list_guests:
        print(json.dumps([{k: g.get(k) for k in ("name", "devices", "scopes", "expires_at", "revoked")}
                          for g in load_guests()], indent=1))
        sys.exit(0)
    if a.revoke_guest:
        guests = load_guests()
        hit = False
        for g in guests:
            if g.get("name") == a.revoke_guest:
                g["revoked"] = True; hit = True
        save_guests(guests)
        print(json.dumps({"revoked": a.revoke_guest, "found": hit}))
        sys.exit(0)
    if a.new_guest:
        scopes = [s.strip() for s in a.guest_scopes.split(",") if s.strip()]
        bad = [s for s in scopes if s not in SCOPES]
        if bad:
            print(json.dumps({"ok": False, "error": "unknown_scopes", "scopes": bad}))
            sys.exit(1)
        ttl_s = a.guest_days * 86400 + a.guest_hours * 3600
        key = secrets.token_hex(24)
        guests = load_guests()
        guests.append({
            "name": a.new_guest,
            "sha256": hashlib.sha256(key.encode()).hexdigest(),
            "devices": [d.strip() for d in a.guest_devices.split(",") if d.strip()],
            "scopes": scopes or None,
            "expires_at": (time.time() + ttl_s) if ttl_s else None,
            "revoked": False,
        })
        save_guests(guests)
        print(json.dumps({"guest": a.new_guest, "api_key": key,
                          "devices": guests[-1]["devices"],
                          "scopes": guests[-1]["scopes"],
                          "expires_at": guests[-1]["expires_at"]}))
        sys.exit(0)
    if a.new_token:
        if not is_valid_device_id(a.new_token):
            print(json.dumps({"ok": False, "error": "invalid_device_id"}))
            sys.exit(1)
        reg = load_registry()
        tok = secrets.token_urlsafe(24)
        existing = dict(reg.get(a.new_token) or {})
        existing["name"] = existing.get("name") or a.new_token
        existing.setdefault("model", None)
        existing["token"] = tok
        existing.setdefault("last_seen", None)
        reg[a.new_token] = existing
        save_registry(reg)
        print(json.dumps({"device_id": a.new_token, "token": tok}))
        sys.exit(0)
    web.run_app(make_app(), host=a.host, port=a.port)
