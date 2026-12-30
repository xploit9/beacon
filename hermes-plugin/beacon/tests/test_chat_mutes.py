"""Row 116: chat mute persistence, routes, and suppression.

Red-first tests for the plugin-side chat mute store, the GET/PUT /mobile/chats/mute
routes, and the suppression of routine notices while a mute is active.
"""
import importlib.util
import sys
import threading
import time
from datetime import datetime, timezone
from pathlib import Path
from types import SimpleNamespace

import pytest

ROOT = Path(__file__).resolve().parents[1]


def _load(name):
    spec = importlib.util.spec_from_file_location('fixture_' + name, ROOT / (name + '.py'))
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


@pytest.fixture
def mute_env(tmp_path, monkeypatch):
    """A private Hermes home with the real mobile store and the chat_mutes module."""
    monkeypatch.setenv('HERMES_HOME', str(tmp_path))
    mobile = _load('mobile')
    monkeypatch.setattr(mobile, 'home', lambda: tmp_path)
    monkeypatch.setattr(mobile, 'protect', lambda p: Path(p).mkdir(parents=True, exist_ok=True))
    mobile._LAUNCH_HOME = None
    mobile._PROTECTED.clear()
    mobile._ROOT_READY.clear()
    mobile._SCHEMA_READY.clear()
    mobile._LOCAL.__dict__.clear()
    cfg = {'owner_id': 'owner', 'owner_provider': 'basic', 'profiles': ['default', 'work']}
    monkeypatch.setattr(mobile, 'settings', lambda profile=None: cfg)
    mutes = _load('chat_mutes')
    return mobile, mutes, cfg, tmp_path


# ---- Storage: persistence, isolation, migration --------------------------------


def test_mute_persists_across_connections(mute_env):
    mobile, mutes, cfg, _ = mute_env
    mutes.set_mute(mobile, 'owner', 'default', 'chat-1', time.time() + 3600)
    mobile._LOCAL.__dict__.clear()  # simulate a restart: a fresh connection
    with mobile.connect() as conn:
        row = conn.execute("SELECT expires FROM chat_mutes WHERE owner='owner' AND profile='default' AND conversation='chat-1'").fetchone()
        assert row is not None
        assert row['expires'] > time.time()


def test_mute_owner_profile_isolation(mute_env):
    mobile, mutes, cfg, _ = mute_env
    mutes.set_mute(mobile, 'owner', 'default', 'chat-1', None)
    with mobile.connect() as conn:
        assert mutes.is_muted(conn, 'owner', 'default', 'chat-1', 'completion') is True
        assert mutes.is_muted(conn, 'owner', 'work', 'chat-1', 'completion') is False
        assert mutes.is_muted(conn, 'other', 'default', 'chat-1', 'completion') is False


def test_mute_migration_on_old_db_without_table(mute_env):
    """An old database without the chat_mutes table gains it on next connect; is_muted fails open before that."""
    mobile, mutes, cfg, tmp_path = mute_env
    import sqlite3
    db = tmp_path / 'plugin-data' / 'beacon' / 'mobile.sqlite'
    db.parent.mkdir(parents=True, exist_ok=True)
    conn = sqlite3.connect(str(db))
    conn.execute('CREATE TABLE meta(key TEXT PRIMARY KEY,value BLOB)')
    conn.commit()
    conn.close()
    mobile._SCHEMA_READY.clear()
    mobile._LOCAL.__dict__.clear()
    with mobile.connect() as conn2:
        tables = {r[0] for r in conn2.execute("SELECT name FROM sqlite_master WHERE type='table'")}
        assert 'chat_mutes' in tables


def test_is_muted_fails_open_when_table_absent(mute_env):
    """A connection whose database has no chat_mutes table never raises."""
    mobile, mutes, cfg, tmp_path = mute_env
    import sqlite3
    bare = tmp_path / 'bare.sqlite'
    conn = sqlite3.connect(str(bare))
    conn.row_factory = sqlite3.Row
    conn.execute('CREATE TABLE meta(key TEXT PRIMARY KEY,value BLOB)')
    conn.commit()
    assert mutes.is_muted(conn, 'owner', 'default', 'chat-1', 'completion') is False
    conn.close()


# ---- Expiry with a controllable clock -------------------------------------------


def test_mute_1h_expires(mute_env):
    mobile, mutes, cfg, _ = mute_env
    now = time.time()
    mutes.set_mute(mobile, 'owner', 'default', 'chat-1', now + 3600)
    with mobile.connect() as conn:
        assert mutes.is_muted(conn, 'owner', 'default', 'chat-1', 'completion', now=now + 100) is True
        assert mutes.is_muted(conn, 'owner', 'default', 'chat-1', 'completion', now=now + 3601) is False


def test_mute_8h_expires(mute_env):
    mobile, mutes, cfg, _ = mute_env
    now = time.time()
    mutes.set_mute(mobile, 'owner', 'default', 'chat-1', now + 28800)
    with mobile.connect() as conn:
        assert mutes.is_muted(conn, 'owner', 'default', 'chat-1', 'completion', now=now + 28799) is True
        assert mutes.is_muted(conn, 'owner', 'default', 'chat-1', 'completion', now=now + 28801) is False


def test_mute_until_on_survives_until_off(mute_env):
    mobile, mutes, cfg, _ = mute_env
    now = time.time()
    mutes.set_mute(mobile, 'owner', 'default', 'chat-1', None)
    with mobile.connect() as conn:
        assert mutes.is_muted(conn, 'owner', 'default', 'chat-1', 'completion', now=now + 999999) is True
    mutes.clear_mute(mobile, 'owner', 'default', 'chat-1')
    with mobile.connect() as conn:
        assert mutes.is_muted(conn, 'owner', 'default', 'chat-1', 'completion', now=now) is False


def test_remute_replaces_expiry(mute_env):
    mobile, mutes, cfg, _ = mute_env
    now = time.time()
    mutes.set_mute(mobile, 'owner', 'default', 'chat-1', now + 3600)
    mutes.set_mute(mobile, 'owner', 'default', 'chat-1', now + 28800)
    with mobile.connect() as conn:
        row = conn.execute("SELECT expires FROM chat_mutes WHERE conversation='chat-1'").fetchone()
        assert abs(row['expires'] - (now + 28800)) < 2


def test_expired_rows_are_pruned_on_list(mute_env):
    mobile, mutes, cfg, _ = mute_env
    now = time.time()
    mutes.set_mute(mobile, 'owner', 'default', 'chat-old', now - 10)
    mutes.set_mute(mobile, 'owner', 'default', 'chat-live', now + 3600)
    result = mutes.list_mutes(mobile, 'owner', 'default', now=now)
    ids = {m['conversation_id'] for m in result}
    assert ids == {'chat-live'}
    with mobile.connect() as conn:
        assert conn.execute("SELECT 1 FROM chat_mutes WHERE conversation='chat-old'").fetchone() is None


# ---- Safety kinds are never suppressed ------------------------------------------


@pytest.mark.parametrize('kind', ['approval', 'clarify', 'incoming_call', 'test', 'phone_request',
                                   'agent_phone_approval', 'agent_phone_done', 'agent_phone_task_done',
                                   'pairing_request', 'device_linked', 'app_update'])
def test_safety_kinds_never_suppressed(mute_env, kind):
    mobile, mutes, cfg, _ = mute_env
    mutes.set_mute(mobile, 'owner', 'default', 'chat-1', None)
    with mobile.connect() as conn:
        assert mutes.is_muted(conn, 'owner', 'default', 'chat-1', kind) is False


@pytest.mark.parametrize('kind', ['completion', 'failure', 'task_result', 'activity_end', 'working', 'chat_changed'])
def test_routine_kinds_suppressed(mute_env, kind):
    mobile, mutes, cfg, _ = mute_env
    mutes.set_mute(mobile, 'owner', 'default', 'chat-1', None)
    with mobile.connect() as conn:
        assert mutes.is_muted(conn, 'owner', 'default', 'chat-1', kind) is True


def test_no_conversation_never_muted(mute_env):
    mobile, mutes, cfg, _ = mute_env
    mutes.set_mute(mobile, 'owner', 'default', 'chat-1', None)
    with mobile.connect() as conn:
        assert mutes.is_muted(conn, 'owner', 'default', '', 'completion') is False


# ---- Routes ---------------------------------------------------------------------


def _make_client(tmp_path, monkeypatch):
    """Build a TestClient against the real plugin_api with a synthetic home."""
    monkeypatch.setenv('HERMES_HOME', str(tmp_path))
    from types import ModuleType
    redaction = ModuleType('agent.redact')
    try:
        redaction.__dict__.update(vars(importlib.import_module('agent.redact')))
    except ModuleNotFoundError as error:
        if error.name not in ('agent', 'agent.redact'):
            raise
    redaction.redact_sensitive_text = lambda value, **kwargs: value
    monkeypatch.setitem(sys.modules, 'agent.redact', redaction)

    name = 'test_beacon_plugin_api_mutes'
    spec = importlib.util.spec_from_file_location(name, ROOT / 'dashboard' / 'plugin_api.py')
    api = importlib.util.module_from_spec(spec)
    sys.modules[name] = api
    spec.loader.exec_module(api)

    cfg = {'owner_id': 'owner', 'owner_provider': 'basic', 'profiles': ['default', 'work'],
           'scheduled_callback_conversation_id': 'assistant-chat'}
    monkeypatch.setattr(api.mobile, 'settings', lambda profile=None: cfg)
    monkeypatch.setattr(api.mobile, 'home', lambda: tmp_path)
    api.mobile._LAUNCH_HOME = None
    api.mobile._PROTECTED.clear()
    api.mobile._ROOT_READY.clear()
    api.mobile._SCHEMA_READY.clear()
    api.mobile._LOCAL.__dict__.clear()

    def protect_fixture(path):
        Path(path).mkdir(parents=True, exist_ok=True)
    monkeypatch.setattr(api.mobile, 'protect', protect_fixture)
    monkeypatch.setattr(api.native, 'verify', lambda *args: {'messages': []})
    monkeypatch.setattr(api.native, 'create', lambda *args: 'native-stored')
    monkeypatch.setitem(sys.modules, 'tui_gateway', SimpleNamespace(
        server=SimpleNamespace(_sessions_lock=threading.RLock(), _sessions={},
                               _profile_home=lambda profile: tmp_path),
        server_requests=SimpleNamespace(open_requests=lambda sid: [])))

    from fastapi import FastAPI, Request
    from fastapi.testclient import TestClient
    app = FastAPI()
    app.state.auth_required = True

    @app.middleware('http')
    async def auth(request: Request, call_next):
        if request.headers.get('x-fixture-owner'):
            request.state.session = SimpleNamespace(
                user_id=request.headers['x-fixture-owner'], provider='basic')
        return await call_next(request)

    app.include_router(api.router, prefix='/api/plugins/beacon')
    client = TestClient(app)
    client.headers['x-fixture-owner'] = 'owner'
    return api, client, cfg, tmp_path


@pytest.fixture
def client_env(tmp_path, monkeypatch):
    return _make_client(tmp_path, monkeypatch)


def test_route_get_empty_list(client_env):
    api, client, cfg, _ = client_env
    r = client.get('/api/plugins/beacon/mobile/chats/mute?profile=default')
    assert r.status_code == 200, r.text
    assert r.json() == {'mutes': []}


def test_route_put_1h_then_get(client_env):
    api, client, cfg, _ = client_env
    before = int(time.time())
    r = client.put('/api/plugins/beacon/mobile/chats/mute',
                   json={'profile': 'default', 'conversation_id': 'chat-1', 'duration': '1h'})
    assert r.status_code == 200, r.text
    body = r.json()
    assert body['conversation_id'] == 'chat-1'
    assert body['muted'] is True
    assert before + 3590 <= body['expires_at'] <= before + 3610

    r = client.get('/api/plugins/beacon/mobile/chats/mute?profile=default')
    assert r.status_code == 200
    mutes = r.json()['mutes']
    assert len(mutes) == 1
    assert mutes[0]['conversation_id'] == 'chat-1'
    assert mutes[0]['expires_at'] == body['expires_at']


def test_route_put_8h(client_env):
    api, client, cfg, _ = client_env
    before = int(time.time())
    r = client.put('/api/plugins/beacon/mobile/chats/mute',
                   json={'profile': 'default', 'conversation_id': 'chat-1', 'duration': '8h'})
    assert r.status_code == 200, r.text
    body = r.json()
    assert body['muted'] is True
    assert before + 28790 <= body['expires_at'] <= before + 28810


def test_route_put_until_on(client_env):
    api, client, cfg, _ = client_env
    r = client.put('/api/plugins/beacon/mobile/chats/mute',
                   json={'profile': 'default', 'conversation_id': 'chat-1', 'duration': 'until_on'})
    assert r.status_code == 200, r.text
    body = r.json()
    assert body['muted'] is True
    assert body['expires_at'] is None


def test_route_put_off(client_env):
    api, client, cfg, _ = client_env
    client.put('/api/plugins/beacon/mobile/chats/mute',
               json={'profile': 'default', 'conversation_id': 'chat-1', 'duration': 'until_on'})
    r = client.put('/api/plugins/beacon/mobile/chats/mute',
                   json={'profile': 'default', 'conversation_id': 'chat-1', 'duration': 'off'})
    assert r.status_code == 200, r.text
    assert r.json() == {'conversation_id': 'chat-1', 'muted': False}
    r = client.get('/api/plugins/beacon/mobile/chats/mute?profile=default')
    assert r.json() == {'mutes': []}


def test_route_put_replaces_existing(client_env):
    api, client, cfg, _ = client_env
    client.put('/api/plugins/beacon/mobile/chats/mute',
               json={'profile': 'default', 'conversation_id': 'chat-1', 'duration': '1h'})
    r = client.put('/api/plugins/beacon/mobile/chats/mute',
                   json={'profile': 'default', 'conversation_id': 'chat-1', 'duration': 'until_on'})
    assert r.status_code == 200
    assert r.json()['expires_at'] is None
    r = client.get('/api/plugins/beacon/mobile/chats/mute?profile=default')
    assert len(r.json()['mutes']) == 1


def test_route_invalid_duration_rejected(client_env):
    api, client, cfg, _ = client_env
    r = client.put('/api/plugins/beacon/mobile/chats/mute',
                   json={'profile': 'default', 'conversation_id': 'chat-1', 'duration': '5m'})
    assert r.status_code == 400


def test_route_invalid_conversation_id_rejected(client_env):
    api, client, cfg, _ = client_env
    r = client.put('/api/plugins/beacon/mobile/chats/mute',
                   json={'profile': 'default', 'conversation_id': 'bad id!', 'duration': '1h'})
    assert r.status_code == 400


def test_route_invalid_profile_rejected(client_env):
    api, client, cfg, _ = client_env
    r = client.put('/api/plugins/beacon/mobile/chats/mute',
                   json={'profile': 'nonexistent', 'conversation_id': 'chat-1', 'duration': '1h'})
    assert r.status_code == 403


def test_route_foreign_owner_rejected(client_env):
    api, client, cfg, _ = client_env
    client.headers['x-fixture-owner'] = 'mallory'
    r = client.put('/api/plugins/beacon/mobile/chats/mute',
                   json={'profile': 'default', 'conversation_id': 'chat-1', 'duration': '1h'})
    assert r.status_code == 403


def test_route_get_other_profile_isolation(client_env):
    api, client, cfg, _ = client_env
    client.put('/api/plugins/beacon/mobile/chats/mute',
               json={'profile': 'default', 'conversation_id': 'chat-1', 'duration': 'until_on'})
    r = client.get('/api/plugins/beacon/mobile/chats/mute?profile=work')
    assert r.status_code == 200
    assert r.json() == {'mutes': []}


def test_route_missing_fields_rejected(client_env):
    api, client, cfg, _ = client_env
    r = client.put('/api/plugins/beacon/mobile/chats/mute',
                   json={'profile': 'default', 'duration': '1h'})
    assert r.status_code == 400
    r = client.put('/api/plugins/beacon/mobile/chats/mute',
                   json={'conversation_id': 'chat-1', 'duration': '1h'})
    assert r.status_code == 400


# ---- Suppression at insert points ------------------------------------------------


def test_store_completion_suppressed_when_muted(mute_env, monkeypatch):
    mobile, mutes, cfg, _ = mute_env
    observers = _load('observers')
    monkeypatch.setitem(sys.modules, 'beacon_mobile', mobile)
    monkeypatch.setitem(sys.modules, 'beacon_chat_mutes', mutes)
    mutes.set_mute(mobile, 'owner', 'default', 'chat-1', None)
    observers._store_completion(mobile, 'owner', 'default', 'chat-1', 'turn-1', 'completion', '', '', '', '')
    with mobile.connect() as conn:
        assert conn.execute("SELECT COUNT(*) FROM notices WHERE conversation='chat-1'").fetchone()[0] == 0


def test_store_completion_not_suppressed_when_unmuted(mute_env, monkeypatch):
    mobile, mutes, cfg, _ = mute_env
    observers = _load('observers')
    monkeypatch.setitem(sys.modules, 'beacon_mobile', mobile)
    monkeypatch.setitem(sys.modules, 'beacon_chat_mutes', mutes)
    observers._store_completion(mobile, 'owner', 'default', 'chat-1', 'turn-1', 'completion', '', '', '', '')
    with mobile.connect() as conn:
        assert conn.execute("SELECT COUNT(*) FROM notices WHERE conversation='chat-1'").fetchone()[0] == 1


def test_store_completion_suppressed_only_for_muted_chat(mute_env, monkeypatch):
    mobile, mutes, cfg, _ = mute_env
    observers = _load('observers')
    monkeypatch.setitem(sys.modules, 'beacon_mobile', mobile)
    monkeypatch.setitem(sys.modules, 'beacon_chat_mutes', mutes)
    mutes.set_mute(mobile, 'owner', 'default', 'chat-muted', None)
    observers._store_completion(mobile, 'owner', 'default', 'chat-muted', 'turn-1', 'completion', '', '', '', '')
    observers._store_completion(mobile, 'owner', 'default', 'chat-open', 'turn-2', 'completion', '', '', '', '')
    with mobile.connect() as conn:
        rows = conn.execute("SELECT conversation FROM notices").fetchall()
        conversations = {r['conversation'] for r in rows}
        assert conversations == {'chat-open'}


def test_enqueue_task_result_muted_keeps_feed_only_receipt(mute_env, monkeypatch):
    mobile, mutes, cfg, _ = mute_env
    monkeypatch.setitem(sys.modules, 'beacon_chat_mutes', mutes)
    mutes.set_mute(mobile, 'owner', 'default', 'chat-1', None)

    event = mobile.enqueue_task_result('owner', 'default', 'chat-1', 'job-1')

    with mobile.connect() as conn:
        row = conn.execute("SELECT * FROM notices WHERE kind='task_result'").fetchone()
        assert row is not None
        stored = dict(row)
        assert stored['id'] == event
        assert stored['push'] == 'none'
        assert mutes.visible_rows(conn, [stored]) == []
    assert mobile.enqueue_task_result('owner', 'default', 'chat-1', 'job-1') == event
    with mobile.connect() as conn:
        assert conn.execute("SELECT COUNT(*) FROM notices WHERE kind='task_result'").fetchone()[0] == 1
    mutes.clear_mute(mobile, 'owner', 'default', 'chat-1')
    with mobile.connect() as conn:
        assert mutes.visible_rows(conn, [stored]) == [stored]


def test_enqueue_task_result_not_suppressed_when_unmuted(mute_env, monkeypatch):
    mobile, mutes, cfg, _ = mute_env
    monkeypatch.setitem(sys.modules, 'beacon_chat_mutes', mutes)
    mobile.enqueue_task_result('owner', 'default', 'chat-1', 'job-1')
    with mobile.connect() as conn:
        assert conn.execute("SELECT COUNT(*) FROM notices WHERE kind='task_result'").fetchone()[0] == 1


def test_observers_notice_suppressed_when_muted(mute_env, monkeypatch):
    mobile, mutes, cfg, _ = mute_env
    observers = _load('observers')
    monkeypatch.setitem(sys.modules, 'beacon_mobile', mobile)
    monkeypatch.setitem(sys.modules, 'beacon_chat_mutes', mutes)
    mutes.set_mute(mobile, 'owner', 'default', 'chat-1', None)
    now = datetime.now(timezone.utc)
    observers._notice(mobile, 'owner', 'default', 'chat-1', 'test reason', 'alert-key-1', now)
    with mobile.connect() as conn:
        assert conn.execute("SELECT COUNT(*) FROM notices").fetchone()[0] == 0


def test_ended_activity_end_suppressed_when_muted(mute_env, monkeypatch):
    mobile, mutes, cfg, _ = mute_env
    observers = _load('observers')
    monkeypatch.setitem(sys.modules, 'beacon_mobile', mobile)
    monkeypatch.setitem(sys.modules, 'beacon_chat_mutes', mutes)
    mutes.set_mute(mobile, 'owner', 'default', 'chat-1', None)
    now = time.time()
    with mobile.connect() as conn:
        conn.execute("INSERT INTO notices(id,owner,profile,kind,conversation,created,expires,activity_key) VALUES(?,?,?,?,?,?,?,?)",
                     ('evt-1', 'owner', 'default', 'working', 'chat-1', now, now + 300, 'act-1'))
        row = conn.execute("SELECT * FROM notices WHERE id='evt-1'").fetchone()
        observers.ended(mobile, conn, row, now)
        assert conn.execute("SELECT COUNT(*) FROM notices WHERE kind='activity_end'").fetchone()[0] == 0


def test_ended_activity_end_created_when_unmuted(mute_env, monkeypatch):
    mobile, mutes, cfg, _ = mute_env
    observers = _load('observers')
    monkeypatch.setitem(sys.modules, 'beacon_mobile', mobile)
    monkeypatch.setitem(sys.modules, 'beacon_chat_mutes', mutes)
    now = time.time()
    with mobile.connect() as conn:
        conn.execute("INSERT INTO notices(id,owner,profile,kind,conversation,created,expires,activity_key) VALUES(?,?,?,?,?,?,?,?)",
                     ('evt-1', 'owner', 'default', 'working', 'chat-1', now, now + 300, 'act-1'))
        row = conn.execute("SELECT * FROM notices WHERE id='evt-1'").fetchone()
        observers.ended(mobile, conn, row, now)
        assert conn.execute("SELECT COUNT(*) FROM notices WHERE kind='activity_end'").fetchone()[0] == 1


@pytest.mark.parametrize('kind', ['approval', 'clarify'])
def test_safety_end_survives_mute_insert_poll_detail_and_push(client_env, monkeypatch, kind):
    api, client, cfg, _ = client_env
    cfg['firebase_credentials'] = 'fixture-private-file'
    _register_push(client)
    now = time.time()
    event = 'human-' + kind
    with api.mobile.connect() as conn:
        conn.execute("INSERT INTO notices(id,owner,profile,kind,conversation,created,expires,activity_key) VALUES(?,?,?,?,?,?,?,?)",
                     (event, 'owner', 'default', kind, 'chat-1', now, now + 300, 'act-' + kind))
    client.put('/api/plugins/beacon/mobile/chats/mute',
               json={'profile': 'default', 'conversation_id': 'chat-1', 'duration': 'until_on'})

    with api.mobile.connect() as conn:
        row = conn.execute('SELECT * FROM notices WHERE id=?', (event,)).fetchone()
        sys.modules['beacon_observers'].ended(api.mobile, conn, row, now)
        ended = conn.execute('SELECT * FROM notices WHERE id=?', ('settled-' + event,)).fetchone()
        assert ended is not None

    end_id = 'settled-' + event
    detail = client.get('/api/plugins/beacon/mobile/notifications/events/' + end_id + '?profile=default')
    assert detail.status_code == 200, detail.text
    polled = client.get('/api/plugins/beacon/mobile/notifications/events?profile=default&after=0')
    assert polled.status_code == 200, polled.text
    assert end_id in {e['event_id'] for e in polled.json()['events']}
    sent = []
    _fake_firebase(monkeypatch, sent)

    api.push('owner', 'default')

    assert end_id in {message['data']['event_id'] for message in sent}


# ---- Suppression at poll/push time ------------------------------------------------


def test_poll_filters_muted_routine_notices(client_env):
    api, client, cfg, tmp_path = client_env
    now = time.time()
    with api.mobile.connect() as conn:
        conn.execute("INSERT INTO notices(id,owner,profile,kind,conversation,created,expires) VALUES(?,?,?,?,?,?,?)",
                     ('evt-routine', 'owner', 'default', 'completion', 'chat-1', now, now + 86400))
        conn.execute("INSERT INTO notices(id,owner,profile,kind,conversation,created,expires) VALUES(?,?,?,?,?,?,?)",
                     ('evt-safety', 'owner', 'default', 'approval', 'chat-1', now, now + 86400))
    client.put('/api/plugins/beacon/mobile/chats/mute',
               json={'profile': 'default', 'conversation_id': 'chat-1', 'duration': 'until_on'})
    r = client.get('/api/plugins/beacon/mobile/notifications/events?profile=default&after=0')
    assert r.status_code == 200, r.text
    events = r.json()['events']
    kinds = {e['kind'] for e in events}
    assert 'completion' not in kinds
    assert 'approval' in kinds


def test_poll_unmuted_chat_shows_routine_notices(client_env):
    api, client, cfg, tmp_path = client_env
    now = time.time()
    with api.mobile.connect() as conn:
        conn.execute("INSERT INTO notices(id,owner,profile,kind,conversation,created,expires) VALUES(?,?,?,?,?,?,?)",
                     ('evt-routine', 'owner', 'default', 'completion', 'chat-1', now, now + 86400))
    r = client.get('/api/plugins/beacon/mobile/notifications/events?profile=default&after=0')
    assert r.status_code == 200, r.text
    kinds = {e['kind'] for e in r.json()['events']}
    assert 'completion' in kinds


def test_poll_other_profile_unaffected(client_env):
    api, client, cfg, tmp_path = client_env
    now = time.time()
    with api.mobile.connect() as conn:
        conn.execute("INSERT INTO notices(id,owner,profile,kind,conversation,created,expires) VALUES(?,?,?,?,?,?,?)",
                     ('evt-default', 'owner', 'default', 'completion', 'chat-1', now, now + 86400))
        conn.execute("INSERT INTO notices(id,owner,profile,kind,conversation,created,expires) VALUES(?,?,?,?,?,?,?)",
                     ('evt-work', 'owner', 'work', 'completion', 'chat-1', now, now + 86400))
    client.put('/api/plugins/beacon/mobile/chats/mute',
               json={'profile': 'default', 'conversation_id': 'chat-1', 'duration': 'until_on'})
    r = client.get('/api/plugins/beacon/mobile/notifications/events?profile=work&after=0')
    assert r.status_code == 200, r.text
    kinds = {e['kind'] for e in r.json()['events']}
    assert 'completion' in kinds


def test_mute_expiry_restores_visibility(client_env):
    api, client, cfg, tmp_path = client_env
    now = time.time()
    with api.mobile.connect() as conn:
        conn.execute("INSERT INTO chat_mutes(owner,profile,conversation,expires) VALUES(?,?,?,?)",
                     ('owner', 'default', 'chat-1', now - 10))
        conn.execute("INSERT INTO notices(id,owner,profile,kind,conversation,created,expires) VALUES(?,?,?,?,?,?,?)",
                     ('evt-1', 'owner', 'default', 'completion', 'chat-1', now, now + 86400))
    r = client.get('/api/plugins/beacon/mobile/notifications/events?profile=default&after=0')
    assert r.status_code == 200, r.text
    kinds = {e['kind'] for e in r.json()['events']}
    assert 'completion' in kinds


# ---- Hook-process loading and compression lineage -------------------------------


def test_hook_process_loads_mutes_without_dashboard(mute_env, monkeypatch):
    mobile, mutes, cfg, _ = mute_env
    observers = _load('observers')
    monkeypatch.delitem(sys.modules, 'beacon_chat_mutes', raising=False)
    mutes.set_mute(mobile, 'owner', 'default', 'chat-1', None)

    observers._store_completion(mobile, 'owner', 'default', 'chat-1', 'turn-1', 'completion', '', '', '', '')

    with mobile.connect() as conn:
        assert conn.execute("SELECT COUNT(*) FROM notices WHERE conversation='chat-1'").fetchone()[0] == 0


def test_hook_process_loader_failure_fails_open(mute_env, monkeypatch):
    mobile, mutes, cfg, _ = mute_env
    observers = _load('observers')
    monkeypatch.setattr(mobile, '_CHAT_MUTES', None)
    monkeypatch.delitem(sys.modules, 'beacon_chat_mutes', raising=False)

    def unavailable(*args):
        raise OSError('synthetic helper load failure')

    monkeypatch.setattr(mobile.importlib.util, 'spec_from_file_location', unavailable)
    assert mobile.chat_mutes() is None
    observers._store_completion(mobile, 'owner', 'default', 'chat-1', 'turn-1', 'completion', '', '', '', '')

    with mobile.connect() as conn:
        assert conn.execute("SELECT COUNT(*) FROM notices WHERE conversation='chat-1'").fetchone()[0] == 1


def _lineage(monkeypatch, native, stored='saved-chat', continued='compressed-chat'):
    monkeypatch.setattr(native, 'continues_chat',
                        lambda profile, left, right: profile == 'default' and left == stored and right == continued,
                        raising=False)


@pytest.mark.parametrize('muted_id,notice_id', [('saved-chat', 'compressed-chat'),
                                                ('compressed-chat', 'saved-chat')])
def test_compression_aliases_share_one_mute(mute_env, monkeypatch, muted_id, notice_id):
    mobile, mutes, cfg, _ = mute_env
    native = SimpleNamespace()
    monkeypatch.setitem(sys.modules, 'beacon_native', native)
    _lineage(monkeypatch, native)
    mutes.set_mute(mobile, 'owner', 'default', muted_id, None)

    with mobile.connect() as conn:
        assert mutes.is_muted(conn, 'owner', 'default', notice_id, 'completion') is True


def test_compression_alias_does_not_mute_an_unrelated_branch(mute_env, monkeypatch):
    mobile, mutes, cfg, _ = mute_env
    native = SimpleNamespace()
    monkeypatch.setitem(sys.modules, 'beacon_native', native)
    _lineage(monkeypatch, native)
    mutes.set_mute(mobile, 'owner', 'default', 'saved-chat', None)

    with mobile.connect() as conn:
        assert mutes.is_muted(conn, 'owner', 'default', 'helper-chat', 'completion') is False


def test_lineage_failure_fails_open_but_keeps_direct_match(mute_env, monkeypatch):
    mobile, mutes, cfg, _ = mute_env

    def unavailable(*args):
        raise RuntimeError('synthetic lineage failure')

    monkeypatch.setitem(sys.modules, 'beacon_native', SimpleNamespace(continues_chat=unavailable))
    mutes.set_mute(mobile, 'owner', 'default', 'saved-chat', None)
    with mobile.connect() as conn:
        assert mutes.is_muted(conn, 'owner', 'default', 'compressed-chat', 'completion') is False
        assert mutes.is_muted(conn, 'owner', 'default', 'saved-chat', 'completion') is True


def test_poll_filters_compressed_alias_and_preserves_other_chats(client_env, monkeypatch):
    api, client, cfg, _ = client_env
    _lineage(monkeypatch, api.native)
    now = time.time()
    with api.mobile.connect() as conn:
        for event, conversation in [('evt-alias', 'compressed-chat'), ('evt-open', 'other-chat')]:
            conn.execute("INSERT INTO notices(id,owner,profile,kind,conversation,created,expires) VALUES(?,?,?,?,?,?,?)",
                         (event, 'owner', 'default', 'completion', conversation, now, now + 86400))
    client.put('/api/plugins/beacon/mobile/chats/mute',
               json={'profile': 'default', 'conversation_id': 'saved-chat', 'duration': 'until_on'})

    r = client.get('/api/plugins/beacon/mobile/notifications/events?profile=default&after=0')

    assert r.status_code == 200, r.text
    assert {e['event_id'] for e in r.json()['events']} == {'evt-open'}


def test_poll_does_not_starve_unmuted_chat_behind_muted_backlog(client_env, monkeypatch):
    api, client, cfg, _ = client_env
    monkeypatch.setattr(api.native, 'continues_chat', lambda *args: False)
    now = time.time()
    with api.mobile.connect() as conn:
        for index in range(100):
            conn.execute("INSERT INTO notices(id,owner,profile,kind,conversation,created,expires) VALUES(?,?,?,?,?,?,?)",
                         (f'muted-{index:03d}', 'owner', 'default', 'completion', 'chat-muted', now + index, now + 86400))
        conn.execute("INSERT INTO notices(id,owner,profile,kind,conversation,created,expires) VALUES(?,?,?,?,?,?,?)",
                     ('evt-after-backlog', 'owner', 'default', 'completion', 'chat-open', now + 100, now + 86400))
    client.put('/api/plugins/beacon/mobile/chats/mute',
               json={'profile': 'default', 'conversation_id': 'chat-muted', 'duration': 'until_on'})

    r = client.get('/api/plugins/beacon/mobile/notifications/events?profile=default&after=0')

    assert r.status_code == 200, r.text
    assert {e['event_id'] for e in r.json()['events']} == {'evt-after-backlog'}


def test_detail_hides_muted_routine_but_not_safety_notices(client_env):
    api, client, cfg, _ = client_env
    now = time.time()
    with api.mobile.connect() as conn:
        for event, kind in [('evt-routine-detail', 'completion'), ('evt-safety-detail', 'approval')]:
            conn.execute("INSERT INTO notices(id,owner,profile,kind,conversation,created,expires) VALUES(?,?,?,?,?,?,?)",
                         (event, 'owner', 'default', kind, 'chat-1', now, now + 86400))
    client.put('/api/plugins/beacon/mobile/chats/mute',
               json={'profile': 'default', 'conversation_id': 'chat-1', 'duration': 'until_on'})

    routine = client.get('/api/plugins/beacon/mobile/notifications/events/evt-routine-detail?profile=default')
    safety = client.get('/api/plugins/beacon/mobile/notifications/events/evt-safety-detail?profile=default')

    assert routine.status_code == 404
    assert safety.status_code == 200, safety.text


@pytest.mark.parametrize('kind', ['approval', 'clarify', 'incoming_call', 'test'])
def test_poll_safety_notices_reach_a_muted_chat(client_env, kind):
    api, client, cfg, _ = client_env
    now = time.time()
    with api.mobile.connect() as conn:
        conn.execute("INSERT INTO notices(id,owner,profile,kind,conversation,created,expires) VALUES(?,?,?,?,?,?,?)",
                     ('evt-safety-' + kind, 'owner', 'default', kind, 'chat-1', now, now + 86400))
    client.put('/api/plugins/beacon/mobile/chats/mute',
               json={'profile': 'default', 'conversation_id': 'chat-1', 'duration': 'until_on'})

    r = client.get('/api/plugins/beacon/mobile/notifications/events?profile=default&after=0')

    assert r.status_code == 200, r.text
    assert kind in {e['kind'] for e in r.json()['events']}


# ---- Phone push ----------------------------------------------------------------


def _register_push(client):
    device = client.post('/api/plugins/beacon/devices/link',
                         json={'device_name': 'Synthetic phone'}).json()['device_id']
    response = client.post('/api/plugins/beacon/mobile/notifications/targets',
                           json={'id': 'mute-phone', 'token': 'synthetic-token-' + 'x' * 24, 'profile': 'default'},
                           headers={'x-beacon-device-id': device})
    assert response.status_code == 200, response.text


def _fake_firebase(monkeypatch, sent):
    messaging = SimpleNamespace(Message=lambda **kwargs: kwargs, AndroidConfig=lambda **kwargs: kwargs,
                                send=lambda message, app=None: sent.append(message))
    monkeypatch.setitem(sys.modules, 'firebase_admin', SimpleNamespace(
        get_app=lambda name: object(), credentials=SimpleNamespace(), messaging=messaging))


@pytest.mark.parametrize('safety_kind', ['approval', 'clarify', 'incoming_call', 'test'])
def test_push_suppresses_compressed_alias_but_not_safety(client_env, monkeypatch, safety_kind):
    api, client, cfg, _ = client_env
    cfg['firebase_credentials'] = 'fixture-private-file'
    _register_push(client)
    _lineage(monkeypatch, api.native)
    now = time.time()
    with api.mobile.connect() as conn:
        for event, kind in [('evt-push-routine', 'completion'), ('evt-push-safety', safety_kind)]:
            conn.execute("INSERT INTO notices(id,owner,profile,kind,conversation,created,expires) VALUES(?,?,?,?,?,?,?)",
                         (event, 'owner', 'default', kind, 'compressed-chat', now, now + 86400))
    client.put('/api/plugins/beacon/mobile/chats/mute',
               json={'profile': 'default', 'conversation_id': 'saved-chat', 'duration': 'until_on'})
    sent = []
    _fake_firebase(monkeypatch, sent)

    api.push('owner', 'default')

    assert {message['data']['event_id'] for message in sent} == {'evt-push-safety'}


def test_push_does_not_starve_unmuted_chat_behind_muted_backlog(client_env, monkeypatch):
    api, client, cfg, _ = client_env
    cfg['firebase_credentials'] = 'fixture-private-file'
    _register_push(client)
    monkeypatch.setattr(api.native, 'continues_chat', lambda *args: False)
    now = time.time()
    with api.mobile.connect() as conn:
        for index in range(65):
            conn.execute("INSERT INTO notices(id,owner,profile,kind,conversation,created,expires) VALUES(?,?,?,?,?,?,?)",
                         (f'muted-{index:03d}', 'owner', 'default', 'completion', 'chat-muted', now + index, now + 86400))
        conn.execute("INSERT INTO notices(id,owner,profile,kind,conversation,created,expires) VALUES(?,?,?,?,?,?,?)",
                     ('evt-after-backlog', 'owner', 'default', 'completion', 'chat-open', now + 100, now + 86400))
    client.put('/api/plugins/beacon/mobile/chats/mute',
               json={'profile': 'default', 'conversation_id': 'chat-muted', 'duration': 'until_on'})
    sent = []
    _fake_firebase(monkeypatch, sent)

    api.push('owner', 'default')

    assert 'evt-after-backlog' in {message['data']['event_id'] for message in sent}
    with api.mobile.connect() as conn:
        pending = conn.execute("SELECT COUNT(*) FROM notices WHERE conversation='chat-muted' AND push='pending'").fetchone()[0]
        assert pending == 0
    statements = []
    with api.mobile.connect() as conn:
        conn.set_trace_callback(statements.append)
    api.push('owner', 'default')
    with api.mobile.connect() as conn:
        conn.set_trace_callback(None)
    reads = [sql for sql in statements if sql.startswith('SELECT * FROM notices WHERE owner=')
             and "push='pending' AND state='pending'" in sql]
    assert len(reads) == 1
