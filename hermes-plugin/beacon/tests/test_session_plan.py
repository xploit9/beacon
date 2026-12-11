"""The compact goal/todo block a chat reopens with, read from Hermes' stored control state."""
import json
from contextlib import contextmanager

from test_mobile import harness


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


def test_a_todos_history_is_bounded_and_a_zero_snapshot_is_not_shown(harness, monkeypatch):
    api, client, cfg, tmp_path, _ = harness
    plan = api._plan_todos({'revision': 0, 'todos': []})
    assert plan is None
    bounded = api._plan_todos({'revision': 5, 'todos': [{'id': str(i), 'content': 'x' * 900, 'status': 'pending'} for i in range(80)]})
    assert len(bounded['todos']) == 64
    assert all(len(row['content']) == 500 for row in bounded['todos'])
