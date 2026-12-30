"""The compact goal/todo block a chat reopens with, read from Hermes' stored control state."""
import importlib
import json
import sys
from contextlib import contextmanager

import pytest

from test_mobile import harness


@pytest.fixture(autouse=True)
def load_native_goal_projection():
    # The mobile harness replaces the gateway package with a test double.
    importlib.import_module('tui_gateway.methods_session_control')
    importlib.import_module('tui_gateway.tool_progress')


class _Messages:
    def __init__(self, todos):
        self.todos = todos

    def latest_todo_result(self, session_id, *, max_chars):
        return self.todos


class _Store:
    def __init__(self, todos):
        self.messages = _Messages(todos)


class _Db:
    def __init__(self, goal=None, todos=None, store=True):
        self.goal = goal
        self.store = _Store(todos) if store else None
        self.messages = []

    def get_session(self, session_id):
        return {'id': session_id} if session_id == 'chat-a' else None

    def get_compression_chain(self, session_id):
        return ['chat-a']

    def get_meta(self, key):
        return self.goal if key == 'goal:chat-a' else None

    def get_messages_as_conversation(self, session_id, include_ancestors=False):
        return self.messages


def _profile_db(monkeypatch, api, db):
    @contextmanager
    def fake(params):
        yield db

    monkeypatch.setattr(api.native, 'profile_db', fake)


def test_the_route_returns_the_stored_goal_and_todo_plan(harness, monkeypatch):
    api, client, cfg, tmp_path, _ = harness
    db = _Db(
        goal=json.dumps({'goal': 'Ship 1.2.10', 'status': 'active', 'turns_used': 2, 'max_turns': 10}),
        todos=json.dumps({'revision': 3, 'todos': [
            {'id': '1', 'content': 'write the line', 'status': 'completed'},
            {'id': '2', 'content': 'run the gates', 'status': 'in_progress'},
        ]}),
    )
    _profile_db(monkeypatch, api, db)
    body = client.get('/api/plugins/beacon/mobile/session-plan?profile=default&session_id=chat-a').json()
    assert body['goal'] == {'title': 'Ship 1.2.10', 'status': 'active', 'turns_used': 2, 'max_turns': 10}
    assert [row['content'] for row in body['todos']['todos']] == ['write the line', 'run the gates']
    assert body['todos']['revision'] == 3


def test_a_cleared_goal_and_an_unknown_chat_are_not_invented(harness, monkeypatch):
    api, client, cfg, tmp_path, _ = harness
    _profile_db(monkeypatch, api, _Db(goal=json.dumps({'goal': 'Old', 'status': 'cleared'}), todos=None))
    body = client.get('/api/plugins/beacon/mobile/session-plan?profile=default&session_id=chat-a').json()
    assert body.get('goal') is None and body.get('todos') is None, body
    assert client.get('/api/plugins/beacon/mobile/session-plan?profile=default&session_id=chat-b').status_code == 404
    assert client.get('/api/plugins/beacon/mobile/session-plan?profile=default&session_id=bad%20id').status_code == 400


def test_completed_goal_preserves_native_times_and_legacy_records_still_open(harness, monkeypatch):
    api, client, _, _, _ = harness
    state = {'goal': 'Verify example.com', 'status': 'done', 'turns_used': 2, 'max_turns': 5,
             'created_at': 1000.25, 'last_turn_at': 1053.75}
    db = _Db(goal=json.dumps(state), todos=json.dumps({'revision': 1, 'todos': []}))
    _profile_db(monkeypatch, api, db)
    route = '/api/plugins/beacon/mobile/session-plan?profile=default&session_id=chat-a'
    response = client.get(route)
    assert response.status_code == 200, response.text
    result = response.json()['goal']
    assert result['created_at'] == 1000.25
    assert result['updated_at'] == 1053.75
    db.goal = json.dumps({'goal': 'Legacy example.com goal'})
    result = client.get(route).json()['goal']
    assert result['status'] == 'active'
    assert result['max_turns'] > 0
    assert 'updated_at' not in result


def test_a_parked_goal_keeps_its_wait_barrier_on_reopen(harness, monkeypatch):
    api, client, _, _, _ = harness
    state = {'goal': 'Wait for the build', 'status': 'active', 'waiting_on_pid': 1234}
    _profile_db(monkeypatch, api, _Db(goal=json.dumps(state)))
    response = client.get('/api/plugins/beacon/mobile/session-plan?profile=default&session_id=chat-a')
    assert response.status_code == 200, response.text
    assert response.json()['goal']['wait_barrier']['type'] == 'pid'


def test_a_paused_goal_keeps_hermes_reason_on_reopen_and_a_running_one_has_none(harness, monkeypatch):
    api, client, _, _, _ = harness
    state = {'goal': 'Verify example.com', 'status': 'paused', 'turns_used': 20, 'max_turns': 20,
             'paused_reason': 'turn budget exhausted (20/20)'}
    db = _Db(goal=json.dumps(state))
    _profile_db(monkeypatch, api, db)
    route = '/api/plugins/beacon/mobile/session-plan?profile=default&session_id=chat-a'
    assert client.get(route).json()['goal']['paused_reason'] == 'turn budget exhausted (20/20)'
    db.goal = json.dumps(dict(state, status='active'))
    assert 'paused_reason' not in client.get(route).json()['goal']


def test_an_unavailable_goal_projection_does_not_claim_the_goal_is_empty(harness, monkeypatch):
    api, client, _, _, _ = harness
    _profile_db(monkeypatch, api, _Db(goal=json.dumps({'goal': 'Still active'})))
    monkeypatch.setitem(sys.modules, 'hermes_cli.goals', None)
    response = client.get('/api/plugins/beacon/mobile/session-plan?profile=default&session_id=chat-a')
    assert response.status_code == 200, response.text
    assert 'goal' not in response.json()
    assert 'todos' in response.json()


def test_a_todos_history_is_bounded_and_a_zero_snapshot_is_not_shown(harness, monkeypatch):
    api, client, cfg, tmp_path, _ = harness
    plan = api._plan_todos({'revision': 0, 'todos': []})
    assert plan is None
    bounded = api._plan_todos({'revision': 5, 'todos': [{'id': str(i), 'content': 'x' * 900, 'status': 'pending'} for i in range(80)]})
    assert len(bounded['todos']) == 64
    assert all(len(row['content']) == 500 for row in bounded['todos'])


def test_open_and_post_turn_reads_keep_automation_on_compression_tip(harness, monkeypatch):
    api, client, *_ = harness
    class Db(_Db):
        def get_compression_chain(self, session_id):
            return ['chat-a', 'tip']
        def get_meta(self, key):
            return {
                'loop:tip': json.dumps({'prompt': 'check loop', 'status': 'active'}),
                'heartbeat:tip': json.dumps({'prompt': 'check heartbeat', 'status': 'active', 'interval_seconds': 60}),
            }.get(key)
    _profile_db(monkeypatch, api, Db(todos=json.dumps({'revision': 1, 'todos': []})))
    route = '/api/plugins/beacon/mobile/session-plan?profile=default&session_id=chat-a'
    for _ in range(2):
        body = client.get(route).json()
        assert body['loop']['prompt'] == 'check loop'
        assert body['heartbeat']['prompt'] == 'check heartbeat'


def test_missing_automation_degrades_to_an_empty_plan_read(harness, monkeypatch):
    api, client, *_ = harness
    _profile_db(monkeypatch, api, _Db(goal=json.dumps({'goal': 'Still active'}),
                                     todos=json.dumps({'revision': 1, 'todos': []})))
    monkeypatch.setitem(sys.modules, 'hermes_cli.loops', None)
    monkeypatch.setitem(sys.modules, 'hermes_cli.heartbeat', None)
    body = client.get('/api/plugins/beacon/mobile/session-plan?profile=default&session_id=chat-a').json()
    assert body['goal']['title'] == 'Still active'
    assert body['todos']['revision'] == 1
    assert 'loop' not in body and 'heartbeat' not in body


def test_a_failed_todo_read_does_not_say_the_chat_has_no_list(harness, monkeypatch):
    api, client, *_ = harness
    db = _Db()
    def busy(session_id, *, max_chars): raise RuntimeError('database is locked')
    db.store.messages.latest_todo_result = busy
    _profile_db(monkeypatch, api, db)
    body = client.get('/api/plugins/beacon/mobile/session-plan?profile=default&session_id=chat-a').json()
    assert 'goal' in body and 'todos' not in body


@pytest.mark.parametrize('older', [False, True], ids=['the-todo-read', 'an-older-hermes'])
def test_only_an_older_hermes_reads_the_chat_for_its_todo_list(harness, monkeypatch, older):
    api, client, *_ = harness
    db, read = _Db(store=not older), []
    history = [{'role': 'assistant', 'tool_calls': [{'id': 'c1', 'type': 'function', 'function': {'name': 'todo', 'arguments': '{}'}}]},
               {'role': 'tool', 'tool_call_id': 'c1', 'content': json.dumps(
                   {'revision': 1, 'todos': [{'id': '1', 'content': 'write the line', 'status': 'pending'}]})}]
    db.get_messages_as_conversation = lambda session_id, include_ancestors=False: read.append(session_id) or history
    _profile_db(monkeypatch, api, db)
    body = client.get('/api/plugins/beacon/mobile/session-plan?profile=default&session_id=chat-a').json()
    assert read == (['chat-a'] if older else [])
    assert (body['todos'] or {}).get('revision') == (1 if older else None)
