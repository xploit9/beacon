import importlib.util
import json
from pathlib import Path
import sys
import asyncio
from types import SimpleNamespace
import pytest
from fastapi import HTTPException, Request
from test_mobile import harness


def test_plugin_gateway_restart_uses_safe_native_helper_and_selected_profile(harness, monkeypatch):
    host, client, _, _, app = harness
    app.include_router(api.build_router(host.identity), prefix='/api/plugins/beacon-restart-fixture')
    calls = []
    async def status(_request): return {'pid': None, 'running': False, 'exit_code': None}
    monkeypatch.setattr(api, 'native_plugin_restart_status', status, raising=False)
    monkeypatch.setattr(api, 'native_plugin_restart', lambda profile: calls.append(profile) or {'restart_started': True, 'restart_pid': 123}, raising=False)
    response = client.post('/api/plugins/beacon-restart-fixture/admin/plugin/restart', json={})
    assert response.status_code == 200
    assert response.json() == {'restart_started': True, 'restart_pid': 123}
    assert calls == ['default']


def test_plugin_restart_does_not_credit_a_recent_completed_restart(harness, monkeypatch):
    host, client, _, _, app = harness
    app.include_router(api.build_router(host.identity), prefix='/api/plugins/beacon-restart-fixture')
    async def status(_request): return {'pid': 123, 'running': False, 'exit_code': 0}
    monkeypatch.setattr(api, 'native_plugin_restart_status', status, raising=False)
    monkeypatch.setattr(api, 'native_plugin_restart', lambda profile: {'restart_started': True, 'restart_pid': 123}, raising=False)
    response = client.post('/api/plugins/beacon-restart-fixture/admin/plugin/restart', json={})
    assert response.status_code == 200
    assert response.json()['restart_started'] is False


def test_restart_completion_uses_authorized_native_http_status(harness, monkeypatch):
    host, client, _, _, app = harness
    app.include_router(api.build_router(host.identity), prefix='/beacon-restart-fixture')
    seen = []

    @app.get('/api/actions/gateway-restart/status')
    async def native_status(request: Request, lines: int):
        seen.append((request.state.session.user_id, request.headers.get('authorization'), lines))
        if request.headers.get('authorization') != 'Bearer synthetic-fixture':
            raise HTTPException(401, 'Sign in')
        return {'pid': 123, 'running': False, 'exit_code': 0}

    monkeypatch.setitem(sys.modules, 'hermes_cli.web_routers.actions', None)
    response = client.get('/beacon-restart-fixture/admin/plugin/restart/status?pid=123',
                          headers={'authorization': 'Bearer synthetic-fixture', 'x-fixture-bearer': 'owner'})
    assert response.status_code == 200
    assert response.json()['completed'] is True
    assert seen == [('owner', 'Bearer synthetic-fixture', 1)]


LIVE_SESSIONS_REFUSAL = ('Refusing to restart the gateway: 2 live session(s) would be interrupted.\n'
                         '  Let them finish, or interrupt them deliberately:\n'
                         '    POST /api/gateway/restart?interrupt=true   # interrupts 2 live session(s)')


def _restart(harness, monkeypatch, native, before=None):
    host, client, _, _, app = harness
    app.include_router(api.build_router(host.identity), prefix='/api/plugins/beacon-restart-fixture')
    async def status(_request): return before or {'pid': None, 'running': False, 'exit_code': None}
    monkeypatch.setattr(api, 'native_plugin_restart_status', status, raising=False)
    monkeypatch.setattr(api, 'native_plugin_restart', native, raising=False)
    return client.post('/api/plugins/beacon-restart-fixture/admin/plugin/restart', json={})


def test_a_restart_hermes_refuses_for_live_sessions_says_so_and_keeps_its_text(harness, monkeypatch):
    response = _restart(harness, monkeypatch, lambda profile: {'restart_started': False, 'restart_error': LIVE_SESSIONS_REFUSAL})
    assert response.status_code == 200
    assert response.json() == {'restart_started': False, 'restart_error': LIVE_SESSIONS_REFUSAL, 'restart_error_code': 'live_sessions'}


@pytest.mark.parametrize('result', [{'restart_started': False, 'restart_error': 'spawn failed'},
                                    {'restart_started': False, 'restart_error': ''},
                                    {'restart_started': False}])
def test_any_other_refused_restart_is_a_failed_restart(harness, monkeypatch, result):
    response = _restart(harness, monkeypatch, lambda profile: dict(result))
    assert response.status_code == 200
    assert response.json() == {**result, 'restart_error_code': 'failed'}


def test_a_restart_that_is_only_an_earlier_one_is_stale_not_started(harness, monkeypatch):
    response = _restart(harness, monkeypatch, lambda profile: {'restart_started': True, 'restart_pid': 123, 'restart_action': 'gateway-restart'},
                        before={'pid': 123, 'running': False, 'exit_code': 0})
    assert response.status_code == 200
    assert response.json() == {'restart_started': False, 'restart_pid': 123, 'restart_action': 'gateway-restart', 'restart_error_code': 'stale'}


def test_a_started_restart_carries_no_error_code(harness, monkeypatch):
    response = _restart(harness, monkeypatch, lambda profile: {'restart_started': True, 'restart_pid': 124, 'restart_action': 'gateway-restart'},
                        before={'pid': 123, 'running': False, 'exit_code': 0})
    assert response.json() == {'restart_started': True, 'restart_pid': 124, 'restart_action': 'gateway-restart'}


def test_a_restart_hermes_cannot_start_still_answers_503_without_a_code(harness, monkeypatch):
    def broken(profile): raise RuntimeError('private detail')
    response = _restart(harness, monkeypatch, broken)
    assert response.status_code == 503
    assert response.json() == {'detail': 'Hermes could not start the gateway restart'}


def test_native_plugin_restart_is_hermes_own_forced_restart(monkeypatch):
    # Owner, 3 Nov: a restart asked for from the phone happens even while Hermes is busy. Hermes' own force path
    # (`hermes gateway restart --interrupt`, the one POST /api/gateway/restart?interrupt=true uses) does it; nothing native is patched.
    from types import SimpleNamespace
    calls = []

    def spawn(profile=None, *, interrupt=False):
        calls.append((profile, interrupt))
        return SimpleNamespace(pid=4321), False
    monkeypatch.setitem(sys.modules, 'hermes_cli.web_server', SimpleNamespace(_spawn_gateway_restart=spawn))
    monkeypatch.setitem(sys.modules, 'hermes_cli.web_server_gateway', SimpleNamespace(
        _restart_gateway_after=lambda profile, **kwargs: pytest.fail('The forced path is used when Hermes has it')))
    assert api.native_plugin_restart('work') == {'restart_started': True, 'restart_action': 'gateway-restart', 'restart_pid': 4321}
    assert calls == [('work', True)]


def test_native_plugin_restart_reports_a_failed_forced_spawn(monkeypatch):
    from types import SimpleNamespace

    def spawn(profile=None, *, interrupt=False):
        raise RuntimeError('gateway restart already in progress for another profile')
    monkeypatch.setitem(sys.modules, 'hermes_cli.web_server', SimpleNamespace(_spawn_gateway_restart=spawn))
    assert api.native_plugin_restart('work') == {'restart_started': False, 'restart_error': 'gateway restart already in progress for another profile'}


def test_native_plugin_restart_on_a_hermes_without_the_force_path_restarts_as_before(monkeypatch):
    from types import SimpleNamespace
    calls = []
    monkeypatch.setitem(sys.modules, 'hermes_cli.web_server', SimpleNamespace(_spawn_gateway_restart=lambda profile=None: pytest.fail('No interrupt here')))
    monkeypatch.setitem(sys.modules, 'hermes_cli.web_server_gateway', SimpleNamespace(
        _restart_gateway_after=lambda profile, **kwargs: calls.append((profile, kwargs)) or {'restart_started': False}))
    assert api.native_plugin_restart('work') == {'restart_started': False}
    assert calls == [('work', {'what': 'Beacon plugin update', 'label': 'Beacon plugin update'})]


def test_plugin_gateway_restart_refuses_an_active_call_or_foreign_owner(harness, monkeypatch):
    from test_mobile import reserve
    host, client, _, _, app = harness
    app.include_router(api.build_router(host.identity), prefix='/api/plugins/beacon-restart-fixture')
    monkeypatch.setattr(api, 'native_plugin_restart', lambda profile: pytest.fail('No restart before admission'), raising=False)
    call_id = reserve(client)
    assert client.post('/api/plugins/beacon-restart-fixture/admin/plugin/restart', json={}).status_code == 409
    with host.mobile.connect() as conn:
        conn.execute('UPDATE calls SET closed=1 WHERE id=?', (call_id,))
    client.headers['x-fixture-owner'] = 'foreign'
    assert client.post('/api/plugins/beacon-restart-fixture/admin/plugin/restart', json={}).status_code == 403
    client.headers.pop('x-fixture-owner')
    assert client.post('/api/plugins/beacon-restart-fixture/admin/plugin/restart', json={}).status_code == 401


def test_dashboard_restart_refuses_an_active_call_and_never_reaches_the_restarter(harness, monkeypatch):
    from test_mobile import reserve
    host, client, _, _, app = harness
    app.include_router(api.build_router(host.identity), prefix='/api/plugins/beacon-restart-fixture')
    begun = []

    class Restarter:
        def begin(self, *args):
            begun.append(args)
            return {'restart_started': True}, None
    monkeypatch.setattr(api, 'dashboard_restarter', Restarter, raising=False)
    call_id = reserve(client)
    refused = client.post('/api/plugins/beacon-restart-fixture/admin/dashboard/restart', json={})
    assert refused.status_code == 409
    assert refused.json()['detail'] == 'End your call before restarting Hermes'
    assert begun == [], 'a restart with a call open would end the call'
    # The same request goes through once the call is over, so the refusal above is the guard and not a broken route.
    with host.mobile.connect() as conn:
        conn.execute('UPDATE calls SET closed=1 WHERE id=?', (call_id,))
    allowed = client.post('/api/plugins/beacon-restart-fixture/admin/dashboard/restart', json={})
    assert allowed.status_code == 200 and allowed.json() == {'restart_started': True}
    assert len(begun) == 1


@pytest.mark.parametrize('pid,running,exit_code,completed', [(123, False, 0, True), (124, False, 0, False), (123, True, None, False), (123, False, 1, False), (None, False, None, False)])
def test_plugin_restart_completion_is_bound_to_the_actual_native_action(harness, monkeypatch, pid, running, exit_code, completed):
    host, client, _, _, app = harness
    app.include_router(api.build_router(host.identity), prefix='/api/plugins/beacon-restart-fixture')
    async def status(_request): return {'pid': pid, 'running': running, 'exit_code': exit_code, 'lines': ['not exposed']}
    monkeypatch.setattr(api, 'native_plugin_restart_status', status, raising=False)
    response = client.get('/api/plugins/beacon-restart-fixture/admin/plugin/restart/status', params={'pid': 123})
    assert response.status_code == 200
    assert response.json()['completed'] is completed
    assert 'lines' not in response.json()

spec = importlib.util.spec_from_file_location('test_admin_api_module', Path(__file__).resolve().parents[1] / 'admin_api.py')
api = importlib.util.module_from_spec(spec)
spec.loader.exec_module(api)


def test_reasoning_choices_use_published_metadata_and_no_invented_levels():
    assert api.reasoning_options({'reasoning_efforts': [{'value': 'low'}, {'value': 'max'}, {'value': 'future'}]}) == ['low', 'max']
    assert api.reasoning_options({'capabilities': {'reasoning_effort': ['high', 'low']}}) == ['low', 'high']
    assert api.reasoning_options({'supports_reasoning_effort': False, 'reasoning_efforts': ['high']}) == []
    assert api.reasoning_options({}) is None
    assert api.reasoning_options({'capabilities': None, 'reasoning_efforts': ['low', 'max']}) == ['low', 'max']


def test_reasoning_for_lazy_sessions_uses_native_profile_provider_resolution(monkeypatch):
    from contextlib import nullcontext
    from types import SimpleNamespace
    seen = []
    monkeypatch.setitem(sys.modules, 'hermes_cli.web_server_profiles', SimpleNamespace(_config_profile_scope=lambda profile: nullcontext()))
    monkeypatch.setitem(sys.modules, 'hermes_cli.runtime_provider', SimpleNamespace(resolve_runtime_provider=lambda **values: seen.append(values) or {'provider': 'fixture', 'base_url': ''}))
    monkeypatch.setitem(sys.modules, 'providers', SimpleNamespace(get_provider_profile=lambda provider: SimpleNamespace(supported_reasoning_efforts=lambda model: ['low', 'high']) if provider == 'fixture' else None))
    result = api.model_capabilities('default', '', 'fixture-model')
    assert seen == [{'requested': None, 'target_model': 'fixture-model'}]
    assert result == {'model': 'fixture-model', 'provider': 'fixture', 'reasoning_options': ['low', 'high'], 'reasoning_known': True}


def test_reasoning_default_provider_keeps_auth_and_query_validation(harness, monkeypatch):
    host, client, _, _, app = harness
    seen = []
    monkeypatch.setattr(api, 'model_capabilities', lambda profile, provider, model: seen.append((profile, provider, model)) or {'reasoning_options': ['low'], 'reasoning_known': True})
    app.include_router(api.build_router(host.identity), prefix='/api/plugins/beacon-fixture')
    url = '/api/plugins/beacon-fixture/admin/model-capabilities'
    assert client.get(url, params={'model': 'fixture-model'}).status_code == 200
    assert seen == [('default', '', 'fixture-model')]
    assert client.get(url, params={'model': 'fixture-model', 'provider': 'bad provider'}).status_code == 400
    assert client.get(url, params={'model': 'fixture-model', 'profile': 'foreign'}).status_code == 403
    del client.headers['x-fixture-owner']
    assert client.get(url, params={'model': 'fixture-model'}).status_code == 401


def test_bot_list_only_exposes_configured_profiles(harness, monkeypatch):
    host, client, cfg, _, app = harness
    from types import ModuleType, SimpleNamespace
    hermes_cli = ModuleType('hermes_cli'); hermes_cli.__path__ = []
    native_profiles = ModuleType('hermes_cli.profiles')
    native_profiles.list_profiles = lambda **kwargs: [
        SimpleNamespace(name='default', display_name='Owner bot', description='Personal tasks'),
        SimpleNamespace(name='foreign', display_name='Foreign bot', description='Private purpose'),
    ]
    hermes_cli.profiles = native_profiles
    monkeypatch.setitem(sys.modules, 'hermes_cli', hermes_cli)
    monkeypatch.setitem(sys.modules, 'hermes_cli.profiles', native_profiles)
    monkeypatch.setitem(sys.modules, 'hermes_cli.web_routers.profiles', None)
    app.include_router(api.build_router(host.identity), prefix='/api/plugins/beacon-list-fixture')
    url = '/api/plugins/beacon-list-fixture/admin/bots'
    assert client.get(url).json() == {'bots': [{'profile': 'default', 'title': 'Owner bot', 'purpose': 'Personal tasks'}]}
    client.headers['x-fixture-owner'] = 'foreign'
    assert client.get(url).status_code == 403
    del client.headers['x-fixture-owner']
    assert client.get(url).status_code == 401


def test_update_in_progress_asks_hermes_for_its_marker_and_checkout_lock(monkeypatch):
    seen = []
    monkeypatch.setattr(api, '_native_update_in_progress', lambda: seen.append('asked') or True)
    assert api.update_in_progress() is True and seen == ['asked']
    monkeypatch.setattr(api, '_native_update_in_progress', None)
    assert api.update_in_progress() is False


@pytest.mark.parametrize('served_by,answered_by,asked,completed', [
    ('instance-old', 'instance-new', 555, True),     # migrated Hermes: a new gateway answers for the restart this route started
    ('instance-old', 'instance-old', 555, False),    # the same gateway still answers: the restart has not happened yet
    ('instance-old', 'instance-new', 556, False),    # another restart's pid proves nothing
    (None, None, 555, False),                        # a separate dashboard (old topology): the native action stays the only proof
])
def test_a_gateway_hosted_restart_completes_when_a_new_gateway_answers(harness, monkeypatch, served_by, answered_by, asked, completed):
    """Lane migrate-129: once the dashboard runs inside the gateway (hermes gateway migrate --backends), the process that started the
    restart is the one it replaces, so Hermes' in-memory action record (hermes_cli/web_routers/actions.py get_action_status) is gone."""
    from types import SimpleNamespace
    host, client, _, _, app = harness
    app.include_router(api.build_router(host.identity), prefix='/api/plugins/beacon-restart-fixture')
    runner = lambda instance: SimpleNamespace(session_runtime_descriptor={'state': 'ready', 'instance_id': instance}) if instance else None
    started = lambda profile: {'restart_started': True, 'restart_action': 'gateway-restart', 'restart_pid': 555}
    monkeypatch.setattr(api, 'native_plugin_restart', started, raising=False)
    monkeypatch.setattr(api, 'restart_outside_gateway', started, raising=False)
    async def before(_request): return {'pid': 111, 'running': False, 'exit_code': 0}
    monkeypatch.setattr(api, 'native_plugin_restart_status', before, raising=False)
    app.state.gateway_runner = runner(served_by)
    started = client.post('/api/plugins/beacon-restart-fixture/admin/plugin/restart', json={})
    assert started.status_code == 200 and started.json()['restart_pid'] == 555
    async def forgotten(_request): return {'pid': None, 'running': False, 'exit_code': None}
    monkeypatch.setattr(api, 'native_plugin_restart_status', forgotten, raising=False)
    app.state.gateway_runner = runner(answered_by)
    answer = client.get('/api/plugins/beacon-restart-fixture/admin/plugin/restart/status', params={'pid': asked}).json()
    assert answer == {'pid': asked, 'running': False, 'completed': completed, 'failed': False}
    app.state.gateway_runner = None


@pytest.mark.parametrize('work,body,started', [
    ([{'kind': 'cron', 'job_id': 'job-synthetic', 'restart_safe': False}], {}, False),            # a running job waits
    ([{'kind': 'cron', 'job_id': 'job-synthetic', 'restart_safe': False}], {'force': True}, True),  # the owner's one-tap override
    ([{'kind': 'chat', 'session': 'synthetic-chat'}], {}, True),                                   # chats never block an update
    ([{'kind': 'cron', 'job_id': 'job-synthetic', 'restart_safe': True}], {}, True),                # Hermes says this run survives a restart
    (None, {}, True),                                                                              # no gateway answer: the restart goes ahead
])
def test_a_phone_started_restart_waits_for_a_running_scheduled_job(harness, monkeypatch, work, body, started):
    """Root, 29 Nov (msg_0082d8ac2449): on Windows a gateway restart cuts a cron run after ~30 s (hermes_cli/gateway_windows.py:1844-1852,
    hermes_cli/gateway.py:1912-1926), and Hermes then auto-pauses the job. A phone-started restart waits for it unless the owner forces it."""
    from types import SimpleNamespace
    host, client, _, _, app = harness
    app.include_router(api.build_router(host.identity), prefix='/api/plugins/beacon-restart-fixture')
    asked, spawned = [], []
    def query(home, verb, **kwargs):
        asked.append(verb)
        return None if work is None else {'active_agents': len(work), 'active_work': work, 'pid': 1}
    monkeypatch.setitem(sys.modules, 'gateway.control_socket', SimpleNamespace(query_gateway_control=query))
    monkeypatch.setattr(api, 'native_plugin_restart', lambda profile: spawned.append(profile) or {'restart_started': True, 'restart_action': 'gateway-restart', 'restart_pid': 777}, raising=False)
    async def status(_request): return {'pid': 1, 'running': False, 'exit_code': 0}
    monkeypatch.setattr(api, 'native_plugin_restart_status', status, raising=False)
    answer = client.post('/api/plugins/beacon-restart-fixture/admin/plugin/restart', json=body)
    assert answer.status_code == 200, answer.text
    if started:
        assert answer.json()['restart_started'] is True and spawned
    else:
        assert answer.json() == {'restart_started': False, 'restart_error_code': 'cron_running', 'job_id': 'job-synthetic'}
        assert not spawned, 'nothing restarts while the job runs'
    assert asked == ([] if body.get('force') else ['active-work'])


def test_a_restart_request_takes_only_a_boolean_force(harness):
    host, client, _, _, app = harness
    app.include_router(api.build_router(host.identity), prefix='/api/plugins/beacon-restart-fixture')
    for body in ({'force': 'yes'}, {'force': True, 'other': 1}):
        assert client.post('/api/plugins/beacon-restart-fixture/admin/plugin/restart', json=body).status_code == 400


@pytest.mark.parametrize('hosted', [True, False])
def test_a_gateway_hosted_restart_starts_outside_the_gateway_and_a_dashboard_keeps_hermes_own(harness, monkeypatch, hosted):
    """Root, 29 Nov (msg_3c0cfdbfcd3d): from inside the gateway, Hermes' own spawn makes the restart the gateway's descendant, and the
    Windows force stop (taskkill /T /F, gateway/status.py:408) killed it with the gateway: Hermes stayed down. A separate dashboard is not
    in the gateway's tree, so it keeps Hermes' own restart exactly as before."""
    from types import SimpleNamespace
    host, client, _, _, app = harness
    app.include_router(api.build_router(host.identity), prefix='/api/plugins/beacon-restart-fixture')
    used = []
    monkeypatch.setattr(api, 'native_plugin_restart', lambda profile: used.append('hermes') or {'restart_started': True, 'restart_pid': 11}, raising=False)
    monkeypatch.setattr(api, 'restart_outside_gateway', lambda profile: used.append('outside') or {'restart_started': True, 'restart_pid': 12}, raising=False)
    monkeypatch.setattr(api, 'running_cron_job', lambda home: None, raising=False)
    async def status(_request): return {'pid': 1, 'running': False, 'exit_code': 0}
    monkeypatch.setattr(api, 'native_plugin_restart_status', status, raising=False)
    app.state.gateway_runner = SimpleNamespace(session_runtime_descriptor={'state': 'ready', 'instance_id': 'instance-a'}) if hosted else None
    try:
        assert client.post('/api/plugins/beacon-restart-fixture/admin/plugin/restart', json={}).status_code == 200
    finally:
        app.state.gateway_runner = None
    assert used == (['outside'] if hosted else ['hermes'])


@pytest.mark.parametrize('windows', [True, False])
def test_the_outside_restart_is_a_fixed_command_detached_from_the_gateway(monkeypatch, tmp_path, windows):
    import subprocess
    monkeypatch.setenv('HERMES_HOME', str(tmp_path))
    monkeypatch.setenv('_HERMES_GATEWAY', '1')
    calls = []
    class Launcher:
        pid = 4100
        def communicate(self, timeout=None): return b'4242\n', None
    def popen(argv, **kwargs):
        calls.append((argv, kwargs))
        if windows and len(calls) == 1:
            raise OSError('breakaway refused')  # a job that forbids breakaway: the second try drops only that flag
        return Launcher()
    result = api.restart_outside_gateway('ignored-profile', popen=popen, windows=windows)
    assert result == {'restart_started': True, 'restart_action': 'gateway-restart', 'restart_pid': 4242}
    argv, kwargs = calls[-1]
    assert argv[:3] == [sys.executable, '-c', api.LAUNCHER]
    restart, log_path, flags = json.loads(argv[3])
    assert restart == [sys.executable, '-m', 'hermes_cli.main', 'gateway', 'restart', '--interrupt']
    assert Path(log_path) == tmp_path / 'logs' / 'gateway-restart.log' and Path(log_path).is_file()
    assert flags & 0x8 and flags & 0x200 and flags & 0x01000000
    assert '_HERMES_GATEWAY' not in kwargs['env'] and 'ignored-profile' not in json.dumps(argv)
    if windows:
        assert [c[1]['creationflags'] for c in calls] == [0x8 | 0x200 | 0x01000000, 0x8 | 0x200]
    else:
        assert kwargs['start_new_session'] is True and 'creationflags' not in kwargs and len(calls) == 1


def test_the_launcher_starts_the_command_and_exits_at_once(tmp_path):
    """The real launcher program: it prints the started pid and ends while the started command runs on alone."""
    import subprocess, time
    log_file = tmp_path / 'restart.log'
    child = [sys.executable, '-c', 'import time; time.sleep(10); print("restart ran")']
    done = subprocess.run([sys.executable, '-c', api.LAUNCHER, json.dumps([child, str(log_file), api.detach_flags()])],
                          capture_output=True, timeout=30)
    assert done.returncode == 0
    pid = int(done.stdout.split()[0])
    import psutil
    assert psutil.pid_exists(pid), 'the launcher returned while the command it started still runs'
    deadline = time.monotonic() + 30
    while psutil.pid_exists(pid) and time.monotonic() < deadline:
        time.sleep(0.2)
    assert 'restart ran' in log_file.read_text()


def test_a_gateway_hosted_restart_is_failed_when_the_old_gateway_still_answers_past_its_window(tmp_path):
    record = api.plugin_restart_path(tmp_path)
    record.parent.mkdir(parents=True)
    record.write_text(json.dumps({'pid': 9, 'instance': 'old', 'requested': 1000.0}))
    assert api.gateway_restart_outcome(tmp_path, 9, 'old', now=1000.0 + 60) is None
    assert api.gateway_restart_outcome(tmp_path, 9, 'old', now=1000.0 + api.GATEWAY_RESTART_WINDOW + 1) == 'failed'
    assert api.gateway_restart_outcome(tmp_path, 9, 'new', now=1000.0 + 5) == 'completed'
    assert api.gateway_restart_outcome(tmp_path, 8, 'new', now=1000.0 + 5) is None


def hosted_restart_fixture(harness, monkeypatch, spawn):
    from types import SimpleNamespace
    host, client, _, _, app = harness
    app.include_router(api.build_router(host.identity), prefix='/api/plugins/beacon-restart-fixture')
    monkeypatch.setattr(api, 'restart_outside_gateway', spawn, raising=False)
    monkeypatch.setattr(api, 'running_cron_job', lambda home: None, raising=False)
    async def forgotten(_request): return {'pid': None, 'running': False, 'exit_code': None}
    monkeypatch.setattr(api, 'native_plugin_restart_status', forgotten, raising=False)
    serve = lambda instance: setattr(app.state, 'gateway_runner', SimpleNamespace(session_runtime_descriptor={'state': 'ready', 'instance_id': instance}))
    record = api.plugin_restart_path(sys.modules['beacon_mobile'].home())
    return client, serve, record


def test_a_second_restart_ask_waits_on_the_one_in_flight(harness, monkeypatch):
    """Hermes' own spawn reuses an in-flight restart because concurrent ones race on the kill-and-start path (hermes_cli/web_server.py:703-735);
    the restart Beacon starts outside the gateway must too. Live, two asks 250 ms apart started two restart CLIs (agent.log 20:10:43)."""
    pids = iter([555, 556, 557])
    spawned = []
    client, serve, record = hosted_restart_fixture(harness, monkeypatch, lambda profile: spawned.append(1) or {'restart_started': True, 'restart_pid': next(pids)})
    serve('instance-a')
    try:
        assert client.post('/api/plugins/beacon-restart-fixture/admin/plugin/restart', json={}).json()['restart_pid'] == 555
        again = client.post('/api/plugins/beacon-restart-fixture/admin/plugin/restart', json={'force': True}).json()
        assert again == {'restart_started': False, 'restart_error_code': 'stale', 'restart_pid': 555} and len(spawned) == 1
        old = json.loads(record.read_text())
        record.write_text(json.dumps({**old, 'requested': old['requested'] - api.GATEWAY_RESTART_WINDOW - 1}))
        assert client.post('/api/plugins/beacon-restart-fixture/admin/plugin/restart', json={}).json()['restart_pid'] == 556, 'past its window it is history'
        serve('instance-b')
        assert client.post('/api/plugins/beacon-restart-fixture/admin/plugin/restart', json={}).json()['restart_pid'] == 557, 'a new gateway is a new restart'
    finally:
        harness[4].state.gateway_runner = None


def test_the_status_route_says_failed_when_the_same_gateway_outlives_the_window(harness, monkeypatch):
    client, serve, record = hosted_restart_fixture(harness, monkeypatch, lambda profile: {'restart_started': True, 'restart_pid': 555})
    serve('instance-a')
    try:
        assert client.post('/api/plugins/beacon-restart-fixture/admin/plugin/restart', json={}).status_code == 200
        status = lambda: client.get('/api/plugins/beacon-restart-fixture/admin/plugin/restart/status', params={'pid': 555}).json()
        assert status() == {'pid': 555, 'running': False, 'completed': False, 'failed': False}
        old = json.loads(record.read_text())
        record.write_text(json.dumps({**old, 'requested': old['requested'] - api.GATEWAY_RESTART_WINDOW - 1}))
        assert status() == {'pid': 555, 'running': False, 'completed': False, 'failed': True}
    finally:
        harness[4].state.gateway_runner = None


def test_a_launcher_that_fails_is_a_refused_restart_not_a_crash(harness, monkeypatch):
    import subprocess
    def broken(profile): raise subprocess.TimeoutExpired('launcher', 30)
    client, serve, record = hosted_restart_fixture(harness, monkeypatch, broken)
    serve('instance-a')
    try:
        answer = client.post('/api/plugins/beacon-restart-fixture/admin/plugin/restart', json={})
        assert answer.status_code == 503 and not record.exists()
    finally:
        harness[4].state.gateway_runner = None
