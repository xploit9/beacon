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
    assert [line for line, _ in learning.notes('skill_manage', {'operations': []}, json.dumps(result))] == [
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


def _hooked_plugin(harness, monkeypatch):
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
    return plugin


def test_each_line_of_a_skill_batch_keeps_the_facts_of_its_own_row(harness, monkeypatch):
    """The phone files a line under the skill its detail names, so a line about b must never carry a's name."""
    plugin = _hooked_plugin(harness, monkeypatch)
    results = [
        {'success': True, 'action': 'patch', 'name': 'a'},
        {'success': True, 'action': 'create', 'name': 'b'},
        {'success': False, 'action': 'patch', 'name': 'c'},
        {'success': True, 'action': 'write_file', 'name': 'b', 'file_path': 'references/example.md'},
    ]
    plugin.native_learning_notes(tool_name='skill_manage', args={'operations': []}, status='ok', session_id='chat-batch', tool_call_id='tc-1',
                                 result=json.dumps({'success': True, 'operations_applied': 3, 'results': results}))
    notes = harness[0].mobile.session_notes('owner', 'default', 'chat-batch')
    assert [(row['text'], row.get('detail')) for row in notes] == [
        ("Skill 'a' patched", {'action': 'patch', 'name': 'a'}),
        ("Skill 'b' created", {'action': 'create', 'name': 'b'}),
        ("Skill 'b' written (references/example.md)", {'action': 'write_file', 'name': 'b', 'path': 'references/example.md'}),
    ]


def test_the_hook_writes_only_a_successful_learning_tool_for_the_hook_session(harness, monkeypatch):
    api = harness[0]
    plugin = _hooked_plugin(harness, monkeypatch)
    plugin.native_learning_notes(tool_name='memory', args={'action': 'add', 'target': 'memory'},
                                 result=json.dumps({'success': True, 'target': 'memory', 'message': 'Entry added.'}),
                                 status='ok', session_id='chat-hook', tool_call_id='tc-9')
    plugin.native_learning_notes(tool_name='memory', args={'target': 'memory'},
                                 result=json.dumps({'success': False}), status='error',
                                 session_id='chat-hook', tool_call_id='tc-10')
    plugin.native_learning_notes(tool_name='terminal', result='{}', status='ok', session_id='chat-hook', tool_call_id='tc-11')

    notes = api.mobile.session_notes('owner', 'default', 'chat-hook')
    assert [(row['id'], row['kind'], row['text']) for row in notes] == [('tc-9:0', 'memory', 'Memory updated')]


def test_a_note_keeps_the_events_own_details(harness):
    """Round 3, idea 317: the line carries which skill, which action, which target and which staged write."""
    api, client, cfg, tmp_path, _ = harness
    mobile = api.mobile
    detail = {'action': 'patch', 'name': 'booking-availability-watch', 'pending_id': 'ab12cd34'}
    assert mobile.record_session_note('owner', 'default', 'chat-a', 'tc-1:0', 'skill', "Skill 'booking-availability-watch' patched", at=10.0, detail=detail)
    row = mobile.session_notes('owner', 'default', 'chat-a')[0]
    assert row['detail'] == detail

    # A line with no details of its own stores nothing extra and reads back exactly as it always did.
    assert mobile.record_session_note('owner', 'default', 'chat-a', 'tc-2:0', 'memory', 'Memory updated', at=20.0)
    plain = mobile.session_notes('owner', 'default', 'chat-a')[1]
    assert plain == {'id': 'tc-2:0', 'kind': 'memory', 'text': 'Memory updated', 'at': 20.0}
    assert 'detail' not in plain

    # Only the keys a card can act on survive, bounded.
    assert mobile.record_session_note('owner', 'default', 'chat-a', 'tc-3:0', 'learning', 'x', at=30.0,
                                      detail={'action': 'create', 'secret': 'never kept', 'name': 'n' * 400})
    kept = mobile.session_notes('owner', 'default', 'chat-a')[2]['detail']
    assert kept == {'action': 'create', 'name': 'n' * 200}


def test_the_route_returns_the_detail_with_the_line(harness):
    api, client, cfg, tmp_path, _ = harness
    api.mobile.record_session_note('owner', 'default', 'chat-a', 'tc-1:0', 'skill', 'Skill patched', at=10.0,
                                   detail={'action': 'create', 'name': 'weekly-report'})
    body = client.get('/api/plugins/beacon/mobile/session-notes?profile=default&session_id=chat-a').json()
    assert body['notes'][0]['detail'] == {'action': 'create', 'name': 'weekly-report'}


def test_the_note_detail_stays_valid_json_at_the_worst_case_cap(harness):
    api, client, cfg, tmp_path, _ = harness
    mobile = api.mobile
    escaped = '"\\\n' * 70
    detail = {
        'action': 'patch', 'name': 'n' * 200, 'target': 't' * 200, 'pending_id': 'p' * 200,
        'path': 'd' * 200, 'description': 'x' * 200, 'content': escaped,
        'old': escaped, 'new': 'y' * 200,
    }
    text = mobile.session_note_detail(detail)
    assert text and len(text) <= mobile.SESSION_NOTE_DETAIL_MAX
    kept = json.loads(text)
    assert kept and set(kept) <= set(mobile.SESSION_NOTE_DETAIL_KEYS)
    assert mobile.record_session_note('owner', 'default', 'chat-a', 'tc-cap:0', 'skill', 'Skill patched', at=10.0, detail=detail)
    row = mobile.session_notes('owner', 'default', 'chat-a')[0]
    assert row['detail'] == kept


def _learning_details(tool, args, result):
    return _learning_module().details(tool, args, result)


def test_details_name_the_skill_and_its_action():
    details = _learning_details
    assert details('skill_manage', {'action': 'patch', 'name': 'note-keeping'},
                   json.dumps({'success': True, 'message': 'Skill patched.'})) == {'action': 'patch', 'name': 'note-keeping'}
    assert details('memory', {'action': 'add', 'target': 'user'}, json.dumps({'success': True, 'target': 'user'})) == {'action': 'add', 'target': 'user'}
    assert details('memory', {}, json.dumps({'success': False})) == {}
    assert details('terminal', {}, json.dumps({'success': True})) == {}


def test_details_keep_the_staged_writes_own_id():
    staged = json.dumps({'success': True, 'staged': True, 'proposal_staged': True, 'pending_id': 'ab12cd34',
                         'message': 'The proposed batch was staged for your approval.'})
    kept = _learning_details('memory', {}, staged)
    assert kept['pending_id'] == 'ab12cd34'
    assert kept['action'] == 'staged'
    assert kept['description'].startswith('The proposed batch')


def test_details_keep_the_remembered_line_and_a_patch_preview():
    """Round 3, ideas 317/333: the phone's card shows what was kept and a patch's before and after."""
    kept = _learning_details('memory', {'action': 'add', 'target': 'memory', 'content': 'Prefers morning calls.'},
                             json.dumps({'success': True, 'target': 'memory'}))
    assert kept['content'] == 'Prefers morning calls.'
    patch = _learning_details('skill_manage', {'action': 'patch', 'name': 'deploy-watch', 'old_text': 'check once', 'new_text': 'check and name what broke'},
                              json.dumps({'success': True}))
    assert patch['old'] == 'check once'
    assert patch['new'] == 'check and name what broke'


def test_details_keep_only_the_lines_a_patch_added_compared_before_any_cut():
    """Row 375: the phone opens a skill at these, so a line the patch only quoted must not be among them, however long."""
    def added(old, new, **args):
        return _learning_details('skill_manage', {'action': 'patch', 'name': 'mail', 'old_string': old, 'new_string': new, **args},
                                 json.dumps({'success': True})).get('added')

    long = 'A paragraph that goes on. ' * 10
    quoted = 'The next paragraph stays as it was.'
    assert added(long + '\n\n' + quoted, quoted) is None
    assert added(long + '\n\n' + quoted, 'Shorter now.\n\n' + quoted) == 'Shorter now.'
    assert added(long, long + '\n\n## Labels\n- Ask first.') == '## Labels\n- Ask first.'
    # A line the new text repeats from the quoted one is not new.
    assert added(quoted, quoted + '\n' + quoted + '\nAsk first.') == 'Ask first.'
    assert added('old', 'new', file_path='references/labels.md') is None
    assert added('old', 'new', file_path='mail/SKILL.md') == 'new'


def test_the_waiting_changes_route_lists_what_hermes_holds(harness):
    """The route reads Hermes' own ``list_pending`` for memory and skills, and never stages or approves anything."""
    import sys
    plugin_api = sys.modules.get('test_beacon_plugin_api')
    assert plugin_api is not None, 'the dashboard plugin module is loaded by the harness'
    pending = {
        'memory': [{'id': 'mem0001', 'subsystem': 'memory', 'action': 'batch', 'summary': 'Remove 2 entries',
                    'origin': 'background_review', 'created_at': 100.0, 'payload': {'action': 'batch'}}],
        'skills': [{'id': 'skl0002', 'subsystem': 'skills', 'action': 'create', 'summary': "create 'weekly-report'",
                    'origin': 'foreground', 'created_at': 200.0, 'payload': {'action': 'create', 'name': 'weekly-report', 'content': 'x'}}],
    }
    from approval import write_approval as real
    original = real.list_pending
    real.list_pending = lambda subsystem: pending[subsystem]
    try:
        rows = plugin_api._waiting_changes('default')
    finally:
        real.list_pending = original
    assert [row['id'] for row in rows] == ['mem0001', 'skl0002']
    assert rows[0]['subsystem'] == 'memory' and rows[0]['origin'] == 'background_review'
    assert rows[1]['name'] == 'weekly-report' and rows[1]['subsystem'] == 'skills'
    # Only the facts a card acts on: never the staged contents themselves.
    assert set(rows[1]) == {'id', 'subsystem', 'action', 'summary', 'origin', 'created_at', 'name', 'gist'}
