"""Relay 0.3.4 capsule mailbox: POST /capsule delivers an opaque blob to an
online agent exactly once via the protocol 1.1 journal, expires offline,
enforces guest scope and the 16 KiB blob limit, and never stores the blob."""
import asyncio, base64, hashlib, json, os, tempfile, unittest
from unittest.mock import patch
from aiohttp.test_utils import TestClient, TestServer
import relay

CAPS = {"manufacturer": "SimCorp", "model": "SIM-1", "api_level": 34,
        "screen": {"width": 3840, "height": 2160},
        "launchable_apps": ["com.google.android.youtube.tv"],
        "audio_streams": ["music", "alarm"],
        "accessibility_enabled": True,
        "capsule_pubkey": base64.b64encode(b"\x01" * 32).decode()}

BLOB = base64.b64encode(b"\x7b\x22ciphertext-only\x22\x7d").decode()


class CapsuleTest(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.tmp = tmp.name
        env = patch.dict(os.environ, RELAY_API_KEY='owner-key')
        env.start()
        self.addCleanup(env.stop)
        paths = patch.multiple(relay, REGISTRY=tmp.name + '/devices.json',
            GUESTS_FILE=tmp.name + '/guests.json', SHOTS_DIR=tmp.name,
            COMMANDS_LOG=tmp.name + '/commands.jsonl',
            current_payload=lambda: None)
        paths.start()
        self.addCleanup(paths.stop)
        relay.save_registry({n: {'token': n} for n in ('cap-tv', 'other-tv', 'off-tv')})
        relay.save_guests([dict(sha256=hashlib.sha256(b'guest-key').hexdigest(),
                                devices=['cap-tv'])])
        self.client = TestClient(TestServer(relay.make_app()))
        await self.client.start_server()
        self.addAsyncCleanup(self.client.close)
        self.deliveries = []
        await self.connect('cap-tv')
        await self.connect('other-tv')

    async def connect(self, device_id):
        ws = await self.client.ws_connect('/ws')
        await ws.send_json(dict(type='hello', device_id=device_id, token=device_id,
                                name=device_id, model='SIM-1', capabilities=CAPS))
        hello_ok = await ws.receive_json()
        self.assertEqual(hello_ok['type'], 'hello_ok')

        async def mock():
            async for msg in ws:
                data = msg.json()
                if 'action' not in data:
                    continue
                if data['action'] == 'capsule.deliver':
                    self.deliveries.append((device_id, (data.get('args') or {}).get('blob')))
                    await ws.send_json(dict(id=data['id'], ok=True,
                                            result={'capsule': 'accepted'}))
                else:
                    await ws.send_json(dict(id=data['id'], ok=True, result={}))
        task = asyncio.create_task(mock())
        self.addCleanup(task.cancel)
        self.addAsyncCleanup(ws.close)

    async def capsule(self, device='cap-tv', key='owner-key', **extra):
        body = dict(device=device, blob=BLOB)
        body.update(extra)
        r = await self.client.post('/capsule', json=body, headers={'X-Api-Key': key})
        return r.status, await r.json()

    async def status(self, cmd_id, key='owner-key'):
        r = await self.client.get('/cmd_status/' + cmd_id, headers={'X-Api-Key': key})
        return r.status, await r.json()

    async def test_delivery_online_and_journal(self):
        s, r = await self.capsule(cmd_id='cap-1', ttl_ms=300000)
        self.assertEqual(s, 200)
        self.assertEqual(r['ok'], True)
        self.assertEqual(r['result'], {'capsule': 'accepted'})
        self.assertEqual(self.deliveries, [('cap-tv', BLOB)])
        st, rec = await self.status('cap-1')
        self.assertEqual(st, 200)
        self.assertEqual(rec['command']['action'], 'capsule.deliver')
        self.assertEqual(rec['command']['status'], 'executed')

    async def test_one_time_only(self):
        s1, r1 = await self.capsule(cmd_id='cap-once')
        s2, r2 = await self.capsule(cmd_id='cap-once')
        self.assertEqual(r1, r2)
        self.assertEqual(len(self.deliveries), 1)
        # A different cmd_id is a different capsule and delivers again.
        await self.capsule(cmd_id='cap-twice')
        self.assertEqual(len(self.deliveries), 2)

    async def test_offline_expired_and_blob_not_stored(self):
        s, r = await self.capsule(device='off-tv', cmd_id='cap-off')
        self.assertEqual(r['error'], 'device_offline')
        st, rec = await self.status('cap-off')
        self.assertEqual(rec['command']['status'], 'expired')
        with open(self.tmp + '/commands.jsonl') as f:
            journal = f.read()
        self.assertNotIn(BLOB, journal)
        self.assertIn('cap-off', journal)

    async def test_guest_scope_and_auth(self):
        s, r = await self.capsule(key='guest-key', cmd_id='cap-g1')
        self.assertEqual((s, r['ok']), (200, True))
        s, r = await self.capsule(device='other-tv', key='guest-key', cmd_id='cap-g2')
        self.assertEqual((s, r['error']), (403, 'out_of_scope'))
        r = await self.client.post('/capsule', json=dict(device='cap-tv', blob=BLOB))
        self.assertEqual(r.status, 401)

    async def test_oversize_and_bad_blob(self):
        big = base64.b64encode(b"\x00" * (relay.CAPSULE_MAX_BLOB_BYTES + 1)).decode()
        s, r = await self.capsule(blob=big)
        self.assertEqual((s, r['error']), (400, 'capsule_too_large'))
        s, r = await self.capsule(blob='!!!not-base64!!!')
        self.assertEqual((s, r['error']), (400, 'bad_capsule'))
        s, r = await self.capsule(ttl_ms=relay.CAPSULE_MAX_TTL_MS + 1)
        self.assertEqual((s, r['error']), (400, 'bad_command'))
        self.assertEqual(self.deliveries, [])

    async def test_health_reports_capsule_without_degrading(self):
        r = await self.client.get('/devices', headers={'X-Api-Key': 'owner-key'})
        body = await r.json()
        by_id = {d['device_id']: d for d in body['devices']}
        health = by_id['cap-tv']['health']
        self.assertEqual(health['primitives'].get('capsule'), 'available')
        self.assertEqual(health['state'], 'ready')


if __name__ == '__main__':
    unittest.main()
