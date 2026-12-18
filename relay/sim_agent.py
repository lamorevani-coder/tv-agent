#!/usr/bin/env python3
"""Simulated TV agent: connects to the relay, registers, answers commands with mocks.
Run: .venv/bin/python sim_agent.py --url ws://127.0.0.1:8765/ws --device sim-tv-1 --token <token>
"""
import argparse, asyncio, hashlib, json
from aiohttp import ClientSession, WSMsgType

SIM_VERSION_CODE = 2  # sim pretends to run agent 0.1.1
SIM_VERSION_NAME = "0.1.1"

CAPS = {"manufacturer": "SimCorp", "model": "SIM-AndroidTV-34", "device": "simtv",
        "android_version": "14", "api_level": 34, "screen": {"width": 3840, "height": 2160, "density_dpi": 640},
        "launchable_apps": ["com.google.android.youtube.tv", "com.netflix.mediaclient", "org.mozilla.tv.firefox"],
        "accessibility_enabled": True,
        "audio_streams": ["music", "alarm", "notification", "system", "ring", "dtmf"],
        "abis": ["arm64-v8a"], "hardware": "simboard", "default_launcher": "com.google.android.tvlauncher",
        "ui_mode": "television"}
STATE = {"volume": 12, "muted": False, "screen_on": True, "foreground": "com.google.android.youtube.tv",
         "capabilities": CAPS, "agent_version_code": SIM_VERSION_CODE, "agent_version_name": SIM_VERSION_NAME}

def http_base(ws_url):
    u = ws_url
    if u.startswith("wss://"): u = "https://" + u[6:]
    elif u.startswith("ws://"): u = "http://" + u[5:]
    i = u.find("/", u.find("://") + 3)
    return u[:i] if i >= 0 else u

async def update_check(s, base, token, ws, source):
    """Mirror of the real agent's Updater: manifest -> download -> sha256."""
    result = {"checked": True, "installed_version_code": SIM_VERSION_CODE,
              "update_available": False, "offered": False}
    hdr = {"X-Device-Token": token}
    async with s.get(base + "/agent/update.json", headers=hdr) as resp:
        if resp.status == 404:
            result["reason"] = "no_update_published"
            print("sim: update check (%s): no update published" % source, flush=True)
            return result
        if resp.status != 200:
            result["error"] = "manifest_http_%s" % resp.status
            print("sim: update check failed:", result["error"], flush=True)
            return result
        manifest = await resp.json()
    remote = int(manifest.get("versionCode") or 0)
    result["remote_version_code"] = remote
    if remote <= SIM_VERSION_CODE:
        print("sim: update check (%s): up to date (remote %s)" % (source, remote), flush=True)
        return result
    await ws.send_json({"type": "event", "name": "update_available",
                        "data": {"from_version_code": SIM_VERSION_CODE, "to_version_code": remote,
                                 "version_name": manifest.get("versionName"), "source": source}})
    apk_url = manifest.get("apk_url") or "/agent/app.apk"
    if not apk_url.startswith("http"): apk_url = base + apk_url
    async with s.get(apk_url, headers=hdr) as resp:
        if resp.status != 200:
            result["error"] = "download_http_%s" % resp.status
            await ws.send_json({"type": "event", "name": "update_failed",
                                "data": {"reason": result["error"], "source": source}})
            return result
        data = await resp.read()
    sha = hashlib.sha256(data).hexdigest()
    if manifest.get("size") is not None and len(data) != int(manifest["size"]):
        result["error"] = "size_mismatch"
    elif sha != manifest.get("sha256"):
        result["error"] = "sha256_mismatch"
    if result.get("error"):
        await ws.send_json({"type": "event", "name": "update_failed",
                            "data": {"reason": result["error"], "source": source}})
        print("sim: update FAILED:", result["error"], flush=True)
        return result
    with open("/tmp/sim-update.apk", "wb") as f: f.write(data)
    print("sim: update v%s (%s) downloaded, sha256 verified OK (%d bytes) -> /tmp/sim-update.apk"
          % (remote, manifest.get("versionName"), len(data)), flush=True)
    await ws.send_json({"type": "event", "name": "update_offered",
                        "data": {"version_code": remote, "version_name": manifest.get("versionName"),
                                 "source": source}})
    result["update_available"] = True
    result["offered"] = True
    result["version_code"] = remote
    return result

async def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--url", default="ws://127.0.0.1:8765/ws")
    ap.add_argument("--device", default="sim-tv-1")
    ap.add_argument("--token", required=True)
    a = ap.parse_args()
    base = http_base(a.url)
    async with ClientSession() as s:
        async with s.ws_connect(a.url) as ws:
            await ws.send_json({"type": "hello", "device_id": a.device,
                                "name": "Sim TV (гостиная)", "model": "SIM-AndroidTV-34", "token": a.token,
                                "capabilities": CAPS})
            async for msg in ws:
                if msg.type != WSMsgType.TEXT: continue
                d = json.loads(msg.data)
                if d.get("type") == "hello_ok":
                    if d.get("payload"): print("sim: server payload decision:", d["payload"], flush=True)
                    await update_check(s, base, a.token, ws, "startup")
                    continue
                if d.get("type") == "pong": continue
                if d.get("type") == "error":
                    print("relay error:", d, flush=True); return
                cid, action, args = d.get("id"), d.get("action"), d.get("args") or {}
                if action == "update.check":
                    r = await update_check(s, base, a.token, ws, "command")
                    await ws.send_json({"id": cid, "ok": True, "result": r}); continue
                if action == "volume.set":
                    STATE["volume"] = int(args.get("level", STATE["volume"])); r = {"volume": STATE["volume"]}
                elif action == "volume.up": STATE["volume"] += 1; r = {"volume": STATE["volume"]}
                elif action == "volume.down": STATE["volume"] -= 1; r = {"volume": STATE["volume"]}
                elif action == "volume.mute": STATE["muted"] = not STATE["muted"]; r = {"muted": STATE["muted"]}
                elif action == "app.launch": r = {"launched": args.get("package"), "url": args.get("url")}
                elif action == "app.youtube_search": r = {"launched": "youtube_search", "query": args.get("query")}
                elif action in ("key.home", "key.back"): r = {"key": action}
                elif action == "screen.off": STATE["screen_on"] = False; r = {"screen_on": False}
                elif action in ("media.play_pause", "media.next", "media.prev"): r = {"media": action}
                elif action == "device.state": r = dict(STATE)
                elif action in ("screen.shot", "key.dpad", "input.text"):
                    await ws.send_json({"id": cid, "ok": False, "error": "not_implemented_stage2"}); continue
                else:
                    await ws.send_json({"id": cid, "ok": False, "error": "unknown_action"}); continue
                await ws.send_json({"id": cid, "ok": True, "result": r})

if __name__ == "__main__":
    asyncio.run(main())
