"""Local Hermes schedule notes reach the phone once, with no leaked or duplicated text."""
import json
import sqlite3
import time
from types import SimpleNamespace

import pytest

from store_fixtures import open_db
from test_mobile import harness  # noqa: F401  (harness is a fixture)


@pytest.fixture
def schedule(harness, monkeypatch):
    api, _, cfg, home, _ = harness
    from hermes_cli import profiles

    monkeypatch.setattr(profiles, 'get_profile_dir', lambda profile: home)
    state = SimpleNamespace(api=api, home=home, cfg=cfg, allowed={}, private=set(), verified=[])

    def verify_saved(owner, provider, profile, chat):
        state.verified.append((owner, provider, profile, chat))
        if chat not in state.allowed:
            raise LookupError('Native stored conversation not owned')
        return state.allowed[chat]

    monkeypatch.setattr(api.native, 'verify_saved', verify_saved)
    monkeypatch.setattr(api.activity, 'private_chat', lambda native, profile, chat: chat in state.private)
    state.watch = lambda: api._watch_chat_results('owner', 'basic', 'default')
    getattr(api, '_chat_results', {}).clear()
    yield state
    getattr(api, '_chat_results', {}).clear()


def allow(state, session='chat-1', principal='login-1', user_id='basic:owner'):
    db = open_db(state.home / 'state.db')
    db.create_session(session, 'local', user_id=user_id)
    db.close()
    state.allowed[session] = principal
    return session


def add_session(state, session, user_id='basic:other'):
    db = open_db(state.home / 'state.db')
    db.create_session(session, 'local', user_id=user_id)
    db.close()
    return session


def add_note(state, session, content, *, when=None, note='cron', diagnostic=False, metadata=None):
    number = time.time_ns()
    entry = json.dumps([note, f'agent:main:local:dm:{session}', f'run-{number}'])
    if metadata is None:
        metadata = {'completion_note': [entry], 'presentation': 'notice', 'completion_admission': f'{number:032x}'}
        if diagnostic:
            metadata['notification_category'] = 'diagnostic'
    conn = sqlite3.connect(state.home / 'state.db')
    message_id = conn.execute(
        'INSERT INTO messages(session_id,role,content,timestamp,display_kind,display_metadata) VALUES(?,?,?,?,?,?)',
        (session, 'user', content, time.time() if when is None else when, 'internal_notification', json.dumps(metadata)),
    ).lastrowid
    conn.commit()
    conn.close()
    return message_id


def add_other_notes(state, session, count, *, when):
    entry = json.dumps(['other', f'agent:main:local:dm:{session}', 'run'])
    metadata = json.dumps({'completion_note': [entry], 'presentation': 'notice'})
    conn = sqlite3.connect(state.home / 'state.db')
    try:
        conn.executemany(
            'INSERT INTO messages(session_id,role,content,timestamp,display_kind,display_metadata) VALUES(?,?,?,?,?,?)',
            [(session, 'user', 'old words', when, 'internal_notification', metadata)] * count)
        conn.commit()
    finally:
        conn.close()


def store(state, sql, *values):
    conn = sqlite3.connect(state.home / 'state.db')
    try:
        found = conn.execute(sql, values).fetchall()
        conn.commit()
        return found
    finally:
        conn.close()


def admission(state, message_id):
    return json.loads(store(state, 'SELECT display_metadata FROM messages WHERE id=?', message_id)[0][0])['completion_admission']


def wrapped(name, job_id, body):
    return (f'Cronjob Response: {name}\n(job_id: {job_id})\n-------------\n\n{body}\n\n'
            f'To stop or manage this job, send me a new message (e.g. "stop reminder {name}").')


def set_jobs(state, *jobs):
    folder = state.home / 'cron'
    folder.mkdir(exist_ok=True)
    (folder / 'jobs.json').write_text(json.dumps({'jobs': list(jobs)}), encoding='utf-8')


def set_notify_false(state):
    (state.home / 'config.yaml').write_text('cron:\n  delivery:\n    notify: false\n', encoding='utf-8')


def notices(state, kind=None):
    with state.api.mobile.connect() as conn:
        rows = [dict(row) for row in conn.execute('SELECT * FROM notices ORDER BY seq')]
    return [row for row in rows if kind is None or row['kind'] == kind]


def assert_absent(state, secret):
    root = state.home / 'plugin-data' / 'beacon'
    for name in ('mobile.sqlite', 'mobile.sqlite-wal'):
        path = root / name
        if path.exists():
            assert secret.encode('utf-8') not in path.read_bytes()


def test_a_null_character_in_a_result_holds_back_neither_it_nor_the_next_one(schedule):
    session = allow(schedule)
    add_note(schedule, session, wrapped('Ket\x00tle', 'job-kettle-1', 'ket\x00tle'))
    add_note(schedule, session, wrapped('Pear', 'job-pear-1', 'pear'))

    schedule.watch()

    assert [(row['job_name'], row['reason']) for row in notices(schedule)] == [('Kettle', 'kettle'), ('Pear', 'pear')]


def test_a_result_in_a_chat_no_notice_can_name_does_not_hold_back_the_next_one(schedule):
    add_note(schedule, allow(schedule, 'old:chat.1'), wrapped('Kettle', 'job-kettle-1', 'kettle'))
    add_note(schedule, allow(schedule), wrapped('Pear', 'job-pear-1', 'pear'))

    schedule.watch()

    assert [row['job_name'] for row in notices(schedule)] == ['Pear']


def test_first_look_turns_a_recent_wrapped_result_into_one_schedule_notice(schedule):
    session = allow(schedule)
    message_id = add_note(schedule, session, wrapped('Kettle', 'job-kettle-1', 'kettle'), when=time.time() - 900)

    schedule.watch()

    rows = notices(schedule)
    assert len(rows) == 1
    row = rows[0]
    assert (row['kind'], row['conversation'], row['reason']) == ('task_result', session, 'kettle')
    assert (row['job_name'], row['native_job_id'], row['principal']) == ('Kettle', 'job-kettle-1', 'login-1')
    assert row['job_id'] == f'chat-note-{admission(schedule, message_id)}' and schedule.api.mobile.ID.fullmatch(row['job_id'])
    assert (row['push'], row['quiet']) == ('pending', 0)
    assert schedule.verified == [('owner', 'basic', 'default', session)]


@pytest.mark.parametrize('diagnostic', [False, True])
def test_a_result_told_late_carries_the_time_it_came(schedule, diagnostic):
    """25 Dec: the first look after an update told of a result from 7:44, and the phone's chat list showed 8:42 for that chat."""
    came = time.time() - 900
    add_note(schedule, allow(schedule), 'kettle', when=came, diagnostic=diagnostic)

    schedule.watch()

    row, = notices(schedule)
    assert abs(row['created'] - came) < 1
    assert row['expires'] > time.time() + 80_000, 'it stays readable for a day from now'


@pytest.mark.parametrize('matches, expected', [(1, ('Teatime', 'job-77')), (2, ('', ''))])
def test_an_unwrapped_result_uses_name_and_id_only_for_one_matching_job(schedule, matches, expected):
    session = allow(schedule)
    jobs = [
        {'id': f'job-{77 + index}', 'name': 'Teatime', 'origin': {'platform': 'local', 'chat_id': session}}
        for index in range(matches)
    ]
    jobs.append({'id': 'other-job', 'name': 'Other', 'origin': {'platform': 'local', 'chat_id': 'another-chat'}})
    set_jobs(schedule, *jobs)
    add_note(schedule, session, 'teatime')

    schedule.watch()

    row, = notices(schedule)
    assert row['reason'] == 'teatime'
    assert (row['job_name'], row['native_job_id']) == expected


def test_a_second_pass_and_watcher_restart_do_not_alert_the_same_row_twice(schedule):
    session = allow(schedule)
    add_note(schedule, session, 'teatime')

    schedule.watch()
    schedule.watch()
    assert len(notices(schedule)) == 1

    schedule.api._chat_results.clear()
    schedule.watch()
    assert len(notices(schedule)) == 1


@pytest.mark.parametrize('diagnostic,legacy_marker', [(False, False), (True, False), (True, True)])
def test_a_shortened_chat_copies_the_row_and_nobody_is_told_twice(schedule, diagnostic, legacy_marker):
    session = allow(schedule)
    later = allow(schedule, 'chat-1-continued')
    message = add_note(schedule, session, wrapped('Kettle', 'job-kettle-1', 'kettle'), diagnostic=diagnostic)
    schedule.watch()
    if legacy_marker:
        with schedule.api.mobile.connect() as conn:
            conn.execute("UPDATE meta SET key=? WHERE key LIKE 'completion:owner:default:%'",
                         (f'completion:owner:default:{session}:chat-note-{admission(schedule, message)}',))
    for chat in (session, later):
        store(schedule, 'INSERT INTO messages(session_id,role,content,timestamp,display_kind,display_metadata) '
                        'SELECT ?,role,content,timestamp,display_kind,display_metadata FROM messages WHERE id=1', chat)
        schedule.watch()

    assert [(row['kind'], row['conversation']) for row in notices(schedule)] == [
        ('failure' if diagnostic else 'task_result', session)]


@pytest.mark.parametrize('copies', [40, 2002])
def test_a_result_below_the_copies_of_a_shortened_chat_is_told_after_a_restart(schedule, copies):
    session = allow(schedule)
    for _ in range(3): add_note(schedule, session, 'old words', when=time.time() - 9000, note='other')
    add_note(schedule, session, wrapped('Kettle', 'job-kettle-1', 'kettle'))
    add_other_notes(schedule, session, copies, when=time.time() - 9000)

    schedule.watch()

    assert [row['native_job_id'] for row in notices(schedule)] == ['job-kettle-1']


def test_a_result_after_the_store_lost_its_newest_rows_is_told(schedule):
    session = allow(schedule)
    for _ in range(3):
        add_note(schedule, session, 'Background process finished', note='background-process')
    schedule.watch()
    store(schedule, 'DELETE FROM messages')
    store(schedule, "DELETE FROM sqlite_sequence WHERE name='messages'")
    add_note(schedule, session, wrapped('Kettle', 'job-kettle-1', 'kettle'))

    schedule.watch()

    assert [row['reason'] for row in notices(schedule)] == ['kettle']


def test_an_old_result_from_two_hours_ago_is_never_alerted(schedule):
    session = allow(schedule)
    add_note(schedule, session, wrapped('Kettle', 'job-old', 'old kettle'), when=time.time() - 7200)

    schedule.watch()

    assert notices(schedule) == []


def test_another_owners_chat_is_skipped_after_verify_saved_refuses_it(schedule):
    session = add_session(schedule, 'chat-other')
    add_note(schedule, session, wrapped('Kettle', 'job-other', 'other kettle'))

    schedule.watch()

    assert notices(schedule) == []
    assert schedule.verified == [('owner', 'basic', 'default', 'chat-other')]


def test_a_private_chat_result_keeps_no_words_in_mobile_sqlite(schedule):
    session = allow(schedule, 'chat-private')
    schedule.private.add(session)
    secret = 'SYNTHETIC_PRIVATE_SCHEDULE_WORDS'
    add_note(schedule, session, wrapped('Kettle', 'job-private', secret))

    schedule.watch()

    row, = notices(schedule)
    assert (row['kind'], row['conversation'], row['reason'], row['job_name']) == ('task_result', session, '', 'Kettle')
    assert_absent(schedule, secret)


def test_a_diagnostic_failure_is_a_failure_notice_without_hermes_words(schedule):
    session = allow(schedule)
    secret = 'SYNTHETIC_DIAGNOSTIC_DETAIL_DO_NOT_SHOW'
    add_note(schedule, session, wrapped('Kettle', 'job-fail', secret), diagnostic=True)

    schedule.watch()
    schedule.api._chat_results.clear()
    schedule.watch()

    row, = notices(schedule)
    assert (row['kind'], row['conversation'], row['reason']) == ('failure', session, '')
    assert_absent(schedule, secret)


@pytest.mark.parametrize("private", [False, True])
def test_bot_chat_failure_preview_is_only_available_for_an_ordinary_chat(schedule, private):
    session = allow(schedule)
    if private:
        schedule.private.add(session)
    notice = "⚠️ Cron 'Kettle' failed: its script timed out."
    add_note(schedule, session, wrapped('Kettle', 'job-fail', notice), diagnostic=True)
    schedule.watch()
    row, = notices(schedule, 'failure')
    wire = schedule.api.notice_wire(row, 'owner')
    preview = wire['preview']
    assert preview.get('schedule_failure') == (None if private else notice)
    assert ('Beacon work failed', 'Open Beacon to see what went wrong.') == (wire['title'], wire['body'])
    assert preview['body'] == wire['body']
    assert not wire.get('reason')
    assert schedule.api.notice_preview('failure', row['reason']) == (wire['title'], wire['body'])


def test_notify_false_is_quiet(schedule):
    session = allow(schedule)
    set_notify_false(schedule)
    add_note(schedule, session, wrapped('Kettle', 'job-quiet', 'quiet kettle'))

    schedule.watch()

    row, = notices(schedule)
    assert (row['kind'], row['quiet'], row['push']) == ('task_result', 1, 'pending')


def test_a_muted_chat_result_is_feed_only(schedule):
    session = allow(schedule)
    schedule.api.mobile.chat_mutes().set_mute(schedule.api.mobile, 'owner', 'default', session, None)
    add_note(schedule, session, wrapped('Kettle', 'job-muted', 'muted kettle'))

    schedule.watch()

    row, = notices(schedule)
    assert (row['kind'], row['conversation'], row['push']) == ('task_result', session, 'none')


@pytest.mark.parametrize('first', ['origin', 'phone'])
@pytest.mark.parametrize('muted_first', [False, True])
def test_origin_and_phone_deliveries_without_a_shared_id_keep_both_receipts(schedule, monkeypatch, first, muted_first):
    api = schedule.api
    origin = allow(schedule, 'chat-origin')
    phone = allow(schedule, 'assistant-chat')
    message = wrapped('Kettle', 'job-both', 'Water is ready')
    if muted_first:
        api.mobile.chat_mutes().set_mute(api.mobile, 'owner', 'default', origin if first == 'origin' else phone, None)
    monkeypatch.setattr(api.native, 'post', lambda *args: None)
    monkeypatch.setattr(api.phone_delivery, '_profile_state', lambda: (api.mobile, schedule.cfg, 'default'))

    def deliver_origin():
        add_note(schedule, origin, message)
        schedule.watch()

    def deliver_phone():
        body, job_id, name = api.phone_delivery._strip_cron_header(message)
        return api.phone_delivery._queue_standalone_result(body, job_id, name, 'phone', session_id='run-1')

    for deliver in ((deliver_origin, deliver_phone) if first == 'origin' else (deliver_phone, deliver_origin)):
        deliver()
    api._chat_results.clear()
    schedule.watch()
    deliver_phone()

    rows = notices(schedule, 'task_result')
    order = [origin, phone] if first == 'origin' else [phone, origin]
    assert [(row['conversation'], row['push']) for row in rows] == [
        (order[0], 'none' if muted_first else 'pending'), (order[1], 'pending')]


def test_two_recent_runs_with_the_same_text_both_ring(schedule):
    origin = allow(schedule, 'chat-origin')
    mobile = schedule.api.mobile
    wrapped_result = wrapped('Kettle', 'job-both', 'Water is ready')

    first = mobile.enqueue_task_result('owner', 'default', 'assistant-chat', 'phone-cron-run-1', 'Water is ready',
                                       'login-1', 'job-both', 'Kettle')
    add_note(schedule, origin, wrapped_result)
    schedule.watch()
    schedule.api._chat_results.clear()
    schedule.watch()

    rows = notices(schedule)
    assert [(row['conversation'], row['push']) for row in rows] == [('assistant-chat', 'pending'), (origin, 'pending')]
    assert rows[0]['id'] == first


def test_an_old_phone_notice_does_not_suppress_a_new_origin_result(schedule):
    session = allow(schedule, 'chat-origin')
    old = schedule.api.mobile.enqueue_task_result(
        'owner', 'default', 'assistant-chat', 'phone-cron-old', 'old phone copy', 'login-1', 'job-repeat', 'Kettle')
    with schedule.api.mobile.connect() as conn:
        conn.execute('UPDATE notices SET created=? WHERE id=?', (time.time() - 300, old))
    add_note(schedule, session, wrapped('Kettle', 'job-repeat', 'new origin copy'))

    schedule.watch()

    rows = notices(schedule, 'task_result')
    assert {row['conversation'] for row in rows} == {'assistant-chat', 'chat-origin'}


def test_a_recent_phone_notice_with_different_text_does_not_hide_another_run(schedule):
    origin = allow(schedule, 'chat-origin')
    phone = schedule.api.mobile.enqueue_task_result(
        'owner', 'default', 'assistant-chat', 'phone-cron-previous', "Yesterday's result", 'login-1', 'job-repeat',
        'Kettle')
    add_note(schedule, origin, wrapped('Kettle', 'job-repeat', "Today's result"))
    schedule.watch()

    rows = notices(schedule, 'task_result')
    assert [(row['conversation'], row['reason']) for row in rows] == [
        ('assistant-chat', "Yesterday's result"), (origin, "Today's result")]
    assert rows[0]['id'] == phone


def test_two_results_of_the_same_job_one_minute_apart_both_notify(schedule):
    session = allow(schedule)
    add_note(schedule, session, wrapped('Kettle', 'job-often', 'first kettle'), when=time.time() - 60)
    schedule.watch()
    add_note(schedule, session, wrapped('Kettle', 'job-often', 'second kettle'))

    schedule.watch()

    rows = notices(schedule, 'task_result')
    assert [row['reason'] for row in rows] == ['first kettle', 'second kettle']
    assert {row['native_job_id'] for row in rows} == {'job-often'}
    assert len({row['job_id'] for row in rows}) == 2


def test_two_results_of_the_same_job_in_one_pass_both_notify(schedule):
    session = allow(schedule)
    add_note(schedule, session, wrapped('Kettle', 'job-same-pass', 'first kettle'))
    add_note(schedule, session, wrapped('Kettle', 'job-same-pass', 'second kettle'))

    schedule.watch()

    rows = notices(schedule, 'task_result')
    assert [row['reason'] for row in rows] == ['first kettle', 'second kettle']
    assert len({row['job_id'] for row in rows}) == 2


def test_other_internal_notifications_are_ignored(schedule):
    session = allow(schedule)
    add_note(schedule, session, '[Continuing toward your standing goal]', note='goal-continuation')
    add_note(schedule, session, 'Background process finished', note='background-process')
    add_note(schedule, session, 'No completion identity', metadata={'presentation': 'notice'})

    schedule.watch()

    assert notices(schedule) == []


def test_unchanged_store_costs_no_query(schedule, monkeypatch):
    allow(schedule)
    schedule.watch()
    schedule.watch()  # settle the empty WAL SQLite creates on first read
    calls = []
    real = schedule.api.sqlite3.connect

    def record(*args, **kwargs):
        calls.append(args)
        return real(*args, **kwargs)

    with monkeypatch.context() as scope:
        scope.setattr(schedule.api.sqlite3, 'connect', record)
        schedule.watch()
    assert calls == []


def test_an_older_store_without_note_columns_does_nothing(schedule):
    conn = sqlite3.connect(schedule.home / 'state.db')
    conn.execute('CREATE TABLE messages(id INTEGER PRIMARY KEY, session_id TEXT, content TEXT, timestamp REAL)')
    conn.execute("INSERT INTO messages VALUES(1,'chat-1','teatime',?)", (time.time(),))
    conn.commit()
    conn.close()

    schedule.watch()

    assert notices(schedule) == []


def test_a_long_result_is_cut_to_4000_characters(schedule):
    session = allow(schedule)
    add_note(schedule, session, wrapped('Kettle', 'job-long', 'x' * 4205))

    schedule.watch()

    row, = notices(schedule)
    assert row['reason'] == 'x' * 4000
