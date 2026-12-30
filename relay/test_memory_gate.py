import asyncio, hashlib, json, os, tempfile, unittest
from unittest.mock import patch
from aiohttp.test_utils import TestClient, TestServer
import relay

class MemoryTest(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        # Exercise both sources without inheriting the deployment's device list.
        with open(tmp.name + '/memory_required.json', 'w', encoding='utf-8') as config:
            json.dump(['B'], config)
        env = patch.dict(os.environ, RELAY_API_KEY='owner-key', TV_MEMORY_REQUIRED='A')
        env.start()
        self.addCleanup(env.stop)
        paths = patch.multiple(relay, BASE=tmp.name, REGISTRY=tmp.name+'/devices.json',
            COMMANDS_LOG=tmp.name+'/commands.jsonl',
            GUESTS_FILE=tmp.name+'/guests.json', SHOTS_DIR=tmp.name,
            current_payload=lambda:None)
        paths.start()
        self.addCleanup(paths.stop)
        relay.save_registry({n:{'token':n} for n in 'ABC'})
        relay.save_guests([dict(sha256=hashlib.sha256(b'guest-key').hexdigest(), devices=['A'])])
        self.client = TestClient(TestServer(relay.make_app()))
        await self.client.start_server()
        self.addAsyncCleanup(self.client.close)
        self.notes='initial\n'
        self.calls=[]
        self.lose=False
        self.truncated=False
        for n in 'ABC':
            await self.connect(n)

    async def connect(self,n):
        ws=await self.client.ws_connect('/ws')
        await ws.send_json(dict(type='hello',device_id=n,token=n))
        self.assertEqual((await ws.receive_json())['type'],'hello_ok')
        async def mock():
            async for msg in ws:
                data=msg.json()
                a=data['action']
                self.calls.append(a)
                result={'click_ok':True}
                if a=='knowledge.read':
                    result=dict(storage='on_device',content=self.notes,truncated=self.truncated)
                if a=='knowledge.append' and not self.lose:
                    self.notes+=data['args']['text']+'\n'
                await ws.send_json(dict(id=data['id'],ok=True,result=result))
        task=asyncio.create_task(mock())
        self.addCleanup(task.cancel)
        self.addAsyncCleanup(ws.close)

    async def cmd(self,action,ticket='',key='owner-key',dev='A',**args):
        r=await self.client.post('/cmd',json=dict(device=dev,action=action,args=args),
            headers={'X-Api-Key':key,'X-TV-Session':ticket})
        return await r.json()

    async def test_access(self):
        self.assertEqual((await self.cmd('app.launch'))['error'],'knowledge_read_required')
        self.assertEqual(self.calls,[])
        t=(await self.cmd('knowledge.read'))['session']
        self.assertFalse((await self.cmd('ui.tree',t,dev='B'))['ok'])
        self.assertFalse((await self.cmd('ui.tree',t,key='guest-key'))['ok'])
        self.assertEqual((await self.cmd('knowledge.read',key='guest-key',dev='B'))['error'],'out_of_scope')
        self.assertTrue((await self.cmd('device.state',dev='C'))['ok'])
        r=await self.client.get('/api/shot/A',headers={'X-Api-Key':'owner-key'})
        self.assertEqual(r.status,428)
        await self.connect('A')
        self.assertFalse((await self.cmd('ui.tree',t))['ok'])

    async def test_shot_requires_session_for_file_guarded_device(self):
        shot = b'\xff\xd8\xff\xe0test'
        upload = await self.client.post('/agent/shot', data=shot, headers={'X-Device-Token': 'B'})
        self.assertEqual(upload.status, 200)
        headers = {'X-Api-Key': 'owner-key'}
        denied = await self.client.get('/api/shot/B', headers=headers)
        self.assertEqual(denied.status, 428)
        self.assertEqual((await denied.json())['error'], 'knowledge_read_required')
        headers['X-TV-Session'] = (await self.cmd('knowledge.read', dev='B'))['session']
        allowed = await self.client.get('/api/shot/B', headers=headers)
        self.assertEqual(allowed.status, 200)
        self.assertEqual(await allowed.read(), shot)
        await self.connect('B')
        self.assertEqual((await self.client.get('/api/shot/B', headers=headers)).status, 428)

    async def test_handoff(self):
        t=(await self.cmd('knowledge.read'))['session']
        results=await asyncio.gather(*(self.cmd('ui.click',t,text='private search') for _ in range(2)))
        # Commands require an explicit handoff. No activity history belongs in TV memory.
        self.assertTrue(all(x['ok'] and x['handoff_required'] for x in results))
        self.assertEqual(self.calls.count('ui.click'),2)
        self.assertEqual(self.calls.count('knowledge.append'),0)
        self.assertEqual(self.notes,'initial\n')
        self.assertNotIn('private search',self.notes)
        self.assertFalse((await self.cmd('knowledge.finish',t))['ok'])
        t2=(await self.cmd('knowledge.read'))['session']
        self.assertFalse((await self.cmd('key.back',t2))['ok'])
        self.assertTrue((await self.cmd('knowledge.finish',t,outcome='no_new_knowledge'))['ok'])
        self.assertFalse((await self.cmd('ui.tree',t))['ok'])
        self.assertTrue((await self.cmd('ui.tree',t2))['ok'])

    async def test_verified(self):
        t=(await self.cmd('knowledge.read'))['session']
        await self.cmd('nav.down',t)
        args=dict(title='Guide',section='Приложения',author='tester',text='Use the Guide tab first')
        self.assertFalse((await self.cmd('knowledge.append',t,**dict(args,text='https://invalid.test')))['ok'])
        self.assertNotIn('knowledge.append',self.calls)
        self.lose=True
        missed=await self.cmd('knowledge.append',t,**args)
        self.assertFalse(missed['ok'])
        self.assertEqual(missed['result']['memory'],'verification_pending')
        self.assertTrue((await self.cmd('ui.click',t))['handoff_required'])
        self.assertEqual(self.calls.count('knowledge.append'),1)
        self.assertFalse((await self.cmd('knowledge.finish',t))['ok'])
        self.assertEqual(self.calls.count('ui.click'),1)
        self.lose=False
        for status in ('verified','known'):
            self.assertEqual((await self.cmd('knowledge.append',t,**args))['result']['memory'],status)
        self.assertTrue((await self.cmd('knowledge.finish',t))['ok'])

    async def test_limits(self):
        self.truncated=True
        self.assertNotIn('session',await self.cmd('knowledge.read'))
        self.truncated=False
        with patch('memory_gate.TTL',-1):
            t=(await self.cmd('knowledge.read'))['session']
        self.assertFalse((await self.cmd('ui.click',t))['ok'])
