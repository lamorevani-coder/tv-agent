"""Relay 0.3.5 guest command scopes (P0-3): per-scope guest rights,
guest key expiry (403 guest_expired), legacy guests without scopes,
admin actions master-only, caller audit in the command journal
(denials included), and guest isolation on denied records."""
import asyncio, base64, hashlib, json, os, tempfile, time, unittest
from unittest.mock import patch
from aiohttp.test_utils import TestClient, TestServer
import relay

CAPS = {"manufacturer": "SimCorp", "model": "SIM-1", "api_level": 34,
        "screen": {"width": 3840, "height": 2160},
        "launchable_apps": ["com.google.android.youtube.tv"],
        "audio_streams": ["music", "alarm"],
        "accessibility_enabled": True,
        "capsule_pubkey": base64.b64encode(b"\x02" * 32).decode()}

BLOB = base64.b64encode(b"\x7b\x22ciphertext-only\x22\x7d").decode()


def guest_entry(key, **kw):
    entry = dict(name=kw.pop("name", "g-" + key), sha256=hashlib.sha256(key.encode()).hexdigest(),
                 devices=["tv"])
    entry.update(kw)
    return entry


class GuestScopesTest(unittest.IsolatedAsyncioTestCase):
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
        relay.save_registry({'tv': {'token': 'tv'}})
        relay.save_guests([
            guest_entry('vol-key', name='vol-guest', scopes=['volume']),
            guest_entry('legacy-key', name='legacy-guest'),  # no scopes field
            guest_entry('shot-key', name='shot-guest', scopes=['screenshot']),
            guest_entry('plain-key', name='plain-guest', scopes=['observe']),
            guest_entry('dead-key', name='dead-guest', scopes=['volume'],
                        expires_at=time.time() - 60),
        ])
        self.client = TestClient(TestServer(relay.make_app()))
        await self.client.start_server()
        self.addAsyncCleanup(self.client.close)
        self.counts = {}
        await self.connect('tv')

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
                self.counts[data['action']] = self.counts.get(data['action'], 0) + 1
                await ws.send_json(dict(id=data['id'], ok=True, result={}))
        task = asyncio.create_task(mock())
        self.addCleanup(task.cancel)
        self.addAsyncCleanup(ws.close)

    async def cmd(self, action, key, device='tv', **extra):
        body = dict(device=device, action=action, args={})
        body.update(extra)
        r = await self.client.post('/cmd', json=body, headers={'X-Api-Key': key})
        return r.status, await r.json()

    async def status(self, cmd_id, key='owner-key'):
        r = await self.client.get('/cmd_status/' + cmd_id, headers={'X-Api-Key': key})
        return r.status, await r.json()

    async def test_volume_guest_allowed_and_denied(self):
        s, r = await self.cmd('volume.set', 'vol-key', args={}, cmd_id='sc-vol-ok')
        self.assertEqual((s, r['ok']), (200, True))
        self.assertEqual(self.counts.get('volume.set'), 1)
        s, r = await self.cmd('ui.type', 'vol-key', cmd_id='sc-type-no')
        self.assertEqual(s, 403)
        self.assertEqual(r['error'], 'scope_denied')
        self.assertEqual(r['scope'], 'input')
        s, r = await self.cmd('app.launch', 'vol-key', cmd_id='sc-launch-no')
        self.assertEqual((s, r['error'], r['scope']), (403, 'scope_denied', 'launch'))
        # Denied actions never reach the device.
        self.assertNotIn('ui.type', self.counts)
        self.assertNotIn('app.launch', self.counts)

    async def test_denied_journaled_with_caller(self):
        await self.cmd('ui.type', 'vol-key', cmd_id='sc-denied-1')
        st, rec = await self.status('sc-denied-1')
        self.assertEqual(st, 200)
        self.assertEqual(rec['command']['status'], 'denied')
        self.assertEqual(rec['command']['error'], 'scope_denied')
        self.assertEqual(rec['command']['caller'], 'guest:vol-guest')
        with open(self.tmp + '/commands.jsonl') as f:
            lines = [json.loads(x) for x in f if x.strip()]
        denied = [x for x in lines if x['cmd_id'] == 'sc-denied-1']
        self.assertEqual(len(denied), 1)
        self.assertEqual(denied[0]['caller'], 'guest:vol-guest')
        self.assertEqual(denied[0]['status'], 'denied')
        # The guest sees its own denied record; executed records name
        # the master caller as well.
        st, rec = await self.status('sc-denied-1', key='vol-key')
        self.assertEqual(st, 200)
        await self.cmd('device.state', 'owner-key', cmd_id='sc-master-1')
        st, rec = await self.status('sc-master-1')
        self.assertEqual(rec['command']['caller'], 'master')

    async def test_expired_guest_everywhere(self):
        s, r = await self.cmd('volume.set', 'dead-key', cmd_id='sc-dead-1')
        self.assertEqual((s, r['error']), (403, 'guest_expired'))
        self.assertNotIn('volume.set', self.counts)
        r = await self.client.get('/devices', headers={'X-Api-Key': 'dead-key'})
        self.assertEqual(r.status, 403)
        self.assertEqual((await r.json())['error'], 'guest_expired')
        body = dict(device='tv', blob=BLOB, cmd_id='sc-dead-cap')
        r = await self.client.post('/capsule', json=body, headers={'X-Api-Key': 'dead-key'})
        self.assertEqual(r.status, 403)
        self.assertEqual((await r.json())['error'], 'guest_expired')
        # The expired /cmd attempt is journaled as denied with caller.
        st, rec = await self.status('sc-dead-1')
        self.assertEqual(st, 200)
        self.assertEqual(rec['command']['status'], 'denied')
        self.assertEqual(rec['command']['error'], 'guest_expired')
        self.assertEqual(rec['command']['caller'], 'guest:dead-guest')

    async def test_legacy_guest_unchanged(self):
        for action in ('volume.set', 'ui.type', 'app.launch', 'device.state',
                       'ui.shot'):
            s, r = await self.cmd(action, 'legacy-key', cmd_id='sc-leg-' + action)
            self.assertEqual((action, s, r['ok']), (action, 200, True))
        body = dict(device='tv', blob=BLOB, cmd_id='sc-leg-cap')
        r = await self.client.post('/capsule', json=body, headers={'X-Api-Key': 'legacy-key'})
        self.assertEqual(r.status, 200)

    async def test_screenshot_scope(self):
        s, r = await self.cmd('ui.shot', 'shot-key', cmd_id='sc-shot-ok')
        self.assertEqual((s, r['ok']), (200, True))
        s, r = await self.cmd('ui.shot', 'plain-key', cmd_id='sc-shot-no')
        self.assertEqual((s, r['error'], r['scope']), (403, 'scope_denied', 'screenshot'))
        # The stored-shot fetch honours the same scope.
        r = await self.client.get('/api/shot/tv', headers={'X-Api-Key': 'plain-key'})
        self.assertEqual(r.status, 403)
        self.assertEqual((await r.json())['error'], 'scope_denied')
        r = await self.client.get('/api/shot/tv', headers={'X-Api-Key': 'shot-key'})
        self.assertEqual(r.status, 404)  # allowed, simply no shot stored yet

    async def test_capsule_scope(self):
        body = dict(device='tv', blob=BLOB, cmd_id='sc-cap-no')
        r = await self.client.post('/capsule', json=body, headers={'X-Api-Key': 'vol-key'})
        self.assertEqual(r.status, 403)
        self.assertEqual((await r.json())['error'], 'scope_denied')
        self.assertEqual((await r.json())['scope'], 'capsule')
        st, rec = await self.status('sc-cap-no')
        self.assertEqual(rec['command']['status'], 'denied')
        self.assertEqual(rec['command']['caller'], 'guest:vol-guest')

    async def test_admin_actions_master_only(self):
        for action in ('update.check', 'knowledge.append', 'home.enable',
                       'media.disable', 'module.whatever'):
            s, r = await self.cmd(action, 'legacy-key', cmd_id='sc-adm-' + action)
            self.assertEqual((action, s, r['error'], r['scope']),
                             (action, 403, 'scope_denied', 'admin'))
            s, r = await self.cmd(action, 'owner-key', cmd_id='sc-admm-' + action)
            self.assertEqual((action, s, r['ok']), (action, 200, True))

    async def test_unknown_action_denied_for_guest_only(self):
        s, r = await self.cmd('bogus.action', 'vol-key', cmd_id='sc-unk-1')
        self.assertEqual((s, r['error'], r['scope']), (403, 'scope_denied', 'unknown'))
        s, r = await self.cmd('bogus.action', 'owner-key', cmd_id='sc-unk-2')
        self.assertEqual((s, r['ok']), (200, True))

    async def test_master_unrestricted(self):
        for action in ('volume.set', 'ui.type', 'capsule.deliver', 'update.check'):
            s, r = await self.cmd(action, 'owner-key', cmd_id='sc-mst-' + action)
            self.assertEqual((action, s, r['ok']), (action, 200, True))


if __name__ == '__main__':
    unittest.main()
