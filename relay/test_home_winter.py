import hashlib
import json
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

from aiohttp.test_utils import TestClient, TestServer

import relay


class HomeWinterTests(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        registry = patch.object(relay, "REGISTRY", str(Path(tmp.name) / "devices.json"))
        registry.start()
        self.addCleanup(registry.stop)
        relay.save_registry({"device": {"token": "test-token"}})
        self.client = TestClient(TestServer(relay.make_app()))
        await self.client.start_server()
        self.addAsyncCleanup(self.client.close)

    async def get(self, name, token="test-token"):
        return await self.client.get("/agent/home/winter/" + name, headers={"X-Device-Token": token})

    async def test_access_and_fixed_paths(self):
        for file in ("index.json", "snow_01.webp"):
            for token in ("", "wrong"):
                self.assertEqual((await self.get(file, token)).status, 401)
        for file in ("snow_00.webp", "snow_21.webp", "devices.json", "relay.py", "update.json"):
            self.assertEqual((await self.get(file)).status, 404)

    async def test_all_twenty_unique_images_match_in_order(self):
        res = await self.get("index.json")
        self.assertEqual(res.status, 200)
        manifest = await res.json()
        self.assertEqual(manifest["version"], 1)
        self.assertEqual(len(manifest["items"]), 20)
        hashes = set()
        total = 0
        for n, item in enumerate(manifest["items"], 1):
            self.assertTrue(item["name"].strip())
            res = await self.get(f"snow_{n:02d}.webp")
            self.assertEqual(res.status, 200)
            self.assertEqual(res.content_type, "image/webp")
            body = await res.read()
            self.assertEqual(body[8:12], b"WEBP")
            self.assertLessEqual(len(body), 768 * 1024)
            self.assertEqual(hashlib.sha256(body).hexdigest(), item["sha256"])
            hashes.add(item["sha256"])
            total += len(body)
        self.assertEqual(len(hashes), 20)
        self.assertLess(total, 7 * 1024 * 1024)
