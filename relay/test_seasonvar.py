"""SeasonVar module (agent 0.4.1): relay-side execution of seasonvar.*
data commands against the server catalog service, the device-token
/agent/seasonvar/* door for the TV UI, scope mapping and profile ads.

The service itself is replaced by a stub here (its live behaviour against
seasonvar.ru is verified separately); these tests pin the relay wiring.
"""
import asyncio, json, os, tempfile, unittest
from unittest.mock import patch
from aiohttp.test_utils import TestClient, TestServer
import relay

FAKE = {
    "/api/health": {"ok": True, "session": "guest"},
    "/api/updates": {"ok": True, "items": [{"title": "Сериал, 1 серия", "url": "https://seasonvar.ru/serial-1-x.html", "date": "today"}]},
    "/api/search": {"ok": True, "items": [{"page_id": 7216, "title": "Декстер", "title_en": "Dexter", "seasons": 8, "url": "https://seasonvar.ru/serial-7216-x.html", "poster": None}]},
    "/api/serial": {"ok": True, "serial": {"title": "Декстер", "translations": []}},
    "/api/play": {"ok": True, "play": {"file": "https://cdn.example/ep1.mp4", "title": "1 серия", "serial_title": "Декстер", "translation": "0", "session": "guest"}},
    "/api/filters": {"ok": True, "filters": {"genres": [{"id": 6, "name": "детективы"}], "countries": ["Россия", "США"], "years": [2026, 2025], "sorts": [{"key": "added", "label": "По добавлению"}], "origins": [{"key": "russian", "label": "Российские"}]}},
    "/api/catalog": {"ok": True, "catalog": {"total": 1, "page": 1, "pages": 1, "items": [{"page_id": 7216, "title": "Декстер", "url": "https://seasonvar.ru/serial-7216-x.html", "poster": "https://cdn.svstat.net/oblojka/7216.jpg"}]}},
}


def fake_api(path, params=None, timeout=30):
    if path not in FAKE:
        raise RuntimeError("unexpected path " + path)
    return FAKE[path]


class SeasonvarTests(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.tmp = tmp.name
        env = patch.dict(os.environ, RELAY_API_KEY="test-master-key")
        env.start()
        self.addCleanup(env.stop)
        paths = patch.multiple(
            relay,
            REGISTRY=tmp.name + "/devices.json",
            GUESTS_FILE=tmp.name + "/guests.json",
            PAIRINGS_FILE=tmp.name + "/pairings.json",
            SHOTS_DIR=tmp.name + "/shots",
            UPDATE_DIR=tmp.name + "/update",
            EVENTS_LOG=tmp.name + "/events.log",
            COMMANDS_LOG=tmp.name + "/commands.jsonl",
            current_payload=lambda: None,
            seasonvar_api=fake_api,
        )
        paths.start()
        self.addCleanup(paths.stop)
        relay.save_registry({
            "tv-1": {"name": "TV 1", "model": "G05", "token": "tok-1", "last_seen": 100.0},
            "tv-2": {"name": "TV 2", "model": "G05", "token": "tok-2", "last_seen": 100.0},
        })
        self.app = relay.make_app()
        self.client = TestClient(TestServer(self.app))
        await self.client.start_server()
        self.addAsyncCleanup(self.client.close)
        self.key = {"X-Api-Key": "test-master-key"}

    def test_scopes(self):
        self.assertEqual(relay.scope_for_action("seasonvar.search"), "observe")
        self.assertEqual(relay.scope_for_action("seasonvar.card"), "observe")
        self.assertEqual(relay.scope_for_action("seasonvar.catalog"), "observe")
        self.assertEqual(relay.scope_for_action("seasonvar.filters"), "observe")
        self.assertEqual(relay.scope_for_action("seasonvar.play"), "media")

    def test_profile_advertises_seasonvar_when_active(self):
        report = {"api_level": 30, "module_api": 1,
                  "active_modules": ["home", "media", "seasonvar"],
                  "launchable_apps": [], "audio_streams": ["music"],
                  "screen": {"width": 1920}, "accessibility_enabled": True}
        prof = relay.build_profile(report)
        for a in ("seasonvar.status", "seasonvar.updates", "seasonvar.search",
                  "seasonvar.card", "seasonvar.catalog", "seasonvar.filters",
                  "seasonvar.play", "seasonvar.resume"):
            self.assertIn(a, prof["supported_actions"])
        report["active_modules"] = ["home", "media"]
        prof = relay.build_profile(report)
        self.assertNotIn("seasonvar.search", prof["supported_actions"])

    async def test_agent_door_requires_device_token(self):
        r = await self.client.get("/agent/seasonvar/updates")
        self.assertEqual(r.status, 401)
        r = await self.client.get("/agent/seasonvar/updates",
                                  headers={"X-Device-Token": "tok-1"})
        self.assertEqual(r.status, 200)
        d = await r.json()
        self.assertTrue(d["ok"])
        self.assertEqual(d["items"][0]["title"], "Сериал, 1 серия")
        r = await self.client.get("/agent/seasonvar/search",
                                  headers={"X-Device-Token": "tok-1"})
        self.assertEqual(r.status, 400)

    async def _connect_agent(self, device="tv-1", token="tok-1"):
        ws = await self.client.ws_connect("/ws")
        await ws.send_json({"type": "hello", "device_id": device, "name": "TV",
                            "model": "G05", "token": token,
                            "capabilities": {"module_api": 1,
                                             "active_modules": ["seasonvar"]}})
        msg = await ws.receive_json()
        self.assertEqual(msg.get("type"), "hello_ok")
        return ws

    async def test_cmd_updates_served_by_relay_not_device(self):
        ws = await self._connect_agent()
        r = await self.client.post("/cmd", headers=self.key, json={
            "device": "tv-1", "action": "seasonvar.updates", "args": {}})
        d = await r.json()
        self.assertTrue(d["ok"], d)
        self.assertEqual(d["result"]["items"][0]["title"], "Сериал, 1 серия")
        with self.assertRaises(asyncio.TimeoutError):
            await asyncio.wait_for(ws.receive_json(), 0.3)
        await ws.close()

    async def test_cmd_search_and_status(self):
        ws = await self._connect_agent()
        r = await self.client.post("/cmd", headers=self.key, json={
            "device": "tv-1", "action": "seasonvar.search", "args": {"q": "Декстер"}})
        d = await r.json()
        self.assertTrue(d["ok"], d)
        self.assertEqual(d["result"]["items"][0]["title"], "Декстер")
        r = await self.client.post("/cmd", headers=self.key, json={
            "device": "tv-1", "action": "seasonvar.status", "args": {}})
        d = await r.json()
        self.assertTrue(d["ok"], d)
        self.assertEqual(d["result"]["session"], "guest")
        self.assertTrue(d["result"]["enabled"])
        await ws.close()

    async def test_cmd_catalog_and_filters(self):
        ws = await self._connect_agent()
        r = await self.client.post("/cmd", headers=self.key, json={
            "device": "tv-1", "action": "seasonvar.catalog",
            "args": {"origin": "russian", "genre": 6, "page": 2}})
        d = await r.json()
        self.assertTrue(d["ok"], d)
        self.assertEqual(d["result"]["catalog"]["items"][0]["title"], "Декстер")
        r = await self.client.post("/cmd", headers=self.key, json={
            "device": "tv-1", "action": "seasonvar.filters", "args": {}})
        d = await r.json()
        self.assertTrue(d["ok"], d)
        self.assertEqual(d["result"]["filters"]["genres"][0]["name"], "детективы")
        await ws.close()

    async def test_agent_door_catalog_and_filters(self):
        r = await self.client.get("/agent/seasonvar/catalog",
                                  headers={"X-Device-Token": "tok-1"})
        self.assertEqual(r.status, 200)
        d = await r.json()
        self.assertTrue(d["ok"])
        self.assertEqual(d["catalog"]["total"], 1)
        r = await self.client.get("/agent/seasonvar/filters",
                                  headers={"X-Device-Token": "tok-1"})
        self.assertEqual(r.status, 200)
        d = await r.json()
        self.assertEqual(d["filters"]["countries"][0], "Россия")

    async def test_cmd_enable_is_owner_choice(self):
        ws = await self._connect_agent()
        r = await self.client.post("/cmd", headers=self.key, json={
            "device": "tv-1", "action": "seasonvar.enable", "args": {}})
        d = await r.json()
        self.assertFalse(d["ok"])
        self.assertIn("owner_choice_required", d["error"])
        await ws.close()

    async def test_cmd_play_resolves_and_sends_media_play(self):
        # tv-2 is not memory-guarded in this fixture: full flow —
        # service resolves the fresh file, relay issues media.play.
        ws = await self._connect_agent("tv-2", "tok-2")
        task = asyncio.create_task(self.client.post("/cmd", headers=self.key, json={
            "device": "tv-2", "action": "seasonvar.play",
            "args": {"url": "https://seasonvar.ru/serial-7216-x.html", "episode": 1}}))
        msg = await asyncio.wait_for(ws.receive_json(), 5)
        self.assertEqual(msg["action"], "media.play")
        self.assertEqual(msg["args"]["url"], "https://cdn.example/ep1.mp4")
        await ws.send_json({"id": msg["id"], "ok": True, "result": {"playing": True}})
        r = await task
        d = await r.json()
        self.assertTrue(d["ok"], d)
        self.assertEqual(d["result"]["seasonvar"]["serial_title"], "Декстер")
        await ws.close()

    async def test_cmd_play_on_guarded_device_stays_behind_memory_gate(self):
        # tv-1 IS in memory_required.json of this repo: seasonvar.play
        # must not bypass the knowledge gate — no media.play may reach
        # the device and the caller gets the gate's 428.
        ws = await self._connect_agent("tv-1", "tok-1")
        r = await self.client.post("/cmd", headers=self.key, json={
            "device": "tv-1", "action": "seasonvar.play",
            "args": {"url": "https://seasonvar.ru/serial-7216-x.html", "episode": 1}})
        self.assertEqual(r.status, 428)
        d = await r.json()
        self.assertEqual(d["error"], "knowledge_read_required")
        with self.assertRaises(asyncio.TimeoutError):
            await asyncio.wait_for(ws.receive_json(), 0.3)
        await ws.close()


if __name__ == "__main__":
    unittest.main()
