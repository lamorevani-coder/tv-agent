import hashlib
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

    async def test_missing_allowed_files_require_auth_and_return_404(self):
        with tempfile.TemporaryDirectory() as empty, patch.object(relay, "BASE", empty):
            for name in ("index.json", "snow_01.webp"):
                self.assertEqual((await self.get(name, "wrong")).status, 401)
                self.assertEqual((await self.get(name)).status, 404)

    async def test_all_twenty_unique_images_match_in_order(self):
        # A partial export can contain index.json but omit binary scenes.
        album = Path(relay.BASE) / "home_winter"
        files = ["index.json"] + [f"snow_{n:02d}.webp" for n in range(1, 21)]
        missing = [name for name in files if not (album / name).is_file()]
        self.assertFalse(missing, f"Incomplete relay/home_winter (see agent/BUILD.md): {missing}")
        res = await self.get("index.json")
        self.assertEqual(res.status, 200)
        self.assertLessEqual(len(await res.read()), 8 * 1024)
        manifest = await res.json()
        self.assertEqual(manifest["version"], 1)
        self.assertEqual(len(manifest["items"]), 20)
        hashes = set()
        total = 0
        for n, item in enumerate(manifest["items"], 1):
            self.assertTrue(item["name"].strip())
            res = await self.get(files[n])
            self.assertEqual(res.status, 200, files[n])
            self.assertEqual(res.content_type, "image/webp")
            body = await res.read()
            self.assertEqual(body[8:12], b"WEBP")
            self.assertLessEqual(len(body), 768 * 1024)
            self.assertEqual(hashlib.sha256(body).hexdigest(), item["sha256"], files[n])
            hashes.add(item["sha256"])
            total += len(body)
        self.assertEqual(len(hashes), 20)
        self.assertLess(total, 7 * 1024 * 1024)
