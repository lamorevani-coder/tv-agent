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
import seasonvar_service as svc

FAKE = {
    "/api/health": {"ok": True, "session": "guest"},
    "/api/updates": {"ok": True, "items": [{"title": "Сериал, 1 серия", "url": "https://seasonvar.ru/serial-1-x.html", "date": "today"}]},
    "/api/search": {"ok": True, "items": [{"page_id": 7216, "title": "Декстер", "title_en": "Dexter", "seasons": 8, "url": "https://seasonvar.ru/serial-7216-x.html", "poster": None}]},
    "/api/serial": {"ok": True, "serial": {"title": "Декстер", "translations": []}},
    "/api/play": {"ok": True, "play": {"file": "https://cdn.example/ep1.mp4", "title": "1 серия", "serial_title": "Декстер", "translation": "0", "session": "guest"}},
    "/api/filters": {"ok": True, "filters": {"genres": [{"id": 6, "name": "детективы"}], "countries": ["Россия", "США"], "years": [2026, 2025], "sorts": [{"key": "added", "label": "По добавлению"}], "origins": [{"key": "russian", "label": "Российские"}]}},
    "/api/catalog": {"ok": True, "catalog": {"total": 1, "page": 1, "pages": 1, "items": [{"page_id": 7216, "title": "Декстер", "url": "https://seasonvar.ru/serial-7216-x.html", "poster": "https://cdn.svstat.net/oblojka/7216.jpg"}]}},
    "/api/soon": {"ok": True, "items": [{"page_id": 999010, "title": "Скоро Сериал", "url": "https://seasonvar.ru/serial-999010-x.html", "date": "Ориентировочная дата выхода: 01.01.2027"}]},
    "/api/top": {"ok": True, "period": "day", "items": [{"page_id": 7216, "title": "Декстер", "url": "https://seasonvar.ru/serial-7216-x.html"}]},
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


SERIAL_URL = "https://seasonvar.ru/serial-51864-test.html"

INFO_BLOCK = """
<div class="pgs-sinfo-actor" data-info="actor">
<a href="/actor/1"><img src="//cdn.example/a1.jpg">Актёр Один</a>
<a href="/actor/2"><img src="//cdn.example/a2.jpg">Актёр Два</a>
<a href="/actor/1"><img src="//cdn.example/a1.jpg">Актёр Один</a>
</div>
<p>Режиссер: <span>Том Варбертон , Крис Олсен </span></p>
<p>Ограничение: <span style="color: #ff7600">18+</span></p>
<div class="pgs-sinfo_list rating">IMDB: <span>7.20</span> <i class="svico-chat-empty" title="Количество голосов">25000</i></div>
<div class="pgs-sinfo_list rating">КиноПоиск: <span>5.81</span> <i class="svico-chat-empty" title="Количество голосов">771</i></div>
"""

SERIAL_PAGE = """<html><body>
<h1>Сериал Тестовый (2026)/Тестовый онлайн</h1>
<div data-id-season="51864" data-id-serial="123"></div>
<span data-translate="0">Озвучка А</span>
<span data-translate="1">Озвучка Б</span>
<script>var pl = {'0': "/playls2/mark/trans/0/plist.txt", '1': "/playls2/mark/trans/1/plist.txt"};</script>
""" + INFO_BLOCK + "</body></html>"

SERIAL_PAGE_NO_INFO = SERIAL_PAGE.replace(INFO_BLOCK, "")

PLAYLIST = json.dumps([
    {"id": 101, "title": "1 серия",
     "file": "https://cdn.example/ep101.mp4", "subtitle": ""},
    {"id": 102, "title": "2 серия",
     "file": "https://cdn.example/ep102.mp4", "subtitle": ""},
])


def make_fake_fetch(page=SERIAL_PAGE):
    calls = {"page": 0, "playlist": 0}

    def fake_fetch(url, referer=None):
        if "playls2" in url:
            calls["playlist"] += 1
            return PLAYLIST
        calls["page"] += 1
        return page

    return fake_fetch, calls


class CacheKeyTests(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.dir = tmp.name
        p = patch.object(svc, "CACHE_DIR", self.dir)
        p.start()
        self.addCleanup(p.stop)

    def test_cyrillic_keys_do_not_collide(self):
        calls = []

        def producer_for(value):
            def produce():
                calls.append(value)
                return {"v": value}
            return produce

        self.assertEqual(svc.cached("дюна", 600, producer_for("duna")),
                         {"v": "duna"})
        self.assertEqual(svc.cached("окно", 600, producer_for("okno")),
                         {"v": "okno"})
        self.assertEqual(calls, ["duna", "okno"])
        self.assertEqual(len(os.listdir(self.dir)), 2)
        # Same key again: cache hit, producer not called again.
        self.assertEqual(svc.cached("дюна", 600, producer_for("duna2")),
                         {"v": "duna"})
        self.assertEqual(calls, ["duna", "okno"])

    def test_catalog_country_keys_do_not_collide(self):
        key_cuba = "catalog_all_Куба_-_-_added.json"
        key_peru = "catalog_all_Перу_-_-_added.json"
        self.assertEqual(svc.cached(key_cuba, 600, lambda: [{"c": "Куба"}]),
                         [{"c": "Куба"}])
        self.assertEqual(svc.cached(key_peru, 600, lambda: [{"c": "Перу"}]),
                         [{"c": "Перу"}])
        self.assertEqual(len(os.listdir(self.dir)), 2)

    def test_corrupt_cache_file_is_a_miss_not_an_error(self):
        self.assertEqual(svc.cached("broken.json", 600, lambda: {"v": 1}),
                         {"v": 1})
        files = os.listdir(self.dir)
        self.assertEqual(len(files), 1)
        with open(os.path.join(self.dir, files[0]), "w",
                  encoding="utf-8") as f:
            f.write("{not json")
        calls = []

        def produce():
            calls.append(1)
            return {"v": 2}

        self.assertEqual(svc.cached("broken.json", 600, produce), {"v": 2})
        self.assertEqual(calls, [1])


class FetchSerialTests(unittest.TestCase):
    def test_info_block_parsed(self):
        fake_fetch, _ = make_fake_fetch()
        with patch.object(svc, "fetch", fake_fetch):
            card = svc._fetch_serial(SERIAL_URL)
        self.assertEqual(card["actors"], ["Актёр Один", "Актёр Два"])
        self.assertEqual(card["director"], "Том Варбертон, Крис Олсен")
        self.assertEqual(card["age_limit"], "18+")
        self.assertEqual(card["imdb"], 7.2)
        self.assertEqual(card["kinopoisk"], 5.81)
        self.assertEqual(card["imdb_votes"], "25 000 оценок")
        self.assertEqual(card["kinopoisk_votes"], "771 оценка")

    def test_no_info_block_no_fields(self):
        fake_fetch, _ = make_fake_fetch(SERIAL_PAGE_NO_INFO)
        with patch.object(svc, "fetch", fake_fetch):
            card = svc._fetch_serial(SERIAL_URL)
        for field in ("actors", "director", "age_limit", "imdb",
                      "kinopoisk", "imdb_votes", "kinopoisk_votes"):
            self.assertNotIn(field, card)

    def test_only_translation_downloads_one_playlist(self):
        fake_fetch, calls = make_fake_fetch()
        with patch.object(svc, "fetch", fake_fetch):
            card = svc._fetch_serial(SERIAL_URL, only_translation="1")
        self.assertEqual(calls["playlist"], 1)
        by_key = {tr["key"]: tr for tr in card["translations"]}
        self.assertEqual(by_key["0"]["episodes"], [])
        self.assertEqual(by_key["0"]["label"], "Озвучка А")
        self.assertEqual(len(by_key["1"]["episodes"]), 2)

    def test_all_translations_by_default(self):
        fake_fetch, calls = make_fake_fetch()
        with patch.object(svc, "fetch", fake_fetch):
            svc._fetch_serial(SERIAL_URL)
        self.assertEqual(calls["playlist"], 2)

    def test_season_pages_parsed_from_seaslist(self):
        # The season switcher block of a season page (live shape,
        # serial-50601 «Невский»): one anchor per season of the same
        # serial; the current season's anchor carries a <span> with
        # the air date and must still parse. Links to OTHER serials
        # elsewhere on the page are not seasons and must not leak in.
        seaslist = """
<div class="pgs-seaslist">
  <ul class="tabs-title one"><li><strong>Сезоны</strong></li></ul>
  <ul class="tabs-result">
    <li class="act">
      <h2><a href="/serial-11111-test-1.html">Сериал Тестовый 1 сезон </a></h2>
      <h2><a href="/serial-51864-test.html"> >>> Сериал Тестовый 2 сезон
        <span>(01.01.2026 5-6 серия из 12)</span></a></h2>
      <h2><a href="/serial-33333-test-3.html">Сериал Тестовый 3 сезон </a></h2>
    </li>
  </ul>
</div>
<div class="recom"><a href="/serial-44444-other.html">Сериал Чужой 9 сезон</a></div>
"""
        page = SERIAL_PAGE.replace("</body></html>", seaslist + "</body></html>")
        fake_fetch, _ = make_fake_fetch(page)
        with patch.object(svc, "fetch", fake_fetch):
            card = svc._fetch_serial(SERIAL_URL)
        self.assertEqual(card["season_pages"], [
            {"season": 1, "page_id": 11111,
             "url": "https://seasonvar.ru/serial-11111-test-1.html"},
            {"season": 2, "page_id": 51864,
             "url": "https://seasonvar.ru/serial-51864-test.html"},
            {"season": 3, "page_id": 33333,
             "url": "https://seasonvar.ru/serial-33333-test-3.html"},
        ])
        # SERIAL_URL's own page id (51864, data-id-season) is season 2.
        self.assertEqual(card["season_number"], 2)

    def test_no_seaslist_no_season_pages(self):
        fake_fetch, _ = make_fake_fetch()
        with patch.object(svc, "fetch", fake_fetch):
            card = svc._fetch_serial(SERIAL_URL)
        self.assertNotIn("season_pages", card)
        self.assertNotIn("season_number", card)

    def test_serial_by_url_normalizes_cache_key(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        fake_fetch, calls = make_fake_fetch()
        with patch.object(svc, "CACHE_DIR", tmp.name), \
                patch.object(svc, "fetch", fake_fetch):
            svc.get_serial_by_url(SERIAL_URL + "/")
            svc.get_serial_by_url(SERIAL_URL + "?ref=x#frag")
        self.assertEqual(calls["page"], 1)


class GetPlayTests(unittest.TestCase):
    def play(self, **kw):
        fake_fetch, calls = make_fake_fetch()
        with patch.object(svc, "fetch", fake_fetch):
            result = svc.get_play(SERIAL_URL, **kw)
        return result, calls

    def test_single_translation_one_playlist_fetch(self):
        result, calls = self.play(translation="1", episode=1)
        self.assertEqual(calls["playlist"], 1)
        self.assertEqual(result["file"], "https://cdn.example/ep101.mp4")
        self.assertEqual(result["translation"], "1")
        self.assertEqual(result["url"], SERIAL_URL)
        self.assertEqual(result["episode_index"], 1)
        self.assertEqual(result["episodes_total"], 2)

    def test_unknown_translation(self):
        with self.assertRaises(ValueError) as cm:
            self.play(translation="99")
        self.assertEqual(str(cm.exception), "unknown_translation")

    def test_unknown_episode_and_zero(self):
        for bad in (999, 0, "abc"):
            with self.assertRaises(ValueError) as cm:
                self.play(episode=bad)
            self.assertEqual(str(cm.exception), "unknown_episode")

    def test_match_by_id_and_by_1based_index(self):
        result, _ = self.play(episode=102)
        self.assertEqual(result["file"], "https://cdn.example/ep102.mp4")
        self.assertEqual(result["episode_index"], 2)
        result, _ = self.play(episode=2)
        self.assertEqual(result["file"], "https://cdn.example/ep102.mp4")
        result, _ = self.play(episode="101")
        self.assertEqual(result["file"], "https://cdn.example/ep101.mp4")

    def test_defaults_first_translation_first_episode(self):
        result, calls = self.play()
        # 0.5.0: a translation-less resolve takes the first voice
        # anyway, so only its playlist is downloaded (was 2 — every
        # voice's playlist inside the resolve budget, Qwen audit).
        self.assertEqual(calls["playlist"], 1)
        self.assertEqual(result["translation"], "0")
        self.assertEqual(result["episode_index"], 1)

    def test_first_only_fetches_first_playlist(self):
        fake_fetch, calls = make_fake_fetch()
        with patch.object(svc, "fetch", fake_fetch):
            card = svc._fetch_serial(SERIAL_URL, first_only=True)
        self.assertEqual(calls["playlist"], 1)
        by_key = {tr["key"]: tr for tr in card["translations"]}
        self.assertEqual(len(by_key["0"]["episodes"]), 2)
        self.assertEqual(by_key["1"]["episodes"], [])


class FetchLockTests(unittest.TestCase):
    def test_body_read_happens_outside_the_fetch_lock(self):
        # 0.5.0: _FETCH_LOCK guards the cookie jar during open();
        # the body read must NOT hold it, or one slow page keeps
        # every other fetch (and the resolve budget) waiting.
        lock_states = []

        class Resp:
            def __enter__(self):
                return self

            def __exit__(self, *a):
                return False

            def read(self):
                acquired = svc._FETCH_LOCK.acquire(blocking=False)
                lock_states.append(acquired)
                if acquired:
                    svc._FETCH_LOCK.release()
                return "ok".encode()

        class Opener:
            def open(self, req, timeout=None):
                return Resp()

        with patch.object(svc, "_opener", Opener()):
            self.assertEqual(svc.fetch("https://seasonvar.ru/x"), "ok")
        self.assertEqual(lock_states, [True])


TOP_PAGE = """<html><body>
<div class="pgs-search-wrap">
<a href="/serial-999001-alpha.html" class="pst"><img src="//cdn.example/p1.jpg"></a>
<div class="pgs-search-info"><a href="/serial-999001-alpha.html">Альфа</a>
<a href="/serial-999001-alpha.html">Alpha</a> Сезонов: 3</div>
</div>
<div class="pgs-search-wrap">
<a href="/serial-999002-beta.html" class="pst"><img src="//cdn.example/p2.jpg"></a>
<div class="pgs-search-info"><a href="/serial-999002-beta.html">Бета</a>
<a href="/serial-999002-beta.html">Beta</a> (2 сезона)</div>
</div>
</body></html>"""


class _NoMeta:
    def get(self, page_id):
        return None


class GetTopTests(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        for target, value in (("CACHE_DIR", tmp.name),
                              ("_meta_cache", _NoMeta())):
            p = patch.object(svc, target, value)
            p.start()
            self.addCleanup(p.stop)

    def test_top_items_in_site_order(self):
        with patch.object(svc, "fetch", lambda url, referer=None: TOP_PAGE):
            items = svc.get_top("day")
        self.assertEqual([i["page_id"] for i in items], [999001, 999002])
        self.assertEqual(items[0]["title"], "Альфа")
        self.assertEqual(items[0]["title_en"], "Alpha")
        self.assertEqual(items[0]["seasons"], 3)
        self.assertEqual(items[0]["poster"], "https://cdn.example/p1.jpg")
        self.assertEqual(items[0]["url"],
                         "https://seasonvar.ru/serial-999001-alpha.html")
        self.assertEqual(items[1]["title"], "Бета")
        self.assertEqual(items[1]["seasons"], 2)

    def test_bad_period(self):
        with self.assertRaises(ValueError) as cm:
            svc.get_top("year")
        self.assertEqual(str(cm.exception), "bad_period")

    def test_html_entities_in_titles_are_decoded(self):
        # Live data (0.5.0): the top page carries title_en with raw
        # entities — «Harry Potter and the Philosopher&#039;s Stone»
        # reached the TV verbatim. Parsers decode entities in title
        # fields; the text itself is the site's own, unaltered
        # beyond the decoding.
        page = """<html><body>
<div class="pgs-search-wrap">
<a href="/serial-999005-hp.html" class="pst"><img src="//cdn.example/p5.jpg"></a>
<div class="pgs-search-info"><a href="/serial-999005-hp.html">Гарри Поттер</a>
<a href="/serial-999005-hp.html">Harry Potter and the Philosopher&#039;s Stone</a></div>
</div>
</body></html>"""
        with patch.object(svc, "fetch", lambda url, referer=None: page):
            items = svc.get_top("day")
        self.assertEqual(items[0]["title_en"],
                         "Harry Potter and the Philosopher's Stone")
        self.assertEqual(items[0]["title"], "Гарри Поттер")

    def test_small_oblojka_poster_normalised_to_canonical(self):
        # Live defect (0.4.7 on TV): the top page's <img> for «Один за
        # всех» (51841) is oblojka/small/51841.jpg, which the CDN
        # answers 404; the canonical oblojka/51841.jpg is a live JPEG.
        # The service must serve the canonical address, and must not
        # touch posters that are not oblojka URLs at all.
        page = """<html><body>
<div class="pgs-search-wrap">
<a href="/serial-999003-gamma.html" class="pst"><img src="//cdn.svstat.net/oblojka/small/999003.jpg"></a>
<div class="pgs-search-info"><a href="/serial-999003-gamma.html">Гамма</a></div>
</div>
<div class="pgs-search-wrap">
<a href="/serial-999004-delta.html" class="pst"><img src="//cdn.svstat.net/oblojka/999004.jpg"></a>
<div class="pgs-search-info"><a href="/serial-999004-delta.html">Дельта</a></div>
</div>
</body></html>"""
        with patch.object(svc, "fetch", lambda url, referer=None: page):
            items = svc.get_top("week")
        self.assertEqual(items[0]["poster"],
                         "https://cdn.svstat.net/oblojka/999003.jpg")
        self.assertEqual(items[1]["poster"],
                         "https://cdn.svstat.net/oblojka/999004.jpg")
        # The pre-existing fixture proves non-oblojka hosts pass through.
        with patch.object(svc, "fetch", lambda url, referer=None: TOP_PAGE):
            items = svc.get_top("day")
        self.assertEqual(items[0]["poster"], "https://cdn.example/p1.jpg")


class GetSearchTests(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        for target, value in (("CACHE_DIR", tmp.name),
                              ("_meta_cache", _NoMeta())):
            p = patch.object(svc, target, value)
            p.start()
            self.addCleanup(p.stop)

    def test_search_small_oblojka_poster_normalised(self):
        # Search <img> tags carry the same oblojka/small/ variant as
        # the top blocks; get_search has its own parse and must
        # normalise through the same helper (0.4.8 regression: the
        # first 0.4.8 deploy normalised only _parse_search_wrap and
        # live /api/search kept serving small/ URLs).
        page = """<html><body>
<a href="/serial-999005-eps.html" class="pst"><img src="//cdn.svstat.net/oblojka/small/999005.jpg"></a>
<div class="pgs-search-info"><a href="/serial-999005-eps.html">Эпсилон</a> Сезонов: 4</div>
</body></html>"""
        with patch.object(svc, "fetch", lambda url, referer=None: page):
            items = svc.get_search("эпсилон")
        self.assertEqual(len(items), 1)
        self.assertEqual(items[0]["page_id"], 999005)
        self.assertEqual(items[0]["poster"],
                         "https://cdn.svstat.net/oblojka/999005.jpg")
        self.assertEqual(items[0]["seasons"], 4)


# ------------------------------------------------------------- 0.4.9 relay
class Seasonvar049Tests(unittest.IsolatedAsyncioTestCase):
    """Relay fixes of 0.4.9: service errors must surface as ok:false
    (not as empty ok:true results), status must report a dead service
    honestly, seasonvar.soon exists on both doors, and the play
    contract distinguishes a season finale from the series finale."""

    async def asyncSetUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.tmp = tmp.name
        env = patch.dict(os.environ, RELAY_API_KEY="test-master-key")
        env.start()
        self.addCleanup(env.stop)
        self.api_calls = []

        def recording_api(path, params=None, timeout=30):
            self.api_calls.append((path, params))
            return fake_api(path, params, timeout)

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
            seasonvar_api=recording_api,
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

    async def _connect_agent(self, device="tv-2", token="tok-2"):
        ws = await self.client.ws_connect("/ws")
        await ws.send_json({
            "type": "hello", "device_id": device, "name": "TV",
            "model": "G05", "token": token,
            "capabilities": {"module_api": 1,
                             "active_modules": ["seasonvar"]}})
        msg = await ws.receive_json()
        self.assertEqual(msg.get("type"), "hello_ok")
        return ws

    def _fail_api(self, error="svc_dead"):
        p = patch.object(relay, "seasonvar_api",
                         lambda path, params=None, timeout=30:
                         {"ok": False, "error": error, "_status": 502})
        p.start()
        self.addCleanup(p.stop)

    def test_soon_scope_and_advertisement(self):
        self.assertEqual(relay.scope_for_action("seasonvar.soon"), "observe")
        report = {"api_level": 30, "module_api": 1,
                  "active_modules": ["seasonvar"],
                  "launchable_apps": [], "audio_streams": ["music"],
                  "screen": {"width": 1920}, "accessibility_enabled": True}
        prof = relay.build_profile(report)
        self.assertIn("seasonvar.soon", prof["supported_actions"])

    async def test_cmd_read_branches_surface_service_errors(self):
        ws = await self._connect_agent()
        self._fail_api()
        for action, args in (("seasonvar.updates", {}),
                             ("seasonvar.search", {"q": "x"}),
                             ("seasonvar.card", {"url": "https://seasonvar.ru/serial-1-x.html"}),
                             ("seasonvar.filters", {}),
                             ("seasonvar.catalog", {}),
                             ("seasonvar.soon", {})):
            r = await self.client.post("/cmd", headers=self.key, json={
                "device": "tv-2", "action": action, "args": args})
            d = await r.json()
            self.assertFalse(d["ok"], (action, d))
            self.assertEqual(d["error"], "svc_dead", action)
        await ws.close()

    async def test_cmd_status_reports_service_down(self):
        ws = await self._connect_agent()
        self._fail_api("health_broken")
        r = await self.client.post("/cmd", headers=self.key, json={
            "device": "tv-2", "action": "seasonvar.status", "args": {}})
        d = await r.json()
        self.assertTrue(d["ok"], d)
        self.assertEqual(d["result"]["service"], "down")
        self.assertEqual(d["result"]["service_error"], "health_broken")
        await ws.close()

    async def test_cmd_and_door_soon(self):
        ws = await self._connect_agent()
        r = await self.client.post("/cmd", headers=self.key, json={
            "device": "tv-2", "action": "seasonvar.soon", "args": {}})
        d = await r.json()
        self.assertTrue(d["ok"], d)
        self.assertEqual(d["result"]["items"][0]["title"], "Скоро Сериал")
        r = await self.client.get("/agent/seasonvar/soon",
                                   headers={"X-Device-Token": "tok-2"})
        self.assertEqual(r.status, 200)
        d = await r.json()
        self.assertTrue(d["ok"])
        self.assertEqual(d["items"][0]["page_id"], 999010)
        await ws.close()

    async def test_agent_door_read_kinds_surface_service_errors(self):
        self._fail_api()
        for kind in ("updates", "search?q=x", "filters", "catalog",
                     "card?url=https://seasonvar.ru/serial-1-x.html",
                     "soon", "status"):
            r = await self.client.get("/agent/seasonvar/" + kind,
                                      headers={"X-Device-Token": "tok-2"})
            self.assertEqual(r.status, 502, kind)
            d = await r.json()
            self.assertFalse(d["ok"], kind)
            self.assertEqual(d["error"], "svc_dead", kind)

    async def test_agent_door_top_passes_quality(self):
        r = await self.client.get("/agent/seasonvar/top?period=week&quality=fhd",
                                   headers={"X-Device-Token": "tok-2"})
        self.assertEqual(r.status, 200)
        top_calls = [c for c in self.api_calls if c[0] == "/api/top"]
        self.assertEqual(top_calls[-1][1], {"period": "week", "quality": "fhd"})

    async def _play_and_capture(self, play):
        def api(path, params=None, timeout=30):
            if path == "/api/play":
                return {"ok": True, "play": play}
            return fake_api(path, params, timeout)
        p = patch.object(relay, "seasonvar_api", api)
        p.start()
        self.addCleanup(p.stop)
        ws = await self._connect_agent("tv-2", "tok-2")
        task = asyncio.create_task(self.client.post("/cmd", headers=self.key, json={
            "device": "tv-2", "action": "seasonvar.play",
            "args": {"url": "https://seasonvar.ru/serial-7216-x.html", "episode": 2}}))
        msg = await asyncio.wait_for(ws.receive_json(), 5)
        self.assertEqual(msg["action"], "media.play")
        await ws.send_json({"id": msg["id"], "ok": True, "result": {"playing": True}})
        r = await task
        self.assertTrue((await r.json())["ok"])
        await ws.close()
        return msg["args"]

    async def test_play_season_finale_is_not_series_finale(self):
        args = await self._play_and_capture({
            "file": "https://cdn.example/s1e2.mp4", "title": "2 серия",
            "serial_title": "Декстер", "translation": "0",
            "translation_label": "LostFilm", "subtitle": "https://cdn.example/s1e2.srt",
            "episode_index": 2, "episodes_total": 2,
            "season_number": 1, "seasons_total": 3, "session": "guest"})
        self.assertNotIn("next_final", args)
        self.assertTrue(args["next_season_final"])
        self.assertEqual(args["translation_label"], "LostFilm")
        self.assertEqual(args["subtitle"], "https://cdn.example/s1e2.srt")

    async def test_play_series_finale_sets_next_final(self):
        args = await self._play_and_capture({
            "file": "https://cdn.example/s3e2.mp4", "title": "2 серия",
            "serial_title": "Декстер", "translation": "0",
            "episode_index": 2, "episodes_total": 2,
            "season_number": 3, "seasons_total": 3, "session": "guest"})
        self.assertTrue(args["next_final"])
        self.assertNotIn("next_season_final", args)


# ----------------------------------------------------------- 0.4.9 service
class CacheAtomicWriteTests(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.dir = tmp.name
        p = patch.object(svc, "CACHE_DIR", self.dir)
        p.start()
        self.addCleanup(p.stop)

    def test_write_is_atomic_and_leaves_no_tmp_files(self):
        svc.cached("atomic.json", 600, lambda: {"v": 1})
        names = os.listdir(self.dir)
        self.assertEqual(len(names), 1)
        self.assertNotIn(".tmp-", names[0])
        with open(os.path.join(self.dir, names[0]), encoding="utf-8") as f:
            self.assertEqual(json.load(f), {"v": 1})
        # A second write replaces the content atomically.
        os.remove(os.path.join(self.dir, names[0]))
        svc.cached("atomic.json", 600, lambda: {"v": 2})
        self.assertEqual(svc.cached("atomic.json", 600, lambda: {"v": 3}),
                         {"v": 2})


class StudioFromTitleTests(unittest.TestCase):
    def test_studio_parsed_from_trailing_parens(self):
        self.assertEqual(
            svc._studio_from_title("Сериал (5 сезон), 3 серия (LostFilm)"),
            "LostFilm")
        self.assertEqual(
            svc._studio_from_title("Сериал (1 сезон), 1 серия (Дубляжная)"),
            "Дубляжная")

    def test_no_studio_for_year_or_episode_tails(self):
        self.assertIsNone(svc._studio_from_title("Сериал (2026)"))
        self.assertIsNone(svc._studio_from_title("Сериал (5 сезон), 3 серия"))
        self.assertIsNone(svc._studio_from_title("Сериал"))


SOON_PAGE = """<html><body>
<div class="pgs-search-wrap">
<a href="/serial-999010-soon.html" class="pst"><img src="//cdn.svstat.net/oblojka/small/999010.jpg"></a>
<div class="pgs-search-info"><a href="/serial-999010-soon.html">Скоро Сериал (2027)</a>
Премьера <br><a href="/serial-999010-soon.html">Soon Serial</a>
<span>Ориентировочная дата выхода: 01.01.2027</span>
<p>Описание.</p></div>
</div>
</body></html>"""


class GetSoonTests(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        for target, value in (("CACHE_DIR", tmp.name),
                              ("_meta_cache", _NoMeta())):
            p = patch.object(svc, target, value)
            p.start()
            self.addCleanup(p.stop)

    def test_soon_items_carry_site_date_and_premiere(self):
        with patch.object(svc, "fetch", lambda url, referer=None: SOON_PAGE):
            items = svc.get_soon()
        self.assertEqual(len(items), 1)
        it = items[0]
        self.assertEqual(it["page_id"], 999010)
        self.assertEqual(it["title"], "Скоро Сериал (2027)")
        self.assertEqual(it["title_en"], "Soon Serial")
        self.assertEqual(it["date"],
                         "Ориентировочная дата выхода: 01.01.2027")
        self.assertTrue(it["premiere"])
        self.assertEqual(it["poster"],
                         "https://cdn.svstat.net/oblojka/999010.jpg")


class CatalogQualityTests(unittest.TestCase):
    def test_quality_flags_reach_the_site_filter_form(self):
        captured = {}

        class Resp:
            def read(self):
                return b'<a data-id="42" href="/serial-42-x.html">X</a>'

            def __enter__(self):
                return self

            def __exit__(self, *a):
                return False

        class Opener:
            def open(self, req, timeout=None):
                captured["data"] = req.data.decode()
                return Resp()

        with patch.object(svc, "_opener", Opener()):
            out = svc._fetch_catalog_list("all", None, None, None,
                                          "added", True, False, True)
        self.assertEqual([i["page_id"] for i in out], [42])
        self.assertIn("filter%5Bfhd%5D=1", captured["data"])
        self.assertIn("filter%5Bsub%5D=1", captured["data"])
        self.assertNotIn("filter%5Bhd%5D", captured["data"])

    def test_top_quality_intersects_with_catalog_ids(self):
        with patch.object(svc, "fetch", lambda url, referer=None: TOP_PAGE), \
                patch.object(svc, "_fetch_catalog_list",
                             lambda *a, **kw: [{"page_id": 999002}]):
            tmp = tempfile.TemporaryDirectory()
            self.addCleanup(tmp.cleanup)
            with patch.object(svc, "CACHE_DIR", tmp.name), \
                    patch.object(svc, "_meta_cache", _NoMeta()):
                items = svc.get_top("day", quality="fhd")
        self.assertEqual([i["page_id"] for i in items], [999002])

    def test_top_bad_quality(self):
        with self.assertRaises(ValueError) as cm:
            svc.get_top("day", quality="4k")
        self.assertEqual(str(cm.exception), "bad_quality")


class GetPlaySeasonTests(unittest.TestCase):
    def test_play_reports_season_position(self):
        seaslist = """
<div class="pgs-seaslist">
  <ul class="tabs-result"><li class="act">
      <h2><a href="/serial-11111-test-1.html">Сериал Тестовый 1 сезон </a></h2>
      <h2><a href="/serial-51864-test.html">Сериал Тестовый 2 сезон </a></h2>
  </li></ul>
</div>
"""
        page = SERIAL_PAGE.replace("</body></html>", seaslist + "</body></html>")
        fake_fetch, _ = make_fake_fetch(page)
        with patch.object(svc, "fetch", fake_fetch):
            result = svc.get_play(SERIAL_URL, translation="0", episode=1)
        self.assertEqual(result["season_number"], 2)
        self.assertEqual(result["seasons_total"], 2)


RESUME_PAGE = """<html><body>
<div class="pgs-marks-el">
<a href="/serial-777-x.html#rewind=754"><img src="//cdn.example/p.jpg"></a>
<div class="pgs-marks-name">Сериал Семь</div>
<div class="pgs-marks-current">11 из 12</div>
</div>
</body></html>"""


class GetResumeRewindTests(unittest.TestCase):
    def test_rewind_seconds_preserved(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        with patch.object(svc, "CACHE_DIR", tmp.name), \
                patch.object(svc, "_logged_in", True), \
                patch.object(svc, "fetch", lambda url, referer=None: RESUME_PAGE):
            out = svc.get_resume()
        self.assertEqual(len(out["items"]), 1)
        self.assertEqual(out["items"][0]["rewind_seconds"], 754)
        self.assertEqual(out["items"][0]["progress"], "11 из 12")


if __name__ == "__main__":
    unittest.main()
