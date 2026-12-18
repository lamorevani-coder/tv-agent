"""One-shot launcher for a known package. Never logs memory or credentials."""
import json
import os
import sys
import urllib.request


def main(device, package):
    headers = {'X-Api-Key': os.environ['RELAY_API_KEY'], 'Content-Type': 'application/json'}

    def call(action, **args):
        data = json.dumps(dict(device=device, action=action, args=args)).encode()
        request = urllib.request.Request('http://127.0.0.1:18765/cmd', data, headers)
        with urllib.request.urlopen(request, timeout=70) as response:
            result = json.load(response)
        if not result.get('ok'):
            raise RuntimeError('command failed: ' + action)
        return result

    start = call('knowledge.read')
    if not start['result']['content'] or start.get('handoff_required'):
        raise RuntimeError('operator review required')
    headers['X-TV-Session'] = start['session']
    launch = call('app.launch', package=package)
    if launch.get('memory') not in ('known', 'verified'):
        raise RuntimeError('check memory before next launch')
    call('knowledge.finish', outcome='no_new_knowledge')
    print('launch accepted, memory checked')


if __name__ == '__main__':
    main(*sys.argv[1:])
