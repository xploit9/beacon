"""Lane migrate-129: every read Beacon took from the removed ``hermes_state_*`` helpers, against a REAL store of the Hermes this
test runs on. Before the storage interface (the owner's 5 Nov install) that is a ``SessionDB``; after upstream be3d6aff (17 Nov,
"refactor(state)!: remove the old session store") it is a store handle (``persistence_assembly.open_persistence``). Each test seeds
the store with that Hermes' own write API, then reads it through Beacon. Run it on both Hermes versions; synthetic ids only.
"""
from contextlib import closing, contextmanager
import importlib.util
import json
import os
from pathlib import Path
import re
import subprocess
import sys

import pytest
from test_mobile import harness, load_private  # noqa: F401  (harness is the fixture)

PLUGIN = Path(__file__).resolve().parents[1]
INSTANCE = 'synthetic-instance'


def storage_interface():
    return importlib.util.find_spec('persistence_assembly') is not None


@contextmanager
def real_store(home):
    """A writable store in [home] made by Hermes itself: the storage interface's handle, else a SessionDB."""
    home.mkdir(parents=True, exist_ok=True)
    if storage_interface():
        from persistence_assembly import open_persistence, profile_scope
        store = open_persistence(profile_scope(home=home), eager=True)
        try:
            yield store
        finally:
            store.close()
    else:
        from hermes_state import SessionDB
        with closing(SessionDB(home / 'state.db')) as db:
            yield db


def seed_row(store, session_id, source, user_id=None, **fields):
    if storage_interface():
        from persistence.conversation.sessions import NewSession
        store.sessions.create(NewSession(session_id=session_id, source=source, user_id=user_id, **fields))
    else:
        store.create_session(session_id, source=source, user_id=user_id, **fields)


def seed_epoch(store):
    if storage_interface():
        return store.runtime.begin_epoch(instance_id=INSTANCE)
    from hermes_state_runtime import begin_runtime_epoch
    return begin_runtime_epoch(store, instance_id=INSTANCE)


def seed_admission(store, epoch, principal, session_id, request):
    if storage_interface():
        record, _ = store.admissions.admit(epoch=epoch, principal_id=principal, session_id=session_id, request_id=request,
                                           payload={'text': 'synthetic'})
        return record.admission_id
    from hermes_state_runtime import admit_session_input
    return admit_session_input(store, epoch=epoch, principal_id=principal, session_id=session_id, request_id=request,
                               payload={'text': 'synthetic'})['admission_id']


def seed_claim(store, epoch, session_id):
    if storage_interface():
        store.admissions.claim(epoch=epoch, session_id=session_id)
    else:
        from hermes_state_runtime import claim_session_input
        claim_session_input(store, epoch=epoch, session_id=session_id)


def seed_recover(store, epoch):
    """A restart: the next epoch marks the previous run's started input unknown."""
    if storage_interface():
        store.admissions.recover(epoch=epoch)
    else:
        from hermes_state_runtime import recover_session_inputs
        recover_session_inputs(store, epoch=epoch)


def seed_receipt(store, session_id, receipt):
    key = 'gateway.local_policy.v1:' + session_id
    (store.state_meta.set if storage_interface() else store.set_meta)(key, json.dumps(receipt))


def load(name, path):
    spec = importlib.util.spec_from_file_location(name, path)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


@pytest.fixture
def gen(harness, monkeypatch, tmp_path):
    """The dashboard harness with Hermes' session store replaced by a real one in a private home."""
    from types import SimpleNamespace
    from gateway.session_identity import authenticated_subject
    api, client, cfg, _, app = harness
    home = tmp_path / 'hermes-home'
    with real_store(home) as store:
        native = load('beacon_native', PLUGIN / 'native.py')
        monkeypatch.setitem(sys.modules, 'beacon_native', native)
        monkeypatch.setattr(api, 'native', native)

        @contextmanager
        def profile_db(params, *, writer=False):
            yield store
        server = sys.modules['tui_gateway'].server
        monkeypatch.setattr(server, '_profile_db', profile_db, raising=False)
        monkeypatch.setattr(server, '_profile_home', lambda profile: home, raising=False)
        monkeypatch.setattr(server, '_hermes_home', home, raising=False)
        login = authenticated_subject({'provider': 'basic', 'issuer': 'https://one.synthetic', 'user_id': 'owner'})
        yield SimpleNamespace(api=api, client=client, native=native, store=store, home=home, login=login,
                              execution=native.execution_subject('owner', 'basic', login), monkeypatch=monkeypatch)


@contextmanager
def session_db(gen):
    """The store as Beacon's code reaches it: native.profile_db, or Hermes' own handle on a plugin without it."""
    opener = getattr(gen.native, 'profile_db', None) or sys.modules['tui_gateway'].server._profile_db
    with opener({'profile': 'default'}) as db:
        yield db


def read_row(gen, session_id):
    with session_db(gen) as db:
        return db.get_session(session_id)


# ---- provision: hermes_state_ids.new_session_id ------------------------------------------------------------------------

def test_an_empty_owned_chat_is_saved_on_this_hermes(gen):
    gen.monkeypatch.setattr(gen.native, 'verify', lambda *args, **kwargs: {'id': args[3]})
    stored = gen.native.provision('owner', 'basic', 'default')
    assert re.fullmatch(r'\d{8}_\d{6}_[0-9a-f]{6}', stored)
    row = read_row(gen, stored)
    assert row['source'] == 'android' and row['user_id'] == 'basic:owner'


# ---- creation receipts: hermes_state_keys.local_identity, hermes_state_local.local_receipt -------------------------------

def test_a_canonical_create_is_confirmed_only_by_its_exact_native_receipt(gen):
    mobile, native = gen.api.mobile, gen.native
    binding = {'owner': 'owner', 'provider': 'basic', 'principal': gen.login, 'home': native.home_fingerprint(gen.home), 'epoch': 3}
    pending = native.prepare_created(mobile, binding, 'default', 'create-exact')
    assert pending is not None, 'the create could not claim its provenance on this Hermes'
    stored = pending['session']
    assert stored.startswith('local-')
    seed_row(gen.store, stored, 'desktop', gen.execution)
    seed_receipt(gen.store, stored, {'profile_id': str(gen.home.resolve()), 'principal_id': gen.execution,
                                     'request_id': 'create-exact', 'session_id': stored, 'route': 'local:' + stored,
                                     'entry': {'session_id': stored}, 'policy': {}, 'lineage': [stored]})
    response = {'session_id': stored, 'stored_session_id': stored, 'authority_epoch': 3}
    assert not native.confirm_created(mobile, dict(pending, request='create-other'), response)
    assert native.confirm_created(mobile, pending, response)
    assert mobile.native_conversation('owner', 'basic', 'default', binding['home'], stored, gen.login)['kind'] == 'canonical'


# ---- admissions: hermes_state_runtime.find/get/list_session_admissions, _epoch -------------------------------------------

def test_remote_admissions_are_read_from_this_hermes_store(gen):
    epoch = seed_epoch(gen.store)
    seed_row(gen.store, 'chat-remote', 'android', gen.execution)
    admission = seed_admission(gen.store, epoch, gen.execution, 'chat-remote', 'request-remote')
    with session_db(gen) as db:
        row = gen.native.find_admission(db, 'owner', 'basic', 'chat-remote', gen.login, 'request-remote')
        assert row['admission_id'] == admission and row['status'] == 'queued' and row['target_session_id'] == 'chat-remote'
        assert gen.native.find_admission(db, 'owner', 'basic', 'chat-remote', gen.login, 'request-absent') is None
        store = gen.native.session_store()
        assert store.get_admission(db, admission)['request_id'] == 'request-remote'
        assert [r['admission_id'] for r in store.list_admissions(db, 'chat-remote')] == [admission]


# ---- lost turns: hermes_state_runtime.list_session_admissions on a read-only store ----------------------------------------

def test_a_reply_lost_in_a_restart_is_listed(gen):
    lost_turns = load('beacon_lost_turns_api_generations', PLUGIN / 'lost_turns_api.py')
    epoch = seed_epoch(gen.store)
    seed_row(gen.store, 'chat-lost', 'android', gen.execution)
    admission = seed_admission(gen.store, epoch, gen.execution, 'chat-lost', 'request-lost')
    seed_claim(gen.store, epoch, 'chat-lost')
    seed_recover(gen.store, seed_epoch(gen.store))
    found = lost_turns.lost_chats(gen.home / 'state.db', ['chat-lost', 'chat-absent'])
    assert list(found) == ['chat-lost']
    assert [u['admission_id'] for u in found['chat-lost']['unknown']] == [admission]


# ---- cron delivery key: hermes_state_keys.legacy_cron_run_job, CRON_PRINCIPAL_ID ------------------------------------------

def test_a_scheduled_run_names_its_job_and_principal(gen):
    plugin = load_private('__init__')
    gen.monkeypatch.setattr(plugin, 'native', gen.native)
    run = 'cron_jobsynthetic7_20261129_101010'
    seed_row(gen.store, run, 'cron', 'cron-owner')
    row = plugin._cron_row('default', run)
    assert row['source'] == 'cron' and row['cron_job_id'] == 'jobsynthetic7'
    assert plugin._cron_job_id({'id': run}, run) == 'jobsynthetic7'
    assert plugin._cron_job_id({'id': '20261129_101010_abcdef'}, None) is None
    assert plugin._cron_fallback_allowed({'scheduled_callbacks_enabled': True}, {'source': 'cron', 'user_id': 'cron-owner'})


# ---- POLICY_PREFIX: a row its canonical receipt owns is not pinned behind its back ----------------------------------------

def test_the_pin_fallback_refuses_a_row_its_receipt_owns(gen):
    seed_row(gen.store, 'chat-keyed', 'cli', None, session_key='xara:synthetic', chat_id='chat-keyed')
    seed_receipt(gen.store, 'chat-keyed', {'profile_id': str(gen.home.resolve()), 'principal_id': gen.execution,
                                           'request_id': 'r', 'session_id': 'chat-keyed', 'route': 'xara:synthetic',
                                           'entry': {'session_id': 'chat-keyed'}, 'policy': {}, 'lineage': ['chat-keyed']})
    answer = gen.client.post('/api/plugins/beacon/mobile/session/pin', json={'profile': 'default', 'session_id': 'chat-keyed', 'pinned': True})
    assert answer.status_code == 409, answer.text


# ---- RuntimeStoreError: a responder refuses with Hermes' own refusal type --------------------------------------------------

def test_a_refusal_is_hermes_own_store_refusal(gen):
    error = gen.native.session_store().refusal('not_found')
    if storage_interface():
        from persistence import AuthorityRefusal as expected
    else:
        from hermes_state_runtime import RuntimeStoreError as expected
    assert isinstance(error, expected) and isinstance(error, ValueError) and error.reason == 'not_found'


# ---- the call's past-chat search keeps its owner-only filter or refuses ---------------------------------------------------

def test_a_call_search_reads_the_owned_transcript_and_never_hydrates_a_foreign_one(gen):
    # The route harness substitutes one redaction method. Session search runs Hermes' own redactor.
    gen.monkeypatch.delitem(sys.modules, 'agent.redact', raising=False)
    voice = load('beacon_voice_context_generations', PLUGIN / 'voice_context.py')
    for sid, owner, marker in (
        ('synthetic-owned-chat', gen.execution, 'synthetic-visible-message'),
        ('synthetic-foreign-chat', 'basic:other', 'synthetic-hidden-message'),
    ):
        seed_row(gen.store, sid, 'local', owner)
        if storage_interface():
            from persistence.conversation.messages import NewMessage
            gen.store.messages.append(sid, NewMessage(role='user', content=marker))
        else:
            gen.store.append_message(sid, 'user', marker)
    assert gen.native.bind_conversation(gen.api.mobile, 'owner', 'basic', 'default',
                                        'synthetic-owned-chat', gen.login, gen.execution, 'canonical', 'synthetic-search')
    def search(**args):
        return json.loads(voice.session_search_call('owner', 'basic', 'default', args, gen.login))
    own = search(session_id='synthetic-owned-chat')
    assert own['success'] is True and 'synthetic-visible-message' in json.dumps(own)
    foreign = search(session_id='synthetic-foreign-chat')
    assert foreign['success'] is False and 'synthetic-hidden-message' not in json.dumps(foreign)
    browse = search()
    assert browse['success'] is True and 'synthetic-owned-chat' in json.dumps(browse)
    assert 'synthetic-foreign-chat' not in json.dumps(browse)
    matches = search(query='synthetic', detail='full')
    assert matches['success'] is True and 'synthetic-visible-message' in json.dumps(matches)
    assert 'synthetic-hidden-message' not in json.dumps(matches) and 'synthetic-foreign-chat' not in json.dumps(matches)


@pytest.mark.parametrize('kind', ['private', 'ordinary', 'cannot tell'])
def test_a_call_search_never_returns_a_private_chat(gen, kind):
    """Neither the chat nor what Hermes continued it under, by words, by id or in the plain list. A read that cannot tell finds nothing."""
    gen.monkeypatch.delitem(sys.modules, 'agent.redact', raising=False)
    gen.monkeypatch.setattr(gen.api.activity, 'private_chats', gen.api._beacon_original_private_chats)
    voice = load('beacon_voice_context_private', PLUGIN / 'voice_context.py')
    ids = ('synthetic-secret-chat', 'synthetic-secret-next', 'synthetic-open-chat')
    for sid in ids:
        more = {'chat_id': ids[0], 'parent_session_id': ids[0]} if sid == ids[1] else {}
        seed_row(gen.store, sid, 'local', gen.execution, **more)
        if storage_interface():
            from persistence.conversation.messages import NewMessage
            gen.store.messages.append(sid, NewMessage(role='user', content='synthetic words of ' + sid))
        else:
            gen.store.append_message(sid, 'user', 'synthetic words of ' + sid)
        assert gen.native.bind_conversation(gen.api.mobile, 'owner', 'basic', 'default', sid, gen.login, gen.execution, 'canonical', 'req-' + sid)
    seed_row(gen.store, 'synthetic-helper', 'subagent', parent_session_id=ids[0])  # Hermes gives a helper's session no owner
    if storage_interface(): gen.store.messages.append('synthetic-helper', NewMessage(role='user', content='synthetic words of a helper'))
    else: gen.store.append_message('synthetic-helper', 'user', 'synthetic words of a helper')
    request = {'client': {'name': 'beacon'}, 'ignore_rules': kind == 'private'}
    seed_receipt(gen.store, ids[0], {'policy': {'request_json': json.dumps(request)}, 'lineage': list(ids[:2])})
    if kind == 'cannot tell': gen.monkeypatch.setattr(gen.native, '_store_sql', lambda *args: None)
    reads, real = [], gen.api.activity.private_chats
    gen.monkeypatch.setattr(gen.api.activity, 'private_chats', lambda *args: reads.append(1) or real(*args))
    def search(**args): return json.loads(voice.session_search_call('owner', 'basic', 'default', args, gen.login))
    looks = [search(), search(query='synthetic', detail='full'), search(session_id=ids[0]), search(session_id=ids[1]), search(session_id='synthetic-helper')]
    said = json.dumps(looks)
    assert looks[-1]['success'] is False and 'words of a helper' not in said
    assert (ids[0] in json.dumps(looks[:2])) is (kind == 'ordinary')
    assert ('words of ' + ids[0] in said) is (kind == 'ordinary') and ('words of ' + ids[1] in said) is (kind == 'ordinary')
    assert len(reads) == len(looks)  # one read for a whole search
    if kind == 'cannot tell': assert all(look == {'success': False, 'error': 'Past chats cannot be searched right now. Try again in a moment.'} for look in looks)
    else: assert ids[2] in json.dumps(looks[0]) and 'words of ' + ids[2] in json.dumps(looks[1])


# ---- the derivations Beacon computes itself match this Hermes' own ---------------------------------------------------------

def test_beacon_derives_ids_exactly_as_this_hermes_does(gen):
    store = gen.native.session_store()
    if storage_interface():
        from persistence.authority.bindings import legacy_cron_run_job, local_session_id as local_identity
        from session_rules.session_ids import is_known_session_id
    else:
        from hermes_state_keys import legacy_cron_run_job, local_identity
        is_known_session_id = lambda value: re.match(r'^\d{8}_\d{6}_', value) is not None  # noqa: E731
    for args in (('C:/h', 'basic:owner', 'r1'), ('/home/x', 'subject:éø', 'create-exact')):
        assert store.local_identity(*args) == local_identity(*args)
    for value in ('cron_a_b_20261129_101010', 'cron__20261129_101010', 'x', None):
        assert store.legacy_cron_run_job(value) == legacy_cron_run_job(value)
    assert is_known_session_id(store.new_session_id())


# ---- the adapter imports nothing private (upstream's own lint) -------------------------------------------------------------

def test_the_store_adapter_has_no_private_hermes_import():
    source = os.environ.get('HERMES_AGENT_SOURCE', '')
    lint = Path(source) / 'hermes_cli' / 'plugin_validate_private_imports.py'
    if not source or not lint.is_file():
        pytest.skip('this Hermes has no private-import lint')
    script = ('import sys, pathlib, shutil, tempfile\n'
              'from hermes_cli.plugin_validate_private_imports import private_import_findings, private_attribute_findings\n'
              'd = pathlib.Path(tempfile.mkdtemp()); shutil.copy(sys.argv[1], d)\n'
              'print(private_import_findings(d) + private_attribute_findings(d))\n')
    out = subprocess.run([sys.executable, '-c', script, str(PLUGIN / 'session_store.py')], capture_output=True, text=True,
                         cwd=source, timeout=120, env={**os.environ, 'HERMES_DISABLE_LAZY_INSTALLS': '1'})
    assert out.returncode == 0, out.stderr[-2000:]
    assert out.stdout.strip().splitlines()[-1] == '[]'


# ---- every other store read Beacon makes, on a real storage-interface store ----------------------------------------------

def test_every_store_read_beacon_makes_answers_on_the_storage_interface(tmp_path):
    """The rest of session_store.StoreSessions on a real upstream store: the reads native.py, voice and lost turns make through it."""
    if not storage_interface():
        pytest.skip('this Hermes hands out a SessionDB; the store handle exists only from upstream be3d6aff on')
    from types import SimpleNamespace
    store_module = load('beacon_session_store_contract', PLUGIN / 'session_store.py')
    home = tmp_path / 'hermes-home'
    with real_store(home) as raw:
        db = store_module.session_db(raw)
        assert isinstance(db, store_module.StoreSessions) and store_module.session_db(db) is db
        assert store_module.authority_db(SimpleNamespace(persistence=raw)).store is raw
        assert store_module.authority_db(SimpleNamespace(persistence=None, db='old')) == 'old'
        seed_row(raw, 'chat-a', 'android', 'basic:owner')
        assert db.get_session('chat-a')['user_id'] == 'basic:owner' and db.get_session('absent') is None
        assert db.set_session_title('chat-a', 'Synthetic title')
        assert db.resolve_session_by_title('Synthetic title') == 'chat-a'
        assert db.set_session_pinned('chat-a', True) is not None
        assert db.get_conversation_root('chat-a') == 'chat-a'
        assert db.get_compression_chain('chat-a') == ['chat-a']
        assert db.resume_lineage('chat-a') == ['chat-a']
        assert db.resolve_resume_session_id('chat-a') == 'chat-a'
        assert db.get_messages('chat-a') == [] and db.get_messages('chat-a', limit=32, latest=True) == []
        assert db.get_messages_as_conversation('chat-a', include_ancestors=True, include_row_ids=True) == []
        assert db.cron_run_identity('chat-a') is None
        assert db.get_meta('migrate-129.absent') is None
        assert db.CANONICAL_BOT_CHAT_TITLE == 'Bot Chat'
        assert Path(db.db_path).name == 'state.db'
        assert db.lineage_owner('chat-a') == 'chat-a' and db.routing_entry('no-route') is None
        assert db.profile_name == 'default'
        epoch = seed_epoch(raw)
        assert db.current_epoch() == epoch
        admission = seed_admission(raw, epoch, 'basic:owner', 'chat-a', 'request-a')
        assert store_module.list_admissions(db, 'chat-a', pending_only=False)[0]['admission_id'] == admission
    with store_module.read_only(home / 'state.db') as reader:
        assert isinstance(reader, store_module.StoreSessions) and reader.get_session('chat-a')['source'] == 'android'
