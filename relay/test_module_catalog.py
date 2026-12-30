import hashlib
import json
import os
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

from aiohttp.test_utils import TestClient, TestServer

import module_catalog
import relay


def facts(*apps):
    return dict(module_api=1, api_level=30, module_engines=["home", "media", "shelf"],
                active_modules=[], launchable_apps=list(apps))


def ids(packet):
    return [entry["id"] for entry in json.loads(packet["body"])]


class CatalogTests(unittest.TestCase):
    def test_device_selection(self):
        for report in [None, {}, dict(api_level=30), dict(facts(), module_api=2),
                       dict(facts(), launchable_apps=None)]:
            self.assertIsNone(module_catalog.offer(report))
        self.assertEqual(ids(module_catalog.offer(facts())), ["home", "media"])
        self.assertEqual(ids(module_catalog.offer(facts("ru.ivi.client"))), ["home", "media", "shelf.cinema"])
        self.assertEqual(ids(module_catalog.offer(facts("com.spotify.tv.android"))), ["home", "media", "shelf.music"])
        self.assertEqual(ids(module_catalog.offer(dict(facts("tv.okko.androidtv"),
                                                     module_engines=["media", "shelf"]))), ["media"])
        self.assertEqual(ids(module_catalog.offer(dict(facts(), api_level=25))), [])

    def test_profile_separates_grant_from_live_control_and_respects_choice(self):
        caps = dict(facts(), accessibility_enabled=True,
                    a11y=dict(service_connected=False, control_ok=False))
        actions = relay.build_profile(caps)["supported_actions"]
        self.assertNotIn("ui.tree", actions)
        self.assertNotIn("media.play", actions)
        self.assertNotIn("home.show", actions)
        caps.update(active_modules=["media", "home"], a11y=dict(service_connected=True, control_ok=True))
        self.assertTrue({"ui.tree", "media.play", "home.show"} <= set(relay.build_profile(caps)["supported_actions"]))
        self.assertIn("media.play", relay.build_profile({})["supported_actions"])

    def test_failure_does_not_replace_catalog(self):
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "modules.json"
            with patch.object(module_catalog, "CATALOG", path), \
                    patch.object(module_catalog, "SIGNED", Path(tmp) / "absent.json"):
                for invalid in [None, "[", "{}", "[null]", "0" * 70000]:
                    if invalid is not None:
                        path.write_text(invalid)
                    self.assertIsNone(module_catalog.offer(facts()))


class SignedCatalogTests(unittest.TestCase):
    """Signed envelope present in the repo (tools/sign_catalog.py). The
    packet must stay v1-shaped for pre-0.3.4 agents and add the signature
    fields for verifying agents."""

    def test_signed_offer_shape_and_selection(self):
        envelope = json.loads(module_catalog.SIGNED.read_text(encoding="utf-8"))
        packet = module_catalog.offer(facts("ru.ivi.client"))
        self.assertEqual(packet["v"], 1)
        self.assertEqual(hashlib.sha256(packet["body"].encode()).hexdigest(), packet["sha256"])
        # Protocol v1 stays fixed. The signed catalog advances independently.
        self.assertGreaterEqual(envelope["catalog_version"], 2)  # SeasonVar
        self.assertEqual(packet["catalog_version"], envelope["catalog_version"])
        self.assertEqual(packet["key_id"], envelope["key_id"])
        self.assertTrue(packet["key_id"].startswith("ed25519-"))
        entries = json.loads(packet["body"])
        self.assertEqual([e["id"] for e in entries], ["home", "media", "shelf.cinema"])
        signed = {e["def"]["id"]: e for e in envelope["entries"]}
        self.assertEqual(packet["sigs"], [signed[e["id"]]["sig"] for e in entries])

    def test_seasonvar_requires_its_engine_in_both_catalogs(self):
        for supported in (False, True):
            with self.subTest(supported=supported), tempfile.TemporaryDirectory() as tmp:
                report = facts("ru.ivi.client")
                expected = ["home", "media", "shelf.cinema"]
                if supported:
                    report["module_engines"].append("seasonvar")
                    expected.append("seasonvar")
                signed = module_catalog.offer(report)
                with patch.object(module_catalog, "SIGNED", Path(tmp) / "absent.json"):
                    legacy = module_catalog.offer(report)
                self.assertCountEqual(ids(signed), expected)
                self.assertEqual(signed["body"], legacy["body"])

    def test_signed_have_hash_suppresses_offer(self):
        packet = module_catalog.offer(facts())
        self.assertIsNone(module_catalog.offer(facts(), have=packet["sha256"]))

    def test_tampered_envelope_fails_closed(self):
        envelope = json.loads(module_catalog.SIGNED.read_text(encoding="utf-8"))
        envelope["entries"][0]["body_json"] += " "
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "modules.signed.json"
            path.write_text(json.dumps(envelope, ensure_ascii=False))
            with patch.object(module_catalog, "SIGNED", path):
                self.assertIsNone(module_catalog.offer(facts()))

    def test_missing_envelope_falls_back_to_unsigned_v1(self):
        with tempfile.TemporaryDirectory() as tmp:
            with patch.object(module_catalog, "SIGNED", Path(tmp) / "absent.json"):
                packet = module_catalog.offer(facts())
        self.assertEqual(packet["v"], 1)
        self.assertNotIn("catalog_version", packet)
        self.assertNotIn("sigs", packet)


class WebSocketTests(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        for change in (patch.dict(os.environ, RELAY_API_KEY="test"),
                       patch.object(module_catalog, "SIGNED", Path(tmp.name) / "absent.json"),
                       patch.multiple(relay, REGISTRY=tmp.name + "/devices.json", current_payload=lambda: None)):
            change.start()
            self.addCleanup(change.stop)
        relay.save_registry({"A": {"token": "test-token"}})
        self.client = TestClient(TestServer(relay.make_app()))
        await self.client.start_server()
        self.addAsyncCleanup(self.client.close)
        self.ws = await self.client.ws_connect("/ws")
        self.addAsyncCleanup(self.ws.close)

    async def hello(self, caps, token="test-token"):
        await self.ws.send_json(dict(type="hello", device_id="A", token=token, capabilities=caps))
        return await self.ws.receive_json()

    async def test_old_agent_unchanged(self):
        self.assertNotIn("module_catalog", await self.hello({"api_level": 30}))
        await self.ws.send_json({"type": "ping"})
        self.assertEqual(await self.ws.receive_json(), {"type": "pong"})

    async def test_opening_modules_with_newly_installed_apps(self):
        first = (await self.hello(facts()))["module_catalog"]
        self.assertNotIn("shelf.music", ids(first))
        await self.ws.send_json(dict(type="ping", module_hash=first["sha256"],
                                     launchable_apps=["com.spotify.tv.android"]))
        new = (await self.ws.receive_json())["module_catalog"]
        self.assertIn("shelf.music", ids(new))
        self.assertNotIn("shelf.cinema", ids(new))

    async def test_unauthenticated_device_gets_no_catalog(self):
        await self.ws.send_json({"type": "ping"})
        self.assertNotIn("module_catalog", await self.ws.receive_json())
        self.assertEqual((await self.hello(facts(), "wrong"))["type"], "error")

    async def test_unsupported_engine_change_does_not_trigger_refresh(self):
        packet = (await self.hello(facts("tv.okko.androidtv")))["module_catalog"]
        self.assertNotIn("seasonvar", ids(packet))
        definitions = json.loads(module_catalog.CATALOG.read_text(encoding="utf-8"))
        seasonvar = next(d for d in definitions if d["id"] == "seasonvar")
        seasonvar["revision"] += 1
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "modules.json"
            path.write_text(json.dumps(definitions), encoding="utf-8")
            with patch.object(module_catalog, "CATALOG", path):
                await self.ws.send_json(dict(type="ping", module_hash=packet["sha256"]))
                self.assertEqual(await self.ws.receive_json(), {"type": "pong"})

    async def test_offers_refresh_without_reconnecting_or_updating_apk(self):
        msg = await self.hello(facts("tv.okko.androidtv"))
        packet = msg["module_catalog"]
        self.assertEqual(hashlib.sha256(packet["body"].encode()).hexdigest(), packet["sha256"])
        self.assertIn("shelf.cinema", ids(packet))
        self.assertNotIn("shelf.music", ids(packet))
        ping = dict(type="ping", module_hash=packet["sha256"], active_modules=["home"])
        await self.ws.send_json(ping)
        self.assertEqual(await self.ws.receive_json(), {"type": "pong"})
        r = await self.client.get("/devices", headers={"X-Api-Key": "test"})
        profile = (await r.json())["devices"][0]["profile"]
        self.assertIn("home.show", profile["supported_actions"])
        self.assertNotIn("media.play", profile["supported_actions"])
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "modules.json"
            definitions = json.loads(module_catalog.CATALOG.read_text(encoding="utf-8"))
            cinema = next(d for d in definitions if d["id"] == "shelf.cinema")
            definitions.append(dict(cinema, id="shelf.new", name="Новый ряд"))
            path.write_text(json.dumps(definitions))
            with patch.object(module_catalog, "CATALOG", path):
                await self.ws.send_json(ping)
                update = await self.ws.receive_json()
                self.assertEqual(update["type"], "pong")
                refreshed = update["module_catalog"]
                self.assertEqual(ids(refreshed), ids(packet) + ["shelf.new"])
                self.assertNotEqual(refreshed["sha256"], packet["sha256"])
                self.assertNotIn("payload", update)
                await self.ws.send_json(dict(ping, module_hash=refreshed["sha256"]))
                self.assertEqual(await self.ws.receive_json(), {"type": "pong"})
