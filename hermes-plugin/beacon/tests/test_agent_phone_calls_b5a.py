"""Batch 5A: activity ids, app policy, pause/resume, blurred glimpses and agent ghost input."""
import asyncio
import base64
import importlib.util
import io
import json
import os
import subprocess
import sys
import threading
import time
import types
from pathlib import Path

import psutil
import pytest
from PIL import Image

from test_agent_phone_approvals import load_approvals
from test_agent_phone_api import PREFIX, phone_api
from test_agent_phone_tools import PKG, capture, element, node, owner_answers, phone, run as run_tool, screen_xml
from test_mobile import harness  # noqa: F401
import test_agent_phone_stream as stream_tests

ROOT = Path(__file__).resolve().parents[1]
NOW = 2_000_000_000.0


def load(name, key):
    spec = importlib.util.spec_from_file_location(key, ROOT / f'{name}.py')
    module = importlib.util.module_from_spec(spec)
    sys.modules[key] = module
    spec.loader.exec_module(module)
    return module


@pytest.fixture
def approvals_world(harness):
    api, client, cfg, tmp, app = harness
    module = load_approvals()
    yield module, api
    sys.modules.pop('beacon_agent_phone_approvals', None)


def _age(path, seconds):
    path.write_text('')
    os.utime(path, (NOW - seconds, NOW - seconds))


# -- 250: activity task and chat ids ---------------------------------------------------------------------------------------

def test_activity_ids_migrate_existing_rows_and_round_trip(approvals_world):
    approvals, api = approvals_world
    with api.mobile.connect() as conn:
        conn.execute('DROP TABLE agent_phone_activity')
        conn.execute('CREATE TABLE agent_phone_activity(seq INTEGER PRIMARY KEY AUTOINCREMENT,owner TEXT NOT NULL,profile TEXT NOT NULL,'
                     "at REAL NOT NULL,app TEXT NOT NULL DEFAULT '',action TEXT NOT NULL DEFAULT '',label TEXT NOT NULL DEFAULT '',"
                     "approved INTEGER NOT NULL DEFAULT 0,outcome TEXT NOT NULL DEFAULT '')")
        conn.execute('INSERT INTO agent_phone_activity(owner,profile,at,app,action,label,approved,outcome) VALUES(?,?,?,?,?,?,?,?)',
                     ('owner', 'default', NOW, 'Clock', 'tap', 'Open', 0, 'done'))
        api.mobile._initialize_schema(conn)
    seq = approvals.add_activity('owner', 'default', 'Clock', 'tap', 'Back', False, 'done', session='chat-1', task='task-1')
    rows = approvals.activity('owner')
    assert len(rows) == 2 and rows[0]['seq'] == seq
    assert (rows[0]['session'], rows[0]['task']) == ('chat-1', 'task-1')
    assert (rows[1]['session'], rows[1]['task']) == ('', '')
    approvals.vault_notifier('owner', 'default', 'chat-1', lambda: None, task='task-1')(
        'saved', {'label': 'Clock', 'identifier': 'Synthetic user'})
    saved = approvals.activity('owner')[0]
    assert (saved['session'], saved['task']) == ('chat-1', 'task-1')


# -- 251: app policy and Needs-you -----------------------------------------------------------------------------------------

def test_app_policy_is_bounded_and_backward_compatible(approvals_world):
    approvals, api = approvals_world
    assert approvals.policy('owner') == {'enabled': True, 'ask': 'payments_and_sends'}
    saved = approvals.set_policy('owner', app_mode='only', apps=['com.example.one', 'com.example.two', 'com.example.one'])
    assert saved['app_mode'] == 'only' and saved['apps'] == ['com.example.one', 'com.example.two']
    assert approvals.policy('owner')['apps'] == ['com.example.one', 'com.example.two']
    approvals.set_policy('owner', app_mode='any')
    assert approvals.policy('owner') == {'enabled': True, 'ask': 'payments_and_sends'}
    with api.mobile.connect() as conn:
        conn.execute('UPDATE meta SET value=? WHERE key=?',
                     (json.dumps({'enabled': True, 'ask': 'payments_and_sends', 'app_mode': 'only', 'apps': 'bad'}),
                      'agent_phone_policy:owner'))
        conn.commit()
    # a damaged stored list keeps 'only' with no apps: the limit fails closed, never open to every app
    assert approvals.policy('owner') == {'enabled': True, 'ask': 'payments_and_sends', 'app_mode': 'only', 'apps': []}
    # fresh review Must 3: a mode that is present but empty, null or unknown fails closed too; only a missing key means any app
    for stored in ({'enabled': True, 'ask': 'payments_and_sends', 'app_mode': ''},
                   {'enabled': True, 'ask': 'payments_and_sends', 'app_mode': None},
                   {'enabled': True, 'ask': 'payments_and_sends', 'app_mode': 'everything'}):
        with api.mobile.connect() as conn:
            conn.execute('UPDATE meta SET value=? WHERE key=?', (json.dumps(stored), 'agent_phone_policy:owner'))
            conn.commit()
        assert approvals.policy('owner') == {'enabled': True, 'ask': 'payments_and_sends', 'app_mode': 'only', 'apps': []}
    with api.mobile.connect() as conn:
        conn.execute('UPDATE meta SET value=? WHERE key=?',
                     (json.dumps({'enabled': True, 'ask': 'payments_and_sends'}), 'agent_phone_policy:owner'))
        conn.commit()
    assert approvals.policy('owner') == {'enabled': True, 'ask': 'payments_and_sends'}  # no mode key: an older row, any app
    for bad in ({'app_mode': 'some'}, {'apps': 'com.example.one'}, {'apps': ['bad']}, {'apps': ['com..example']},
                {'apps': ['com.example.' + ('a' * 160)]}, {'apps': ['com.example.a'] * 65}):
        with pytest.raises(ValueError):
            approvals.set_policy('owner', **bad)


def test_open_app_outside_only_becomes_a_needs_you_question(phone):
    tools, approvals, world, api = phone
    approvals.set_policy('owner', app_mode='only', apps=[PKG])
    result = run_tool(tools, action='open_app', package='com.example.outside')
    assert result['error'] == 'needs_you'
    assert not [call for call in world.calls if call[0] == 'shell' and call[1][:2] == ['am', 'start']]
    asked = approvals.open_records('owner')
    assert len(asked) == 1 and asked[0]['kind'] == 'needs_you' and asked[0]['reason'] == 'app.policy'
    assert asked[0]['label'] == 'com.example.outside'
    world.shell_answers.append((r'resolve-activity', f'priority=0 preferredOrder=0\n{PKG}/.LoginActivity\n'))
    assert run_tool(tools, action='open_app', package=PKG) == {'success': True, 'opened': PKG}
    approvals.set_policy('owner', app_mode='any')
    world.shell_answers.insert(0, (r'resolve-activity.*com\.example\.outside',
                                   'priority=0 preferredOrder=0\ncom.example.outside/.MainActivity\n'))
    assert run_tool(tools, action='open_app', package='com.example.outside') == {'success': True,
                                                                                 'opened': 'com.example.outside'}
    assert len(approvals.open_records('owner')) == 1


def test_tap_in_an_unlisted_app_is_refused_before_any_input(phone):
    """B5 review fix 1: the app list gates every input, not only open_app."""
    tools, approvals, world, api = phone
    approvals.set_policy('owner', app_mode='only', apps=[PKG])
    world.xml = screen_xml(node(text='Open'), package='com.example.outside')
    world.package = 'com.example.outside'
    capture(tools)  # the model taps a point of the picture it was shown
    result = run_tool(tools, action='tap', coordinate=[500, 960], purpose='Open the app')
    assert result['error'] == 'needs_you'
    assert not world.inputs  # no input reached the phone
    approvals.set_policy('owner', app_mode='any')
    assert run_tool(tools, action='tap', coordinate=[500, 960], purpose='Open the app').get('success') is True
    assert world.inputs  # the same tap runs once the list allows the app


def test_type_with_an_element_in_an_unlisted_app_is_refused_before_the_tap(phone):
    """Fresh review Must 1: do_type's element branch tapped the field before any check read the app list."""
    tools, approvals, world, api = phone
    approvals.set_policy('owner', app_mode='only', apps=[PKG])
    world.xml = screen_xml(node('android.widget.EditText', hint='Email', focused=True), node(text='Sign in'),
                           package='com.example.outside')
    world.package = 'com.example.outside'
    summary = capture(tools)
    result = run_tool(tools, action='type', element=element(summary, 'Email'), text='a@b.c', purpose='sign in')
    assert result['error'] == 'needs_you'
    assert not world.inputs  # the field tap never landed
    asked = approvals.open_records('owner')
    assert len(asked) == 1 and asked[0]['reason'] == 'app.policy'  # the refusal leaves one actionable statement (Should 4)
    approvals.set_policy('owner', app_mode='any')
    summary = capture(tools)
    assert run_tool(tools, action='type', element=element(summary, 'Email'), text='a@b.c',
                    purpose='sign in').get('success') is True
    assert world.inputs  # the same type runs once the list allows the app


def test_new_login_in_an_unlisted_app_is_refused_before_any_input(phone):
    """Fresh review Must 1: the vault's _fill_screen tapped the field before any check read the app list."""
    tools, approvals, world, api = phone
    approvals.set_policy('owner', app_mode='only', apps=[PKG])
    world.xml = screen_xml(node('android.widget.EditText', hint='Email', focused=True), node(text='Sign in'),
                           package='com.example.outside')
    world.package = 'com.example.outside'
    summary = capture(tools)
    result = run_tool(tools, action='new_login', label='Kanto Foods', identifier='a@b.c',
                      element=element(summary, 'Email'))
    assert result['error'] == 'needs_you'
    assert not world.inputs and not world.vault.calls  # no tap, and the vault was never reached


def test_a_picker_over_an_allowed_app_accepts_a_tap(phone):
    """Root 20 Dec (fresh review Should 6, option C): Play services and the documents picker are helpers, not
    destinations — allowed only while the last non-system app in front was on the list."""
    tools, approvals, world, api = phone
    approvals.set_policy('owner', app_mode='only', apps=[PKG])
    world.xml = screen_xml(node(text='Open'), package=PKG)
    world.package = PKG
    capture(tools)  # the agent was working in the allowed app
    world.xml = screen_xml(node(text='Choose an account'), package='com.google.android.gms')
    world.package = 'com.google.android.gms'
    capture(tools)  # the allowed app opened its sign-in picker
    assert run_tool(tools, action='tap', coordinate=[500, 960], purpose='Pick the account').get('success') is True
    assert world.inputs  # the tap landed in the picker


def test_the_same_picker_from_home_or_an_unlisted_app_is_refused(phone):
    """Root 20 Dec: the same package reached from the home screen or an unlisted app gets needs_you, and open_app
    straight to it stays refused even over an allowed app."""
    tools, approvals, world, api = phone
    approvals.set_policy('owner', app_mode='only', apps=[PKG])
    for before in ('com.example.launcher', 'com.example.outside'):
        world.xml = screen_xml(node(text='Open'), package=before)
        world.package = before
        capture(tools)  # the last non-system app in front
        world.xml = screen_xml(node(text='Choose an account'), package='com.google.android.gms')
        world.package = 'com.google.android.gms'
        capture(tools)
        result = run_tool(tools, action='tap', coordinate=[500, 960], purpose='Pick the account')
        assert result['error'] == 'needs_you', before
        assert not world.inputs
    world.xml = screen_xml(node(text='Open'), package=PKG)
    world.package = PKG
    capture(tools)  # even over an allowed app, open_app straight to the picker is a destination, not a helper
    assert run_tool(tools, action='open_app', package='com.google.android.gms')['error'] == 'needs_you'


def test_nav_keys_still_leave_an_unlisted_app_while_a_tap_is_refused(phone):
    """B5 review fix 1, Root 20 Dec: the way out is never blocked. do_key sends back/home/recents before any gate
    (its own short-circuit, older than this patch), so the agent is never trapped in an app the list refuses."""
    tools, approvals, world, api = phone
    approvals.set_policy('owner', app_mode='only', apps=[PKG])
    world.xml = screen_xml(node(text='Open'), package='com.example.outside')
    world.package = 'com.example.outside'
    capture(tools)
    assert run_tool(tools, action='key', key='home', purpose='Go home') == {'success': True, 'action': 'key', 'key': 'home'}
    assert any(call[0] == 'key' for call in world.inputs)  # the key reached the phone
    result = run_tool(tools, action='tap', coordinate=[500, 960], purpose='Open the app')
    assert result['error'] == 'needs_you'


def test_open_link_with_an_allowed_default_handler_opens_as_today(phone):
    """B5 review fix 1, Root 20 Dec: under 'Only these apps' a link whose default handler is allowed opens as today."""
    tools, approvals, world, api = phone
    approvals.set_policy('owner', app_mode='only', apps=[PKG, 'com.android.chrome'])
    url = 'https://kanto.example.com/'
    world.shell_answers += [
        (r'resolve-activity --brief -a android\.intent\.action\.VIEW -d https://kanto\.example\.com/$',
         'priority=0 preferredOrder=0\ncom.android.chrome/com.google.android.apps.chrome.Main\n'),
        (r'^am start -a android\.intent\.action\.VIEW', 'Starting: Intent { act=android.intent.action.VIEW }'),
    ]
    assert run_tool(tools, action='open_link', url=url) == {'success': True, 'opened': 'link'}
    assert ('shell', ['am', 'start', '-a', 'android.intent.action.VIEW', '-d', url]) in world.calls


def test_open_link_with_an_unlisted_default_opens_in_the_first_allowed_handler(phone):
    """B5 review fix 1, Root 20 Dec: an unlisted default handler does not refuse the link — it opens explicitly in the
    first allowed app that handles it ('Only Chrome' still opens web links in Chrome)."""
    tools, approvals, world, api = phone
    approvals.set_policy('owner', app_mode='only', apps=[PKG, 'com.android.chrome'])
    url = 'https://kanto.example.com/'
    world.shell_answers += [
        (r'resolve-activity --brief -a android\.intent\.action\.VIEW -d https://kanto\.example\.com/$',
         'priority=0 preferredOrder=0\ncom.example.mail/.MainActivity\n'),
        (r'query-activities --brief -a android\.intent\.action\.VIEW',
         'com.example.mail/.MainActivity\ncom.android.chrome/com.google.android.apps.chrome.Main\n'),
        (r'resolve-activity --brief -a android\.intent\.action\.VIEW -d https://kanto\.example\.com/ -p com\.android\.chrome',
         'priority=0 preferredOrder=0\ncom.android.chrome/com.google.android.apps.chrome.Main\n'),
        (r'^am start -a android\.intent\.action\.VIEW', 'Starting: Intent { act=android.intent.action.VIEW }'),
    ]
    assert run_tool(tools, action='open_link', url=url) == {'success': True, 'opened': 'link'}
    assert ('shell', ['am', 'start', '-a', 'android.intent.action.VIEW', '-d', url, '-p', 'com.android.chrome']) in world.calls


def test_open_link_with_no_allowed_handler_refuses_once_with_one_notice(phone):
    """B5 review fix 1, Root 20 Dec: no allowed app handles the link — needs_you, and the retry asks once, not per attempt."""
    tools, approvals, world, api = phone
    approvals.set_policy('owner', app_mode='only', apps=[PKG])
    url = 'https://kanto.example.com/'
    world.shell_answers += [
        (r'resolve-activity --brief -a android\.intent\.action\.VIEW -d https://kanto\.example\.com/$',
         'priority=0 preferredOrder=0\ncom.example.mail/.MainActivity\n'),
        (r'query-activities --brief -a android\.intent\.action\.VIEW',
         'com.example.mail/.MainActivity\ncom.android.chrome/com.google.android.apps.chrome.Main\n'),
    ]
    assert run_tool(tools, action='open_link', url=url)['error'] == 'needs_you'
    assert run_tool(tools, action='open_link', url=url)['error'] == 'needs_you'
    assert len(approvals.open_records('owner')) == 1  # one deduped app.policy notice, not one per retry
    assert not any(call[0] == 'shell' and call[1][0] == 'am' for call in world.calls)  # nothing opened


def test_open_link_with_a_handle_obeys_the_list_through_the_vaults_opener(phone):
    """Fresh review Must 2: the handle branch handed the vault the plain opener, so an e-mailed link opened in whatever
    browser was default, list or no list. The bound opener answers False after one deduped notice; the vault turns that
    into its own fixed line, so no Refusal is raised into its except."""
    tools, approvals, world, api = phone
    approvals.set_policy('owner', app_mode='only', apps=[PKG])
    world.shell_answers += [
        (r'resolve-activity --brief -a android\.intent\.action\.VIEW -d https://kanto\.example\.com/magic\?t=SECRET$',
         'priority=0 preferredOrder=0\ncom.example.mail/.MainActivity\n'),
        (r'query-activities --brief -a android\.intent\.action\.VIEW -d https://kanto\.example\.com/magic\?t=SECRET',
         'com.example.mail/.MainActivity\n'),
    ]
    result = run_tool(tools, action='open_link', handle='vault_card')
    assert result.get('success') is False  # the vault's own line, not a swallowed Refusal
    assert run_tool(tools, action='open_link', handle='vault_card').get('success') is False
    asked = approvals.open_records('owner')
    assert len(asked) == 1 and asked[0]['reason'] == 'app.policy'  # one deduped notice, not one per retry
    assert not any(call[0] == 'shell' and call[1][0] == 'am' for call in world.calls)  # nothing opened


# -- 252: pause and resume -------------------------------------------------------------------------------------------------

def test_keeper_pauses_an_idle_phone_and_cleanup_reasons_still_win(monkeypatch, tmp_path):
    keeper = load('agent_phone_keeper', 'beacon_agent_phone_keeper_b5a_decide')
    monkeypatch.setattr(keeper, '_alive', lambda pid, birth: True)
    run = tmp_path / 'run'
    run.mkdir()
    plugin = tmp_path / 'plugin'
    plugin.mkdir()
    _age(run / 'heartbeat', 10)
    _age(run / 'activity', 31 * 60)
    conf = {'plugin_dir': str(plugin), 'idle_minutes': 30, 'heartbeat_hours': 24}
    state = {'running': True, 'pid': 1, 'create_time': 1, 'started_at_epoch': NOW - 3600}
    assert keeper.decide(tmp_path, NOW, conf, state) == 'idle'
    assert keeper.decide(tmp_path, NOW, conf, {**state, 'paused': True}) is None
    assert keeper.decide(tmp_path, NOW, {**conf, 'plugin_dir': str(tmp_path / 'gone')}, {**state, 'paused': True}) == 'beacon-removed'
    _age(run / 'heartbeat', 25 * 3600)
    assert keeper.decide(tmp_path, NOW, conf, {**state, 'started_at_epoch': NOW - 30 * 3600, 'paused': True}) == 'hermes-silent'


def test_watch_pauses_idle_then_stops_when_hermes_goes_silent(tmp_path, monkeypatch):
    keeper = load('agent_phone_keeper', 'beacon_agent_phone_keeper_b5a_watch')
    monkeypatch.setitem(sys.modules, 'beacon_agent_phone_host', None)
    run, plugin = tmp_path / 'run', tmp_path / 'plugin'
    run.mkdir()
    plugin.mkdir()
    p = subprocess.Popen([sys.executable, '-I', '-c', 'import time; time.sleep(60)'])
    birth = psutil.Process(p.pid).create_time()
    (run / 'state.json').write_text(json.dumps({'running': True, 'pid': p.pid, 'create_time': birth, 'started_at_epoch': NOW - 3600}))
    (plugin / 'agent_phone_host.py').write_text(
        'import json\nfrom pathlib import Path\nclass PhoneHost:\n'
        '  def __init__(self, folder): self.run = Path(folder) / "run"\n'
        '  def pause(self, reason):\n'
        '    self.run.mkdir(exist_ok=True); (self.run / "calls").open("a").write("pause:" + reason + "\\n"); st = json.loads((self.run / "state.json").read_text()); st["paused"] = not (self.run / "step").exists(); (self.run / "state.json").write_text(json.dumps(st)); return {"paused": st["paused"]}\n'
        '  def stop(self, reason): (self.run / "calls").open("a").write("stop:" + reason + "\\n")\n')
    (run / 'keeper.json').write_text(json.dumps({'plugin_dir': str(plugin), 'idle_minutes': 30, 'heartbeat_hours': 24}))
    _age(run / 'heartbeat', 10)
    _age(run / 'activity', 45 * 60)
    try:
        (run / 'step').touch()  # a step began after the idle decision: the host leaves the phone awake, and the keeper keeps watching
        assert keeper.watch(tmp_path, clock=lambda: NOW, sleep=lambda _: None, max_ticks=1) is None
        assert 'paused the phone' not in (run / 'keeper.log').read_text()
        (run / 'step').unlink()
        (run / 'calls').unlink()
        assert keeper.watch(tmp_path, clock=lambda: NOW, sleep=lambda _: None, max_ticks=4) is None
        assert (run / 'calls').read_text().splitlines() == ['pause:idle']
        _age(run / 'heartbeat', 25 * 3600)
        state = json.loads((run / 'state.json').read_text())
        state['started_at_epoch'] = NOW - 30 * 3600
        (run / 'state.json').write_text(json.dumps(state))
        assert keeper.watch(tmp_path, clock=lambda: NOW, sleep=lambda _: None, max_ticks=1) == 'hermes-silent'
        assert (run / 'calls').read_text().splitlines() == ['pause:idle', 'stop:hermes-silent']
    finally:
        p.kill()


def test_host_pause_resume_is_idempotent(tmp_path, monkeypatch):
    host = load('agent_phone_host', 'beacon_agent_phone_host_b5a')
    folder = host.Folder(tmp_path / 'phone')
    folder.run.mkdir(parents=True)
    calls = []

    class Grpc:
        def __enter__(self): return self
        def __exit__(self, *exc): pass
        def pause(self): calls.append('pause')
        def resume(self): calls.append('resume')
        def status(self, timeout=None): calls.append('status'); return {'booted': True}

    class Adb:
        def shell(self, args, timeout=60): return subprocess.CompletedProcess(args, 0, '1\n', '')

    h = host.PhoneHost(folder)
    monkeypatch.setattr(host, 'alive', lambda pid, birth: True)
    monkeypatch.setattr(h, 'grpc', lambda state=None, timeout=15.0: Grpc())
    monkeypatch.setattr(h, 'adb', lambda state=None: Adb())
    state = {'running': True, 'pid': 123, 'create_time': 1, 'ports': {'console': 5640, 'grpc': 8554}, 'paused': False}
    host.write_json(folder.state, state)
    assert h.pause('idle')['paused'] is True
    assert h.pause('idle')['reused'] is True and calls == ['pause']
    assert h.resume()['paused'] is False
    assert h.resume()['paused'] is False and calls.count('resume') == 1


@pytest.mark.parametrize('began', ['activity', 'lease.json'])
def test_the_idle_pause_leaves_a_phone_in_use_awake(tmp_path, monkeypatch, began):
    host = load('agent_phone_host', 'beacon_agent_phone_host_b5a_race')
    folder = host.Folder(tmp_path / 'phone')
    folder.run.mkdir(parents=True)
    paused = []

    class Grpc:
        def __enter__(self): return self
        def __exit__(self, *exc): pass
        def pause(self): paused.append(True)

    h = host.PhoneHost(folder)
    monkeypatch.setattr(h, 'grpc', lambda state=None, timeout=15.0: Grpc())
    me = psutil.Process()
    host.write_json(folder.state, {'running': True, 'pid': me.pid, 'create_time': me.create_time(), 'started_at_epoch': time.time() - 7200})
    h.write_heartbeat()
    for name in ('activity', 'lease.json'):
        (folder.run / name).touch()
        os.utime(folder.run / name, (time.time() - 3600,) * 2)
    (folder.run / began).touch()  # the agent's step, or the owner's view, between the keeper's decision and its pause
    assert h.pause('idle') == {'paused': False, 'why': 'in use'} and not paused
    os.utime(folder.run / began, (time.time() - 3600,) * 2)
    assert h.pause('idle') == {'paused': True} and paused == [True]


def test_tool_entry_resumes_before_use(phone, tmp_path):
    fresh_tools = load('agent_phone_tools', 'beacon_agent_phone_tools_b5a')
    calls, state = [], {'running': True, 'paused': True, 'ports': {'console': 5640, 'grpc': 8554}}

    class Host:
        def state(self): return dict(state)
        def running(self, value=None): return True
        def resume(self, *args, **kwargs):
            calls.append('resume')
            state['paused'] = False
            return dict(state)

    fresh_tools._host = lambda folder: Host()
    result = fresh_tools.running_phone(str(tmp_path / 'phone'), start=False)
    assert result is not None and calls == ['resume'] and state['paused'] is False


def test_an_agent_step_starts_a_phone_that_does_not_wake(phone, tmp_path, monkeypatch):
    fresh_tools = load('agent_phone_tools', 'beacon_agent_phone_tools_b5a_wake')
    started = []

    class Host:
        def state(self): return {'running': True, 'paused': True, 'ports': {'console': 5640, 'grpc': 8554}}
        def running(self, value=None): return True
        def resume(self): raise RuntimeError('no wake')
        def start(self): started.append(True); return {'running': True, 'ports': {'console': 5640, 'grpc': 8554}}

    monkeypatch.setattr(fresh_tools, '_host', lambda folder: Host())
    monkeypatch.setattr(fresh_tools, '_sibling', lambda name, required=True: types.SimpleNamespace(start_gate=lambda: (True, None)))
    assert fresh_tools.running_phone(str(tmp_path / 'phone'), start=False) is None and started == []  # a look starts nothing
    assert isinstance(fresh_tools.running_phone(str(tmp_path / 'phone')), fresh_tools.Phone) and started == [True]


def test_helper_update_refuses_when_a_paused_phone_will_not_wake(phone_api, monkeypatch):
    monkeypatch.setattr(phone_api.apimod.Deps, 'helper_pin', lambda self: {'package': 'dev.hermes.agentphone.helper'})
    host, tries = phone_api.host, []
    monkeypatch.setattr(host, 'state', lambda: {'running': True, 'paused': True})

    def resume():
        tries.append(True)
        raise RuntimeError('no wake')

    monkeypatch.setattr(host, 'resume', resume, raising=False)
    answer = phone_api.client.post(f'{PREFIX}/mobile/agent-phone/helper/update?beacon_profile=default', json={})
    assert answer.status_code == 409
    assert answer.json() == {'helper': None, 'line': "The phone didn't start.", 'reason': 'phone.not_started'}
    assert tries == [True]


def test_grpc_exposes_pause_and_run_state_values():
    grpc = load('agent_phone_grpc', 'beacon_agent_phone_grpc_b5a')
    proto = (ROOT / 'tests' / 'fixtures' / 'emulator_controller_37_2_13_excerpt.proto').read_text(encoding='utf-8')
    assert (grpc.RUNNING, grpc.PAUSED) == (1, 3)
    assert grpc.parse(grpc.vm_run_state(grpc.PAUSED)) == {1: [3]}
    assert grpc.parse(grpc.vm_run_state(grpc.RUNNING)) == {1: [1]}
    assert grpc.check_proto(proto) == []


# -- 419: blurred glimpse -------------------------------------------------------------------------------------------------

class GlimpsePhone:
    def __init__(self, screen, image=None, after_capture=None, tree_after_capture=None, focus_after_capture=None):
        self._screen, self._image, self.closed = screen, image, False
        self._after_capture, self._tree_after_capture = after_capture, tree_after_capture
        self._focus_after_capture = focus_after_capture
        self.adb = None
        self.captures = 0
        self.tree_reads = 0

    def focus(self):
        if self.captures and self._focus_after_capture is not None: return self._focus_after_capture
        return 'com.example.app/.Main', 'com.example.app'
    def driver_window(self, window): return False, False, None
    def tree(self):
        self.tree_reads += 1
        if self.captures and self._tree_after_capture is not None: return self._tree_after_capture
        return '<hierarchy rotation="0"><node package="com.example.app" bounds="[0,0][720,1600]"/></hierarchy>'
    def screenshot(self, width=0, height=0):
        self.captures += 1
        if self._after_capture is not None: self._screen = self._after_capture
        return self._image
    def close(self): self.closed = True


class GlimpseScreen:
    def __init__(self, *, pay=False, nodes=()): self.pay, self.nodes, self.package = pay, list(nodes), 'com.example.app'
    def checkout(self, **kwargs): return self.pay


def test_glimpse_blurs_and_shrinks_in_memory_before_returning(phone, monkeypatch):
    glimpse = load('agent_phone_glimpse', 'beacon_agent_phone_glimpse_b5a')
    tools, approvals, world, api = phone
    image = Image.new('RGB', (720, 1600), 'black')
    for x in range(360, 720):
        for y in range(1600):
            image.putpixel((x, y), (255, 255, 255))
    preview_phone = GlimpsePhone(GlimpseScreen(), image)
    monkeypatch.setattr(tools, 'Screen', lambda *args, **kwargs: preview_phone._screen)
    body = glimpse.preview(preview_phone, profile='default', folder=Path('.'), tools=tools,
                           redact=sys.modules['beacon_agent_phone_redact'], keyboard_probe=lambda adb: False)
    out = Image.open(io.BytesIO(body)).convert('RGB')
    assert out.width <= 160 and out.height <= 356 and len(body) < 32_000
    edge = [out.getpixel((out.width // 2 + d, out.height // 2))[0] for d in range(-5, 6)]
    assert any(25 < value < 230 for value in edge)  # the sharp half-screen edge is blurred


def test_glimpse_returns_nothing_for_payment_password_or_password_keyboard(phone, monkeypatch):
    glimpse = load('agent_phone_glimpse', 'beacon_agent_phone_glimpse_b5a_guard')
    tools, approvals, world, api = phone
    redact = sys.modules['beacon_agent_phone_redact']
    clean = GlimpsePhone(GlimpseScreen(), Image.new('RGB', (720, 1600), 'gray'))
    for fake, keyboard in ((GlimpsePhone(GlimpseScreen(pay=True)), False),
                           (GlimpsePhone(GlimpseScreen(nodes=[{'password': 'true'}])), False),
                           (clean, 'password')):
        monkeypatch.setattr(tools, 'Screen', lambda *args, _fake=fake, **kwargs: _fake._screen)
        assert glimpse.preview(fake, profile='default', folder=Path('.'), tools=tools, redact=redact, keyboard_probe=lambda adb: keyboard) is None
        assert fake.closed


def test_glimpse_rechecks_privacy_after_capture(phone, monkeypatch):
    glimpse = load('agent_phone_glimpse', 'beacon_agent_phone_glimpse_b5a_capture_guard')
    tools, approvals, world, api = phone
    fake = GlimpsePhone(GlimpseScreen(), Image.new('RGB', (720, 1600), 'gray'),
                        after_capture=GlimpseScreen(pay=True))
    monkeypatch.setattr(tools, 'Screen', lambda *args, **kwargs: fake._screen)
    body = glimpse.preview(fake, profile='default', folder=Path('.'), tools=tools,
                           redact=sys.modules['beacon_agent_phone_redact'], keyboard_probe=lambda adb: False)
    assert body is None
    assert fake.captures == 1 and fake.closed


def test_glimpse_rejects_a_window_change_after_capture(phone, monkeypatch):
    glimpse = load('agent_phone_glimpse', 'beacon_agent_phone_glimpse_b5a_window_change')
    tools, approvals, world, api = phone
    other = GlimpseScreen()
    other.package = 'com.example.other'
    fake = GlimpsePhone(GlimpseScreen(), Image.new('RGB', (720, 1600), 'gray'), after_capture=other,
                        focus_after_capture=('com.example.other/.Main', 'com.example.other'))
    monkeypatch.setattr(tools, 'Screen', lambda *args, **kwargs: fake._screen)
    body = glimpse.preview(fake, profile='default', folder=Path('.'), tools=tools,
                           redact=sys.modules['beacon_agent_phone_redact'], keyboard_probe=lambda adb: False)
    assert body is None
    assert fake.captures == 1 and fake.tree_reads == 2 and fake.closed


def test_glimpse_allows_a_tree_only_change_after_capture(phone, monkeypatch):
    glimpse = load('agent_phone_glimpse', 'beacon_agent_phone_glimpse_b5a_tree_change')
    tools, approvals, world, api = phone
    fake = GlimpsePhone(GlimpseScreen(), Image.new('RGB', (720, 1600), 'gray'),
                        tree_after_capture='<hierarchy rotation="0"><node package="com.example.app" bounds="[0,0][720,1600]"/><node text="12:01"/></hierarchy>')
    monkeypatch.setattr(tools, 'Screen', lambda *args, **kwargs: fake._screen)
    body = glimpse.preview(fake, profile='default', folder=Path('.'), tools=tools,
                           redact=sys.modules['beacon_agent_phone_redact'], keyboard_probe=lambda adb: False)
    assert body is not None
    assert fake.captures == 1 and fake.tree_reads == 2 and fake.closed


def test_glimpse_route_returns_bytes_and_does_not_wake_a_paused_phone(phone_api, monkeypatch):
    glimpse = phone_api.apimod.need('agent_phone_glimpse')
    url = f'{PREFIX}/mobile/agent-phone/glimpse?beacon_profile=default'
    jpeg = b'\xff\xd8\xff\xe0' + b'x' * 12 + b'\xff\xd9'
    calls = []
    monkeypatch.setattr(glimpse, 'preview', lambda *args, **kwargs: calls.append((args, kwargs)) or jpeg)
    response = phone_api.client.get(url)
    assert response.status_code == 200 and response.headers['cache-control'] == 'no-store'
    assert response.json() == {'glimpse': base64.b64encode(jpeg).decode('ascii')}
    assert len(calls) == 1
    monkeypatch.setattr(glimpse, 'preview', lambda *args, **kwargs: calls.append(None))
    assert phone_api.client.get(url).json() == {}
    calls.clear()
    monkeypatch.setattr(phone_api.host, 'state', lambda: {'running': True, 'pid': 1,
                                                          'ports': {'console': 5640, 'grpc': 8554}, 'paused': True})
    assert phone_api.client.get(url).json() == {}
    assert calls == []


def test_policy_and_apps_routes_validate_and_bound_the_shared_policy(phone_api, monkeypatch):
    base = f'{PREFIX}/mobile/agent-phone'
    calls = []

    class Approvals:
        def set_policy(self, owner, **value):
            if any(not isinstance(package, str) or '.' not in package for package in value.get('apps', [])):
                raise ValueError('invalid')
            calls.append((owner, value))
            return {'enabled': True, 'ask': 'payments_and_sends', 'app_mode': 'only', 'apps': ['com.example.clock']}

    monkeypatch.setitem(sys.modules, 'beacon_agent_phone_approvals', Approvals())
    saved = phone_api.client.put(f'{base}/policy?beacon_profile=default',
                                 json={'app_mode': 'only', 'apps': ['com.example.clock']})
    assert saved.status_code == 200 and saved.json()['app_mode'] == 'only'
    assert calls == [('owner', {'app_mode': 'only', 'apps': ['com.example.clock']})]
    assert phone_api.client.put(f'{base}/policy?beacon_profile=default', json={'apps': ['bad']}).status_code == 400

    tools = phone_api.apimod.need('agent_phone_tools')
    monkeypatch.setattr(tools, 'list_apps', lambda phone: [f'com.example.app{i}' for i in range(70)])
    monkeypatch.setattr(tools, 'known_label', lambda package: f'App {package.rsplit("app", 1)[-1]}')
    apps = phone_api.client.get(f'{base}/apps?beacon_profile=default')
    assert apps.status_code == 200 and apps.headers['cache-control'] == 'no-store'
    assert len(apps.json()['apps']) == 64
    assert apps.json()['apps'][0] == {'package': 'com.example.app0', 'label': 'App 0'}
    monkeypatch.setattr(phone_api.host, 'state', lambda: {'running': True, 'paused': True, 'pid': 1,
                                                          'ports': {'console': 5640, 'grpc': 8554}})
    monkeypatch.setattr(phone_api.host, 'resume', lambda: (_ for _ in ()).throw(RuntimeError('no wake')), raising=False)
    assert phone_api.client.get(f'{base}/apps?beacon_profile=default').json() == {'apps': []}


# -- 427: agent ghost input -------------------------------------------------------------------------------------------------

def test_agent_input_is_sent_only_to_a_watching_view_and_typing_carries_no_text(tmp_path):
    stream = stream_tests.stream
    async def main():
        socket, log = stream_tests.FakeSocket(), []
        session, lease, _ = stream_tests.make(tmp_path, socket, log, folder=tmp_path)
        session.watching = True
        session.epoch = lease.release().epoch
        task = asyncio.create_task(session.run())
        await stream_tests.until(lambda: session.frames is not None)
        stream.agent_input(tmp_path, kind='tap', x=54, y=120, width=108, height=160)
        await stream_tests.until(lambda: socket.of('agent_input'))
        assert socket.of('agent_input')[0] == {'t': 'agent_input', 'kind': 'tap', 'x': 0.5, 'y': 0.75}
        stream.agent_input(tmp_path, kind='typing')
        await stream_tests.until(lambda: len(socket.of('agent_input')) == 2)
        typed = socket.of('agent_input')[1]
        assert typed == {'t': 'agent_input', 'kind': 'typing'}
        assert not ({'text', 'key', 'keys', 'chars'} & set(typed))
        socket.push({'t': 'done'})
        await task
    stream_tests.run(main())


def test_tool_taps_emit_points_and_typing_emits_no_text(phone, monkeypatch):
    tools, approvals, world, api = phone
    seen = []
    bridge = types.ModuleType('beacon_agent_phone_stream')
    bridge.agent_input = lambda folder, **kw: seen.append((kw.get('kind'), kw.get('x'), kw.get('y'), kw.get('width'), kw.get('height'))) or 1
    bridge.agent_typing = lambda folder, **kw: seen.append(('typing',)) or 1
    monkeypatch.setitem(sys.modules, 'beacon_agent_phone_stream', bridge)
    world.xml = screen_xml(node('android.widget.Button', text='Open', bounds=(10, 10, 100, 100)),
                           node('android.widget.EditText', text='', focused=True, bounds=(100, 300, 900, 420)))
    assert run_tool(tools, action='tap', coordinate=[30, 30], purpose='open the page')['success']
    assert run_tool(tools, action='long_press', coordinate=[30, 30], purpose='open the menu')['success']
    assert [item[0] for item in seen] == ['tap', 'long_press']
    points = [item[1:3] for item in seen]
    assert points == [(30, 30), (30, 30)]
    assert all(item[3:] == (1080, 2400) for item in seen)
    seen.clear()
    result = run_tool(tools, action='type', text='PRIVATE-INPUT', purpose='type a search')
    assert result['success'] and seen == [('typing',)]
    assert 'PRIVATE-INPUT' not in json.dumps(seen)


def test_427_a_swipe_carries_both_ends_and_a_waiting_tap_its_point(tmp_path):
    stream = stream_tests.stream

    async def main():
        socket = stream_tests.FakeSocket()
        session, lease, _ = stream_tests.make(tmp_path, socket, [], folder=tmp_path)
        session.watching = True
        session.epoch = lease.release().epoch
        task = asyncio.create_task(session.run())
        await stream_tests.until(lambda: session.frames is not None)
        size = {'width': 100, 'height': 200}
        stream.agent_input(tmp_path, kind='swipe', x=50, y=150, x2=50, y2=20, **size)
        stream.agent_input(tmp_path, kind='waiting', x=20, y=40, seconds=120, **size)
        stream.agent_input(tmp_path, kind='answered')
        await stream_tests.until(lambda: len(socket.of('agent_input')) == 3)
        assert socket.of('agent_input') == [{'t': 'agent_input', 'kind': 'swipe', 'x': 0.5, 'y': 0.75, 'x2': 0.5, 'y2': 0.1},
                                            {'t': 'agent_input', 'kind': 'waiting', 'x': 0.2, 'y': 0.2},
                                            {'t': 'agent_input', 'kind': 'answered'}]
        socket.push({'t': 'done'})
        await task
    stream_tests.run(main())
    for bad in ({'kind': 'swipe', 'x': 1, 'y': 1, 'width': 100, 'height': 200}, {'kind': 'pinch'}, {'kind': 'waiting'}):
        with pytest.raises(ValueError):
            stream.agent_input(tmp_path, **bad)


@pytest.mark.parametrize('sent', [{'kind': 'swipe', 'x': 0.5, 'y': 0.75, 'x2': 0.5, 'y2': 0.1}, {'kind': 'waiting', 'x': 0.2, 'y': 0.2}])
def test_427_a_watching_view_is_sent_the_swipe_and_the_waiting_tap(tmp_path, sent):
    """The line as the log holds it, so an older plugin is asked the same: it dropped both."""
    async def main():
        socket = stream_tests.FakeSocket()
        session, lease, _ = stream_tests.make(tmp_path, socket, [], folder=tmp_path)
        session.watching = True
        session.epoch = lease.release().epoch
        task = asyncio.create_task(session.run())
        await stream_tests.until(lambda: session.frames is not None)
        stream_tests.stream._append_input(tmp_path, {'t': 'agent_input', **sent})
        await asyncio.sleep(0.4)
        assert socket.of('agent_input') == [{'t': 'agent_input', **sent}]
        socket.push({'t': 'done'})
        await task
    stream_tests.run(main())


@pytest.mark.parametrize('seconds,then,shown', [(120, None, True), (-1, None, False), (120, 'answered', False)])
def test_427_a_view_opened_during_the_question_shows_the_waiting_tap(tmp_path, seconds, then, shown):
    """The owner opens the phone because a question came: the tap it asks about is already in the log. An old one, or an
    answered one, is never replayed."""
    stream = stream_tests.stream
    stream.agent_input(tmp_path, kind='tap', x=90, y=90, width=100, height=100)
    stream.agent_input(tmp_path, kind='waiting', x=20, y=40, width=100, height=100, seconds=seconds)
    if then:
        stream.agent_input(tmp_path, kind=then)

    async def main():
        socket = stream_tests.FakeSocket()
        session, lease, _ = stream_tests.make(tmp_path, socket, [], folder=tmp_path)
        session.watching = True
        session.epoch = lease.release().epoch
        task = asyncio.create_task(session.run())
        await stream_tests.until(lambda: session.frames is not None)
        await asyncio.sleep(0.2)
        assert socket.of('agent_input') == ([{'t': 'agent_input', 'kind': 'waiting', 'x': 0.2, 'y': 0.4}] if shown else [])
        socket.push({'t': 'done'})
        await task
    stream_tests.run(main())


@pytest.mark.parametrize('yes', [True, False])
def test_427_the_tool_marks_the_tap_that_waits_and_the_swipe_it_made(phone, monkeypatch, yes):
    tools, approvals, world, api = phone
    seen = []
    bridge = types.ModuleType('beacon_agent_phone_stream')
    bridge.agent_input = lambda folder, **kw: seen.append({k: v for k, v in kw.items() if k not in ('width', 'height')})
    monkeypatch.setitem(sys.modules, 'beacon_agent_phone_stream', bridge)
    world.xml = screen_xml(node('android.widget.Button', text='Send', bounds=(10, 10, 110, 110)))
    thread, asked = owner_answers(approvals, yes=yes, check=lambda record: seen.append('asked'))
    result = run_tool(tools, action='tap', coordinate=[60, 60], purpose='send the message')
    thread.join()
    assert len(asked) == 1 and bool(result.get('success')) is yes, result
    assert seen[:3] == [{'kind': 'waiting', 'x': 60, 'y': 60, 'seconds': 120}, 'asked', {'kind': 'answered'}]
    assert seen[3:] == ([{'kind': 'tap', 'x': 60, 'y': 60}] if yes else [])
    if yes:
        seen.clear()
        world.xml = screen_xml(node('android.widget.TextView', text='A list', bounds=(0, 0, 1080, 2400)))
        assert run_tool(tools, action='swipe', direction='up', purpose='scroll the list')['success']
        [swipe] = seen
        assert swipe['kind'] == 'swipe' and swipe['x'] == swipe['x2'] and swipe['y'] > swipe['y2']


def test_agent_input_is_not_sent_to_a_controlling_view(tmp_path):
    stream = stream_tests.stream

    async def main():
        socket, log = stream_tests.FakeSocket(), []
        session, _, _ = stream_tests.make(tmp_path, socket, log, folder=tmp_path)
        task = asyncio.create_task(session.run())
        await stream_tests.until(lambda: session.frames is not None)
        stream.agent_input(tmp_path, kind='typing')
        await asyncio.sleep(0.2)
        assert socket.of('agent_input') == []
        socket.push({'t': 'done'})
        await task
    stream_tests.run(main())


def test_watching_view_gets_agent_input_from_another_process_without_replaying_old(tmp_path):
    stream = stream_tests.stream
    run_dir = tmp_path / 'run'
    run_dir.mkdir()
    (run_dir / 'agent-input.jsonl').write_text(
        json.dumps({'t': 'agent_input', 'kind': 'tap', 'x': 0.9, 'y': 0.9}) + '\n', encoding='utf-8')

    async def main():
        socket = stream_tests.FakeSocket()
        session, lease, _ = stream_tests.make(tmp_path, socket, [], folder=tmp_path)
        session.watching = True
        session.epoch = lease.release().epoch
        task = asyncio.create_task(session.run())
        await stream_tests.until(lambda: session.frames is not None)
        code = ("import importlib.util,sys;"
                "s=importlib.util.spec_from_file_location('ghost_writer',sys.argv[1]);"
                "m=importlib.util.module_from_spec(s);s.loader.exec_module(m);"
                "m.agent_input(sys.argv[2],kind='tap',x=10,y=20,width=100,height=100)")
        subprocess.run([sys.executable, '-c', code, str(ROOT / 'agent_phone_stream.py'), str(tmp_path)], check=True, timeout=20)
        await stream_tests.until(lambda: socket.of('agent_input'))
        assert socket.of('agent_input') == [{'t': 'agent_input', 'kind': 'tap', 'x': 0.1, 'y': 0.2}]
        socket.push({'t': 'done'})
        await task
    stream_tests.run(main())


def test_phone_tree_dumps_serialize_across_handles(tmp_path, monkeypatch):
    hostmod = load('agent_phone_host', 'beacon_agent_phone_host_b5a_screen_lock')
    tools = load('agent_phone_tools', 'beacon_agent_phone_tools_b5a_screen_lock')
    folder = hostmod.Folder(tmp_path / 'phone')
    folder.run.mkdir(parents=True)
    host = hostmod.PhoneHost(folder)
    guard = threading.Lock()
    active = peak = 0

    class Adb:
        def exec_out(self, args, timeout=30):
            nonlocal active, peak
            with guard:
                active += 1
                peak = max(peak, active)
            time.sleep(0.15)
            with guard:
                active -= 1
            return '<hierarchy rotation="0"><node text="Clock" bounds="[0,0][100,100]" package="com.example.clock"/></hierarchy>'

    monkeypatch.setattr(host, 'adb', lambda state=None: Adb())
    threads = [threading.Thread(target=tools.Phone(host, {}).tree) for _ in range(3)]
    for thread in threads: thread.start()
    for thread in threads: thread.join(20)
    assert not any(thread.is_alive() for thread in threads)
    assert peak == 1
