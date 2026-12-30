import json
import sqlite3
import sys
import time
from contextlib import nullcontext
from pathlib import Path
from types import SimpleNamespace

import pytest

from test_agent_phone_approvals import load_approvals
from test_agent_phone_tools import load
from test_mobile import harness  # noqa: F401  (fixture)
from test_push_payload import push, register


def prepare(api, tmp_path, monkeypatch):
    approvals = load_approvals()
    tasks = load('phonedriver_mobile', 'test_beacon_mobile_task_done')
    monkeypatch.setattr(tasks, 'threading', SimpleNamespace(Thread=lambda *a, **k: SimpleNamespace(start=lambda: None)))
    folder = tmp_path / 'phone'
    store = tasks.Tasks(folder, 'owner', 'basic', 'default', approvals)
    return approvals, tasks, folder, store


def test_started_at_is_recorded_at_admission_and_kept_through_progress(tmp_path, monkeypatch):
    tasks = load('phonedriver_mobile', 'test_beacon_mobile_task_started')
    approvals = SimpleNamespace(holder_tag=lambda: 'live', _holder_alive=lambda _: True)
    store = tasks.Tasks(tmp_path, 'owner', 'basic', 'default', approvals)
    monkeypatch.setattr(tasks, 'threading', SimpleNamespace(Thread=lambda *a, **k: SimpleNamespace(start=lambda: None)))
    now = int(time.time())
    monkeypatch.setattr(tasks.time, 'time', lambda: float(now))
    task_id = f'{now * 1000}-started'

    admitted = store.submit(task_id, 'one', lambda: None, lambda *args: None, 180)
    store.update(task_id, 'completed', 3, None)
    finished = store.latest()

    assert admitted['started_at'] == now
    assert finished['id'] == task_id and finished['state'] == 'completed' and finished['steps'] == 3
    assert finished['started_at'] == now
    assert store.by_id(task_id)['started_at'] == now


def test_an_older_task_database_gains_started_at_without_losing_its_old_rows(tmp_path, monkeypatch):
    tasks = load('phonedriver_mobile', 'test_beacon_mobile_task_migrate')
    approvals = SimpleNamespace(holder_tag=lambda: 'live', _holder_alive=lambda _: True)
    store = tasks.Tasks(tmp_path, 'owner', 'basic', 'default', approvals)
    store.path.parent.mkdir(parents=True, exist_ok=True)
    scope = store.scope
    now_ms = int(time.time() * 1000)
    with sqlite3.connect(store.path) as db:
        db.execute('CREATE TABLE tasks (scope BLOB, id TEXT, digest BLOB, created INTEGER, holder TEXT, deadline REAL, '
                   'state TEXT, steps INTEGER, message TEXT, PRIMARY KEY(scope,id))')
        db.execute('INSERT INTO tasks VALUES (?,?,?,?,?,?,?,?,?)',
                   (scope, f'{now_ms - 1000}-old', b'digest', now_ms - 1000, 'dead', time.time() - 1, 'completed', 2, None))
    monkeypatch.setattr(tasks, 'threading', SimpleNamespace(Thread=lambda *a, **k: SimpleNamespace(start=lambda: None)))
    monkeypatch.setattr(tasks.time, 'time', lambda: now_ms / 1000)

    assert store.latest()['steps'] == 2
    store.submit(f'{now_ms}-new', 'new', lambda: None, lambda *args: None, 180)
    with sqlite3.connect(store.path) as db:
        columns = [row[1] for row in db.execute('PRAGMA table_info(tasks)')]
        old = db.execute('SELECT steps, state, started_at FROM tasks WHERE id=?', (f'{now_ms - 1000}-old',)).fetchone()
        fresh = db.execute('SELECT started_at FROM tasks WHERE id=?', (f'{now_ms}-new',)).fetchone()

    assert 'started_at' in columns
    assert old == (2, 'completed', None)
    assert fresh == (now_ms // 1000,)


def test_cancelling_a_running_task_on_an_old_database_migrates_before_the_first_read(tmp_path):
    tasks = load('phonedriver_mobile', 'test_beacon_mobile_task_cancel_migrate')
    approvals = SimpleNamespace(holder_tag=lambda: 'live', _holder_alive=lambda _: True)
    store = tasks.Tasks(tmp_path, 'owner', 'basic', 'default', approvals)
    store.path.parent.mkdir(parents=True, exist_ok=True)
    now_ms = int(time.time() * 1000)
    task_id = f'{now_ms - 2000}-running'
    with sqlite3.connect(store.path) as db:
        db.execute('CREATE TABLE tasks (scope BLOB, id TEXT, digest BLOB, created INTEGER, holder TEXT, deadline REAL, '
                   'state TEXT, steps INTEGER, message TEXT, PRIMARY KEY(scope,id))')
        db.execute('INSERT INTO tasks VALUES (?,?,?,?,?,?,?,?,?)',
                   (store.scope, task_id, b'digest', now_ms - 2000, 'live', time.time() + 180, 'running', 1, None))

    first = store.cancel(task_id)  # cancel is the first task call on the upgraded database

    assert first == {'id': task_id, 'state': 'cancelled', 'steps': 1, 'message': 'The phone task was stopped.'}
    with sqlite3.connect(store.path) as db:
        row = db.execute('SELECT state, message FROM tasks WHERE id=?', (task_id,)).fetchone()
        columns = [row[1] for row in db.execute('PRAGMA table_info(tasks)')]
    assert row == ('cancelled', 'The phone task was stopped.') and 'started_at' in columns


def test_a_terminal_task_writes_exactly_one_idempotent_notice(harness, tmp_path, monkeypatch):
    api, client, _, _, _ = harness
    approvals, tasks, folder, store = prepare(api, tmp_path, monkeypatch)
    monkeypatch.setattr(tasks.time, 'time', lambda: 1_800_000_000.0)
    task_id = f'{1_800_000_000_000}-done'
    store.submit(task_id, 'open it', lambda: None, lambda *args: None, 180)

    store.update(task_id, 'completed', 4, None)
    store.update(task_id, 'completed', 4, None)
    first = store.by_id(task_id)
    store.update(task_id, 'failed', 4, 'stopped after')

    with api.mobile.connect() as conn:
        rows = [dict(row) for row in conn.execute(
            'SELECT id,kind,profile,reason,activity_key,conversation FROM notices WHERE kind=?', (approvals.TASK_DONE_KIND,))]
    assert len(rows) == 1
    assert rows[0]['profile'] == 'default' and rows[0]['reason'] == 'completed'
    assert rows[0]['activity_key'] == 'agent_phone_task:' + task_id
    assert rows[0]['conversation'].startswith('agent-phone-task-')
    assert first['state'] == 'completed' and first['steps'] == 4


def test_an_owners_stop_does_not_notify_but_a_failed_task_does(harness, tmp_path, monkeypatch):
    api, client, _, _, _ = harness
    approvals, tasks, folder, store = prepare(api, tmp_path, monkeypatch)
    monkeypatch.setattr(tasks.time, 'time', lambda: 1_800_000_001.0)
    cancelled = f'{1_800_000_001_000}-cancel'
    failed = f'{1_800_000_001_500}-fail'
    store.submit(cancelled, 'first', lambda: None, lambda *args: None, 180)
    store.cancel(cancelled)
    store.submit(failed, 'second', lambda: None, lambda *args: None, 180)
    store.update(failed, 'failed', 0, 'The phone task was interrupted.')

    with api.mobile.connect() as conn:
        rows = conn.execute('SELECT reason,activity_key FROM notices WHERE kind=? ORDER BY seq',
                            (approvals.TASK_DONE_KIND,)).fetchall()
    assert [(row['reason'], row['activity_key']) for row in rows] == [('failed', 'agent_phone_task:' + failed)]


@pytest.mark.parametrize('reader', ['page', 'watcher'])
def test_246_a_task_whose_worker_died_tells_the_owner_once(harness, tmp_path, monkeypatch, reader):
    """Hermes restarts mid-task: the row said "running" until somebody opened the page, which then marked it failed in silence.
    The dashboard's own watcher now finds it within seconds, with nobody looking, and either reader says it once."""
    api, client, _, _, _ = harness
    apimod = sys.modules['beacon_agent_phone_api']
    approvals, tasks = apimod.sibling('agent_phone_approvals'), apimod.sibling('phonedriver_mobile')
    monkeypatch.setattr(tasks, 'threading', SimpleNamespace(Thread=lambda *a, **k: SimpleNamespace(start=lambda: None)))
    folder = tmp_path / 'phone'
    store = tasks.Tasks(folder, 'owner', 'basic', 'default', approvals)
    task_id = f'{int(time.time() * 1000)}-lost'
    store.submit(task_id, 'open it', lambda: None, lambda *args: None, 180)
    store.update(task_id, 'running', 3)
    pointer = api.mobile.home() / 'plugin-data' / 'beacon' / 'agent-phone.json'
    pointer.parent.mkdir(parents=True, exist_ok=True)
    pointer.write_text(json.dumps({'folder': str(folder), 'profile': 'default'}), encoding='utf-8')
    monkeypatch.setattr(api.mobile, 'settings', lambda profile=None: {'owner_id': 'owner', 'owner_provider': 'basic'})

    def notices():
        with api.mobile.connect() as conn:
            return [tuple(row) for row in conn.execute('SELECT reason,activity_key FROM notices WHERE kind=?', (approvals.TASK_DONE_KIND,))]
    apimod.sweep_approvals()
    assert notices() == [] and store.latest()['state'] == 'running'  # its worker lives: nothing to say

    monkeypatch.setattr(approvals, '_holder_alive', lambda holder: False)
    read = store.latest if reader == 'page' else apimod.sweep_approvals
    read()
    read()
    assert notices() == [('failed', 'agent_phone_task:' + task_id)]
    detail = apimod.task_done_summary(api.mobile.home(), 'owner', 'basic', 'default', notices()[0][1])
    assert (detail['state'], detail['steps'], detail['message']) == ('failed', 3, 'The phone task was interrupted.')


@pytest.mark.parametrize('late,said', [(3500, 1), (3700, 0)])
def test_246_a_task_found_dead_long_after_its_limit_is_no_news(harness, tmp_path, monkeypatch, late, said):
    api, client, _, _, _ = harness
    approvals, tasks, folder, store = prepare(api, tmp_path, monkeypatch)
    now = time.time()
    store.submit(f'{int(now * 1000)}-old', 'open it', lambda: None, lambda *args: None, 180)
    monkeypatch.setattr(tasks, 'time', SimpleNamespace(time=lambda: now + 180 + late))
    assert store.latest()['state'] == 'failed'
    with api.mobile.connect() as conn:
        assert conn.execute('SELECT count(*) FROM notices WHERE kind=?', (approvals.TASK_DONE_KIND,)).fetchone()[0] == said


def test_246_stopping_a_task_whose_worker_died_stays_silent(harness, tmp_path, monkeypatch):
    api, client, _, _, _ = harness
    approvals, tasks, folder, store = prepare(api, tmp_path, monkeypatch)
    task_id = f'{int(time.time() * 1000)}-stop'
    store.submit(task_id, 'open it', lambda: None, lambda *args: None, 180)
    monkeypatch.setattr(approvals, '_holder_alive', lambda holder: False)
    assert store.cancel(task_id)['state'] == 'failed'  # the owner's own tap shows it on the page
    store.latest()
    with api.mobile.connect() as conn:
        assert conn.execute('SELECT count(*) FROM notices WHERE kind=?', (approvals.TASK_DONE_KIND,)).fetchone()[0] == 0


def test_task_detail_keeps_the_single_preview_notice_wire_built():
    source = (Path(__file__).resolve().parents[1] / 'dashboard/plugin_api.py').read_text(encoding='utf-8')
    start = source.index("if row['kind']=='agent_phone_task_done':")
    end = source.index("if row['kind']=='task_result':", start)
    assert "result['preview']=" not in source[start:end]


def test_task_detail_reads_the_summary_and_push_carries_no_content(harness, tmp_path, monkeypatch):
    api, client, _, _, _ = harness
    approvals, tasks, folder, store = prepare(api, tmp_path, monkeypatch)
    task_id = f'{int(time.time() * 1000)}-detail'
    store.submit(task_id, 'open it', lambda: None, lambda *args: None, 180)
    store.update(task_id, 'completed', 5, None)
    pointer = tmp_path / 'plugin-data' / 'beacon'
    pointer.mkdir(parents=True, exist_ok=True)
    (pointer / 'agent-phone.json').write_text(json.dumps({'folder': str(folder), 'profile': 'default'}), encoding='utf-8')
    avd = folder / 'home' / 'avd' / 'beacon_agent_phone.avd'
    avd.mkdir(parents=True, exist_ok=True)
    (avd / 'config.ini').write_text('', encoding='utf-8')
    with api.mobile.connect() as conn:
        notice = conn.execute('SELECT id FROM notices WHERE kind=?', (approvals.TASK_DONE_KIND,)).fetchone()['id']

    detail = client.get(f'/api/plugins/beacon/mobile/notifications/events/{notice}')

    assert detail.status_code == 200, detail.text
    assert detail.json()['task'] == {'id': task_id, 'state': 'completed', 'steps': 5, 'started_at': detail.json()['task']['started_at']}
    assert 'agent_phone_task' not in json.dumps(detail.json()['preview'])
    register(harness)
    sent = []
    push(api, monkeypatch, sent)
    assert len(sent) == 1
    data = sent[0]['data']
    assert data['kind'] == approvals.TASK_DONE_KIND
    assert 'title' not in data and 'body' not in data
    assert data['activity_ref'] == 'agent_phone_task:' + task_id


def test_tool_count_counts_only_this_turns_assistant_calls_and_caps_at_ten(harness):
    activity = harness[0].activity
    seen = []

    class Rows:
        def __init__(self, rows=None, fail=False):
            self.rows, self.fail = rows, fail

        def get_messages(self, conversation, after_id=None):
            seen.append((conversation, after_id))
            if self.fail:
                raise RuntimeError('unreadable')
            return self.rows

    def native(db):
        return SimpleNamespace(profile_db=lambda opts: nullcontext(db))

    rows = [
        {'role': 'assistant', 'tool_calls': ['a', 'b']},
        {'role': 'tool'},
        {'role': 'assistant', 'tool_calls': ['c']},
        {'role': 'user'},
        {'role': 'assistant', 'tool_calls': ['d']},
    ]
    assert activity.tool_count(native(Rows(rows)), 'default', 'chat', 7) == 3
    assert seen == [('chat', 7)]
    assert activity.tool_count(native(Rows(rows)), 'default', 'chat', '7') == 3
    assert activity.tool_count(native(Rows([{'role': 'assistant', 'tool_calls': list(range(12))}])), 'default', 'chat', 7) == 10
    assert activity.tool_count(native(Rows([{'role': 'assistant', 'tool_calls': 'nope'}, 'bad', {'role': 'assistant', 'tool_calls': ['a']}])), 'default', 'chat', 7) == 1
    assert activity.tool_count(native(None), 'default', 'chat', 7) is None
    assert activity.tool_count(native(Rows(fail=True)), 'default', 'chat', 7) is None
    for turn in (None, True, False, 0, -1, '', '  ', 'abc', 1.5):
        seen.clear()
        assert activity.tool_count(native(Rows(rows)), 'default', 'chat', turn) is None
        assert seen == []
    assert activity.tool_count(native(Rows(rows)), 'default', '', 7) is None


def test_a_request_answers_with_the_tools_of_its_chats_running_turn(harness, monkeypatch):
    api, client, _, _, _ = harness
    seen = []

    def count(native, profile, conversation, turn_id):
        seen.append((conversation, turn_id))
        return 3

    monkeypatch.setattr(api.activity, 'tool_count', count)
    now = time.time()
    with api.mobile.connect() as conn:
        for notice, kind, conversation, turn, state in (('native-turn', 'working', 'chat', '7', 'pending'), ('human-ask', 'approval', 'chat', '', 'pending'),
                                                        ('native-old', 'working', 'other', '4', 'settled'), ('human-alone', 'clarify', 'other', '', 'pending')):
            conn.execute('INSERT INTO notices(id,owner,profile,kind,conversation,created,expires,turn_id,state) VALUES(?,?,?,?,?,?,?,?,?)',
                         (notice, 'owner', 'default', kind, conversation, now, now + 600, turn, state))

    asked = client.get('/api/plugins/beacon/mobile/notifications/events/human-ask').json()
    assert asked['tool_count'] == 3 and seen == [('chat', '7')] and 'turn_id' not in asked
    seen.clear()
    alone = client.get('/api/plugins/beacon/mobile/notifications/events/human-alone').json()
    assert 'tool_count' not in alone and seen == []
