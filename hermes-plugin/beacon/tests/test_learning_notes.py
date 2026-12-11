"""The durable learning lines a chat keeps: Hermes' review wording, one small store, one read."""
import json

from test_mobile import harness


def test_a_memory_success_keeps_hermes_line_once_in_its_chat(harness):
    api, client, cfg, tmp_path, _ = harness
    mobile = api.mobile
    assert mobile.record_session_note('owner', 'default', 'chat-a', 'call-1:0', 'memory', 'Memory updated', at=100.0)
    assert mobile.record_session_note('owner', 'default', 'chat-a', 'call-1:0', 'memory', 'Memory updated', at=100.0) is True
    assert mobile.session_notes('owner', 'default', 'chat-a') == [
        {'id': 'call-1:0', 'kind': 'memory', 'text': 'Memory updated', 'at': 100.0}
    ]
    assert mobile.session_notes('owner', 'default', 'chat-b') == []
    assert mobile.session_notes('owner', 'work', 'chat-a') == []


def test_the_route_reads_after_a_cursor_and_never_another_profile(harness):
    api, client, cfg, tmp_path, _ = harness
    cfg['profiles'] = ['default', 'work']
    for at, text in ((10.0, 'Memory updated'), (20.0, "Skill 'weekly-report' patched")):
        api.mobile.record_session_note('owner', 'default', 'chat-a', f'call-{at}:0', 'learning', text, at=at)
    api.mobile.record_session_note('owner', 'work', 'chat-a', 'other:0', 'learning', 'Memory updated', at=30.0)

    route = '/api/plugins/beacon/mobile/session-notes?profile=default&session_id=chat-a'
    body = client.get(route).json()
    assert [row['text'] for row in body['notes']] == ['Memory updated', "Skill 'weekly-report' patched"]
    after = client.get(route + '&after=10').json()['notes']
    assert [row['id'] for row in after] == ['call-20.0:0']
    assert client.get('/api/plugins/beacon/mobile/session-notes?profile=default').status_code == 400
    assert client.get(route.replace('default', 'work')).json()['notes'][0]['id'] == 'other:0'


def test_the_record_is_bounded_per_session(harness):
    api, client, cfg, tmp_path, _ = harness
    for index in range(api.mobile.SESSION_NOTE_LIMIT + 5):
        api.mobile.record_session_note('owner', 'default', 'chat-a', f'n-{index:03d}', 'learning', f'line {index}', at=float(index))
    notes = api.mobile.session_notes('owner', 'default', 'chat-a')
    assert len(notes) == api.mobile.SESSION_NOTE_LIMIT
    assert notes[0]['text'] == 'line 5' and notes[-1]['text'] == f'line {api.mobile.SESSION_NOTE_LIMIT + 4}'


def _learning_module():
    from pathlib import Path
    import importlib.util
    root = Path(__file__).resolve().parents[1]
    spec = importlib.util.spec_from_file_location('beacon_learning_unit', root / 'learning.py')
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


def test_a_memory_write_says_memory_updated_in_hermes_wording():
    learning = _learning_module()
    assert learning.lines('memory', {'action': 'add', 'target': 'memory'}, json.dumps({'success': True, 'target': 'memory', 'message': 'Entry added.'})) == ['Memory updated']
    assert learning.lines('memory', {'target': 'user'}, json.dumps({'success': True, 'target': 'user'})) == ['User profile updated']
    assert learning.lines('memory', {}, json.dumps({'success': False, 'target': 'memory'})) == []


def test_a_skill_batch_matches_hermes_skill_result_lines():
    learning = _learning_module()
    result = {'success': True, 'operations_applied': 2, 'results': [
        {'success': True, 'action': 'create', 'name': 'weekly-report', 'file_path': 'SKILL.md'},
        {'success': True, 'action': 'patch', 'name': 'weekly-report'},
        {'success': False, 'action': 'delete', 'name': 'old-skill'},
    ]}
    assert learning.lines('skill_manage', {'operations': []}, json.dumps(result)) == [
        "Skill 'weekly-report' created (SKILL.md)",
        "Skill 'weekly-report' patched",
    ]
    assert learning.lines('skill_manage', {'action': 'patch', 'name': 'note-keeping'}, json.dumps({'success': True, 'message': 'Skill patched.'})) == [
        "Skill 'note-keeping' patched"
    ]
    assert learning.lines('skill_manage', {'action': 'patch', 'name': 'x'}, json.dumps({'success': True, 'staged': True})) == []


def test_a_staged_memory_delete_keeps_hermes_own_proposal_line():
    learning = _learning_module()
    message = 'Background review may not delete memory entries unattended. The proposed batch was staged for your approval.'
    assert learning.lines('memory', {}, json.dumps({'success': True, 'staged': True, 'proposal_staged': True, 'message': message})) == [message]


def test_the_hook_writes_only_a_successful_learning_tool_for_the_hook_session(harness, monkeypatch):
    api, client, cfg, tmp_path, _ = harness
    from pathlib import Path
    import importlib.util
    import sys
    from types import SimpleNamespace
    root = Path(__file__).resolve().parents[1]
    monkeypatch.setitem(sys.modules, 'tui_gateway', SimpleNamespace(server=SimpleNamespace(_sessions_lock=__import__('threading').RLock(), _sessions={})))
    spec = importlib.util.spec_from_file_location('beacon_plugin_learning_hook', root / '__init__.py')
    plugin = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(plugin)
    monkeypatch.setattr(plugin, 'current_profile', lambda config: 'default')
    monkeypatch.setattr(plugin.mobile, 'settings', lambda profile=None: cfg)
    monkeypatch.setattr(plugin.mobile, 'home', lambda: tmp_path)
    monkeypatch.setattr(plugin.mobile, 'protect', lambda path: Path(path).mkdir(parents=True, exist_ok=True))

    plugin.native_learning_notes(tool_name='memory', args={'action': 'add', 'target': 'memory'},
                                 result=json.dumps({'success': True, 'target': 'memory', 'message': 'Entry added.'}),
                                 status='ok', session_id='chat-hook', tool_call_id='tc-9')
    plugin.native_learning_notes(tool_name='memory', args={'target': 'memory'},
                                 result=json.dumps({'success': False}), status='error',
                                 session_id='chat-hook', tool_call_id='tc-10')
    plugin.native_learning_notes(tool_name='terminal', result='{}', status='ok', session_id='chat-hook', tool_call_id='tc-11')

    notes = api.mobile.session_notes('owner', 'default', 'chat-hook')
    assert [(row['id'], row['kind'], row['text']) for row in notes] == [('tc-9:0', 'memory', 'Memory updated')]
