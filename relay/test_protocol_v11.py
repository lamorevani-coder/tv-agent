"""Protocol 1.1: device health in /devices, command lifecycle journal,
cmd_id idempotency, offline -> expired, /cmd_status auth and guest scope."""
import asyncio, hashlib, json, os, tempfile, unittest
from unittest.mock import patch
from aiohttp.test_utils import TestClient, TestServer
import relay

READY_CAPS = {"manufacturer": "SimCorp", "model": "SIM-1", "api_level": 34,
              "screen": {"width": 3840, "height": 2160},
              "launchable_apps": ["com.google.android.youtube.tv"],
              "audio_streams": ["music", "alarm"],
              "accessibility_enabled": True}
DEGRADED_CAPS = dict(READY_CAPS, accessibility_enabled=False,
                     a11y={"service_connected": False, "control_ok": False,
                           "secure_enabled": False})


class ProtocolV11Test(unittest.IsolatedAsyncioTestCase):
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
        relay.save_registry({n: {'token': n} for n in ('ready-tv', 'degraded-tv', 'off-tv')})
        relay.save_guests([dict(sha256=hashlib.sha256(b'guest-key').hexdigest(),
                                devices=['ready-tv'])])
        self.client = TestClient(TestServer(relay.make_app()))
        await self.client.start_server()
        self.addAsyncCleanup(self.client.close)
        self.counts = {}
        await self.connect('ready-tv', READY_CAPS)
        await self.connect('degraded-tv', DEGRADED_CAPS)

    async def connect(self, device_id, caps):
        ws = await self.client.ws_connect('/ws')
        await ws.send_json(dict(type='hello', device_id=device_id, token=device_id,
                                name=device_id, model='SIM-1', capabilities=caps))
        hello_ok = await ws.receive_json()
        self.assertEqual(hello_ok['type'], 'hello_ok')
        self.assertEqual(hello_ok.get('protocol_version'), '1.1')

        async def mock():
            async for msg in ws:
                data = msg.json()
                if 'action' not in data:
                    continue
                self.counts[data['action']] = self.counts.get(data['action'], 0) + 1
                await ws.send_json(dict(id=data['id'], ok=True,
                                        result={'capabilities': caps, 'volume': 10}))
        task = asyncio.create_task(mock())
        self.addCleanup(task.cancel)
        self.addAsyncCleanup(ws.close)

    async def devices(self, key='owner-key'):
        r = await self.client.get('/devices', headers={'X-Api-Key': key})
        self.assertEqual(r.status, 200)
        return await r.json()

    async def cmd(self, device, action='device.state', key='owner-key', **extra):
        body = dict(device=device, action=action, args={})
        body.update(extra)
        r = await self.client.post('/cmd', json=body, headers={'X-Api-Key': key})
        return r.status, await r.json()

    async def status(self, cmd_id, key='owner-key'):
        r = await self.client.get('/cmd_status/' + cmd_id, headers={'X-Api-Key': key})
        return r.status, await r.json()

    async def test_health_states(self):
        body = await self.devices()
        self.assertEqual(body['protocol_version'], '1.1')
        by_id = {d['device_id']: d for d in body['devices']}
        ready = by_id['ready-tv']['health']
        self.assertEqual(ready['state'], 'ready')
        self.assertEqual(ready['reasons'], [])
        self.assertTrue(all(v == 'available' for v in ready['primitives'].values()))
        degraded = by_id['degraded-tv']['health']
        self.assertEqual(degraded['state'], 'degraded')
        self.assertIn('accessibility_unavailable', degraded['reasons'])
        self.assertEqual(degraded['primitives']['accessibility'], 'unavailable')
        self.assertEqual(degraded['primitives']['screenshot'], 'unavailable')
        self.assertEqual(degraded['primitives']['home_keys'], 'unavailable')
        self.assertEqual(degraded['primitives']['navigation'], 'unavailable')
        self.assertEqual(degraded['primitives']['volume'], 'available')
        self.assertEqual(degraded['primitives']['media'], 'available')
        off = by_id['off-tv']['health']
        self.assertEqual(off['state'], 'offline')
        self.assertEqual(off['reasons'], ['device_offline'])

    async def test_idempotent_cmd_id(self):
        s1, r1 = await self.cmd('ready-tv', cmd_id='abc-1')
        s2, r2 = await self.cmd('ready-tv', cmd_id='abc-1')
        self.assertEqual((s1, r1['ok']), (200, True))
        self.assertEqual(r2, r1)
        self.assertEqual(self.counts.get('device.state'), 1)
        # Concurrent duplicates share one execution too.
        pair = await asyncio.gather(self.cmd('ready-tv', cmd_id='abc-2'),
                                    self.cmd('ready-tv', cmd_id='abc-2'))
        self.assertTrue(all(r['ok'] for _, r in pair))
        self.assertEqual(self.counts.get('device.state'), 2)
        st, rec = await self.status('abc-1')
        self.assertEqual(st, 200)
        self.assertEqual(rec['command']['status'], 'executed')
        self.assertEqual(rec['command']['device'], 'ready-tv')
        self.assertIsNotNone(rec['command']['ts_end'])

    async def test_offline_expired_and_journal_file(self):
        s, r = await self.cmd('off-tv', cmd_id='off-1')
        self.assertEqual(r['error'], 'device_offline')
        st, rec = await self.status('off-1')
        self.assertEqual(st, 200)
        self.assertEqual(rec['command']['status'], 'expired')
        self.assertEqual(rec['command']['error'], 'device_offline')
        with open(self.tmp + '/commands.jsonl') as f:
            lines = [json.loads(x) for x in f if x.strip()]
        by_id = {x['cmd_id']: x for x in lines}
        self.assertEqual(by_id['off-1']['status'], 'expired')

    async def test_cmd_status_auth_and_guest_scope(self):
        await self.cmd('ready-tv', cmd_id='guest-seen')
        await self.cmd('degraded-tv', cmd_id='guest-hidden')
        st, _ = await self.status('guest-seen', key='guest-key')
        self.assertEqual(st, 200)
        st, _ = await self.status('guest-hidden', key='guest-key')
        self.assertEqual(st, 404)
        r = await self.client.get('/cmd_status/guest-seen')
        self.assertEqual(r.status, 401)
        st, _ = await self.status('no-such-id')
        self.assertEqual(st, 404)

    async def test_no_cmd_id_and_bad_fields(self):
        s, r = await self.cmd('ready-tv')
        self.assertEqual((s, r['ok']), (200, True))
        s, r = await self.cmd('ready-tv', cmd_id='x' * 129)
        self.assertEqual((s, r['error']), (400, 'bad_command'))
        s, r = await self.cmd('ready-tv', ttl_ms=60001)
        self.assertEqual((s, r['error']), (400, 'bad_command'))
        s, r = await self.cmd('ready-tv', ttl_ms=0, cmd_id='ttl-ok')
        self.assertEqual(r['ok'], True)


if __name__ == '__main__':
    unittest.main()
