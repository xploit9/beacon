"""Row 467: a profile renamed in Hermes keeps everything Beacon stored under its old name, from the first look on.

Hermes' own profile reader runs over a temporary Hermes home, and a rename here is what Hermes' `rename_profile` does to the
files: the folder moves, then the old name goes into the profile's `previous_names`. Nothing touches a real Hermes.
"""
import importlib.util
import json
import logging
import os
import shutil
import sys
import threading
import time
from concurrent.futures import ThreadPoolExecutor
from contextlib import contextmanager
from pathlib import Path
from types import ModuleType, SimpleNamespace

import pytest

ROOT = Path(__file__).resolve().parents[1]
API = '/api/plugins/beacon'


class Beacon:
    """The dashboard's plugin over one temporary Hermes home, with a phone that is signed in as its owner."""

    def __init__(self, api, client, root, principal, execution):
        self.api, self.client, self.root, self.principal, self.execution = api, client, root, principal, execution
        self.mobile = api.mobile

    def __getattr__(self, name):  # beacon.proactive, beacon.native, ...: the module the dashboard loaded
        try: return sys.modules['beacon_' + name]
        except KeyError: raise AttributeError(name) from None

    def make(self, name):
        folder = self.root / 'profiles' / name
        folder.mkdir()
        (folder / 'config.yaml').write_text('model: x\n', encoding='utf-8')
        return folder

    def rename(self, old, new, looks=()):
        """[looks]: the moments of Hermes' rename at which something reads the profile list."""
        from hermes_cli.profile_identity import _record_profile_rename
        from hermes_constants import clear_named_profile_deleted, mark_named_profile_deleted
        was, folder = (self.root / 'profiles' / name for name in (old, new))
        mark_named_profile_deleted(was)  # with a gateway running, Hermes hides the profile while it stops serving it
        if 'hidden' in looks: self.look()
        try: os.rename(was, folder)
        finally: clear_named_profile_deleted(was)
        if 'moved' in looks: self.look()
        _record_profile_rename(folder, old)
        return folder

    def copy(self, name, copy):
        shutil.copytree(self.root / 'profiles' / name, self.root / 'profiles' / copy)  # Hermes' full clone keeps profile.yaml

    def delete(self, name):
        shutil.rmtree(self.root / 'profiles' / name)

    def look(self):
        """What every request, every socket and the watcher's three-second pass ask first."""
        return self.api._native_profile_names()

    def ten_seconds_later(self):
        """A look that failed is not tried again before that."""
        self.mobile._RENAMES['again'] = self.mobile._RENAMES.get('again', 0.0) - 10

    def restart(self):
        """The dashboard forgets what it held in memory; the store stays."""
        self.mobile._RENAMES.update(seen=None, failed=None)

    def get(self, path, profile, **more):
        return self.client.get(API + path, params={'profile': profile, **more})

    def write(self, sql, *values):
        with self.mobile.LOCK, self.mobile.connect() as conn: conn.execute(sql, values)

    def rows(self, sql, *values):
        with self.mobile.connect() as conn: return [tuple(row) for row in conn.execute(sql, values)]

    def mute(self, profile, chat):
        self.write('INSERT INTO chat_mutes(owner,profile,conversation,expires) VALUES(?,?,?,?)', 'owner', profile, chat, time.time() + 9e4)

    def mutes(self):
        return sorted(self.rows('SELECT profile,conversation FROM chat_mutes'))

    def signed_in_chat_with_a_call(self, profile, chat='chat-1'):
        self.native.bind_conversation(self.mobile, 'owner', 'basic', profile, chat, self.principal, self.execution, 'canonical', 'req-1')
        call = self.mobile.reserve('owner', profile, chat, principal=self.principal, execution=self.execution,
                                   native_home=self.native.profile_fingerprint(profile))['call_id']
        self.write('UPDATE calls SET closed=1,ended=created+5 WHERE id=?', call)
        words = {'type': 'transcript', 'role': 'user', 'text': 'hello', 'at_ms': 1, 'final': True}
        self.write('INSERT INTO timeline VALUES(?,?,?,?)', call, 'event-1', 'digest', json.dumps(words))
        return call

    def callback(self, profile, name='a', **more):
        key = 'scheduled-callback:' + name * 64
        record = {'fingerprint': 'f', 'conversation': 'chat-1', 'owner': 'owner', 'provider': 'basic', 'profile': profile, 'reason': 'The flight',
                  'scheduled_at': '2027-01-01T10:00:00+00:00', 'request_id': 'r1', 'status': 'scheduled', 'job_id': 'job-9', 'principal': '', **more}
        self.write('INSERT INTO meta VALUES(?,?)', key, json.dumps(record).encode())
        return key


@pytest.fixture
def beacon(tmp_path, monkeypatch):
    root = tmp_path / 'hermes'
    (root / 'profiles').mkdir(parents=True)
    (root / 'config.yaml').write_text('plugins:\n  enabled: [beacon]\n', encoding='utf-8')
    monkeypatch.setenv('HERMES_HOME', str(root))
    name = 'test_beacon_plugin_api_rename'
    spec = importlib.util.spec_from_file_location(name, ROOT / 'dashboard' / 'plugin_api.py')
    api = importlib.util.module_from_spec(spec)
    monkeypatch.setitem(sys.modules, name, api)
    spec.loader.exec_module(api)
    monkeypatch.setattr(api.mobile, '_LAUNCH_HOME', root)
    monkeypatch.setattr(api.mobile, 'protect', lambda path: Path(path).mkdir(parents=True, exist_ok=True))
    from hermes_cli import profiles
    assert profiles._get_default_hermes_home() == root and api.mobile.home() == root  # never the owner's Hermes

    server = ModuleType('tui_gateway.server')
    server._hermes_home, server._sessions, server._sessions_lock = root, {}, threading.RLock()
    server._profile_home = lambda profile: None if profile in ('', 'default') else Path(profiles.get_profile_dir(profile))
    import tui_gateway
    monkeypatch.setitem(sys.modules, 'tui_gateway.server', server)
    monkeypatch.setattr(tui_gateway, 'server', server, raising=False)
    from gateway.session_identity import authenticated_subject
    native = sys.modules['beacon_native']
    principal = authenticated_subject({'provider': 'basic', 'issuer': 'https://pc.example.com', 'user_id': 'owner'})
    execution = native.execution_subject('owner', 'basic', principal)

    @contextmanager
    def profile_db(params, writer=False):
        yield SimpleNamespace(db_path=root / 'state.db', get_session=lambda sid: {'id': sid, 'user_id': execution, 'source': 'tui'} if sid == 'chat-1' else None)

    monkeypatch.setattr(native, 'profile_db', profile_db)

    from fastapi import FastAPI, Request
    from fastapi.testclient import TestClient
    app = FastAPI()
    app.state.auth_required = True

    @app.middleware('http')
    async def auth(request: Request, call_next):
        request.state.session = SimpleNamespace(user_id='owner', provider='basic', issuer='https://pc.example.com')
        return await call_next(request)

    app.include_router(api.router, prefix=API)
    api.mobile.claim_owner('owner', 'basic')
    return Beacon(api, TestClient(app), root, principal, execution)


def _on_the_phone(beacon, profile):
    """What the owner sees of one profile, every part of it through the app's own requests."""
    def read(path, pick, **more):
        answer = beacon.get(path, profile, **more)
        return pick(answer.json()) if answer.status_code == 200 else answer.status_code
    return {
        'call history': read('/mobile/calls', lambda value: [row['conversation_id'] for row in value['calls']]),
        'call words': read('/mobile/sessions/chat-1/voice-history', lambda value: 'hello' in json.dumps(value)),
        'mutes': read('/mobile/chats/mute', lambda value: [row['conversation_id'] for row in value['mutes']]),
        'learning notes': read('/mobile/session-notes', lambda value: 'Prefers trains' in json.dumps(value), session_id='chat-1'),
        'voice': read('/mobile/voice-settings', lambda value: value['selected_provider']),
        'check-ins': read('/mobile/tasks/capabilities', lambda value: value['checkup_cadence']),
        'call-backs': read('/mobile/tasks/capabilities', lambda value: list(value['callbacks'])),
        "the assistant's chat": read('/mobile/assistant-conversation', lambda value: value['conversation_id']),
    }


def test_the_owner_finds_everything_at_the_first_look_with_the_phone_already_open(beacon):
    """The owner's symptom, through the app's own routes. The phone is open on the profile, so nothing here is a cold start."""
    beacon.make('work')
    beacon.signed_in_chat_with_a_call('work')
    beacon.mute('work', 'chat-1')
    beacon.write('INSERT INTO session_notes(owner,profile,session,id,text,at) VALUES(?,?,?,?,?,?)', 'owner', 'work', 'chat-1', 'note-1', 'Prefers trains', 1.0)
    beacon.write('INSERT INTO meta VALUES(?,?)', beacon.voice_models.preference_key('owner', 'work'), 'grok')
    beacon.checkups.set_cadence(beacon.mobile, 'owner', 'work', 'daily')
    beacon.mobile.register_assistant_conversation('owner', 'basic', 'work', 'chat-1', lambda *_: None, principal=beacon.principal)
    beacon.callback('work')
    mine = {'call history': ['chat-1'], 'call words': True, 'mutes': ['chat-1'], 'learning notes': True, 'voice': 'grok', 'check-ins': 'daily',
            'call-backs': ['job-9'], "the assistant's chat": 'chat-1'}
    assert _on_the_phone(beacon, 'work') == mine

    beacon.rename('work', 'office')
    assert _on_the_phone(beacon, 'office') == mine

    # A new profile that takes the old name starts empty.
    beacon.make('work')
    fresh = _on_the_phone(beacon, 'work')
    assert (fresh['call history'], fresh['mutes'], fresh['voice'], fresh['check-ins'], fresh['call-backs'], fresh["the assistant's chat"]) == (
        [], [], 'gemini', 'random', [], 404)
    assert _on_the_phone(beacon, 'office') == mine


@pytest.mark.parametrize('asks', [lambda beacon: beacon.client.get(API + '/devices'), lambda beacon: beacon.api._watch_scope()],
                         ids=['a request for no profile', 'the watcher'])
def test_whatever_reads_the_profile_list_first_moves_the_rows(beacon, asks):
    beacon.make('work')
    beacon.mute('work', 'chat-1')
    beacon.look()
    beacon.rename('work', 'office')
    asks(beacon)
    assert beacon.mutes() == [('office', 'chat-1')]


def test_a_phone_hears_which_names_a_profile_had(beacon):
    def former(): return beacon.client.get(API + '/devices').json()['former_names']
    beacon.make('a')
    assert former() == {}
    beacon.rename('a', 'b')
    beacon.rename('b', 'c')
    assert former() == {'c': ['a', 'b']}
    beacon.copy('c', 'd')
    assert former() == {'c': ['a', 'b'], 'd': ['a', 'b']}, 'the phone sees that two had the name'


def test_a_notice_from_before_the_rename_is_still_known(beacon):
    beacon.make('work')
    beacon.signed_in_chat_with_a_call('work')
    event = beacon.mobile.invitation('owner', 'work', 'chat-1', principal=beacon.principal)
    def detail(profile):
        answer = beacon.get('/mobile/notifications/events/' + event, profile)
        assert answer.status_code == 200, answer.text
        return answer.json()
    before = detail('work')
    assert 'former_refs' not in before
    beacon.rename('work', 'office')
    after = detail('office')
    assert after['source_ref'] != before['source_ref'], 'the phone has the notice under the former one'
    assert after['former_refs'] == [{name: before[name] for name in ('source_ref', 'conversation_ref')}]


def test_the_first_look_ever_may_fall_in_the_middle_of_a_rename(beacon):
    beacon.make('work')
    beacon.mute('work', 'chat-1')
    beacon.rename('work', 'office', 'hidden and moved')
    beacon.look()
    assert beacon.mutes() == [('office', 'chat-1')]


def test_every_table_that_names_a_profile_follows_it(beacon):
    """The tables come from the store, so one that is added later is covered here without a word about it."""
    beacon.make('work')
    beacon.native.mark_thread('owner', 'default', 'thread-1')  # these two tables exist only once their own code ran
    with beacon.mobile.connect() as conn: beacon.email_drafts._table(conn)
    tables = [name for (name,) in beacon.rows("SELECT name FROM sqlite_master WHERE type='table'")
              if 'profile' in [column[1] for column in beacon.rows(f'PRAGMA table_info({name})')]]
    assert len(tables) >= 19
    for table in tables:
        columns = beacon.rows(f'PRAGMA table_info({table})')
        values = ['work' if name == 'profile' else 1 if kind in ('REAL', 'INTEGER') else 'x' for _, name, kind, *_ in columns]
        beacon.write(f"INSERT OR REPLACE INTO {table} VALUES({','.join('?' * len(values))})", *values)
    beacon.rename('work', 'office')
    beacon.look()
    held = {table: beacon.rows(f"SELECT SUM(profile='work'),SUM(profile='office') FROM {table}")[0] for table in tables}
    # The phone registers for push again under the new name; its old registration would refuse it to a new profile named 'work'.
    assert held.pop('targets') == (None, None)
    assert set(held.values()) == {(0, 1)}, held


def test_a_signed_in_chat_stays_the_owners(beacon):
    """Must 2: Beacon knows the owner's chats by a hash of the profile's folder, and the rename moves that folder."""
    beacon.make('work')
    beacon.signed_in_chat_with_a_call('work')
    before = beacon.native.profile_fingerprint('work')
    beacon.write("INSERT INTO calls(id,owner,profile,conversation,created) VALUES('older','owner','work','chat-0',1)")  # from before calls kept the hash
    beacon.write("INSERT INTO remote_admissions(admission_id,owner,provider,profile,home,session,request,principal,epoch,wire_digest,payload_digest,confirmed,expires) "
                 "VALUES('adm-1','owner','basic','work',?,'chat-1','req-1','p',1,'w','d',1,9e9)", before)
    # Work handed over on a call, still running: its result is only accepted under the same profile and folder.
    beacon.write("INSERT INTO jobs(id,owner,profile,request,status,remote_authorization) VALUES('job-1','owner','work','req-1','watching',?)",
                 json.dumps({'admission_id': 'adm-1', 'profile': 'work', 'home': before}))
    beacon.rename('work', 'office')
    beacon.look()
    now = beacon.native.profile_fingerprint('office')
    assert now != before
    assert beacon.rows('SELECT DISTINCT home FROM native_conversations') == beacon.rows('SELECT home FROM remote_admissions') == [(now,)]
    assert sorted(beacon.rows("SELECT id='older',native_home FROM calls")) == [(0, now), (1, '')]
    assert json.loads(beacon.rows('SELECT remote_authorization FROM jobs')[0][0]) == {'admission_id': 'adm-1', 'profile': 'office', 'home': now}
    assert beacon.native.page_owned('owner', 'basic', 'office', {'chat-1': beacon.execution}, beacon.principal) == {'chat-1'}


def _proactive_on(beacon, profile, jobs_version):
    pro, mobile = beacon.proactive, beacon.mobile
    pro._meta_set(mobile, pro._key('owner', profile, 'enabled'), '1')
    pro._meta_set(mobile, pro._key('owner', profile, 'requests'), json.dumps([{'id': 'rule-1', 'text': 'Invoices', 'action': 'call'}]))
    pro._meta_set(mobile, pro._key('owner', profile, 'jobs-version'), jobs_version)
    pro._set_managed_id(mobile, 'owner', profile, 'watch_email', 'job-1')
    pro._store_learned(mobile, 'owner', profile, [{'text': 'Invoices from Example Ltd are important'}])


def test_the_settings_and_the_assistants_chat_follow(beacon):
    """Must 3: these name the profile inside a key or a value of `meta`."""
    pro, voice, mobile = beacon.proactive, beacon.voice_models, beacon.mobile
    beacon.make('work')
    _proactive_on(beacon, 'work', 'older')
    beacon.write('INSERT INTO meta VALUES(?,?)', voice.preference_key('owner', 'work'), 'grok')
    beacon.write('INSERT INTO meta VALUES(?,?)', voice.options_key('owner', 'work', 'grok'), json.dumps({'voice': 'leo', 'personality': 'warm'}))
    mobile.register_assistant_conversation('owner', 'basic', 'work', 'chat-1', lambda *_: None, provisional=True, principal=beacon.principal)
    beacon.rename('work', 'office')
    # The watcher reached the renamed profile in the moment before Hermes wrote its former name, and found no jobs to bring up to date.
    pro._meta_set(mobile, pro._key('owner', 'office', 'jobs-version'), pro.JOBS_VERSION)
    beacon.look()
    assert pro.enabled(mobile, 'owner', 'office')
    assert [rule['text'] for rule in pro.list_requests(mobile, 'owner', 'office')] == ['Invoices']
    assert set(pro.watch_job_ids(mobile, 'owner', 'office')) == {'job-1'}
    assert len(pro.learned_notes(mobile, 'owner', 'office')) == 1
    assert pro._meta_get(mobile, pro._key('owner', 'office', 'jobs-version')) == 'older'  # so the watcher still brings the moved jobs up to date
    chosen = voice.selected(mobile, 'owner', 'office', {})
    assert (chosen['provider'], chosen['voice'], chosen['personality']) == ('grok', 'leo', 'warm')
    claim = json.loads(beacon.rows("SELECT value FROM meta WHERE key='owner_claim'")[0][0])
    assert claim['scheduled_callback_conversations'] == claim['provisional_conversations'] == {'office': 'chat-1'}
    assert claim['scheduled_callback_principals'] == {'office': beacon.principal}
    # A new profile that takes the old name starts empty.
    beacon.make('work')
    beacon.look()
    assert not pro.enabled(mobile, 'owner', 'work') and pro.list_requests(mobile, 'owner', 'work') == []
    assert beacon.rows("SELECT key FROM meta WHERE instr(key,':work:') OR key LIKE '%:work'") == []


def test_a_call_asked_for_before_the_rename_still_rings(beacon):
    from datetime import datetime, timezone
    beacon.make('work')
    beacon.signed_in_chat_with_a_call('work')
    now = datetime.now(timezone.utc)
    key = beacon.callback('work', scheduled_at=now.isoformat(), principal=beacon.principal)
    beacon.write('INSERT INTO meta VALUES(?,?)', 'approval-transport:' + 'b' * 32, json.dumps({'profile': 'work', 'state': 'pending'}).encode())
    beacon.write('INSERT INTO meta VALUES(?,?)', 'approval-transport:' + 'c' * 32, 'not json')
    beacon.rename('work', 'office')
    beacon.look()
    # Hermes' cron runs the script it was given, and that script passes this same key.
    assert beacon.callbacks.deliver(beacon.mobile, beacon.native, key, now)['status'] == 'pending'
    assert beacon.rows("SELECT profile,kind,reason FROM notices") == [('office', 'incoming_call', 'The flight')]
    assert json.loads(beacon.rows('SELECT value FROM meta WHERE key=?', 'approval-transport:' + 'b' * 32)[0][0])['profile'] == 'office'


def test_check_in_calls_keep_running_and_can_still_be_changed(beacon, monkeypatch):
    jobs = []
    cron = SimpleNamespace(_cron_profile_home=lambda profile: (profile, beacon.root / 'profiles' / profile), _call_cron_for_profile=lambda *_: jobs,
                           _create_cron_job_sync=lambda job, profile: jobs.append({'id': 'job-1', **job.model_dump()}) or jobs[-1])
    monkeypatch.setitem(sys.modules, 'hermes_cli.web_server_cron', cron)
    beacon.make('work')
    beacon.api.install_checkup_task('work')
    script = beacon.rename('work', 'office') / 'scripts' / 'beacon-checkups.py'
    assert ",'work'," in script.read_text(encoding='utf-8')
    beacon.look()
    assert ",'office'," in script.read_text(encoding='utf-8') and "'work'" not in script.read_text(encoding='utf-8')
    assert beacon.api.install_checkup_task('office')['existing'] is True  # it refuses a script it did not write for this profile


@pytest.mark.parametrize('looks', ['', 'while hidden and once moved'], ids=['looks after', 'looks during it too'])
def test_there_and_back_and_there_again(beacon, looks):
    """Must 4: Hermes writes each former name down once, so after the third rename its history looks as it did after the first."""
    beacon.make('work')
    beacon.mute('work', 'chat-1')
    beacon.look()
    for old, new in (('work', 'office'), ('office', 'work'), ('work', 'office'), ('office', 'work')):
        beacon.rename(old, new, looks)
        beacon.look()
        assert beacon.mutes() == [(new, 'chat-1')]
    for old, new in (('work', 'office'), ('office', 'lab'), ('lab', 'desk')): beacon.rename(old, new)  # and three at once
    beacon.look()
    assert beacon.mutes() == [('desk', 'chat-1')]


@pytest.mark.parametrize('looked', [True, False], ids=['after a look', 'before any look'])
@pytest.mark.parametrize('then', ['renamed', 'renamed with a look while hidden', 'deleted'])
def test_a_new_profile_with_the_old_name_keeps_its_own_rows(beacon, looked, then):
    beacon.make('work')
    beacon.mute('work', 'first')
    beacon.rename('work', 'office')
    if looked: beacon.look()
    beacon.make('work')
    beacon.mute('work', 'second')
    beacon.look()
    first = ('office', 'first') if looked else ('work', 'first')  # taken before the first look, both profiles' rows are under one name
    assert beacon.mutes() == sorted([first, ('work', 'second')])
    if then == 'deleted':
        beacon.delete('work')
        beacon.look()
        assert beacon.mutes() == sorted([first, ('work', 'second')])  # never handed to the profile that gave the name up
    else:
        beacon.rename('work', 'lab', then)
        beacon.look()
        assert beacon.mutes() == sorted([('office' if looked else 'lab', 'first'), ('lab', 'second')])


def test_a_later_profile_may_take_the_same_two_names(beacon):
    beacon.make('work')
    beacon.rename('work', 'office')
    beacon.look()
    beacon.delete('office')
    beacon.make('work')
    beacon.mute('work', 'chat-1')
    beacon.look()
    beacon.rename('work', 'office')
    beacon.look()
    assert beacon.mutes() == [('office', 'chat-1')]


def test_the_agent_phone_stays_with_its_profile_and_a_failed_write_is_repaired(beacon, monkeypatch, caplog):
    """Must 5: agent-phone.json names the profile that owns the agent phone, and every other profile is refused."""
    install = beacon.agent_phone_api.sibling('agent_phone_install')
    beacon.make('work')
    install.write_pointer(beacon.root, beacon.root / 'phone', profile='work', dashboard='http://127.0.0.1:9')
    beacon.rename('work', 'office')
    write = install.write_pointer
    monkeypatch.setattr(install, 'write_pointer', lambda *_, **__: (_ for _ in ()).throw(PermissionError('held')))
    beacon.look()
    beacon.look()
    assert install.read_pointer(beacon.root)['profile'] == 'work'
    assert len([record for record in caplog.records if 'work: PermissionError' in record.getMessage()]) == 1  # said once, not every three seconds
    monkeypatch.setattr(install, 'write_pointer', write)
    beacon.ten_seconds_later()
    beacon.look()
    pointer = install.read_pointer(beacon.root)
    assert (pointer['profile'], pointer['folder'], pointer['dashboard']) == ('office', str(beacon.root / 'phone'), 'http://127.0.0.1:9')


def test_a_file_that_is_held_makes_one_request_wait_and_not_all_of_them(beacon, monkeypatch):
    """An opening app sends a dozen requests at once; each used to try the held file again while the others stood in line."""
    install = beacon.agent_phone_api.sibling('agent_phone_install')
    beacon.make('work')
    install.write_pointer(beacon.root, beacon.root / 'phone', profile='work', dashboard='http://127.0.0.1:9')
    beacon.rename('work', 'office')
    tries, together = [], threading.Barrier(12)

    def held(*_, **__):
        tries.append(1)
        time.sleep(0.3)
        raise PermissionError('held')

    def read(_):
        together.wait()
        return beacon.get('/mobile/chats/mute', 'default').status_code

    monkeypatch.setattr(install, 'write_pointer', held)
    with ThreadPoolExecutor(12) as pool: assert set(pool.map(read, range(12))) == {200}
    assert len(tries) == 1
    beacon.ten_seconds_later()
    beacon.look()
    assert len(tries) == 2


def _ask(beacon, wait):
    """Keep connected's own request, for the names the phone knows, and how long it was held."""
    began = time.monotonic()
    answer = beacon.client.get(API + '/mobile/notifications/events', params={'profiles': 'default,work', 'after': '0,0', 'wait': wait})
    return answer.json()['profiles_revision'], time.monotonic() - began


@pytest.mark.parametrize('file_held', [False, True], ids=['everything moved', 'a file is held'])
def test_a_rename_ends_the_request_keep_connected_holds(beacon, monkeypatch, file_held):
    """Held under the old name for up to 15 minutes, it kept every alert and call of the renamed profile from the phone."""
    monkeypatch.setattr(beacon.api, 'watch', lambda *_: None)
    install = beacon.agent_phone_api.sibling('agent_phone_install')
    beacon.make('work')
    install.write_pointer(beacon.root, beacon.root / 'phone', profile='work', dashboard='http://127.0.0.1:9')
    if file_held: monkeypatch.setattr(install, 'write_pointer', lambda *_, **__: (_ for _ in ()).throw(PermissionError('held')))
    with ThreadPoolExecutor(1) as pool:
        quiet = pool.submit(_ask, beacon, 2.5)
        while not quiet.done():
            beacon.look()
            time.sleep(0.1)
        known, held_for = quiet.result()
        assert held_for >= 2.5  # nothing changed: the whole wait
        waiting = pool.submit(_ask, beacon, 10)
        time.sleep(1)
        beacon.rename('work', 'office')
        beacon.look()
        told, held_for = waiting.result()
    assert held_for < 6 and told != known


def test_a_phone_that_asks_just_after_a_rename_hears_of_it(beacon, monkeypatch):
    """No request was held at that moment: the next answer carries the new list's stamp, not the one kept for a minute."""
    monkeypatch.setattr(beacon.api, 'watch', lambda *_: None)
    beacon.make('work')
    stamp = lambda: beacon.get('/mobile/notifications/events', 'default').json()['profiles_revision']
    known = stamp()
    beacon.look()
    assert beacon.api._profiles_revision_held[0] > time.monotonic()  # nothing changed: Hermes' list is not read again for it
    assert stamp() == known
    beacon.rename('work', 'office')
    assert stamp() != known


@pytest.mark.parametrize('looked', [True, False], ids=['after a look', 'before any look'])
def test_a_full_copy_never_takes_the_rows(beacon, caplog, looked):
    """Should 1: Hermes copies the former names too, and 'backup' comes before 'work' in its list. Only a look from before the rename knows which
    of the two folders is the old one; without it the rows stay."""
    beacon.make('wrok')
    beacon.mute('wrok', 'chat-1')
    if looked: beacon.look()
    beacon.rename('wrok', 'work')
    beacon.copy('work', 'backup')
    with caplog.at_level(logging.WARNING):
        beacon.look()
        beacon.look()
    assert beacon.mutes() == [('work' if looked else 'wrok', 'chat-1')]
    assert [record.getMessage() for record in caplog.records if 'wrok' in record.getMessage()] == (
        [] if looked else ['Beacon left what profile wrok owned in place: backup, work all had that name'])
    beacon.copy('work', 'another')  # nor does a copy made later, which comes alone
    beacon.look()
    beacon.mute('work', 'chat-2')
    beacon.rename('work', 'desk')
    beacon.look()
    assert beacon.mutes() == sorted([('desk', 'chat-2'), ('desk' if looked else 'wrok', 'chat-1')])


def test_a_copy_made_after_the_move_changes_nothing_and_says_nothing(beacon, caplog):
    beacon.make('wrok')
    beacon.mute('wrok', 'chat-1')
    beacon.rename('wrok', 'work')
    beacon.look()
    beacon.copy('work', 'backup')
    beacon.look()
    beacon.rename('work', 'wrok')
    beacon.look()
    beacon.rename('wrok', 'work')
    beacon.look()
    assert beacon.mutes() == [('work', 'chat-1')]
    assert [record.getMessage() for record in caplog.records if 'Beacon left' in record.getMessage()] == []


@pytest.mark.parametrize('looked', ['never', 'before they were made', 'with them there'])
def test_one_profile_that_cannot_move_stops_no_other_and_moves_later(beacon, caplog, looked):
    """Should 3, and one rename is one transaction: what failed half way is as it was, and the next look tries it again."""
    if looked == 'before they were made': beacon.look()
    for name in ('bad', 'good'):
        beacon.make(name)
        beacon.mute(name, 'chat-1')
        beacon.write('INSERT INTO session_notes(owner,profile,session,id,text,at) VALUES(?,?,?,?,?,?)', 'owner', name, 'chat-1', 'note-1', 'text', 1.0)
    if looked == 'with them there': beacon.look()
    beacon.write("CREATE TRIGGER stuck BEFORE UPDATE ON chat_mutes WHEN OLD.profile='bad' BEGIN SELECT RAISE(FAIL,'stuck'); END")
    beacon.rename('bad', 'a-bad')
    beacon.rename('good', 'z-good')
    names = sorted(['default', 'a-bad', 'z-good'])
    assert sorted(beacon.look()) == sorted(beacon.look()) == names  # the read itself never fails
    assert beacon.mutes() == [('bad', 'chat-1'), ('z-good', 'chat-1')]
    assert sorted(beacon.rows('SELECT profile FROM session_notes')) == [('bad',), ('z-good',)]
    assert len([record for record in caplog.records if 'bad: ' in record.getMessage()]) == 1
    beacon.write('DROP TRIGGER stuck')
    beacon.ten_seconds_later()
    beacon.look()
    assert beacon.mutes() == [('a-bad', 'chat-1'), ('z-good', 'chat-1')]


@pytest.mark.parametrize('then', ['the dashboard ran on', 'the dashboard restarted before the look', 'a look while hidden', 'a look once moved',
                                  'a look while hidden and once moved', 'renamed back before the look', 'a look once moved, then renamed again'])
def test_a_name_a_deleted_profile_had_brings_none_of_its_settings(beacon, then):
    """The usual way to replace a profile: delete 'office', then give 'work' its name. Beacon still holds the deleted one's settings."""
    pro, voice, mobile = beacon.proactive, beacon.voice_models, beacon.mobile
    for profile, rule, choice, login in (('office', 'Parcels', 'openai', 'login-gone'), ('work', 'Invoices', 'grok', '')):
        beacon.make(profile)
        pro._meta_set(mobile, pro._key('owner', profile, 'requests'), json.dumps([{'id': 'rule-1', 'text': rule, 'action': 'call'}]))
        beacon.write('INSERT INTO meta VALUES(?,?)', voice.preference_key('owner', profile), choice)
        mobile.register_assistant_conversation('owner', 'basic', profile, 'chat-' + profile, lambda *_: None, principal=login)
    beacon.look()
    beacon.delete('office')
    beacon.look()
    beacon.rename('work', 'office', then)
    if 'restarted' in then: beacon.restart()
    if 'back' in then: beacon.rename('office', 'work')
    if 'again' in then: beacon.rename('office', 'desk')
    beacon.look()
    name = 'work' if 'back' in then else 'desk' if 'again' in then else 'office'
    assert [rule['text'] for rule in pro.list_requests(mobile, 'owner', name)] == ['Invoices']
    assert voice.selected(mobile, 'owner', name, {})['provider'] == 'grok'
    claim = json.loads(beacon.rows("SELECT value FROM meta WHERE key='owner_claim'")[0][0])
    assert claim['scheduled_callback_conversations'][name] == 'chat-work' and name not in claim['scheduled_callback_principals']


CHAIN = ('office', 'lab'), ('work', 'office')
SWAP = ('office', 'x'), ('work', 'office'), ('x', 'work')


def _give(beacon, profile):
    """Everything of [profile] says whose it is."""
    pro, mobile, script = beacon.proactive, beacon.mobile, beacon.make(profile) / 'scripts' / 'beacon-checkups.py'
    script.parent.mkdir()
    script.write_text(f"module.run('plugin',{profile!r},hermes_timezone,hermes_now)", encoding='utf-8')
    pro._meta_set(mobile, pro._key('owner', profile, 'requests'), json.dumps([{'id': 'rule-1', 'text': 'rule of ' + profile, 'action': 'call'}]))
    beacon.write('INSERT INTO meta VALUES(?,?)', beacon.voice_models.preference_key('owner', profile), {'office': 'openai', 'work': 'grok'}[profile])
    beacon.write('INSERT INTO calls(id,owner,profile,conversation,created,native_home) VALUES(?,?,?,?,1,?)', 'call of ' + profile, 'owner', profile,
                 'chat-1', beacon.native.profile_fingerprint(profile))
    beacon.mute(profile, 'chat-of-' + profile)
    mobile.register_assistant_conversation('owner', 'basic', profile, 'chat-of-' + profile, lambda *_: None)


def _has(beacon, profile):
    pro, mobile = beacon.proactive, beacon.mobile
    claim = json.loads(beacon.rows("SELECT value FROM meta WHERE key='owner_claim'")[0][0])
    return {
        'rules': [rule['text'] for rule in pro.list_requests(mobile, 'owner', profile)],
        'voice': beacon.voice_models.selected(mobile, 'owner', profile, {})['provider'],
        'calls': beacon.rows('SELECT id FROM calls WHERE profile=? AND native_home=?', profile, beacon.native.profile_fingerprint(profile)),
        'mutes': [chat for name, chat in beacon.mutes() if name == profile],
        'chat': claim['scheduled_callback_conversations'].get(profile),
        'check-ins ring for it': f',{profile!r},' in (beacon.root / 'profiles' / profile / 'scripts' / 'beacon-checkups.py').read_text(encoding='utf-8'),
    }


@pytest.mark.parametrize('renames', [CHAIN, SWAP, SWAP * 2, SWAP * 3], ids=['a chain', 'a swap', 'a swap and back', 'three swaps'])
@pytest.mark.parametrize('looks', ['after the last rename', 'after each round', 'while hidden and once moved'])
def test_a_name_passed_on_between_two_looks_brings_nothing_of_who_had_it(beacon, renames, looks):
    """'office' becomes 'lab' and 'work' becomes 'office' while the dashboard is off, or by a script: each keeps its own."""
    install = beacon.agent_phone_api.sibling('agent_phone_install')
    now = {}
    for profile in ('office', 'work'):
        _give(beacon, profile)
        now[profile] = profile
    install.write_pointer(beacon.root, beacon.root / 'phone', profile='office', dashboard='http://127.0.0.1:9')
    beacon.look()
    before = {profile: _has(beacon, profile) for profile in now}
    assert before['office']['rules'] == ['rule of office'] and before['work']['calls'] == [('call of work',)]
    for step, (old, new) in enumerate(renames, 1):
        beacon.rename(old, new, looks)
        now = {profile: new if name == old else name for profile, name in now.items()}
        if looks == 'after each round' and step % len(SWAP) == 0: beacon.look()
    beacon.look()
    assert {profile: _has(beacon, name) for profile, name in now.items()} == before
    assert install.read_pointer(beacon.root)['profile'] == now['office']


@pytest.mark.parametrize('looks', ['by a script', 'the dashboard was off', 'while hidden and once moved', 'Hermes is already renaming it again'])
def test_a_new_profile_on_a_name_just_given_up_gets_nothing(beacon, looks):
    """'work' becomes 'office' and a new 'work' is made before Beacon looks again. The new one has no former names, just like the old one had none."""
    install = beacon.agent_phone_api.sibling('agent_phone_install')
    _give(beacon, 'work')
    install.write_pointer(beacon.root, beacon.root / 'phone', profile='work', dashboard='http://127.0.0.1:9')
    beacon.look()
    before = _has(beacon, 'work')
    assert before['rules'] == ['rule of work'] and before['calls'] == [('call of work',)] and before['chat'] == 'chat-of-work'
    beacon.rename('work', 'office', looks)
    (beacon.make('work') / 'scripts').mkdir()
    (beacon.root / 'profiles' / 'work' / 'scripts' / 'beacon-checkups.py').write_text('', encoding='utf-8')
    if 'off' in looks: beacon.restart()
    if 'again' in looks: beacon.rename('office', 'desk', 'hidden')
    beacon.look()
    name = 'desk' if 'again' in looks else 'office'
    assert _has(beacon, name) == before
    assert _has(beacon, 'work') == {'rules': [], 'voice': 'gemini', 'calls': [], 'mutes': [], 'chat': None, 'check-ins ring for it': False}
    assert install.read_pointer(beacon.root)['profile'] == name


@pytest.mark.parametrize('then', ['a new one takes the name', 'it goes on'])
def test_a_look_that_moves_one_profile_decides_nothing_about_another(beacon, then):
    """It moves what 'office' has while Hermes has not yet noted that the new 'office' was 'work'."""
    for profile in ('office', 'work'): _give(beacon, profile)
    beacon.look()
    before = {profile: _has(beacon, profile) for profile in ('office', 'work')}
    beacon.rename('office', 'lab')
    beacon.rename('work', 'office', 'moved')
    if 'new' in then: beacon.make('work')
    else: beacon.rename('office', 'desk')
    beacon.look()
    assert _has(beacon, 'lab') == before['office']
    assert _has(beacon, 'office' if 'new' in then else 'desk') == before['work']


def test_a_folder_that_moves_while_the_list_is_read_is_looked_at_again(beacon):
    beacon.make('work')
    beacon.mute('work', 'chat-1')
    beacon.look()
    listed = [SimpleNamespace(name='work', path=beacon.root / 'profiles' / 'work', previous_names=['x'])]
    beacon.rename('work', 'office')
    beacon.mobile.apply_profile_renames(listed)
    beacon.look()
    assert beacon.mutes() == [('office', 'chat-1')]


def _put_back(folder, where):
    """[folder] with everything in it at [where], as another folder: a backup, a synced folder, a disk that numbers a moved folder anew."""
    kept = folder.with_name('.kept')
    shutil.copytree(folder, kept)
    shutil.rmtree(folder)
    kept.rename(where)


@pytest.mark.parametrize('restarted', [False, True], ids=['the dashboard ran on', 'the dashboard was off'])
def test_a_profile_put_back_from_a_backup_keeps_everything(beacon, restarted):
    _give(beacon, 'work')
    beacon.look()
    before, folder = _has(beacon, 'work'), beacon.root / 'profiles' / 'work'
    _put_back(folder, folder)
    if restarted: beacon.restart()
    beacon.look()
    assert _has(beacon, 'work') == before
    beacon.rename('work', 'office')
    beacon.look()
    assert _has(beacon, 'office') == before


@pytest.mark.parametrize('numbers', ['new ones after a rename', 'none at all'])
def test_a_disk_that_does_not_keep_a_folders_number_moves_nothing_and_says_so(beacon, monkeypatch, caplog, numbers):
    if 'none' in numbers:
        stat = os.stat
        def unnumbered(path, *args, **more):
            found = stat(path, *args, **more)
            return SimpleNamespace(st_ino=0) if str(path).startswith(str(beacon.root / 'profiles')) and Path(path).parent.name == 'profiles' else found
        monkeypatch.setattr(beacon.mobile, 'os', SimpleNamespace(**{**vars(os), 'stat': unnumbered}))
    beacon.make('work')
    beacon.mute('work', 'chat-1')
    beacon.look()
    with monkeypatch.context() as patch:
        rename = os.rename
        if 'new' in numbers: patch.setattr(os, 'rename', lambda was, folder: patch.setattr(os, 'rename', rename) or _put_back(was, folder))
        beacon.rename('work', 'office')
    beacon.look()
    beacon.restart()
    beacon.look()
    assert beacon.mutes() == [('work', 'chat-1')]
    assert [record.getMessage() for record in caplog.records if 'work' in record.getMessage()] == [
        'Beacon left what profile work owned in place: office had that name, but its folder is another one']


@pytest.mark.parametrize('owns_the_phone', ['office', 'work'])
def test_a_file_held_during_a_chain_is_mended_with_the_right_name(beacon, monkeypatch, owns_the_phone):
    """The files still say the old name, which is another profile's by now, and the dashboard restarts before they can be written."""
    install, files = (beacon.agent_phone_api.sibling(name) for name in ('agent_phone_install', 'atomic_write'))
    held = lambda *_, **__: (_ for _ in ()).throw(PermissionError('held'))
    for profile in ('office', 'work'): _give(beacon, profile)
    install.write_pointer(beacon.root, beacon.root / 'phone', profile=owns_the_phone, dashboard='http://127.0.0.1:9')
    beacon.look()
    with monkeypatch.context() as patch:
        patch.setattr(install, 'write_pointer', held)
        patch.setattr(files, 'write', held)
        for old, new in CHAIN: beacon.rename(old, new)
        beacon.look()
        assert beacon.mutes() == [('lab', 'chat-of-office'), ('office', 'chat-of-work')]  # what is in the store does not wait for a file
        beacon.rename('lab', 'desk')
        beacon.ten_seconds_later()
        beacon.look()
        assert install.read_pointer(beacon.root)['profile'] == owns_the_phone
        assert not _has(beacon, 'desk')['check-ins ring for it']
    beacon.restart()
    beacon.look()
    assert install.read_pointer(beacon.root)['profile'] == {'office': 'desk', 'work': 'office'}[owns_the_phone]
    assert beacon.mutes() == [('desk', 'chat-of-office'), ('office', 'chat-of-work')]
    assert _has(beacon, 'desk')['check-ins ring for it'] and _has(beacon, 'office')['check-ins ring for it']


@pytest.mark.parametrize('owns_the_phone', ['office', 'work'])
def test_a_store_that_cannot_save_leaves_the_files_alone(beacon, owns_the_phone):
    """A full disk. Written before the save, agent-phone.json said 'office' for 'work', and the next look took that for the old 'office'."""
    install = beacon.agent_phone_api.sibling('agent_phone_install')
    for profile in ('office', 'work'): _give(beacon, profile)
    install.write_pointer(beacon.root, beacon.root / 'phone', profile=owns_the_phone, dashboard='http://127.0.0.1:9')
    beacon.look()
    before = {profile: _has(beacon, profile) for profile in ('office', 'work')}
    beacon.write(f"CREATE TRIGGER full BEFORE INSERT ON meta WHEN NEW.key='{beacon.mobile.PROFILES_SEEN}' BEGIN SELECT RAISE(FAIL,'full'); END")
    for old, new in CHAIN: beacon.rename(old, new)
    beacon.look()
    assert beacon.mutes() == [('office', 'chat-of-office'), ('work', 'chat-of-work')]
    beacon.write('DROP TRIGGER full')
    beacon.restart()
    beacon.look()
    assert install.read_pointer(beacon.root)['profile'] == dict(CHAIN)[owns_the_phone]
    assert {'office': _has(beacon, 'lab'), 'work': _has(beacon, 'office')} == before


@pytest.mark.parametrize('owns_the_phone', ['office', 'work'])
def test_a_crash_after_the_agent_phones_file_is_written_does_not_move_it_twice(beacon, owns_the_phone):
    """The process dies, or the disk is full, before the store notes that the file is done: the next start goes through it again."""
    install = beacon.agent_phone_api.sibling('agent_phone_install')
    for profile in ('office', 'work'): _give(beacon, profile)
    install.write_pointer(beacon.root, beacon.root / 'phone', profile=owns_the_phone, dashboard='http://127.0.0.1:9')
    beacon.look()
    beacon.write(f"CREATE TRIGGER full BEFORE UPDATE ON meta WHEN NEW.key='{beacon.mobile.PROFILES_SEEN}' BEGIN SELECT RAISE(FAIL,'full'); END")
    for old, new in CHAIN: beacon.rename(old, new)
    beacon.look()
    assert install.read_pointer(beacon.root)['profile'] == dict(CHAIN)[owns_the_phone]
    beacon.write('DROP TRIGGER full')
    beacon.restart()
    beacon.look()
    assert install.read_pointer(beacon.root)['profile'] == dict(CHAIN)[owns_the_phone]
    assert beacon.mutes() == [('lab', 'chat-of-office'), ('office', 'chat-of-work')]


@pytest.mark.parametrize('owns_the_phone', ['office', 'work'])
def test_an_agent_phone_file_that_cannot_be_read_at_that_moment_is_mended_later(beacon, monkeypatch, owns_the_phone):
    install = beacon.agent_phone_api.sibling('agent_phone_install')
    for profile in ('office', 'work'): _give(beacon, profile)
    install.write_pointer(beacon.root, beacon.root / 'phone', profile=owns_the_phone, dashboard='http://127.0.0.1:9')
    beacon.look()
    for old, new in CHAIN: beacon.rename(old, new)
    with monkeypatch.context() as patch:
        patch.setattr(install, 'read_pointer', lambda root: None)  # what it answers while another program holds the file
        beacon.look()
    assert beacon.mutes() == [('lab', 'chat-of-office'), ('office', 'chat-of-work')]
    beacon.ten_seconds_later()
    beacon.look()
    assert install.read_pointer(beacon.root)['profile'] == dict(CHAIN)[owns_the_phone]


def test_the_look_an_earlier_build_kept_does_not_stop_a_rename(beacon):
    """Beacon's test builds of December kept the last look in another shape."""
    _give(beacon, 'work')
    beacon.write('INSERT INTO meta VALUES(?,?)', 'profile-names-seen', json.dumps({'seen': {'work': []}, 'gone': {}, 'phone': {}, 'scripts': []}))
    beacon.look()
    beacon.rename('work', 'office')
    beacon.look()
    assert beacon.mutes() == [('office', 'chat-of-work')]


def test_a_beacon_without_an_owner_yet_moves_nothing_and_says_nothing(beacon, monkeypatch, caplog):
    beacon.make('work')
    monkeypatch.setattr(beacon.mobile, 'settings', lambda profile=None: {})
    beacon.look()
    beacon.rename('work', 'office')
    beacon.look()
    assert [record.getMessage() for record in caplog.records if 'Beacon' in record.getMessage()] == []


def test_a_chain_moves_as_one_or_waits_as_one(beacon):
    """Were 'work' to move while 'office' cannot, both profiles' rows would be under one name for good."""
    for profile in ('office', 'work'): _give(beacon, profile)
    beacon.look()
    beacon.write("CREATE TRIGGER stuck BEFORE UPDATE ON chat_mutes WHEN OLD.profile='office' BEGIN SELECT RAISE(FAIL,'stuck'); END")
    for old, new in CHAIN: beacon.rename(old, new)
    beacon.look()
    assert beacon.mutes() == [('office', 'chat-of-office'), ('work', 'chat-of-work')]
    beacon.write('DROP TRIGGER stuck')
    beacon.ten_seconds_later()
    beacon.look()
    assert beacon.mutes() == [('lab', 'chat-of-office'), ('office', 'chat-of-work')]


@pytest.mark.parametrize('first_look', ['works', 'fails'])
def test_what_the_owner_chose_after_an_older_rename_stays(beacon, first_look):
    """Renamed under a Beacon from before this move and used since: the later choice stays, and a double is no crash."""
    beacon.make('work')
    for profile, chat, text, voice in (('work', 'chat-1', 'old', 'grok'), ('office', 'chat-1', 'new', 'openai')):
        beacon.mute(profile, chat)
        beacon.write('INSERT INTO session_notes(owner,profile,session,id,text,at) VALUES(?,?,?,?,?,?)', 'owner', profile, chat, 'note-1', text, 1.0)
        beacon.write('INSERT INTO meta VALUES(?,?)', beacon.voice_models.preference_key('owner', profile), voice)
        beacon.mobile.register_assistant_conversation('owner', 'basic', profile, 'chat-' + text, lambda *_: None, principal=text if text == 'old' else '')
    beacon.rename('work', 'office')
    if first_look == 'fails':
        beacon.write("CREATE TRIGGER stuck BEFORE UPDATE ON chat_mutes BEGIN SELECT RAISE(FAIL,'stuck'); END")
        beacon.look()
        beacon.write('DROP TRIGGER stuck')
        beacon.ten_seconds_later()
    beacon.look()
    assert beacon.mutes() == [('office', 'chat-1')]
    assert beacon.rows('SELECT profile,text FROM session_notes') == [('office', 'new')]
    assert beacon.voice_models.selected(beacon.mobile, 'owner', 'office', {})['provider'] == 'openai'
    claim = json.loads(beacon.rows("SELECT value FROM meta WHERE key='owner_claim'")[0][0])
    assert claim['scheduled_callback_conversations'] == {'office': 'chat-new'} and claim['scheduled_callback_principals'] == {}


@pytest.fixture
def in_use(beacon):
    """The dashboard process with files of a profile open: its chat store after a chat there, a log file after one line about it."""
    import hermes_logging
    from hermes_constants import reset_hermes_home_override, set_hermes_home_override
    from persistence_assembly import close_all_stores, open_persistence, profile_scope
    top, stores = logging.getLogger(), []
    handlers, level = list(top.handlers), top.level
    folders = [beacon.make(name) for name in ('work', 'other')]
    hermes_logging.setup_logging(hermes_home=beacon.root, mode='gui')
    assert hermes_logging.enable_profile_log_routing([beacon.root, *folders])

    def use(profile, *kinds):
        folder = beacon.root / 'profiles' / profile
        if 'log' in kinds:
            token = set_hermes_home_override(str(folder))
            logging.getLogger('beacon_compat').warning('one line')
            reset_hermes_home_override(token)
            hermes_logging.flush_log_queue()
        if 'chat store' in kinds: stores.append(open_persistence(profile_scope(home=folder), eager=True))
    yield use
    hermes_logging._reset_queued_handlers()
    close_all_stores()
    top.handlers[:] = handlers
    top.setLevel(level)


RELEASE = API + '/admin/profile/release'


@pytest.mark.skipif(os.name != 'nt', reason='only Windows refuses to move a folder with an open file in it')
@pytest.mark.parametrize('kinds', [('log',), ('chat store',), ('log', 'chat store')], ids=' and '.join)
def test_a_profile_in_use_can_be_renamed_once_its_files_are_released(beacon, in_use, kinds):
    in_use('work', *kinds)
    in_use('other', *kinds)
    beacon.mute('work', 'chat-1')
    with pytest.raises(PermissionError): beacon.rename('work', 'office')  # what Hermes answers with a 500
    answer = beacon.client.post(RELEASE, json={'profile': 'work'})
    assert answer.status_code == 200, answer.text
    assert (answer.json()['ok'], answer.json()['profile'], answer.json()['released'] >= len(kinds)) == (True, 'work', True)
    assert sorted(beacon.look()) == ['default', 'other', 'work'] and beacon.mutes() == [('work', 'chat-1')]  # it renames nothing itself
    with pytest.raises(PermissionError): beacon.rename('other', 'another')  # nor does it touch another profile's files
    beacon.rename('work', 'office')
    beacon.look()
    assert beacon.mutes() == [('office', 'chat-1')]
    assert beacon.client.post(RELEASE, json={'profile': 'office'}).json() == {'ok': True, 'profile': 'office', 'released': 0}


@pytest.mark.parametrize('hermes', ['lacks both functions', 'changed them'])
def test_a_hermes_without_the_release_functions_is_answered_with_nothing_done(beacon, monkeypatch, hermes):
    import hermes_logging, persistence_assembly
    for module, name in ((persistence_assembly, 'close_stores_under'), (hermes_logging, 'release_profile_log_handlers')):
        if 'lacks' in hermes: monkeypatch.delattr(module, name)
        else: monkeypatch.setattr(module, name, lambda: 1)
    beacon.make('work')
    answer = beacon.client.post(RELEASE, json={'profile': 'work'})
    assert (answer.status_code, answer.json()) == (200, {'ok': True, 'profile': 'work', 'released': 0})


def test_only_the_owner_releases_and_only_a_profile_hermes_lists(beacon, monkeypatch):
    asked = []
    monkeypatch.setattr(sys.modules['beacon_admin_api'], 'release_profile_files', lambda home: asked.append(home) or 0)
    folder = beacon.make('work')
    ask = lambda value, **more: beacon.client.post(RELEASE, json=value, **more).status_code
    assert [ask(value) for value in ({}, {'profile': 7}, {'profile': ''}, {'profile': 'work', 'more': 1}, {'profile': 'default'})] == [400] * 5
    assert [ask({'profile': name}) for name in ('gone', '../work', 'work/..')] == [403] * 3
    phone = beacon.mobile.link_device('owner', 'basic', 'A phone', profile='default')['device_id']
    beacon.mobile.remove_device('owner', phone)
    assert ask({'profile': 'work'}, headers={'x-beacon-device-id': phone}) == 403  # the neighbours' check: the owner, and no removed phone
    settings = beacon.mobile.settings
    monkeypatch.setattr(beacon.mobile, 'settings', lambda profile=None: {**settings(profile), 'profiles': ['default', 'gone']})
    assert ask({'profile': 'gone'}) == 422
    monkeypatch.setattr(beacon.mobile, 'settings', lambda profile=None: {**settings(profile), 'owner_id': 'someone-else'})
    assert ask({'profile': 'work'}) == 403
    assert asked == []
    monkeypatch.setattr(beacon.mobile, 'settings', settings)
    assert ask({'profile': 'work'}) == 200 and asked == [folder]
