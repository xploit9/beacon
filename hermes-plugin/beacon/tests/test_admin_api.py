import importlib.util
import json
from pathlib import Path
import sys
import time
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
    monkeypatch.setattr(api, 'native_plugin_restart', lambda profile, when_free=False: calls.append(profile) or {'restart_started': True, 'restart_pid': 123}, raising=False)
    response = client.post('/api/plugins/beacon-restart-fixture/admin/plugin/restart', json={})
    assert response.status_code == 200
    assert response.json() == {'restart_started': True, 'restart_pid': 123}
    assert calls == ['default']


def test_plugin_restart_does_not_credit_a_recent_completed_restart(harness, monkeypatch):
    host, client, _, _, app = harness
    app.include_router(api.build_router(host.identity), prefix='/api/plugins/beacon-restart-fixture')
    async def status(_request): return {'pid': 123, 'running': False, 'exit_code': 0}
    monkeypatch.setattr(api, 'native_plugin_restart_status', status, raising=False)
    monkeypatch.setattr(api, 'native_plugin_restart', lambda profile, when_free=False: {'restart_started': True, 'restart_pid': 123}, raising=False)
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
    response = _restart(harness, monkeypatch, lambda profile, when_free=False: {'restart_started': False, 'restart_error': LIVE_SESSIONS_REFUSAL})
    assert response.status_code == 200
    assert response.json() == {'restart_started': False, 'restart_error': LIVE_SESSIONS_REFUSAL, 'restart_error_code': 'live_sessions'}


@pytest.mark.parametrize('result', [{'restart_started': False, 'restart_error': 'spawn failed'},
                                    {'restart_started': False, 'restart_error': ''},
                                    {'restart_started': False}])
def test_any_other_refused_restart_is_a_failed_restart(harness, monkeypatch, result):
    response = _restart(harness, monkeypatch, lambda profile, when_free=False: dict(result))
    assert response.status_code == 200
    assert response.json() == {**result, 'restart_error_code': 'failed'}


def test_a_restart_that_is_only_an_earlier_one_is_stale_not_started(harness, monkeypatch):
    response = _restart(harness, monkeypatch, lambda profile, when_free=False: {'restart_started': True, 'restart_pid': 123, 'restart_action': 'gateway-restart'},
                        before={'pid': 123, 'running': False, 'exit_code': 0})
    assert response.status_code == 200
    assert response.json() == {'restart_started': False, 'restart_pid': 123, 'restart_action': 'gateway-restart', 'restart_error_code': 'stale'}


def test_a_started_restart_carries_no_error_code(harness, monkeypatch):
    response = _restart(harness, monkeypatch, lambda profile, when_free=False: {'restart_started': True, 'restart_pid': 124, 'restart_action': 'gateway-restart'},
                        before={'pid': 123, 'running': False, 'exit_code': 0})
    assert response.json() == {'restart_started': True, 'restart_pid': 124, 'restart_action': 'gateway-restart'}


def test_a_restart_hermes_cannot_start_still_answers_503_without_a_code(harness, monkeypatch):
    def broken(profile, when_free=False): raise RuntimeError('private detail')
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
    monkeypatch.setattr(api, 'native_plugin_restart', lambda profile, when_free=False: pytest.fail('No restart before admission'), raising=False)
    call_id = reserve(client)
    assert client.post('/api/plugins/beacon-restart-fixture/admin/plugin/restart', json={}).status_code == 409
    with host.mobile.connect() as conn:
        conn.execute('UPDATE calls SET closed=1 WHERE id=?', (call_id,))
    client.headers['x-fixture-owner'] = 'foreign'
    assert client.post('/api/plugins/beacon-restart-fixture/admin/plugin/restart', json={}).status_code == 403
    client.headers.pop('x-fixture-owner')
    assert client.post('/api/plugins/beacon-restart-fixture/admin/plugin/restart', json={}).status_code == 401


def test_dashboard_restart_verifies_the_serving_profile_not_the_first_authorized_profile(harness, monkeypatch):
    host, client, cfg, _, app = harness
    cfg['profiles'] = ['default', 'work']
    app.include_router(api.build_router(host.identity), prefix='/api/plugins/beacon-restart-fixture')
    monkeypatch.setattr(api, 'update_in_progress', lambda: False)
    probes = []

    class Restarter:
        def begin(self, home, port, profile):
            probes.append(profile)
            return {'restart_started': True}, None

    monkeypatch.setattr(api, 'dashboard_restarter', Restarter)
    response = client.post('/api/plugins/beacon-restart-fixture/admin/dashboard/restart', json={})
    assert response.status_code == 200
    assert probes == [None]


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


@pytest.mark.parametrize('gateway_is_new', [True, False])  # False: no gateway version known, so neither done nor failed
def test_a_dashboard_that_knows_no_restart_says_done_once_the_gateway_runs_the_installed_plugin(harness, monkeypatch, gateway_is_new):
    host, client, _, _, app = harness
    app.include_router(api.build_router(host.identity), prefix='/api/plugins/beacon-restart-fixture')
    async def forgotten(_request): return {'pid': None, 'running': False, 'exit_code': None}
    monkeypatch.setattr(api, 'native_plugin_restart_status', forgotten)
    mobile = sys.modules['beacon_mobile']
    installed = mobile.read_plugin_version(Path(api.__file__).resolve().parent / 'plugin.yaml')
    monkeypatch.setattr(mobile, 'gateway_plugin_version', lambda: installed if gateway_is_new else '')
    answer = client.get('/api/plugins/beacon-restart-fixture/admin/plugin/restart/status', params={'pid': 555}).json()
    assert answer == {'pid': 555, 'running': False, 'completed': gateway_is_new, 'failed': False}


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
    assert result == {'model': 'fixture-model', 'provider': 'fixture', 'reasoning_options': ['low', 'high'],
                      'reasoning_known': True, 'reasoning_efforts_declared': True, 'can_disable_reasoning': None}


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
    started = lambda profile, when_free=False: {'restart_started': True, 'restart_action': 'gateway-restart', 'restart_pid': 555}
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
    # 509: a noted restart nothing has proven yet is still under way.
    assert answer == {'pid': asked, 'running': asked == 555 and not completed, 'completed': completed, 'failed': False}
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
    monkeypatch.setattr(api, 'native_plugin_restart', lambda profile, when_free=False: spawned.append(profile) or {'restart_started': True, 'restart_action': 'gateway-restart', 'restart_pid': 777}, raising=False)
    async def status(_request): return {'pid': 1, 'running': False, 'exit_code': 0}
    monkeypatch.setattr(api, 'native_plugin_restart_status', status, raising=False)
    answer = client.post('/api/plugins/beacon-restart-fixture/admin/plugin/restart', json=body)
    assert answer.status_code == 200, answer.text
    if started:
        assert answer.json()['restart_started'] is True and spawned
    else:
        assert answer.json() == {'restart_started': False, 'restart_error_code': 'cron_running', 'job_id': 'job-synthetic'}
        assert not spawned, 'nothing restarts while the job runs'
    assert [verb for verb in asked if verb != 'identify'] == ([] if body.get('force') else ['active-work'])


def test_a_restart_request_takes_only_a_boolean_force(harness):
    host, client, _, _, app = harness
    app.include_router(api.build_router(host.identity), prefix='/api/plugins/beacon-restart-fixture')
    for body in ({'force': 'yes'}, {'force': True, 'other': 1}):
        assert client.post('/api/plugins/beacon-restart-fixture/admin/plugin/restart', json=body).status_code == 400


@pytest.mark.parametrize('supervised', [False, True])
def test_a_when_free_restart_asks_the_running_gateway_once_and_starts_nothing(harness, monkeypatch, supervised):
    """Idea 303: Hermes waits for its own idle moment (gateway/restart_when_idle.py), asked the way /restart asks it. No `gateway restart`
    command is started, forced or not. Beacon asks at an idle moment without a call; "Update now" ends what Hermes still holds, then forces."""
    from types import SimpleNamespace
    host, client, _, _, app = harness
    app.include_router(api.build_router(host.identity), prefix='/api/plugins/beacon-restart-fixture')
    url = '/api/plugins/beacon-restart-fixture/admin/plugin/restart'
    asked, forced = [], []
    loop = SimpleNamespace(call_soon_threadsafe=lambda call: call())
    app.state.gateway_runner = SimpleNamespace(_gateway_loop=loop, _restart_requested=False,
                                               request_restart=lambda **kwargs: asked.append(kwargs))
    monkeypatch.setattr(api.importlib.util, 'find_spec', lambda name: object())
    monkeypatch.setitem(sys.modules, 'gateway.restart', SimpleNamespace(
        is_gateway_supervisor_process=lambda: supervised, is_container_restart_context=lambda: False))
    monkeypatch.setattr(api, 'gateway_instance', lambda request: 'gateway-1')
    monkeypatch.setattr(api, 'restart_outside_gateway', lambda profile: forced.append(profile) or
                        {'restart_started': True, 'restart_action': 'gateway-restart', 'restart_pid': 77})

    async def status(_request): return {'pid': None, 'running': False, 'exit_code': None}
    monkeypatch.setattr(api, 'native_plugin_restart_status', status)
    cancelled = []
    monkeypatch.setitem(sys.modules, 'gateway.restart_when_idle', SimpleNamespace(cancel_update_pause=cancelled.append))
    monkeypatch.setattr(api, 'gateway_idle', lambda mobile, owner: True)
    monkeypatch.setattr(api, 'IDLE_SECONDS', 0)

    with client:
        assert client.post(url, json={'when_free': True}).json() == {'restart_waiting': True}
        for _ in range(250):
            if asked: break
            client.portal.call(asyncio.sleep, 0.02)
        assert asked == [{'detached': not supervised, 'via_service': supervised}]
        assert forced == [] and cancelled == []
        assert client.post(url, json={'force': True}).json()['restart_pid'] == 77
    assert forced == ['default'] and len(asked) == 1 and cancelled == [app.state.gateway_runner]
    monkeypatch.setattr(api, 'update_in_progress', lambda: True)  # Hermes updates itself: no start, and its own wait is left alone
    assert client.post(url, json={'force': True}).json() == {'restart_started': False, 'restart_error_code': 'updating'}
    assert len(cancelled) == 1 and forced == ['default']


@pytest.mark.parametrize('runner, module', [(None, True), ('gateway', False)])
def test_a_hermes_that_cannot_wait_is_not_asked(harness, monkeypatch, runner, module):
    """A dashboard alone has no gateway to ask; an older Hermes has request_restart but no restart-when-idle, and would drain at once."""
    from types import SimpleNamespace
    host, client, _, _, app = harness
    app.include_router(api.build_router(host.identity), prefix='/api/plugins/beacon-restart-fixture')
    asked = []
    app.state.gateway_runner = runner and SimpleNamespace(_gateway_loop=object(), request_restart=lambda **kwargs: asked.append(kwargs))
    monkeypatch.setattr(api.importlib.util, 'find_spec', lambda name: object() if module else None)
    monkeypatch.setitem(sys.modules, 'hermes_cli.web_server', SimpleNamespace(_spawn_gateway_restart=lambda profile=None: None))
    answer = client.post('/api/plugins/beacon-restart-fixture/admin/plugin/restart', json={'when_free': True}).json()
    assert answer == {'restart_started': False, 'restart_error_code': 'unsupported'} and asked == []


def test_a_dashboard_of_its_own_waits_once_and_update_now_ends_the_wait(harness, monkeypatch):
    """303 on the owner's setup: two asks keep one waiting task; "Update now" cancels it and forces one restart, with no second one."""
    from types import SimpleNamespace
    host, client, _, _, app = harness
    app.include_router(api.build_router(host.identity), prefix='/api/plugins/beacon-restart-fixture')
    url = '/api/plugins/beacon-restart-fixture/admin/plugin/restart'
    forced = []
    def spawn(profile=None, *, interrupt=False): pytest.fail('nothing is idle within the first seconds')
    monkeypatch.setitem(sys.modules, 'hermes_cli.web_server', SimpleNamespace(_spawn_gateway_restart=spawn))
    monkeypatch.setattr(api, 'native_plugin_restart', lambda profile: forced.append(profile) or
                        {'restart_started': True, 'restart_action': 'gateway-restart', 'restart_pid': 77})
    async def status(_request): return {'pid': None, 'running': False, 'exit_code': None}
    monkeypatch.setattr(api, 'native_plugin_restart_status', status)
    monkeypatch.setattr(api, 'running_cron_job', lambda home: None)
    with client:  # one event loop for every request, as the dashboard has
        assert client.post(url, json={'when_free': True}).json() == {'restart_waiting': True}
        first = api._waiting
        assert client.post(url, json={'when_free': True}).json() == {'restart_waiting': True}
        assert api._waiting is first and api.waiting() and forced == []
        assert client.post(url, json={'force': True}).json()['restart_pid'] == 77
        client.portal.call(asyncio.sleep, 0)
        assert first.cancelled() and not api.waiting() and forced == ['default']


async def not_held(): return None


@pytest.mark.parametrize('readings, exits, spawned', [
    ([False, True], [0], 1),                 # busy, then idle: one restart
    ([RuntimeError, True], [0], 1),          # a failed reading is not idle
    ([True, True], [1, 0], 2),               # Hermes refused for live work: go on waiting
    ([True, True], [2], 1),                  # any other refusal ends the wait
])
def test_the_waiting_task_restarts_at_the_first_idle_reading_without_interrupting(monkeypatch, readings, exits, spawned):
    from types import SimpleNamespace
    calls, at, now = [], [], [0]
    async def sleep(seconds): now[0] += seconds  # the injected clock: nothing sleeps
    def spawn(profile, *, interrupt):
        calls.append((profile, interrupt))
        at.append(now[0])
        code = exits[len(calls) - 1]
        return SimpleNamespace(poll=lambda: code), False
    def idle():
        value = readings.pop(0)
        if value is RuntimeError: raise RuntimeError('no answer')
        return value
    reason = 'hermes gateway restart --yes   # interrupts 2 live session(s)' if exits[0] == 1 else 'no such profile'
    monkeypatch.setitem(sys.modules, 'hermes_cli.web_server_gateway', SimpleNamespace(gateway_restart_failure=lambda profile: {'reason': reason}))
    asyncio.run(api.restart_when_idle(spawn, 'default', idle, not_held, sleep))
    assert calls == [('default', False)] * spawned
    assert all(second - first >= 30 for first, second in zip(at, at[1:]))


@pytest.mark.parametrize('child, running, state, held', [
    (500, True, 'ready', 'old'),    # the restart child is the gateway itself
    (400, True, 'ready', 'old'),    # its venv launcher
    (500, False, 'ready', None),    # the child ended
    (999, True, 'ready', None),     # another process: a restart really under way stays Hermes' own
    (500, True, 'draining', None),  # it answers, not as ready
])
def test_only_a_restart_child_that_became_the_gateway_is_started_past(monkeypatch, tmp_path, child, running, state, held):
    from types import SimpleNamespace
    monkeypatch.setitem(sys.modules, 'gateway.control_socket', SimpleNamespace(query_gateway_control=lambda home, verb: {'pid': 500, 'state': state, 'instance_id': 'old'}))
    monkeypatch.setitem(sys.modules, 'psutil', SimpleNamespace(Process=lambda pid: SimpleNamespace(ppid=lambda: 400)))
    async def status(_request): return {'pid': child, 'running': running}
    monkeypatch.setattr(api, 'native_plugin_restart_status', status)
    assert asyncio.run(api.gateway_from_restart(None, tmp_path)) == held


@pytest.mark.parametrize('after, alive, holders, starts', [
    (['new'], False, ['old'], 1),                   # the new gateway answers 30 s later
    (['old', 'new'], False, ['old', 'old'], 2),     # the old one still answers and the start is gone: refused, asked again
    ([None], True, ['old', 'new'], 1),              # no answer is not done; the new gateway is found later
    (['old'], True, ['old', 'old', 'new'], 1),      # a slow load: the start lives, so none is started beside it
])
def test_the_waiting_task_starts_past_hermes_guard_without_the_flag(monkeypatch, tmp_path, after, alive, holders, starts):
    from types import SimpleNamespace
    started, now = [], [0]
    async def sleep(seconds): now[0] += seconds
    async def held(): return holders.pop(0)
    monkeypatch.setitem(sys.modules, 'psutil', SimpleNamespace(pid_exists=lambda pid: alive))
    monkeypatch.setitem(sys.modules, 'beacon_mobile', SimpleNamespace(home=lambda: tmp_path))
    monkeypatch.setattr(api, 'restart_outside_gateway', lambda profile, interrupt: started.append((interrupt, now[0])) or {'restart_pid': 77})
    def answering(home):
        assert api.restart_in_flight(home, 'old') == 77  # an Update now in these 30 s joins this start
        return {'instance_id': after.pop(0)}
    monkeypatch.setattr(api, 'answering_gateway', answering)
    asyncio.run(api.restart_when_idle(lambda *a, **k: pytest.fail('not Hermes call'), 'default', lambda: True, held, sleep))
    assert [flag for flag, _ in started] == [False] * starts and holders == []
    assert all(b - a >= 30 for (_, a), (_, b) in zip(started, started[1:]))


def test_a_second_update_now_in_the_start_window_starts_nothing(harness, monkeypatch):
    host, client, _, _, app = harness
    app.include_router(api.build_router(host.identity), prefix='/api/plugins/beacon-restart-fixture')
    started = []
    monkeypatch.setattr(api, 'restart_outside_gateway', lambda profile: started.append(profile) or
                        {'restart_started': True, 'restart_action': 'gateway-restart', 'restart_pid': 77})
    async def status(_request): return {'pid': 500, 'running': True, 'exit_code': None}
    async def gateway(_request, home): return 'old'
    monkeypatch.setattr(api, 'native_plugin_restart_status', status)
    monkeypatch.setattr(api, 'gateway_from_restart', gateway)
    monkeypatch.setattr(api, 'running_cron_job', lambda home: None)
    taps = [client.post('/api/plugins/beacon-restart-fixture/admin/plugin/restart', json={'force': True}).json() for _ in range(2)]
    assert len(started) == 1
    assert taps[1] == {'restart_started': False, 'restart_error_code': 'stale', 'restart_pid': 77}


@pytest.mark.parametrize('held', [True, False])
def test_update_now_starts_past_the_guard_only_for_a_child_that_became_the_gateway(harness, monkeypatch, held):
    host, client, _, _, app = harness
    app.include_router(api.build_router(host.identity), prefix='/api/plugins/beacon-restart-fixture')
    used = []
    def answer(way): return lambda profile: used.append(way) or {'restart_started': True, 'restart_action': 'gateway-restart', 'restart_pid': 77}
    monkeypatch.setattr(api, 'restart_outside_gateway', answer('outside'))
    monkeypatch.setattr(api, 'native_plugin_restart', answer('hermes'))
    async def status(_request): return {'pid': None, 'running': False, 'exit_code': None}
    async def gateway(_request, home): return 'old' if held else None
    monkeypatch.setattr(api, 'native_plugin_restart_status', status)
    monkeypatch.setattr(api, 'gateway_from_restart', gateway)
    monkeypatch.setattr(api, 'running_cron_job', lambda home: None)
    assert client.post('/api/plugins/beacon-restart-fixture/admin/plugin/restart', json={'force': True}).json()['restart_pid'] == 77
    assert used == ['outside' if held else 'hermes']


def test_inside_the_gateway_nothing_is_asked_until_the_first_idle_reading(monkeypatch):
    asked, readings = [], [False, RuntimeError, True]  # busy (a call counts), no answer, idle
    async def sleep(seconds): pass
    def idle():
        value = readings.pop(0)
        if value is RuntimeError: raise RuntimeError('no answer')
        return value
    monkeypatch.setattr(api, 'restart_when_free', lambda runner, loop: asked.append(len(readings)))
    asyncio.run(api.ask_when_idle('runner', 'loop', idle, sleep))
    assert asked == [0]


def test_a_restart_from_elsewhere_ends_the_wait_without_a_second_one():
    async def sleep(seconds): pass
    def never(*args, **kwargs): pytest.fail('the gateway already runs the installed plugin')
    asyncio.run(api.restart_when_idle(never, 'default', never, not_held, sleep, current=lambda: True))


def test_a_hermes_that_cannot_say_why_ends_the_wait_with_a_log_line(monkeypatch, caplog):
    from types import SimpleNamespace
    async def sleep(seconds): pass
    monkeypatch.setitem(sys.modules, 'hermes_cli.web_server_gateway', None)
    asyncio.run(api.restart_when_idle(lambda profile, *, interrupt: (SimpleNamespace(poll=lambda: 1), False), 'default', lambda: True, not_held, sleep))
    assert 'gave up waiting' in caplog.text


def test_a_start_hermes_refuses_to_make_ends_the_wait_with_a_log_line(caplog):
    async def sleep(seconds): pass
    def spawn(profile, *, interrupt): raise RuntimeError('passwordless sudo is unavailable')
    asyncio.run(api.restart_when_idle(spawn, 'default', lambda: True, not_held, sleep))
    assert 'gave up waiting' in caplog.text


def test_the_wait_goes_on_past_a_start_under_way_and_one_hermes_hands_back(caplog):
    from types import SimpleNamespace
    at, now = [], [0]
    async def sleep(seconds): now[0] += seconds
    def spawn(profile, *, interrupt):
        at.append(now[0])
        if len(at) == 1: raise RuntimeError('gateway restart already in progress for another profile')
        return SimpleNamespace(poll=lambda: 0), len(at) == 2  # then the same start handed back, then its own
    asyncio.run(api.restart_when_idle(spawn, 'default', lambda: True, not_held, sleep))
    assert len(at) == 3 and at[1] - at[0] >= 30 and 'gave up' not in caplog.text


def test_a_refused_start_beside_one_still_running_is_followed(harness, monkeypatch):
    host, client, _, _, app = harness
    app.include_router(api.build_router(host.identity), prefix='/api/plugins/beacon-restart-fixture')
    async def status(_request): return {'pid': 61, 'running': True, 'exit_code': None}
    async def not_the_child(_request, home): return None
    monkeypatch.setattr(api, 'restart_target', lambda home: '')
    monkeypatch.setattr(api, 'gateway_from_restart', not_the_child)
    monkeypatch.setattr(api, 'native_plugin_restart_status', status)
    monkeypatch.setattr(api, 'native_plugin_restart', lambda profile: {'restart_started': False, 'restart_error': 'already in progress'})
    monkeypatch.setattr(api, 'running_cron_job', lambda home: None)
    answer = client.post('/api/plugins/beacon-restart-fixture/admin/plugin/restart', json={'force': True}).json()
    assert (answer['restart_error_code'], answer['restart_pid']) == ('stale', 61)


@pytest.mark.parametrize('work, calls, updating, idle', [
    ({'active_work': [], 'active_agents': 0}, 0, False, True),
    ({'active_work': [{'kind': 'process'}], 'active_agents': 0}, 0, False, False),
    ({'active_work': [], 'active_agents': 1}, 0, False, False),
    ({'active_work': [], 'active_agents': 0}, 1, False, False),
    ({'active_work': [], 'active_agents': 0}, 0, True, False),
    (None, 0, False, False),
])
def test_only_a_clear_answer_with_no_call_or_update_is_idle(monkeypatch, tmp_path, work, calls, updating, idle):
    import contextlib
    from types import SimpleNamespace
    monkeypatch.setitem(sys.modules, 'gateway.control_socket', SimpleNamespace(query_gateway_control=lambda home, verb: work))
    monkeypatch.setattr(api, 'update_in_progress', lambda: updating)
    mobile = SimpleNamespace(LOCK=contextlib.nullcontext(), connect=contextlib.nullcontext, home=lambda: tmp_path,
                             active_calls=lambda conn, owner: calls)
    assert api.gateway_idle(mobile, 'owner') is idle


def test_a_when_free_restart_is_a_boolean_and_never_a_forced_one(harness):
    host, client, _, _, app = harness
    app.include_router(api.build_router(host.identity), prefix='/api/plugins/beacon-restart-fixture')
    for body in ({'when_free': 'yes'}, {'when_free': 1}, {'when_free': True, 'other': 1},
                 {'when_free': True, 'force': True}):
        assert client.post('/api/plugins/beacon-restart-fixture/admin/plugin/restart', json=body).status_code == 400, body


@pytest.mark.parametrize('hosted', [True, False])
def test_a_gateway_hosted_restart_starts_outside_the_gateway_and_a_dashboard_keeps_hermes_own(harness, monkeypatch, hosted):
    """Root, 29 Nov (msg_3c0cfdbfcd3d): from inside the gateway, Hermes' own spawn makes the restart the gateway's descendant, and the
    Windows force stop (taskkill /T /F, gateway/status.py:408) killed it with the gateway: Hermes stayed down. A separate dashboard is not
    in the gateway's tree, so it keeps Hermes' own restart exactly as before."""
    from types import SimpleNamespace
    host, client, _, _, app = harness
    app.include_router(api.build_router(host.identity), prefix='/api/plugins/beacon-restart-fixture')
    used = []
    monkeypatch.setattr(api, 'native_plugin_restart', lambda profile, when_free=False: used.append('hermes') or {'restart_started': True, 'restart_pid': 11}, raising=False)
    monkeypatch.setattr(api, 'restart_outside_gateway', lambda profile, when_free=False: used.append('outside') or {'restart_started': True, 'restart_pid': 12}, raising=False)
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
    (tmp_path / 'active_profile').write_text('coder', encoding='utf-8')  # "hermes profile use coder"
    result = api.restart_outside_gateway('ignored-profile', popen=popen, windows=windows)
    assert result == {'restart_started': True, 'restart_action': 'gateway-restart', 'restart_pid': 4242}
    argv, kwargs = calls[-1]
    assert argv[:3] == [sys.executable, '-c', api.LAUNCHER]
    restart, log_path, flags = json.loads(argv[3])
    assert restart == [sys.executable, '-m', 'hermes_cli.main', '-p', 'default', 'gateway', 'restart', '--interrupt']
    assert Path(log_path) == tmp_path / 'logs' / 'gateway-restart.log' and Path(log_path).is_file()
    assert flags & 0x8 and flags & 0x200 and flags & 0x01000000
    assert '_HERMES_GATEWAY' not in kwargs['env'] and 'ignored-profile' not in json.dumps(argv)
    if windows:
        assert [c[1]['creationflags'] for c in calls] == [0x8 | 0x200 | 0x01000000, 0x8 | 0x200]
    else:
        assert kwargs['start_new_session'] is True and 'creationflags' not in kwargs and len(calls) == 1


def test_the_restart_of_a_named_profiles_process_names_that_profile(monkeypatch, tmp_path):
    home = tmp_path / 'profiles' / 'coder'
    home.mkdir(parents=True)
    (home / 'config.yaml').write_text('{}', encoding='utf-8')  # what Hermes counts as a profile
    monkeypatch.setenv('HERMES_HOME', str(home))
    command, env = api.restart_command(interrupt=False)
    assert command == ['-m', 'hermes_cli.main', '-p', 'coder', 'gateway', 'restart'] and env['HERMES_HOME'] == str(home)


def test_a_noted_restart_is_done_when_another_gateway_answers_and_the_next_ask_starts_again(harness, monkeypatch):
    """509: without a service Hermes' restart child is the new gateway and never ends, so only a new instance id says it is back."""
    from types import SimpleNamespace
    host, client, _, _, app = harness
    app.include_router(api.build_router(host.identity), prefix='/api/plugins/beacon-restart-fixture')
    base = '/api/plugins/beacon-restart-fixture/admin/plugin/restart'
    gateway, started, born = {'instance_id': 'A', 'state': 'ready', 'pid': 500}, [], [0]
    action = {'pid': None, 'running': False, 'exit_code': None}
    def restart(profile):
        started.append(profile)
        return {'restart_started': True, 'restart_action': 'gateway-restart', 'restart_pid': 70 + len(started)}
    async def status(_request): return dict(action)
    async def not_the_child(_request, home): return None
    monkeypatch.setattr(api, 'gateway_identity', lambda home: dict(gateway))
    monkeypatch.setattr(api, 'native_plugin_restart', restart)
    monkeypatch.setattr(api, 'native_plugin_restart_status', status)
    monkeypatch.setattr(api, 'gateway_from_restart', not_the_child)
    monkeypatch.setattr(api, 'running_cron_job', lambda home: None)
    monkeypatch.setitem(sys.modules, 'psutil', SimpleNamespace(Process=lambda pid: SimpleNamespace(create_time=lambda: born[0])))
    post = lambda: client.post(base, json={}).json()
    poll = lambda pid: client.get(f'{base}/status?pid={pid}').json()
    waiting = lambda pid: {'pid': pid, 'running': True, 'completed': False, 'failed': False}
    done = lambda pid: {'pid': pid, 'running': False, 'completed': True, 'failed': False}

    assert post()['restart_pid'] == 71 and started == ['default']
    action.update(pid=71, running=True)  # the child stays: it is the gateway
    assert poll(71) == waiting(71)
    assert post() == {'restart_started': False, 'restart_error_code': 'stale', 'restart_pid': 71}
    gateway['instance_id'] = 'B'
    assert poll(71) == done(71)
    action.update(pid=None, running=False)  # a dashboard started since knows only the file
    assert poll(71) == done(71)
    assert post()['restart_pid'] == 72 and len(started) == 2

    gateway.clear()  # stopped: nothing answers when it is asked
    plugin = api.plugin_restart_path(sys.modules['beacon_mobile'].home())
    plugin.unlink()
    assert post()['restart_pid'] == 73 and post()['restart_pid'] == 73 and len(started) == 3  # a second ask joins it
    assert poll(73) == waiting(73)
    gateway.update(instance_id='C', state='ready', pid=500)
    assert poll(73) == waiting(73)  # a process from before the ask was only too busy to say
    born[0] = time.time()
    assert poll(73) == done(73)

    assert post()['restart_pid'] == 74
    monkeypatch.setattr(api, 'GATEWAY_RESTART_WINDOW', -1)  # past the window with the same gateway still answering
    assert poll(74) == {'pid': 74, 'running': False, 'completed': False, 'failed': True}
    assert not plugin.exists()


def test_a_restart_of_another_profiles_gateway_stays_hermes_own_to_report(harness, monkeypatch):
    host, client, _, _, app = harness
    app.include_router(api.build_router(host.identity), prefix='/api/plugins/beacon-restart-fixture')
    base = '/api/plugins/beacon-restart-fixture/admin/plugin/restart'
    async def status(_request): return {'pid': 81, 'running': False, 'exit_code': 0}
    async def before(_request): return {'pid': None, 'running': False, 'exit_code': None}
    monkeypatch.setattr(api, 'restart_target', lambda home: 'other')  # the process's own gateway is not the one asked about
    monkeypatch.setattr(api, 'native_plugin_restart', lambda profile: {'restart_started': True, 'restart_pid': 81})
    monkeypatch.setattr(api, 'native_plugin_restart_status', before)
    monkeypatch.setattr(api, 'running_cron_job', lambda home: None)
    assert client.post(base, json={}).json()['restart_pid'] == 81
    monkeypatch.setattr(api, 'native_plugin_restart_status', status)
    assert client.get(f'{base}/status?pid=81').json() == {'pid': 81, 'running': False, 'completed': True, 'failed': False}


def test_the_version_route_says_whose_gateway_a_restart_restarts(monkeypatch, tmp_path):
    monkeypatch.setenv('HERMES_HOME', str(tmp_path))
    answer = {'state': 'ready', 'instance_id': 'A'}
    monkeypatch.setattr(api, 'gateway_identity', lambda home: dict(answer))
    assert api.restart_target(tmp_path) == 'default'
    del answer['instance_id']  # a gateway that names no instance could never be seen as new
    assert api.restart_target(tmp_path) == ''
    answer.clear()  # stopped: the restart starts it
    assert api.restart_target(tmp_path) == 'default'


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
    client, serve, record = hosted_restart_fixture(harness, monkeypatch, lambda profile, when_free=False: spawned.append(1) or {'restart_started': True, 'restart_pid': next(pids)})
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
    client, serve, record = hosted_restart_fixture(harness, monkeypatch, lambda profile, when_free=False: {'restart_started': True, 'restart_pid': 555})
    serve('instance-a')
    try:
        assert client.post('/api/plugins/beacon-restart-fixture/admin/plugin/restart', json={}).status_code == 200
        status = lambda: client.get('/api/plugins/beacon-restart-fixture/admin/plugin/restart/status', params={'pid': 555}).json()
        assert status() == {'pid': 555, 'running': True, 'completed': False, 'failed': False}
        old = json.loads(record.read_text())
        record.write_text(json.dumps({**old, 'requested': old['requested'] - api.GATEWAY_RESTART_WINDOW - 1}))
        assert status() == {'pid': 555, 'running': False, 'completed': False, 'failed': True}
    finally:
        harness[4].state.gateway_runner = None


def test_a_launcher_that_fails_is_a_refused_restart_not_a_crash(harness, monkeypatch):
    import subprocess
    def broken(profile, when_free=False): raise subprocess.TimeoutExpired('launcher', 30)
    client, serve, record = hosted_restart_fixture(harness, monkeypatch, broken)
    serve('instance-a')
    try:
        answer = client.post('/api/plugins/beacon-restart-fixture/admin/plugin/restart', json={})
        assert answer.status_code == 503 and not record.exists()
    finally:
        harness[4].state.gateway_runner = None
