"""Row 300: what was said in the calls of a chat goes when he deletes the chat, and only then. Deleting is final, so every doubt keeps it."""
import json
import sys
import time

import pytest
from test_mobile import harness  # noqa: F401
from test_native_owner_compat import bound, native_creation  # noqa: F401

TABLES = ('calls', 'timeline', 'call_log', 'jobs', 'tool_receipts', 'call_tool_allowances', 'call_updates')
MARK = 'gateway.retired_session.v1.'


@pytest.fixture
def kept(bound):
    """An owned chat with one ended call and all that hangs on it, and an ordinary chat with the same."""
    b = bound
    b.chat = native_creation(b, beacon=False)[3]['session_id']
    b.db.create_session('other-chat', 'desktop', user_id=b.execution)
    b.calls = {chat: add_call(b, chat) for chat in (b.chat, 'other-chat')}
    b.api._forget_until.clear()
    return b


def add_call(b, chat, owner='owner', profile='default', closed=1):
    mobile, now = b.api.mobile, time.time()
    call_id = mobile.reserve(owner, profile, chat)['call_id']
    with mobile.connect() as conn:
        conn.execute("UPDATE calls SET closed=?,status='saved',ended=? WHERE id=?", (closed, now, call_id))
        conn.execute('INSERT INTO timeline VALUES(?,?,?,?)', (call_id, 'spoken', '', json.dumps({'type': 'transcript', 'role': 'user', 'text': 'Synthetic words'})))
        conn.execute("INSERT INTO call_log(id,owner,profile,conversation,created,expires,state,call_id,reason) VALUES(?,?,?,?,?,?,'missed',?,'Synthetic reason')",
                     ('log-' + call_id, owner, profile, chat, now, now, call_id))
        conn.execute("INSERT INTO jobs(id,call_id,owner,profile,stored,request,title,status) VALUES(?,?,?,?,?,?,'Synthetic work','completed')",
                     ('job-' + call_id, call_id, owner, profile, chat, 'req-' + call_id))
        conn.execute('INSERT INTO tool_receipts VALUES(?,?,?,?,?,?,?,?)', (owner, 'basic', profile, call_id, 'r1', '', '{}', now))
        conn.execute('INSERT INTO call_tool_allowances VALUES(?,?,?,?,?,?,?)', (owner, 'basic', profile, call_id, 't1', 'tool', now))
        conn.execute("INSERT INTO call_updates(call_id,seq,type,key,payload,at) VALUES(?,1,'tool','r1','{}',?)", (call_id, now))
    return call_id


def left(b, call_id):
    with b.api.mobile.connect() as conn:
        return [table for table in TABLES if conn.execute(f"SELECT 1 FROM {table} WHERE {'id' if table == 'calls' else 'call_id'}=?", (call_id,)).fetchone()]


def pass_(b): b.api.forget_deleted_chats('owner', 'default')


def test_the_words_of_a_deleted_chats_calls_go_and_every_other_chats_stay(kept):
    b = kept
    foreign = add_call(b, b.chat, owner='somebody')
    pass_(b)
    assert left(b, b.calls[b.chat]) == list(TABLES)
    b.db.delete_session(b.chat)
    pass_(b)
    assert left(b, b.calls[b.chat]) == list(TABLES)  # looked at a moment ago: once an hour
    b.api._forget_until.clear()
    pass_(b)
    assert left(b, b.calls[b.chat]) == []
    assert left(b, b.calls['other-chat']) == list(TABLES) == left(b, foreign)


def test_a_chat_deleted_under_the_id_it_went_on_under_goes_whole(kept):
    b = kept
    continue_chat(b)
    b.db.delete_session('continued')
    pass_(b)
    assert left(b, b.calls[b.chat]) == []


def continue_chat(b):
    """Hermes compressed the chat: it goes on under a second id."""
    from store_fixtures import POLICY_PREFIX, local_receipt
    b.db.create_session('continued', 'desktop', chat_id=b.chat, parent_session_id=b.chat, user_id=b.execution)
    receipt = {**local_receipt(b.db, b.chat), 'lineage': [b.chat, 'continued']}
    b.db._execute_write(lambda conn: conn.execute('UPDATE state_meta SET value=? WHERE key=?', (json.dumps(receipt), POLICY_PREFIX + b.chat)))


def write(b, statement, *values): b.db._execute_write(lambda conn: conn.execute(statement, values))


def deleted(b): b.db.delete_session(b.chat)


def only_its_first_row_gone(b):
    continue_chat(b)
    write(b, 'INSERT INTO state_meta(key,value) VALUES(?,?)', MARK + b.chat, '{}')
    write(b, 'UPDATE sessions SET parent_session_id=NULL')
    write(b, 'DELETE FROM sessions WHERE id=?', b.chat)


def another_store(b, seed):
    """The profile's store is another file now: made new by Hermes, or one from before the chat put back."""
    from store_fixtures import native_handle, open_db
    from contextlib import contextmanager
    (b.home / 'put-back').mkdir()
    other = open_db(b.home / 'put-back' / 'state.db')
    if seed: other.create_session('older-chat', 'desktop', user_id=b.execution)
    @contextmanager
    def profile_db(params, **kwargs): yield native_handle(other)
    b.monkeypatch.setattr(b.server, '_profile_db', profile_db)
    b.opened = other


def unreadable(b):
    deleted(b)
    import sqlite3
    def busy(*args): raise sqlite3.OperationalError('database is locked')
    b.monkeypatch.setattr(b.native, '_store_sql', busy)


def no_answer(b):
    deleted(b)
    b.monkeypatch.setattr(b.native, '_store_sql', lambda *args: None)


def missing_profile(b):
    deleted(b)
    b.monkeypatch.setattr(b.server, '_profile_home', lambda profile: b.home / 'moved-away')
    b.monkeypatch.setattr(b.server, '_profile_db', lambda *args, **kwargs: pytest.fail('a missing store is never opened: Hermes would make one'))


def cleaned_up_by_hermes(b):
    write(b, 'UPDATE sessions SET ended_at=1 WHERE id=?', b.chat)
    assert b.chat in b.db.raw.sessions.delete_empty(media_root=str(b.home))  # a chat with only calls in it has no messages


def running_call(b):
    deleted(b)
    b.running = add_call(b, b.chat, closed=0)


def waiting_job(b):
    deleted(b)
    with b.api.mobile.connect() as conn: conn.execute("UPDATE jobs SET status='watching' WHERE call_id=?", (b.calls[b.chat],))


def ringing_callback(b):
    deleted(b)
    now = time.time()
    with b.api.mobile.connect() as conn:
        conn.execute("INSERT INTO notices(id,owner,profile,kind,conversation,created,expires,job_id) VALUES('ring','owner','default','incoming_call',?,?,?,?)",
                     (b.chat, now, now + 120, 'job-' + b.calls[b.chat]))


def new_store(b): another_store(b, False)
def older_store(b): another_store(b, True)


STORE_DOUBTS = (new_store, older_store, unreadable, no_answer, missing_profile)


@pytest.mark.parametrize('doubt', [
    lambda b: None, continue_chat, only_its_first_row_gone, lambda b: write(b, 'UPDATE sessions SET archived=1 WHERE id=?', b.chat),
    lambda b: write(b, 'DELETE FROM sessions WHERE id=?', b.chat),
    *STORE_DOUBTS,
    cleaned_up_by_hermes, running_call, waiting_job, ringing_callback,
], ids=['still there', 'continued under another id', 'only the first of its rows gone', 'archived', 'no row and no mark', 'a store made new',
        'an old store put back', 'busy', 'cannot tell', 'profile missing', "Hermes' own clean-up", 'a call runs', 'work waits', 'a callback rings'])
def test_every_doubt_keeps_all_of_it(kept, doubt):
    b = kept
    b.db.create_session('sure-chat', 'desktop', user_id=b.execution)
    sure = add_call(b, 'sure-chat')
    b.db.delete_session('sure-chat')
    doubt(b)
    try: pass_(b)
    finally:
        if hasattr(b, 'opened'): b.opened.close()
    assert left(b, b.calls[b.chat]) == list(TABLES) == left(b, b.calls['other-chat'])
    # The doubt is what kept it: about one chat the sure one beside it goes in the same pass, about the store nothing goes.
    assert left(b, sure) == (list(TABLES) if doubt in STORE_DOUBTS else [])


def test_a_renamed_profiles_calls_stay_until_they_are_under_its_new_name(kept):
    b = kept
    renamed = add_call(b, b.chat, profile='new-name')
    b.db.delete_session(b.chat)
    pass_(b)  # each profile's own store answers for its own calls
    assert left(b, renamed) == list(TABLES) and left(b, b.calls[b.chat]) == []


def test_a_read_that_failed_is_said_once_and_tried_again_at_the_next_pass(kept, caplog):
    caplog.set_level('INFO')
    b = kept
    b.db.delete_session(b.chat)
    real = b.native._store_sql
    b.monkeypatch.setattr(b.native, '_store_sql', lambda *args: None)
    pass_(b); pass_(b)
    b.monkeypatch.setattr(b.native, '_store_sql', real)
    pass_(b)
    assert left(b, b.calls[b.chat]) == []
    said = [record.getMessage() for record in caplog.records if 'deleted chats' in record.getMessage()]
    assert said == ['Beacon could not look for deleted chats: LookupError',
                    'Beacon removed the words of 1 calls and 1 call log rows of deleted chats']  # counts, no words


def test_a_long_history_goes_in_batches_pass_by_pass(kept):
    b = kept
    second = add_call(b, b.chat)
    b.monkeypatch.setattr(b.api.mobile, 'HISTORY_RETENTION_CALLS_PER_BATCH', 1)
    b.db.delete_session(b.chat)
    pass_(b)
    assert len([1 for call_id in (b.calls[b.chat], second) if 'timeline' in left(b, call_id)]) == 1
    pass_(b); pass_(b)
    assert left(b, b.calls[b.chat]) == [] == left(b, second)
    assert left(b, b.calls['other-chat']) == list(TABLES)


def test_an_older_calls_login_proof_can_only_be_lost_never_won(kept):
    """prior_call is the proof whose chat an older Beacon's chat is. Without the row it refuses, for everybody."""
    b = kept
    with b.api.mobile.connect() as conn: conn.execute('UPDATE calls SET principal=? WHERE id=?', (b.login, b.calls[b.chat]))
    assert b.api.mobile.prior_call('owner', 'default', b.chat, b.login)
    b.db.delete_session(b.chat)
    pass_(b)
    for owner, login in (('owner', b.login), ('somebody', 'another-login')):
        assert b.api.mobile.prior_call(owner, 'default', b.chat, login) is None


@pytest.mark.parametrize('job', ["status='unknown'", "status='awaiting_admission',parked=1",
                                 "status='awaiting_admission'"], ids=['unconfirmed', 'parked', 'never sent'])
def test_work_that_can_never_settle_holds_no_words_of_a_deleted_chat(kept, job):
    b = kept
    with b.api.mobile.connect() as conn: conn.execute(f'UPDATE jobs SET {job} WHERE call_id=?', (b.calls[b.chat],))
    deleted(b)
    pass_(b)
    assert left(b, b.calls[b.chat]) == [] and left(b, b.calls['other-chat']) == list(TABLES)
