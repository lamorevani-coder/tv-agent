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
  GET  /devices           -> {"devices":[{device_id,name,model,online,last_seen}]}
  POST /cmd {device, action, args} -> agent reply verbatim (waits, timeout)
  POST /admin/token {device_id, name} -> {device_id, token}  (CLI/local use)
  GET /devices and POST /cmd require header X-Api-Key matching the
  RELAY_API_KEY environment variable; missing/wrong key -> 401.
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
import argparse, asyncio, hashlib, json, os, secrets, sys, time, uuid
from aiohttp import web
from memory_gate import MemoryGate, error as memory_error
from module_catalog import offer as module_offer

BASE = os.path.dirname(os.path.abspath(__file__))
REGISTRY = os.path.join(BASE, "devices.json")
GUESTS_FILE = os.path.join(BASE, "guests.json")


def load_guests():
    try:
        with open(GUESTS_FILE) as f:
            data = json.load(f)
        return data if isinstance(data, list) else []
    except Exception:
        return []


def save_guests(guests):
    tmp = GUESTS_FILE + ".tmp"
    with open(tmp, "w") as f:
        json.dump(guests, f, indent=1)
    os.replace(tmp, GUESTS_FILE)


def find_guest(key):
    """Guest entry for a raw API key, or None. Keys are stored as sha256
    hashes only; revoked or expired entries do not authenticate."""
    if not key:
        return None
    digest = hashlib.sha256(key.encode()).hexdigest()
    for g in load_guests():
        if g.get("revoked"):
            continue
        exp = g.get("expires_at")
        if exp and time.time() > exp:
            continue
        if secrets.compare_digest(digest, str(g.get("sha256") or "")):
            return g
    return None


def guest_allows(guest, device_id):
    devices = (guest or {}).get("devices") or []
    return "*" in devices or device_id in devices


PAIRINGS_FILE = os.path.join(BASE, "pairings.json")
PAIRING_TTL = 600


def load_pairings():
    try:
        with open(PAIRINGS_FILE) as f:
            data = json.load(f)
        return data if isinstance(data, dict) else {}
    except Exception:
        return {}


def save_pairings(pairings):
    tmp = PAIRINGS_FILE + ".tmp"
    with open(tmp, "w") as f:
        json.dump(pairings, f, indent=1)
    os.replace(tmp, PAIRINGS_FILE)
PAYLOAD_FILE = os.path.join(BASE, "payload.json")
UPDATE_DIR = os.path.join(BASE, "update")
SHOTS_DIR = os.path.join(BASE, "shots")
EVENTS_LOG = os.path.join(BASE, "update-events.log")
CMD_TIMEOUT = 15.0
UPDATE_CMD_TIMEOUT = 60.0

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
    enabled = report.get("active_modules")
    if report.get("module_api") != 1 or (isinstance(enabled, list) and "media" in enabled):
        actions += ["media.play", "media.stop"]
    if report.get("module_api") == 1:
        actions += ["home.status"]
        if isinstance(enabled, list) and "home" in enabled:
            actions += ["home.show", "home.move"]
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
        "needs_accessibility_for": ["key.home", "key.back", "screen.off"],
        "accessibility_ok": a11y,
        "screen_class": "uhd" if width >= 3840 else ("fhd" if width >= 1920 else "hd" if width >= 1280 else "sd"),
        "youtube_search_via_deeplink": True,
        "youtube_app_installed": "com.google.android.youtube.tv" in apps or "com.google.android.youtube" in apps,
        "launchable_app_count": len(apps),
    }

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
    tmp = REGISTRY + ".tmp"
    with open(tmp, "w") as f: json.dump(reg, f, indent=2, ensure_ascii=False)
    os.replace(tmp, REGISTRY)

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
                    if not device_id or entry is None or entry.get("token") != token:
                        await ws.send_json({"type": "error", "error": "bad_token"})
                        await ws.close(); return ws
                    entry["name"] = data.get("name") or entry.get("name")
                    entry["model"] = data.get("model") or entry.get("model")
                    if isinstance(data.get("capabilities"), dict):
                        entry["capabilities"] = data["capabilities"]
                        entry["profile"] = build_profile(data["capabilities"])
                    entry["last_seen"] = time.time()
                    save_registry(self.registry)
                    self.conns[device_id] = ws
                    reply = {"type": "hello_ok", "device_id": device_id}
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
                            report = entry.get("capabilities") or {}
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
                    # Agent lifecycle events (self-update etc.): log only.
                    line = "%s event device=%s name=%s data=%s" % (
                        time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime()),
                        device_id, data.get("name"),
                        json.dumps(data.get("data") or {}, ensure_ascii=False))
                    print(line, flush=True)
                    try:
                        with open(EVENTS_LOG, "a") as f: f.write(line + "\n")
                    except Exception:
                        pass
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
            out.append({"device_id": did, "name": e.get("name"), "model": e.get("model"),
                        "online": did in self.conns, "last_seen": e.get("last_seen"),
                        "capabilities": e.get("capabilities"), "profile": e.get("profile")})
            if did in self.guarded:
                out[-1]["memory_policy"] = {"required": True, "start": "knowledge.read",
                    "header": "X-TV-Session", "finish": "knowledge.finish"}
        return web.json_response({"devices": out})

    async def cmd_handler(self, request):
        try: body = await request.json()
        except Exception: return web.json_response({"ok": False, "error": "bad_json"}, status=400)
        if not isinstance(body, dict) or not isinstance(body.get("args", {}), dict):
            return web.json_response({"ok": False, "error": "bad_command"}, status=400)
        device, action, args = body.get("device"), body.get("action"), body.get("args", {})
        if not isinstance(device,str) or not isinstance(action,str):
            return web.json_response({"ok": False, "error": "bad_command"}, status=400)
        if not device or not action:
            return web.json_response({"ok": False, "error": "device_and_action_required"}, status=400)
        guest = request.get("guest")
        if guest is not None and not guest_allows(guest, device):
            return web.json_response({"ok": False, "error": "out_of_scope"}, status=403)
        ws = self.conns.get(device)
        if device not in self.registry:
            return web.json_response({"ok": False, "error": "unknown_device"}, status=404)
        if ws is None or ws.closed:
            return web.json_response({"ok": False, "error": "device_offline", "device": device})
        async def send(name, params):
            return await self.exchange(device, ws, name, params)
        try:
            if device in self.guarded:
                return await self.memory.handle(request,device,ws,body,send)
            return web.json_response(await send(action,args))
        except asyncio.TimeoutError:
            return web.json_response({"ok":False,"error":"agent_timeout"},status=504)
        except ConnectionError:
            return web.json_response({"ok":False,"error":"device_disconnected"},status=503)

    async def exchange(self, device, ws, action, args):
        if ws is not self.conns.get(device) or ws.closed:
            raise ConnectionError()
        cid = uuid.uuid4().hex
        fut = asyncio.get_running_loop().create_future()
        self.pending[cid] = (ws, fut)
        # update.check includes a full APK download on the agent side.
        timeout = UPDATE_CMD_TIMEOUT if action == "update.check" else CMD_TIMEOUT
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
        (--approve-pairing) before any token exists."""
        try: body = await request.json()
        except Exception: return web.json_response({"ok": False, "error": "bad_json"}, status=400)
        code = str(body.get("code") or "")
        if not (code.isdigit() and len(code) == 6):
            return web.json_response({"ok": False, "error": "bad_code"}, status=400)
        pairings = load_pairings()
        pairings[code] = {"capabilities": body.get("capabilities") or {},
                          "created_at": time.time(), "status": "pending",
                          "device_id": None, "token": None, "delivered": False}
        save_pairings(pairings)
        return web.json_response({"ok": True, "expires_in": PAIRING_TTL})

    async def approve_pairing_handler(self, request):
        """Operator approval, in-process (master key only — the middleware
        enforces it). Mutates the live registry: the --approve-pairing CLI
        edits the file from another process and a running relay would not
        see (and could overwrite) the change, so with a live server this
        endpoint is the approval path."""
        try: body = await request.json()
        except Exception: return web.json_response({"ok": False, "error": "bad_json"}, status=400)
        code = str(body.get("code") or "")
        device_id = str(body.get("device_id") or "")
        if not device_id:
            return web.json_response({"ok": False, "error": "device_id_required"}, status=400)
        pairings = load_pairings()
        rec = pairings.get(code)
        if rec is None or rec.get("status") != "pending" \
                or time.time() - rec.get("created_at", 0) > PAIRING_TTL:
            return web.json_response({"ok": False, "error": "no_pending_pairing"}, status=404)
        existing = self.registry.get(device_id) or {}
        tok = secrets.token_urlsafe(24)
        self.registry[device_id] = {
            "name": body.get("name") or existing.get("name") or device_id,
            "model": (rec.get("capabilities") or {}).get("model") or existing.get("model"),
            "token": tok, "last_seen": existing.get("last_seen")}
        save_registry(self.registry)
        rec["status"] = "approved"
        rec["device_id"] = device_id
        rec["token"] = tok
        save_pairings(pairings)
        return web.json_response({"ok": True, "device_id": device_id, "approved": code})

    async def pair_poll_handler(self, request):
        """Agent polls for the operator's decision. The token is handed
        over exactly once; the record is scrubbed on delivery."""
        try: body = await request.json()
        except Exception: return web.json_response({"ok": False, "error": "bad_json"}, status=400)
        code = str(body.get("code") or "")
        pairings = load_pairings()
        rec = pairings.get(code)
        if rec is None or time.time() - rec.get("created_at", 0) > PAIRING_TTL:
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
        return web.json_response({"status": "pending"})

    async def pair_qr_handler(self, request):
        """QR module matrix for the pairing code, so the agent can draw
        the QR on the TV screen without carrying a QR library itself."""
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
        rec = load_pairings().get(code)
        model = ""
        if rec:
            raw = str((rec.get("capabilities") or {}).get("model") or "")
            model = "".join(ch for ch in raw if ch.isalnum() or ch in " -_")
        state = ("не найден или истёк" if not rec else
                 "подтверждён" if rec.get("status") == "approved"
                 else "ожидает подтверждения оператора")
        page = ("<!doctype html><meta charset='utf-8'><title>TV Agent pairing</title>"
                "<body style='font-family:sans-serif;max-width:34em;margin:3em auto;padding:0 1em'>"
                "<h1>TV Agent — сопряжение</h1>"
                f"<p>Код: <b>{code}</b></p><p>Устройство: {model or '—'}</p>"
                f"<p>Состояние: {state}.</p>"
                "<p>Подтверждение выполняет оператор сервера. Эта страница ничего не подключает сама.</p></body>")
        return web.Response(text=page, content_type="text/html")

    # ---------- screenshots (ui.shot) ----------

    async def agent_shot_handler(self, request):
        """Agent uploads a JPEG screenshot of its screen. Authenticated
        by the device token; the shot is stored as that device's last
        shot, atomically replacing the previous one."""
        device_id = self._device_id_for_token(request)
        if device_id is None:
            return web.json_response({"error": "unauthorized"}, status=401)
        body = await request.read()
        if not body:
            return web.json_response({"ok": False, "error": "empty_shot"}, status=400)
        os.makedirs(SHOTS_DIR, exist_ok=True)
        path = os.path.join(SHOTS_DIR, device_id + ".jpg")
        tmp = path + ".tmp"
        with open(tmp, "wb") as f: f.write(body)
        os.replace(tmp, path)
        print("%s shot device=%s size=%s" % (
            time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime()), device_id, len(body)), flush=True)
        return web.json_response({"ok": True, "size": len(body)})

    async def api_shot_handler(self, request):
        """Operator fetches a device's last screenshot (X-Api-Key via
        the middleware). 404 no_shot until the agent uploads one."""
        device_id = request.match_info.get("device_id") or ""
        guest = request.get("guest")
        if guest is not None and not guest_allows(guest, device_id):
            return web.json_response({"error": "out_of_scope"}, status=403)
        if device_id in self.guarded and not self.memory.valid(
                device_id, request.headers.get("X-Api-Key",""),
                request.headers.get("X-TV-Session"), self.conns.get(device_id)):
            return memory_error("knowledge_read_required",next_action="knowledge.read")
        path = os.path.join(SHOTS_DIR, device_id + ".jpg")
        if device_id not in self.registry or not os.path.exists(path):
            return web.json_response({"error": "no_shot"}, status=404)
        resp = web.FileResponse(path)
        resp.content_type = "image/jpeg"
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
        if not version_code:
            return web.json_response({"ok": False, "error": "version_code_required"}, status=400)
        sha = hashlib.sha256(apk_bytes).hexdigest()
        manifest = {"versionCode": version_code, "versionName": version_name,
                    "sha256": sha, "size": len(apk_bytes),
                    "apk_url": "/agent/app.apk",
                    "published_at": time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime())}
        os.makedirs(UPDATE_DIR, exist_ok=True)
        # Atomic publish: APK file first, manifest last (agents key on it).
        tmp_apk = os.path.join(UPDATE_DIR, "app.apk.tmp")
        with open(tmp_apk, "wb") as f: f.write(apk_bytes)
        os.replace(tmp_apk, os.path.join(UPDATE_DIR, "app.apk"))
        tmp_json = os.path.join(UPDATE_DIR, "update.json.tmp")
        with open(tmp_json, "w") as f: json.dump(manifest, f, indent=2)
        os.replace(tmp_json, os.path.join(UPDATE_DIR, "update.json"))
        print("%s publish_update versionCode=%s versionName=%s sha256=%s size=%s" % (
            manifest["published_at"], version_code, version_name, sha, len(apk_bytes)), flush=True)
        return web.json_response({"ok": True, **manifest})

    async def token_handler(self, request):
        try: body = await request.json()
        except Exception: return web.json_response({"ok": False, "error": "bad_json"}, status=400)
        did = body.get("device_id")
        if not did: return web.json_response({"ok": False, "error": "device_id_required"}, status=400)
        token = secrets.token_urlsafe(24)
        self.registry[did] = {"name": body.get("name") or did, "model": body.get("model"),
                              "token": token, "last_seen": None}
        save_registry(self.registry)
        return web.json_response({"device_id": did, "token": token})

@web.middleware
async def api_key_middleware(request, handler):
    """HTTP API auth. The master key (env RELAY_API_KEY) has full access,
    including /admin/*. Scoped guest keys (guests.json, managed with
    --new-guest / --revoke-guest) authenticate /devices, /cmd and
    /api/shot/* only, and only within their device scope; handlers enforce
    the scope via request["guest"] (None means master). Fail closed.
    The /ws agent path and /admin/token are not handled here."""
    if request.path in ("/devices", "/cmd") \
            or request.path.startswith("/api/shot/") \
            or request.path.startswith("/admin/"):
        master = os.environ.get("RELAY_API_KEY") or ""
        given = request.headers.get("X-Api-Key") or ""
        if master and secrets.compare_digest(given, master):
            request["guest"] = None
            return await handler(request)
        if request.path.startswith("/admin/"):
            return web.json_response({"ok": False, "error": "unauthorized"}, status=401)
        guest = find_guest(given)
        if guest is None:
            return web.json_response({"ok": False, "error": "unauthorized"}, status=401)
        request["guest"] = guest
    return await handler(request)

def make_app():
    r = Relay()
    # client_max_size: APK uploads for publish_update exceed aiohttp's 1 MiB default.
    app = web.Application(middlewares=[api_key_middleware], client_max_size=64 * 1024 * 1024)
    app.router.add_get("/ws", r.ws_handler)
    app.router.add_get("/devices", r.devices_handler)
    app.router.add_post("/cmd", r.cmd_handler)
    app.router.add_post("/admin/token", r.token_handler)
    app.router.add_get("/agent/update.json", r.update_manifest_handler)
    app.router.add_get("/agent/app.apk", r.update_apk_handler)
    app.router.add_get("/agent/home/winter/{name}", r.winter_handler)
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
        if not a.device_id:
            print(json.dumps({"ok": False, "error": "device_id_required"}))
            sys.exit(1)
        reg = load_registry()
        tok = secrets.token_urlsafe(24)
        existing = reg.get(a.device_id) or {}
        reg[a.device_id] = {"name": a.name or existing.get("name") or a.device_id,
                            "model": (rec.get("capabilities") or {}).get("model") or existing.get("model"),
                            "token": tok, "last_seen": existing.get("last_seen")}
        save_registry(reg)
        rec["status"] = "approved"
        rec["device_id"] = a.device_id
        rec["token"] = tok
        save_pairings(pairings)
        print(json.dumps({"ok": True, "device_id": a.device_id, "approved": a.approve_pairing}))
        sys.exit(0)
    if a.list_guests:
        print(json.dumps([{k: g.get(k) for k in ("name", "devices", "expires_at", "revoked")}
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
        key = secrets.token_hex(24)
        guests = load_guests()
        guests.append({
            "name": a.new_guest,
            "sha256": hashlib.sha256(key.encode()).hexdigest(),
            "devices": [d.strip() for d in a.guest_devices.split(",") if d.strip()],
            "expires_at": (time.time() + a.guest_days * 86400) if a.guest_days else None,
            "revoked": False,
        })
        save_guests(guests)
        print(json.dumps({"guest": a.new_guest, "api_key": key,
                          "devices": guests[-1]["devices"],
                          "expires_at": guests[-1]["expires_at"]}))
        sys.exit(0)
    if a.new_token:
        reg = load_registry()
        tok = secrets.token_urlsafe(24)
        reg[a.new_token] = {"name": a.new_token, "model": None, "token": tok, "last_seen": None}
        save_registry(reg)
        print(json.dumps({"device_id": a.new_token, "token": tok}))
        sys.exit(0)
    web.run_app(make_app(), host=a.host, port=a.port)
