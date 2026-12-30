import asyncio, hashlib, io, json, os, tempfile, unittest, zipfile
from unittest.mock import patch
from aiohttp.test_utils import TestClient, TestServer
import relay

class HardeningTests(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.tmp = tmp.name
        env = patch.dict(os.environ, RELAY_API_KEY="master-key", TV_MEMORY_REQUIRED="tv-mem")
        env.start()
        self.addCleanup(env.stop)
        paths = patch.multiple(
            relay,
            # Relay also reads memory_required.json from BASE. Only tv-mem
            # should be guarded here, independent of the installed TV list.
            BASE=tmp.name,
            REGISTRY=tmp.name + "/devices.json",
            GUESTS_FILE=tmp.name + "/guests.json",
            PAIRINGS_FILE=tmp.name + "/pairings.json",
            SHOTS_DIR=tmp.name + "/shots",
            UPDATE_DIR=tmp.name + "/update",
            EVENTS_LOG=tmp.name + "/events.log",
            COMMANDS_LOG=tmp.name + "/commands.jsonl",
            current_payload=lambda: None,
        )
        paths.start()
        self.addCleanup(paths.stop)
        relay.save_registry({
            "tv-1": {"name": "TV 1", "model": "G05", "token": "tok-1", "last_seen": 100.0},
            "tv-mem": {"name": "TV M", "model": "G05", "token": "tok-m", "last_seen": 100.0},
        })
        self.app = relay.make_app()
        self.client = TestClient(TestServer(self.app))
        await self.client.start_server()
        self.addAsyncCleanup(self.client.close)

    async def test_healthz(self):
        r = await self.client.get("/healthz")
        self.assertEqual(r.status, 200)
        d = await r.json()
        self.assertTrue(d["ok"])
        self.assertEqual(d["devices_online"], 0)

    async def test_pair_xss_and_headers(self):
        r = await self.client.get("/pair/%3Cscript%3Ealert(1)%3C/script%3E")
        self.assertIn(r.status, (400, 404))
        r_bad = await self.client.get("/pair/%3Cb%3Ex%3C")
        self.assertIn(r_bad.status, (400, 404))
        r_alpha = await self.client.get("/pair/abc123")
        self.assertEqual(r_alpha.status, 400)
        r = await self.client.get("/pair/123456")
        self.assertEqual(r.status, 200)
        self.assertEqual(r.headers.get("X-Content-Type-Options"), "nosniff")
        self.assertIn("default-src 'none'", r.headers.get("Content-Security-Policy", ""))

    async def test_path_traversal_and_invalid_device_id(self):
        hdr = {"X-Api-Key": "master-key"}
        for bad in ("../evil", "a/b", ".hidden", "a..b", "bad id"):
            r = await self.client.post("/admin/token", json={"device_id": bad}, headers=hdr)
            self.assertEqual(r.status, 400, bad)
        r = await self.client.get("/api/shot/..%2Fdevices.json", headers=hdr)
        self.assertIn(r.status, (400, 404))

    async def test_pairing_secret_and_collision(self):
        r = await self.client.post("/agent/pair/request", json={"code": "654321", "capabilities": {"model": "X"}})
        self.assertEqual(r.status, 200)
        r2 = await self.client.post("/agent/pair/request", json={"code": "654321", "capabilities": {"model": "Y"}})
        self.assertEqual(r2.status, 409)
        r3 = await self.client.post("/agent/pair/request", json={
            "code": "111222", "capabilities": {"model": "Z"}, "pair_secret": "s" * 24,
        })
        self.assertEqual(r3.status, 200)
        a = await self.client.post("/admin/approve_pairing", json={"code": "111222", "device_id": "tv-new"},
                                   headers={"X-Api-Key": "master-key"})
        self.assertEqual(a.status, 200)
        bad_poll = await self.client.post("/agent/pair/poll", json={"code": "111222", "pair_secret": "wrong"})
        self.assertEqual((await bad_poll.json())["status"], "unknown")
        ok_poll = await self.client.post("/agent/pair/poll", json={"code": "111222", "pair_secret": "s" * 24})
        self.assertEqual((await ok_poll.json())["status"], "approved")
        replay = await self.client.post("/agent/pair/poll", json={"code": "111222", "pair_secret": "s" * 24})
        self.assertEqual((await replay.json())["status"], "unknown")

    async def test_shot_magic_check(self):
        r = await self.client.post("/agent/shot", data=b"not-a-jpeg", headers={"X-Device-Token": "tok-1"})
        self.assertEqual(r.status, 400)
        self.assertEqual((await r.json())["error"], "invalid_jpeg")
        shot = b"\xff\xd8\xff\xe0test"
        r2 = await self.client.post("/agent/shot", data=shot, headers={"X-Device-Token": "tok-1"})
        self.assertEqual(r2.status, 200)
        g = await self.client.get("/api/shot/tv-1", headers={"X-Api-Key": "master-key"})
        self.assertEqual(g.status, 200)
        self.assertEqual(g.content_type, "image/jpeg")
        self.assertEqual(await g.read(), shot)
        self.assertEqual(g.headers.get("X-Content-Type-Options"), "nosniff")

    async def test_publish_update_validates_apk(self):
        hdr = {"X-Api-Key": "master-key"}
        r = await self.client.post("/admin/publish_update?versionCode=40&versionName=0.4.0",
                                   data=b"not-zip", headers=hdr)
        self.assertEqual(r.status, 400)
        buf = io.BytesIO()
        with zipfile.ZipFile(buf, "w") as z:
            z.writestr("AndroidManifest.xml", b"x")
            z.writestr("classes.dex", b"y")
        r2 = await self.client.post("/admin/publish_update?versionCode=40&versionName=0.4.0",
                                    data=buf.getvalue(), headers=hdr)
        self.assertEqual(r2.status, 200)
        r3 = await self.client.post("/admin/publish_update?versionCode=-1&versionName=bad",
                                    data=buf.getvalue(), headers=hdr)
        self.assertEqual(r3.status, 400)

    async def test_token_rotation_disconnects_ws_and_preserves_caps(self):
        ws = await self.client.ws_connect("/ws")
        await ws.send_json({"type": "hello", "device_id": "tv-1", "token": "tok-1",
                            "capabilities": {"api_level": 30, "a11y": {"service_connected": True, "control_ok": True}}})
        self.assertEqual((await ws.receive_json())["type"], "hello_ok")
        r = await self.client.post("/admin/token", json={"device_id": "tv-1"},
                                   headers={"X-Api-Key": "master-key"})
        self.assertEqual(r.status, 200)
        self.assertTrue(ws.closed or (await ws.receive()).type in (257, 258, 8))
        reg = self.app["relay"].registry["tv-1"]
        self.assertEqual(reg["capabilities"]["api_level"], 30)

    async def test_unauth_event_not_logged(self):
        ws = await self.client.ws_connect("/ws")
        await ws.send_json({"type": "event", "name": "evil\nINJECTED", "data": {"x": 1}})
        await ws.close()
        self.assertFalse(os.path.exists(self.tmp + "/events.log"))

    async def test_memory_gate_home_status_readonly(self):
        ws = await self.client.ws_connect("/ws")
        await ws.send_json({"type": "hello", "device_id": "tv-mem", "token": "tok-m"})
        self.assertEqual((await ws.receive_json())["type"], "hello_ok")
        async def mock():
            async for msg in ws:
                d = msg.json()
                res = {"storage": "on_device", "content": "ok\n", "truncated": False} if d["action"] == "knowledge.read" else {"enabled": True}
                await ws.send_json({"id": d["id"], "ok": True, "result": res})
        task = asyncio.create_task(mock())
        self.addCleanup(task.cancel)
        self.addAsyncCleanup(ws.close)
        hdr = {"X-Api-Key": "master-key"}
        rd = await (await self.client.post("/cmd", json={"device": "tv-mem", "action": "knowledge.read"}, headers=hdr)).json()
        hdr["X-TV-Session"] = rd["session"]
        hs = await (await self.client.post("/cmd", json={"device": "tv-mem", "action": "home.status"}, headers=hdr)).json()
        self.assertTrue(hs["ok"])
        self.assertFalse(hs["handoff_required"])
        gl = await (await self.client.post("/cmd", json={"device": "tv-mem", "action": "home.get_layout"}, headers=hdr)).json()
        self.assertTrue(gl["ok"])
        self.assertFalse(gl["handoff_required"])

    async def test_signed_catalog_offer_still_works(self):
        import module_catalog
        res = module_catalog.offer({
            "module_api": 1, "api_level": 30,
            "module_engines": ["home", "media", "shelf"],
            "launchable_apps": ["com.netflix.ninja"],
        })
        self.assertIsNotNone(res)
        self.assertIn("catalog_version", res)
        self.assertIn("sigs", res)

    def test_build_profile_updates(self):
        prof = relay.build_profile({
            "module_api": 1, "api_level": 30,
            "active_modules": ["home", "media"],
            "audio_streams": ["music"],
            "a11y": {"service_connected": True, "control_ok": True},
        })
        self.assertIn("ui.tree", prof["needs_accessibility_for"])
        self.assertIn("home.get_layout", prof["supported_actions"])
        self.assertIn("home.set_layout", prof["supported_actions"])
        self.assertIn("home.request_role", prof["supported_actions"])
