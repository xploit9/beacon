"""Exercise the real native dashboard routes and the isolated plugin router."""
import importlib.util
import os
from pathlib import Path
import subprocess
import sys
from types import SimpleNamespace

import pytest


PLUGIN = Path(__file__).resolve().parents[1]


@pytest.mark.parametrize('hosting', ['dashboard', 'secondary-profile'])
def test_native_http_routes_in_both_hosts(tmp_path, hosting):
    home = tmp_path / 'hermes'
    if hosting == 'secondary-profile':
        home = home / 'profiles' / 'secondary'
    home.mkdir(parents=True)
    result = subprocess.run(
        [sys.executable, '-X', 'utf8', __file__, hosting, str(home)],
        env={**os.environ, 'HERMES_HOME': str(home), 'HERMES_DASHBOARD_FILES_ROOT': str(home),
             'HERMES_DISABLE_LAZY_INSTALLS': '1'},
        timeout=90, capture_output=True, text=True, encoding='utf-8',
    )
    assert result.returncode == 0, result.stderr


def _plugin_module(name):
    key = f'beacon_{name}'
    spec = importlib.util.spec_from_file_location(key, PLUGIN / f'{name}.py')
    module = importlib.util.module_from_spec(spec)
    sys.modules[key] = module
    spec.loader.exec_module(module)
    return module


def _probe(hosting, home):
    from fastapi import FastAPI, HTTPException
    from fastapi.testclient import TestClient

    _plugin_module('bot_mode_api')
    native, files, admin = (_plugin_module(name) for name in ('native', 'files_api', 'admin_api'))
    sys.modules['beacon_mobile'] = SimpleNamespace(home=lambda: home, read_plugin_version=lambda path: '')
    target = home / 'fixture.txt'
    target.write_text('synthetic file', encoding='utf-8')
    if hosting == 'dashboard':
        from hermes_cli import web_server
        client = TestClient(web_server.app, base_url='http://127.0.0.1',
                            headers={'Authorization': f'Bearer {web_server._SESSION_TOKEN}'})
        api_file = client.get('/api/fs/read-text', params={'path': str(target)})
        assert api_file.status_code == 200 and api_file.json()['text'] == 'synthetic file', api_file.status_code
        api_action = client.get('/api/actions/gateway-restart/status', params={'lines': 1})
        assert api_action.status_code == 200 and api_action.json()['running'] is False, api_action.status_code
        return

    # Hermes forwards a secondary profile to a fresh FastAPI app with just the plugin router.
    app = FastAPI()
    profile = {'profile': 'secondary'}
    assert TestClient(app).get('/api/actions/gateway-restart/status').status_code == 404
    assert TestClient(app).get('/api/fs/read-text').status_code == 404

    def identity(request, *, owner_only=False):
        if request.headers.get('x-beacon-fixture-owner') != 'owner':
            raise HTTPException(401, 'Sign in')
        return 'owner', 'password', profile.get('profile', 'default'), {}

    async def body(request, limit):
        return await request.json()

    app.include_router(files.build_router(identity, body, native), prefix='/beacon-fixture')
    app.include_router(admin.build_router(identity), prefix='/beacon-fixture')
    client = TestClient(app, base_url='http://127.0.0.1')
    file_url = '/beacon-fixture/mobile/files/text'
    assert client.get(file_url, params={**profile, 'path': str(target)}).status_code == 401
    client.headers['x-beacon-fixture-owner'] = 'owner'
    preview = client.get(file_url, params={**profile, 'path': str(target)})
    action = client.get('/beacon-fixture/admin/plugin/restart/status', params={**profile, 'pid': 123})
    assert (preview.status_code, action.status_code) == (200, 200), (preview.text, action.text)
    assert preview.json()['content'] == 'synthetic file'
    assert action.json()['running'] is False


if __name__ == '__main__':
    _probe(sys.argv[1], Path(sys.argv[2]))
