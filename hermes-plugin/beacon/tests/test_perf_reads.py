"""Reads must stay one query per profile and cheap to repeat: gates for the read benchmark (bench_reads.py).

Each gate states the cost it measures. They run against the plugin's real router and real stores (perf_home), with
Hermes' own session listing answered the way Hermes answers it, so a regression in the plugin's own SQL, payload or
re-read cost fails here without a device or a network.
"""
import gzip
import importlib
import importlib.util
import json
import statistics
import sys
import time
from pathlib import Path
from types import ModuleType, SimpleNamespace

import pytest

HERE = Path(__file__).resolve().parent
PLUGIN = HERE.parent
CHATS = 40


def build_reads(tmp_path, monkeypatch, size, **overrides):
    """The plugin's router on a synthetic home, with Hermes' listing inside the same process."""
    import perf_home
    monkeypatch.setenv('HERMES_HOME', str(tmp_path))
    redaction = ModuleType('agent.redact')
    try: redaction.__dict__.update(vars(importlib.import_module('agent.redact')))
    except ModuleNotFoundError: pass
    redaction.redact_sensitive_text = lambda value, **kwargs: value
    monkeypatch.setitem(sys.modules, 'agent.redact', redaction)
    root = tmp_path / 'home'
    perf_home.build(size, root, **overrides)
    spec = importlib.util.spec_from_file_location('perf_beacon_plugin_api', PLUGIN / 'dashboard' / 'plugin_api.py')
    api = importlib.util.module_from_spec(spec)
    sys.modules['perf_beacon_plugin_api'] = api
    spec.loader.exec_module(api)
    cfg = {'owner_id': 'owner', 'owner_provider': 'basic', 'profiles': ['default'],
           'scheduled_callback_conversation_id': 'chat-default-00001'}
    monkeypatch.setattr(api.mobile, 'settings', lambda profile=None: cfg)
    monkeypatch.setattr(api.mobile, 'home', lambda: root)
    monkeypatch.setattr(api.mobile, 'protect', lambda path: Path(path).mkdir(parents=True, exist_ok=True))
    server, stores = perf_home.server_for(size, root)
    # Keep the real package: session_history imports tui_gateway.display_bounds, which a bare namespace hides.
    import tui_gateway
    monkeypatch.setattr(tui_gateway, 'server', server)
    monkeypatch.setattr(api.native, 'rpc', lambda owner, provider, method, params, principal=None, transport=None:
                        perf_home.session_list(stores[params['profile']], params))
    from fastapi import FastAPI, Request
    from fastapi.testclient import TestClient
    app = FastAPI()
    app.state.auth_required = True

    @app.middleware('http')
    async def auth(request: Request, call_next):
        # Fixture identity only: the plugin sees request.state.session, which Hermes sets in production.
        request.state.session = SimpleNamespace(user_id='owner', provider='basic', display_name='Fixture')
        return await call_next(request)

    app.include_router(api.router, prefix='/api/plugins/beacon')
    return SimpleNamespace(api=api, client=TestClient(app), stores=stores, root=root, server=server)


@pytest.fixture
def reads(tmp_path, monkeypatch):
    """A synthetic home of CHATS chats, with Hermes' listing inside the same process."""
    reads = build_reads(tmp_path, monkeypatch, 'small', chats=CHATS, messages=6, tool_chars=6000)
    yield reads
    import perf_home
    perf_home.close_stores(reads.stores)


@pytest.fixture
def children_reads(tmp_path, monkeypatch):
    """Round 5's crowded store: owner chats with compression chains, delegates, cron and foreign rows."""
    reads = build_reads(tmp_path, monkeypatch, 'crowded-children')
    yield reads
    import perf_home
    perf_home.close_stores(reads.stores)


class Lookups:
    """Count the store's per-session reads: the N+1 this lane removes is one lookup per listed chat."""

    def __init__(self, store):
        self.store = store
        self.sessions = []
        self._real = store.sessions.get

    def __enter__(self):
        def get(session_id):
            self.sessions.append(session_id)
            return self._real(session_id)
        self.store.sessions.get = get
        return self

    def __exit__(self, *exc):
        self.store.sessions.get = self._real
        return False


def body(response):
    """The answer's JSON: httpx decodes a compressed body already, so this is the payload text."""
    return gzip.decompress(response.content) if response.content[:2] == b'\x1f\x8b' else response.content


def wire_bytes(response):
    """What the phone downloads: the compressed length when the answer is compressed."""
    return int(response.headers.get('content-length') or len(response.content))


def test_the_session_list_reads_once_per_profile_not_once_per_chat(reads):
    with Lookups(reads.stores['default']) as lookups:
        response = reads.client.get('/api/plugins/beacon/mobile/sessions?profile=default')
    assert response.status_code == 200, response.text
    assert len(json.loads(body(response))['sessions']) == CHATS
    assert len(lookups.sessions) <= 2, '%d per-chat reads for %d chats' % (len(lookups.sessions), CHATS)


def test_the_chat_list_never_waits_on_the_native_rpc(reads, monkeypatch):
    """The RPC is the same listing but waits on the gateway: 0.9-1.2 s per call on the demo, 96 ms for Hermes' own route."""
    monkeypatch.setattr(reads.api.native, 'rpc', lambda *args, **kwargs: pytest.fail('the chat list waited on session.list'))
    response = reads.client.get('/api/plugins/beacon/mobile/sessions?profile=default')
    assert response.status_code == 200, response.text
    assert len(json.loads(body(response))['sessions']) == CHATS


@pytest.mark.parametrize('broken', ['missing', 'wrong', 'raising'])
def test_a_dashboard_without_a_usable_store_handle_still_answers(reads, monkeypatch, broken):
    """``server._profile_db`` is private, so a Hermes without a usable one must still answer through the RPC.

    The fallback is the old reader (``session.list``, stubbed here on the same store): a private attribute that is
    missing, of the wrong type or raising cannot be allowed to empty the chat list.
    """
    import contextlib
    if broken == 'missing':
        monkeypatch.delattr(reads.server, '_profile_db')
    else:
        @contextlib.contextmanager
        def _profile_db(params, writer=False):
            if broken == 'wrong':
                yield object()
            else:
                raise RuntimeError('the shared store handle is gone')
                yield  # pragma: no cover - a contextmanager whose enter raises never yields
        monkeypatch.setattr(reads.server, '_profile_db', _profile_db)
    response = reads.client.get('/api/plugins/beacon/mobile/sessions?profile=default')
    assert response.status_code == 200, response.text
    assert len(json.loads(body(response))['sessions']) == CHATS
    history = reads.client.get('/api/plugins/beacon/mobile/history?profiles=all&limit=200')
    assert history.status_code == 200, history.text
    assert len(json.loads(body(history))['profiles']['default']['sessions']) == CHATS


def test_another_identity_filling_the_page_does_not_hide_this_owners_chats(reads):
    """A store shared by several identities answers its newest rows first; the phone still sees its own older chats.

    The demo store is exactly this shape (1853 visible rows, 14 of them the phone owner's), and a page-sized window
    taken before ownership filtering answered the History drawer with nothing.
    """
    store = reads.stores['default']
    for index in range(420):
        store.sessions.create(NewSession(session_id='chat-default-other-%03d' % index, source='local',
                                         user_id='basic:someone-else'))
    payload = json.loads(body(reads.client.get('/api/plugins/beacon/mobile/sessions?profile=default')))
    ids = [row['id'] for row in payload['sessions']]
    assert len(ids) == CHATS, len(ids)
    assert not [stored for stored in ids if stored.startswith('chat-default-other-')], ids[:3]


def test_an_unchanged_session_list_costs_almost_nothing_to_read_again(reads):
    first = reads.client.get('/api/plugins/beacon/mobile/sessions?profile=default')
    tag = first.headers.get('etag')
    assert tag, 'a list read must carry a tag the phone can send back'
    again = reads.client.get('/api/plugins/beacon/mobile/sessions?profile=default', headers={'If-None-Match': tag})
    assert again.status_code == 304, again.status_code
    assert len(again.content) < 2048


def test_a_changed_chat_list_does_not_answer_304(reads):
    from persistence.conversation.sessions import NewSession
    first = reads.client.get('/api/plugins/beacon/mobile/sessions?profile=default')
    tag = first.headers.get('etag')
    reads.stores['default'].sessions.create(NewSession(session_id='chat-default-newer', source='local', user_id='basic:owner'))
    again = reads.client.get('/api/plugins/beacon/mobile/sessions?profile=default', headers={'If-None-Match': tag})
    assert again.status_code == 200, again.status_code


def test_a_long_chat_read_comes_back_compressed(reads):
    path = '/api/plugins/beacon/mobile/sessions/chat-default-00000?profile=default'
    # httpx asks for gzip by default; the plain read is the one that says it takes none.
    plain = reads.client.get(path, headers={'Accept-Encoding': 'identity'})
    assert plain.status_code == 200, plain.text
    zipped = reads.client.get(path, headers={'Accept-Encoding': 'gzip'})
    assert zipped.status_code == 200
    assert zipped.headers.get('content-encoding') == 'gzip', 'a long transcript must not travel uncompressed'
    assert wire_bytes(zipped) < wire_bytes(plain) // 3, '%d of %d bytes' % (wire_bytes(zipped), wire_bytes(plain))
    assert json.loads(body(zipped))['messages']


def test_a_chat_read_answers_304_when_the_transcript_has_not_moved(reads):
    path = '/api/plugins/beacon/mobile/sessions/chat-default-00000?profile=default'
    tag = reads.client.get(path).headers.get('etag')
    assert tag
    again = reads.client.get(path, headers={'If-None-Match': tag})
    assert again.status_code == 304, again.status_code


def tags_of(reads, path='/api/plugins/beacon/mobile/history?profiles=all&limit=200'):
    response = reads.client.get(path)
    assert response.status_code == 200, response.text
    return response.headers.get('etag')


def test_every_visible_change_moves_the_tag(reads):
    """Root's condition: a saved copy is never kept while something the drawer shows has moved."""
    from persistence.conversation.messages import NewMessage
    store = reads.stores['default']
    seen = [tags_of(reads)]
    store.messages.append('chat-default-00002', NewMessage(role='user', content='one more synthetic turn'))
    seen.append(tags_of(reads))
    store.sessions.set_title('chat-default-00003', 'Renamed synthetic chat')
    seen.append(tags_of(reads))
    store.sessions.set_pinned('chat-default-00004', True)
    seen.append(tags_of(reads))
    store.sessions.update_model('chat-default-00005', 'synthetic-model')
    seen.append(tags_of(reads))
    store.sessions.set_archived('chat-default-00006', True)
    seen.append(tags_of(reads))
    store.sessions.delete('chat-default-00007', media_root=str(reads.root / 'media'))
    seen.append(tags_of(reads))
    assert len(set(seen)) == len(seen), seen


def test_history_answers_only_the_profiles_the_caller_may_read(reads, monkeypatch):
    """Root's condition: profiles=all is exactly the per-profile path's set, never more."""
    cfg = {'owner_id': 'owner', 'owner_provider': 'basic', 'profiles': ['default', 'other'],
           'scheduled_callback_conversation_id': 'chat-default-00001'}
    monkeypatch.setattr(reads.api.mobile, 'settings', lambda profile=None: cfg)
    response = reads.client.get('/api/plugins/beacon/mobile/history?profiles=all&limit=200')
    assert response.status_code == 200, response.text
    payload = json.loads(body(response))
    assert set(payload['profiles']) | set(payload['missing']) == {'default', 'other'}
    assert set(payload['profiles']) <= set(cfg['profiles'])
    # A profile outside the caller's own set is refused here exactly as the per-profile read refuses it.
    assert reads.client.get('/api/plugins/beacon/mobile/history?profiles=stranger').status_code == 403
    assert reads.client.get('/api/plugins/beacon/mobile/sessions?profile=stranger').status_code == 403


def test_r7b_history_tag_covers_missing_profiles(reads, monkeypatch):
    """Two different partial answers are different representations, even when their rows are equal."""
    cfg = {'owner_id': 'owner', 'owner_provider': 'basic', 'profiles': ['default', 'work', 'private'],
           'scheduled_callback_conversation_id': 'chat-default-00001'}
    monkeypatch.setattr(reads.api.mobile, 'settings', lambda profile=None: cfg)
    failing = ['work']

    async def profile_list(owner, provider, profile, archived, limit, principal):
        if profile == failing[0]:
            raise RuntimeError('synthetic profile read failed')
        return '"default-rows"', {'sessions': [{'id': 'chat-default-00001'}]}

    monkeypatch.setattr(reads.api, '_profile_list', profile_list)
    path = '/api/plugins/beacon/mobile/history?profiles=all&limit=200'
    first = reads.client.get(path)
    assert first.status_code == 200, first.text
    first_tag = first.headers['etag']
    assert json.loads(body(first))['missing'] == ['work']

    failing[0] = 'private'
    changed = reads.client.get(path, headers={'If-None-Match': first_tag})
    assert changed.status_code == 200, changed.text
    assert json.loads(body(changed))['missing'] == ['private']
    assert changed.headers['etag'] != first_tag


def test_a_saved_read_says_it_is_private_and_varies_on_the_encoding(reads):
    """Root's condition: Vary: Accept-Encoding, and a private cache rule rather than a shared one."""
    response = reads.client.get('/api/plugins/beacon/mobile/sessions?profile=default')
    assert response.headers.get('vary') == 'Accept-Encoding'
    assert response.headers.get('cache-control') == 'private, no-cache'
    tag = response.headers['etag']
    again = reads.client.get('/api/plugins/beacon/mobile/sessions?profile=default', headers={'If-None-Match': tag})
    assert again.status_code == 304
    assert again.headers.get('vary') == 'Accept-Encoding'
    assert again.headers.get('cache-control') == 'private, no-cache'


def test_history_answers_every_profile_in_one_request(reads):
    response = reads.client.get('/api/plugins/beacon/mobile/history?profiles=all&limit=200')
    assert response.status_code == 200, response.text
    payload = json.loads(body(response))
    assert list(payload['profiles']) == ['default']
    assert len(payload['profiles']['default']['sessions']) == CHATS
    assert payload['profiles']['default']['sessions'][0]['profile'] == 'default'
    tag = response.headers.get('etag')
    assert tag
    again = reads.client.get('/api/plugins/beacon/mobile/history?profiles=all&limit=200', headers={'If-None-Match': tag})
    assert again.status_code == 304
    assert len(again.content) < 2048


def test_the_list_is_exactly_the_rows_this_owner_holds(reads):
    """Root's parity rule: the same ids, in the same order, as the store's own listing filtered to this phone."""
    import perf_home
    everything = perf_home.listing_rows(reads.stores['default'], limit=400)
    expected = [row['id'] for row in everything if row.get('user_id') == 'basic:owner'][:200]
    assert expected
    listed = [row['id'] for row in json.loads(body(
        reads.client.get('/api/plugins/beacon/mobile/sessions?profile=default')))['sessions']]
    assert listed == expected
    history = json.loads(body(reads.client.get('/api/plugins/beacon/mobile/history?profiles=all&limit=200')))
    assert [row['id'] for row in history['profiles']['default']['sessions']] == expected


def foreign_chats(reads, count, source='local'):
    from persistence.conversation.sessions import NewSession
    store = reads.stores['default']
    for index in range(count):
        store.sessions.create(NewSession(session_id='chat-default-other-%03d' % index, source=source,
                                         user_id='basic:someone-else'))


def test_no_route_answers_a_foreign_row_at_any_limit(reads):
    """Root's security gate: foreign rows are the newest and fill whole windows, and no route hands one back."""
    foreign_chats(reads, 420)
    for limit in (1, 50, 200):
        payload = json.loads(body(reads.client.get('/api/plugins/beacon/mobile/history?profiles=all&limit=%d' % limit)))
        for name, held in payload['profiles'].items():
            ids = [row['id'] for row in held['sessions']]
            assert len(ids) <= limit, (name, limit, len(ids))
            assert not [stored for stored in ids if stored.startswith('chat-default-other-')], (name, limit)
    listed = json.loads(body(reads.client.get('/api/plugins/beacon/mobile/sessions?profile=default')))
    assert not [row['id'] for row in listed['sessions'] if row['id'].startswith('chat-default-other-')]


def test_a_foreign_chat_cannot_be_opened_or_listed_as_a_thread(reads):
    from persistence.conversation.sessions import NewSession
    store = reads.stores['default']
    store.sessions.create(NewSession(session_id='chat-default-other-open', source='local', user_id='basic:someone-else'))
    store.sessions.create(NewSession(session_id='chat-default-other-thread', source='android_thread',
                                     user_id='basic:someone-else'))
    assert reads.client.get('/api/plugins/beacon/mobile/sessions/chat-default-other-open?profile=default').status_code == 404
    threads = json.loads(body(reads.client.get('/api/plugins/beacon/mobile/threads?profile=default')))['threads']
    assert not [row['id'] for row in threads if row['id'].startswith('chat-default-other-')]


def test_another_identitys_write_does_not_move_the_phones_tag(reads):
    """Root's security gate: the tag is computed over the rows the route returns, nothing else."""
    path = '/api/plugins/beacon/mobile/history?profiles=all&limit=200'
    first = reads.client.get(path)
    foreign_chats(reads, 3)
    again = reads.client.get(path)
    assert again.headers.get('etag') == first.headers.get('etag')
    assert json.loads(body(again))['profiles'] == json.loads(body(first))['profiles']


def test_a_session_principal_is_not_handed_another_identitys_rows(reads):
    """Root's case (a): a dashboard session principal must not see rows whose stamp is somebody else's."""
    foreign_chats(reads, 5)
    listed = reads.api.native.conversation_list('owner', 'basic', 'default', False,
                                                'auth:v1:["basic","dashboard","owner"]', 200)
    assert not [row['id'] for row in listed['sessions'] if row['id'].startswith('chat-default-other-')]


# ── round 2: the store crowded by other identities, and the principal branch ──────────────────────────────
PRINCIPAL = 'auth:v1:["basic","dashboard","owner"]'
FOREIGN = 'basic:someone-else'
NewSession = importlib.import_module('persistence.conversation.sessions').NewSession


@pytest.fixture
def crowded(reads):
    """A 2,000-row store where 1,850 rows are another identity's and newest: the demo's shape at the brief's size.

    The owner's chats arrive first, so every one of them sits below the newest 400 rows the windowed read sees —
    the shape that made round 1 re-read the whole store on every cache miss.
    """
    store = reads.stores['default']
    for index in range(1850):
        store.sessions.create(NewSession(session_id='chat-default-other-%04d' % index, source='local', user_id=FOREIGN))
    return reads


def perf_home_rows(reads, limit=400):
    """Hermes' own listing of this store, unseen by the plugin: the release branch's page, by construction."""
    import perf_home
    return perf_home.listing_rows(reads.stores['default'], include_hidden=False, limit=limit)


def owner_ids(reads, limit=None):
    """The rows Hermes' own listing holds for this phone, in Hermes' order: the release branch's answer for the phone."""
    return [row['id'] for row in perf_home_rows(reads, limit=None) if row.get('user_id') == 'basic:owner'][:limit]


def listed_ids(reads, path='/api/plugins/beacon/mobile/sessions?profile=default'):
    response = reads.client.get(path)
    assert response.status_code == 200, response.text
    return [row['id'] for row in json.loads(body(response))['sessions']]


def p95(values):
    return sorted(values)[max(0, int(len(values) * 0.95) - 1)]


def test_a_store_crowded_by_another_identity_answers_this_owner_warm(crowded, monkeypatch):
    """Gap 1: the answer is this owner's rows, and a foreign write no longer makes the read list the whole store.

    Round 1 re-read the store on every cache miss — 262 ms window-free, 60 ms windowed on the demo — so a store
    shared with another identity, whose writes move the profile's `state.db` constantly, never got the saved answer.
    The slice is now questioned per chat, and the store work of a warm read is that question (~0.5 ms here).
    """
    expected = owner_ids(crowded)
    assert len(expected) == CHATS, len(expected)
    assert listed_ids(crowded) == expected  # builds the saved slice, the long way
    listed = []
    real = crowded.api.native.listing_rows
    monkeypatch.setattr(crowded.api.native, 'listing_rows',
                        lambda *args: (listed.append(args), real(*args))[1])
    store = crowded.stores['default']
    key = ('sessions', 'owner', 'default', False, 200, None)
    token = crowded.api._read_cache[key][5]
    tag = crowded.api._read_cache[key][1]
    costs = []
    for index in range(10):
        store.sessions.create(NewSession(session_id='chat-default-other-busy-%02d' % index, source='local', user_id=FOREIGN))
        assert listed_ids(crowded) == expected
        started = time.perf_counter()
        current = crowded.api.native.session_token('default', 'basic:owner', False, 200, None)
        costs.append((time.perf_counter() - started) * 1000)
        assert current == token
        answered = crowded.client.get('/api/plugins/beacon/mobile/sessions?profile=default',
                                      headers={'If-None-Match': tag})
        assert answered.status_code == 304, answered.text
    assert listed == [], 'a foreign write made this read list the whole store again'
    # A foreign chat's own message moves the store's newest activity without adding a row: that is the demo's cron
    # traffic, and it must not cost this owner a read either.
    from persistence.conversation.messages import NewMessage
    store.messages.append('chat-default-other-0000', NewMessage(role='user', content='a synthetic foreign turn'))
    assert listed_ids(crowded) == expected
    assert listed == [], 'a foreign chat moving made this read list the whole store again'
    print('token check p50 %.2f ms p95 %.2f ms over %d reads' % (statistics.median(costs), p95(costs), len(costs)))
    assert p95(costs) < 50, 'the store work of a warm read is %.1f ms p95' % p95(costs)


def expected_rows(reads):
    """The saved slice's own rows, as the plugin cached them: what a warm read has to prove still current."""
    return reads.api._read_cache[('sessions', 'owner', 'default', False, 200, None)][2]['sessions']


def facts_of(reads):
    return reads.api._read_cache[('sessions', 'owner', 'default', False, 200, None)][4]


@pytest.mark.parametrize('broken', ['no-handle', 'raising-handle', 'facts-raise', 'always-changed'])
def test_the_saved_slice_fails_open(reads, monkeypatch, broken):
    """Gap 1: a wrong, stale or missing slice is the full owner-filtered read, never fewer rows."""
    import contextlib
    expected = owner_ids(reads)
    assert len(expected) == CHATS
    assert listed_ids(reads) == expected  # build the saved slice first
    if broken == 'no-handle':
        monkeypatch.delattr(reads.server, '_profile_db')
    elif broken == 'raising-handle':
        @contextlib.contextmanager
        def _profile_db(params, writer=False):
            raise RuntimeError('the shared store handle is gone')
            yield  # pragma: no cover - a contextmanager whose enter raises never yields
        monkeypatch.setattr(reads.server, '_profile_db', _profile_db)
    elif broken == 'facts-raise':
        def facts(profile):
            raise RuntimeError('the store went away')
        monkeypatch.setattr(reads.api.native, 'slice_facts', facts)
    else:
        monkeypatch.setattr(reads.api.native, 'slice_changed', lambda *args: True)
    foreign_chats(reads, 2)  # the profile's store moves either way, so the saved slice is questioned
    assert listed_ids(reads) == expected


def dashboard_client(reads):
    """The same router behind the credentials the app sends: an issuer makes `voice_principal` fire.

    `X-Test-Issuer` selects the credential shape: `dashboard` (the cookie/bearer login) by default,
    `session-token` (the `X-Hermes-Session-Token` the app sends for a loopback Hermes), or `none` for a request with
    no verified session at all. Hermes sets `request.state.session` for all three in production; this stands in for it.
    """
    from fastapi import FastAPI, Request
    from fastapi.testclient import TestClient
    app = FastAPI()
    app.state.auth_required = True

    @app.middleware('http')
    async def session(request: Request, call_next):
        shape = request.headers.get('x-test-issuer', 'dashboard')
        request.state.session = None if shape == 'none' else SimpleNamespace(
            user_id='owner', provider='basic', display_name='Fixture', issuer=shape)
        return await call_next(request)

    app.include_router(reads.api.router, prefix='/api/plugins/beacon')
    return TestClient(app)


def credential(shapes=('dashboard', 'session-token', 'none')):
    return [{'X-Test-Issuer': shape} for shape in shapes]


def release_branch_principal_rows(reads, principal=PRINCIPAL):
    """What the release branch answers this caller: the newest page, each row put through `owns_row` on its own."""
    return [row['id'] for row in perf_home_rows(reads, limit=400)
            if reads.api.native.owns_row('owner', 'basic', 'default', row['id'], row, principal)][:200]


def test_a_principal_gets_the_release_branchs_page_in_the_release_branchs_order(reads, monkeypatch):
    """Gap 2: the same ids in the same order as the release branch, and not one `session.list` (0.9-1.2 s live)."""
    foreign_chats(reads, 30)
    expected = release_branch_principal_rows(reads)
    assert expected
    monkeypatch.setattr(reads.api.native, 'rpc',
                        lambda *args, **kwargs: pytest.fail('the principal read waited on session.list'))
    client = dashboard_client(reads)
    response = client.get('/api/plugins/beacon/mobile/sessions?profile=default')
    assert response.status_code == 200, response.text
    assert [row['id'] for row in json.loads(body(response))['sessions']] == expected
    threads = client.get('/api/plugins/beacon/mobile/threads?profile=default')
    assert threads.status_code == 200, threads.text


def test_a_principal_is_refused_a_foreign_row_at_every_limit(reads):
    """Gap 2, Root's security rule: a foreign row is refused at every limit, on every route."""
    store = reads.stores['default']
    for index in range(420):
        store.sessions.create(NewSession(session_id='chat-default-other-%03d' % index, source='local', user_id=FOREIGN))
    store.sessions.create(NewSession(session_id='chat-default-other-thread', source='android_thread', user_id=FOREIGN))
    client = dashboard_client(reads)
    for limit in (1, 50, 200):
        payload = json.loads(body(client.get('/api/plugins/beacon/mobile/history?profiles=all&limit=%d' % limit)))
        for name, held in payload['profiles'].items():
            ids = [row['id'] for row in held['sessions']]
            assert len(ids) <= limit, (name, limit, len(ids))
            assert not [stored for stored in ids if stored.startswith('chat-default-other-')], (name, limit)
    listed = json.loads(body(client.get('/api/plugins/beacon/mobile/sessions?profile=default')))
    assert not [row['id'] for row in listed['sessions'] if row['id'].startswith('chat-default-other-')]
    assert client.get('/api/plugins/beacon/mobile/sessions/chat-default-other-open?profile=default').status_code == 404
    answered = client.get('/api/plugins/beacon/mobile/threads?profile=default')
    assert answered.status_code == 200, answered.text
    threads = json.loads(body(answered))['threads']
    assert not [row['id'] for row in threads if row['id'].startswith('chat-default-other-')]


def test_a_principals_tag_covers_only_the_rows_it_returns(reads):
    """Gap 2, Root's rule: the tag moves for this caller's own visible change, never for somebody else's write."""
    client = dashboard_client(reads)
    path = '/api/plugins/beacon/mobile/sessions?profile=default'
    tag = client.get(path).headers.get('etag')
    assert tag
    assert client.get(path, headers={'If-None-Match': tag}).status_code == 304
    foreign_chats(reads, 3)
    assert client.get(path).headers.get('etag') == tag
    from persistence.conversation.messages import NewMessage
    store = reads.stores['default']
    store.messages.append('chat-default-00002', NewMessage(role='user', content='one more synthetic turn'))
    assert client.get(path).headers.get('etag') != tag


def test_a_principal_page_does_not_read_a_row_at_a_time(reads, monkeypatch):
    """Gap 2: the page's work does not follow the number of rows it returns.

    One page, one ownership decision: a per-row decision made a 150-row page cost 6 s at the crowded size, and a
    per-row store read was the 1.1-2.4 s the release branch pays a dashboard session.
    """
    pages = []
    real = reads.api.native.page_owned
    monkeypatch.setattr(reads.api.native, 'page_owned', lambda *args: (pages.append(args), real(*args))[1])
    client = dashboard_client(reads)
    with Lookups(reads.stores['default']) as lookups:
        response = client.get('/api/plugins/beacon/mobile/sessions?profile=default')
    assert response.status_code == 200, response.text
    assert len(json.loads(body(response))['sessions']) == CHATS
    assert len(lookups.sessions) == 0, '%d per-row reads for %d chats' % (len(lookups.sessions), CHATS)
    assert len(pages) == 1, '%d ownership decisions for one page of %d chats' % (len(pages), CHATS)


def test_history_answers_the_same_caller_the_chat_list_does(reads):
    """Gap 2, Root's rule: per credential shape, History lists exactly what the chat list lists, in the same order.

    Root found this at 2bfc4e49: History read every profile as an uncredentialed caller while the chat list honoured
    the verified session, so a signed-in app would have seen 191 rows in one place and 14 in the other.
    """
    foreign_chats(reads, 30)
    client = dashboard_client(reads)
    for headers in credential(('dashboard', 'session-token')):
        single = client.get('/api/plugins/beacon/mobile/sessions?profile=default', headers=headers)
        assert single.status_code == 200, single.text
        listed = [row['id'] for row in json.loads(body(single))['sessions']]
        history = client.get('/api/plugins/beacon/mobile/history?profiles=all&limit=200', headers=headers)
        assert history.status_code == 200, history.text
        held = json.loads(body(history))['profiles']['default']['sessions']
        assert [row['id'] for row in held] == listed, headers
        threads = client.get('/api/plugins/beacon/mobile/threads?profile=default', headers=headers)
        assert threads.status_code == 200, threads.text
        listed_threads = {row['id'] for row in json.loads(body(threads))['threads']}
        assert listed_threads <= set(listed), headers


def test_the_release_branch_order_holds_for_history_and_threads_too(reads):
    """Gap 2: History and Threads answer the release branch's ids and order, for a signed-in caller and for the phone."""
    foreign_chats(reads, 12)
    client = dashboard_client(reads)
    expected = release_branch_principal_rows(reads)
    assert expected
    for headers in credential(('dashboard', 'session-token')):
        history = json.loads(body(client.get('/api/plugins/beacon/mobile/history?profiles=all&limit=200', headers=headers)))
        assert [row['id'] for row in history['profiles']['default']['sessions']] == expected, headers
    # The uncredentialed caller (the server-side path) still gets the owner's own slice.
    uncredentialed = reads.api.native.conversation_list('owner', 'basic', 'default', False, None, 200)
    assert [row['id'] for row in uncredentialed['sessions']] == owner_ids(reads)


def test_a_saved_answer_is_never_served_to_another_caller(reads):
    """Gap 2, Root's rule: no saved answer crosses a principal, and none is saved under one.

    Every saved answer is keyed by its caller. A principal's page is saved only when its direct token proves the
    page unchanged; no answer is inserted under another caller's key.
    """
    import asyncio
    # A caller without a principal, saved the long way: the server-side path (scheduled posts, bot mode).
    tag, uncredentialed = asyncio.run(reads.api._profile_list('owner', 'basic', 'default', False, 200, None))
    keys = [key for key in reads.api._read_cache if key[0] == 'sessions']
    assert keys and all(key[5] is None for key in keys), keys
    client = dashboard_client(reads)
    for headers in credential(('dashboard', 'session-token')):
        answered = json.loads(body(client.get('/api/plugins/beacon/mobile/sessions?profile=default', headers=headers)))
        ids = [row['id'] for row in answered['sessions']]
        # This principal's saved answer stays under its own key; the uncredentialed answer under `None` is untouched.
        keys = [key for key in reads.api._read_cache if key[0] == 'sessions']
        assert [key[5] for key in keys].count(None) == 1, keys
        assert any(key[5] == PRINCIPAL for key in keys), keys
        saved = reads.api._read_cache[('sessions', 'owner', 'default', False, 200, PRINCIPAL)][2]
        assert [row['id'] for row in saved['sessions']] == ids
        assert ids
    # And the uncredentialed read still answers what it saved: the other caller's page never replaced it.
    again_tag, again = asyncio.run(reads.api._profile_list('owner', 'basic', 'default', False, 200, None))
    assert again_tag == tag and again == uncredentialed


# ── round 3: the thread list from one owner-scoped statement ─────────────────────────────────────────────────────
def thread_oracle(reads, marked=()):
    """Hermes' own listing kept to this owner's thread chats: what /mobile/threads owes this caller, in Hermes' order.

    The release branch answered the profile-wide page and filtered it, so a store crowded by another identity
    answered none of this owner's threads. Hermes' own window-free listing, kept to the owner and to what Beacon
    calls a thread, is the answer's real shape.
    """
    native = reads.api.native
    marked = set(marked)
    return [row['id'] for row in perf_home_rows(reads, limit=None)
            if row.get('user_id') == 'basic:owner'
            and (row.get('source') in native.THREAD_SOURCES or row.get('created_source') in native.THREAD_SOURCES
                 or row['id'] in marked)]


def thread_ids(reads, headers=None, client=None):
    response = (client or reads.client).get('/api/plugins/beacon/mobile/threads?profile=default', headers=headers)
    assert response.status_code == 200, response.text
    return [row['id'] for row in json.loads(body(response))['threads']]


def test_the_thread_list_is_exactly_this_callers_own_threads_in_hermes_order(reads):
    """Round 3: every caller shape gets this caller's own threads, in Hermes' order, and no foreign thread.

    The store is the demo's shape — another identity holds the newest 420 rows — so the page the signed-in branch
    read held none of this owner's rows: its threads were answered empty while the phone's own path answered them.
    """
    native = reads.api.native
    store = reads.stores['default']
    # The store stamps created_source from the creating surface, so one row covers both thread markers.
    store.sessions.create(NewSession(session_id='chat-default-own-thread', source='android_thread',
                                     user_id='basic:owner'))
    store.sessions.create(NewSession(session_id='chat-default-other-thread', source='android_thread', user_id=FOREIGN))
    foreign_chats(reads, 420)
    native.mark_thread('owner', 'default', 'chat-default-00003')
    expected = thread_oracle(reads, {'chat-default-00003'})
    assert 'chat-default-own-thread' in expected and 'chat-default-00003' in expected
    assert 'chat-default-other-thread' not in expected
    client = dashboard_client(reads)
    for headers in credential(('dashboard', 'session-token')):
        assert thread_ids(reads, headers, client) == expected, headers
    assert thread_ids(reads) == expected                                  # the phone's own read
    assert [row['id'] for row in native.threads('owner', 'basic', 'default')] == expected


def test_a_thread_read_runs_at_most_two_statements_and_never_the_stores_page(reads, monkeypatch):
    """Round 3: the marked ids by id plus the source rows by page — not a 200-row page, a whole-store re-read and a
    preview subquery for every one of the 1,850 rows it then discarded.

    Live, the page-shaped read cost 215 ms p95 at the crowded size against a 50 ms budget.
    """
    native = reads.api.native
    foreign_chats(reads, 420)
    native.mark_thread('owner', 'default', 'chat-default-00001')
    monkeypatch.setattr(native, 'conversation_list',
                        lambda *args, **kwargs: pytest.fail('the thread list read the whole page'))
    statements = []
    real = native._store_sql
    monkeypatch.setattr(native, '_store_sql',
                        lambda db, statement, params=(): (statements.append(statement), real(db, statement, params))[1])
    with Lookups(reads.stores['default']) as lookups:
        assert thread_ids(reads) == ['chat-default-00001']
    assert not lookups.sessions, '%d per-row store reads' % len(lookups.sessions)
    assert len([statement for statement in statements if statement.startswith('WITH')]) == 1, statements


def test_a_marked_thread_is_never_dropped_for_a_newer_thread_row(reads):
    """Root's condition (10 Dec): a mark is taken first, so hundreds of newer threads cannot push it out of the page."""
    native = reads.api.native
    native.mark_thread('owner', 'default', 'chat-default-00000')
    for index in range(210):
        reads.stores['default'].sessions.create(NewSession(session_id='chat-default-thread-%03d' % index,
                                                          source='android_thread', user_id='basic:owner'))
    listed = thread_ids(reads)
    assert 'chat-default-00000' in listed, listed[-3:]
    assert len(listed) == native.THREAD_PAGE, len(listed)
    # What fills the rest of the page is Hermes' own order: the rows it names drop off, the order of the rest holds.
    assert listed == [stored for stored in thread_oracle(reads, {'chat-default-00000'}) if stored in set(listed)]
    # A chat that is a marked thread AND a thread row is one chat: the mark's own statement and the source page overlap.
    native.mark_thread('owner', 'default', 'chat-default-thread-003')
    assert len(thread_ids(reads)) == len(set(thread_ids(reads))) == native.THREAD_PAGE


def test_the_thread_page_honours_the_callers_window_and_caps_it(reads):
    """Root's condition (10 Dec): the app's own limit is honoured and a hard ceiling keeps the body bounded."""
    for index in range(210):
        reads.stores['default'].sessions.create(NewSession(session_id='chat-default-thread-%03d' % index,
                                                          source='android_thread', user_id='basic:owner'))
    path = '/api/plugins/beacon/mobile/threads?profile=default'
    assert len(json.loads(body(reads.client.get(path + '&limit=5')))['threads']) == 5
    assert len(json.loads(body(reads.client.get(path + '&limit=1000')))['threads']) == reads.api.native.THREAD_PAGE
    assert reads.api.native.THREAD_PAGE == 200
    assert reads.client.get(path + '&limit=soon').status_code == 400


def test_every_listed_thread_opens(reads):
    """Root's condition (10 Dec): a row the list shows is a row the same ownership rule lets the caller open."""
    native = reads.api.native
    native.mark_thread('owner', 'default', 'chat-default-00004')
    reads.stores['default'].sessions.create(NewSession(session_id='chat-default-own-thread', source='android_thread',
                                                      user_id='basic:owner'))
    client = dashboard_client(reads)
    for headers in (None, *credential(('dashboard', 'session-token'))):
        listed = thread_ids(reads, headers, client)
        assert listed
        for stored in listed:
            opened = (client if headers else reads.client).get(
                '/api/plugins/beacon/mobile/sessions/%s?profile=default' % stored, headers=headers)
            assert opened.status_code == 200, (headers, stored, opened.text)


def test_a_foreign_thread_is_never_this_callers_thread(reads):
    """Round 3, Root's security rule: another identity's thread chat is not listed at any caller shape."""
    store = reads.stores['default']
    for index in range(30):
        store.sessions.create(NewSession(session_id='chat-default-other-thread-%02d' % index, source='android_thread',
                                         user_id=FOREIGN))
    reads.api.native.mark_thread('owner', 'default', 'chat-default-00002')
    client = dashboard_client(reads)
    assert thread_ids(reads) == ['chat-default-00002']
    for headers in credential(('dashboard', 'session-token')):
        assert thread_ids(reads, headers, client) == ['chat-default-00002'], headers


def test_a_principal_is_refused_a_row_stamped_for_its_execution_without_a_binding(reads):
    """Round 3: the new read keeps `owns_row`'s rule — a host execution stamp needs Beacon's own provenance.

    The statement selects it because it is one of this caller's own stamps; the page's ownership decision is what
    refuses it, and that decision is the release branch's, not a new one.
    """
    native = reads.api.native
    execution = native.execution_subject('owner', 'basic', PRINCIPAL)
    assert execution != PRINCIPAL
    reads.stores['default'].sessions.create(NewSession(session_id='chat-default-execution-thread',
                                                       source='android_thread', user_id=execution))
    assert reads.stores['default'].sessions.get('chat-default-execution-thread')
    client = dashboard_client(reads)
    for headers in credential(('dashboard', 'session-token')):
        assert 'chat-default-execution-thread' not in thread_ids(reads, headers, client), headers


def test_a_marked_thread_older_than_the_newest_page_is_still_listed(reads):
    """Round 3: the app's threads are older than its newest chats, so a mark is resolved by id, never by the window."""
    native = reads.api.native
    native.mark_thread('owner', 'default', 'chat-default-00000')
    for index in range(210):
        reads.stores['default'].sessions.create(NewSession(session_id='chat-default-fresh-%03d' % index,
                                                           source='android', user_id='basic:owner'))
    expected = thread_oracle(reads, {'chat-default-00000'})
    assert expected
    assert thread_ids(reads) == expected
    assert [row['id'] for row in native.threads('owner', 'basic', 'default')] == expected


def test_a_store_without_the_columns_a_thread_read_needs_answers_the_long_way(reads, monkeypatch, caplog):
    """Round 3, Root's rule: an older or newer Hermes fails open onto the long read, never onto fewer rows."""
    native = reads.api.native
    native.mark_thread('owner', 'default', 'chat-default-00001')
    expected = thread_oracle(reads, {'chat-default-00001'})
    assert expected == ['chat-default-00001']
    real = native._store_sql

    def without(column):
        def store_sql(db, statement, params=()):
            found = real(db, statement, params)
            if not statement.startswith('PRAGMA table_info(sessions)'): return found
            return [row for row in found if row[1] != column]
        return store_sql

    for column in ('hidden', 'last_activity_at', 'created_source'):
        native._THREAD_READY.clear()
        monkeypatch.setattr(native, '_store_sql', without(column))
        with caplog.at_level('WARNING'):
            assert native.thread_store('default') is False, column
        assert column in caplog.text, caplog.text
        # The route answers the same rows through the long read: the fast read refusing never costs this owner a row.
        assert thread_ids(reads) == expected, column
        assert [row['id'] for row in native.threads('owner', 'basic', 'default')] == expected


def test_the_startup_probe_checks_every_configured_profile(reads, monkeypatch):
    """Round 3: the column check runs once at startup, over every configured profile, and never raises into the plugin."""
    native = reads.api.native
    native._THREAD_READY.clear()
    real = native.thread_store
    asked = []
    monkeypatch.setattr(native, 'thread_store', lambda profile: (asked.append(profile), real(profile))[1])
    native.check_thread_store(lambda: ({}, ['default', 'work']))
    assert asked == ['default', 'work']
    monkeypatch.setattr(native, 'thread_store', lambda profile: 1 / 0)   # a probe that raises must not reach startup
    native.check_thread_store(lambda: ({}, ['default']))


def test_the_threads_tag_covers_only_the_rows_it_returns(reads):
    """Round 3, Root's rule: another identity's write never moves this caller's thread tag."""
    path = '/api/plugins/beacon/mobile/threads?profile=default'
    reads.api.native.mark_thread('owner', 'default', 'chat-default-00001')
    tag = reads.client.get(path).headers.get('etag')
    assert tag
    foreign_chats(reads, 30)
    assert reads.client.get(path).headers.get('etag') == tag
    reads.api.native.mark_thread('owner', 'default', 'chat-default-00002')
    assert reads.client.get(path).headers.get('etag') != tag


# ── round 4: the change token, the one-statement list, cold preparation, and lineage ─────────────
def test_round4_change_token_answers_a_principal_304_without_rebuilding(reads, monkeypatch):
    """Round 4: a signed-in 304 is decided from a caller-scoped token, before any page is built.

    The base saved only the uncredentialed answer, so every signed-in read built the page and only
    then compared tags (161 ms live for 0 bytes). One foreign write makes the file signature differ;
    the token must still prove this caller's page unchanged.
    """
    foreign_chats(reads, 30)
    client = dashboard_client(reads)
    headers = credential(('dashboard',))[0]
    first = client.get('/api/plugins/beacon/mobile/sessions?profile=default', headers=headers)
    assert first.status_code == 200, first.text
    tag = first.headers.get('etag')
    assert tag
    foreign_chats(reads, 1)
    monkeypatch.setattr(reads.api.native, 'principal_rows',
                        lambda *args, **kwargs: pytest.fail('the 304 built the principal page'))
    monkeypatch.setattr(reads.api.native, 'listing_rows',
                        lambda *args, **kwargs: pytest.fail('the 304 built the phone page'))
    monkeypatch.setattr(reads.api, '_read_response',
                        lambda *args, **kwargs: pytest.fail('the 304 encoded a response body'))
    again = client.get('/api/plugins/beacon/mobile/sessions?profile=default',
                       headers={**headers, 'If-None-Match': tag})
    assert again.status_code == 304, again.text
    assert not again.content


def test_round4_fresh_parity_all_callers_on_the_direct_read(reads, monkeypatch):
    """Round 4: every caller shape gets the release branch's ids and order from the direct read.

    `list_sessions` is disabled after the oracle is computed, so the long store API cannot rescue
    the route: this is the fresh SQL path doing the work. The principal answer is still the release
    branch's page-then-ownership answer (parity, not a wider page).
    """
    foreign_chats(reads, 50)
    phone_expected = owner_ids(reads)
    client = dashboard_client(reads)
    expected = {None: phone_expected,
                'dashboard': release_branch_principal_rows(reads),
                'session-token': release_branch_principal_rows(reads)}
    monkeypatch.setattr(reads.stores['default'].sessions, 'list_sessions',
                        lambda *args, **kwargs: pytest.fail('the fresh list used the store API'))
    for shape, ids in expected.items():
        headers = {} if shape is None else {'X-Test-Issuer': shape}
        listing = client.get('/api/plugins/beacon/mobile/sessions?profile=default', headers=headers)
        assert listing.status_code == 200, (shape, listing.text)
        assert [row['id'] for row in json.loads(body(listing))['sessions']] == ids, shape
        history = client.get('/api/plugins/beacon/mobile/history?profiles=all&limit=200', headers=headers)
        assert history.status_code == 200, (shape, history.text)
        assert [row['id'] for row in json.loads(body(history))['profiles']['default']['sessions']] == ids, shape


def test_round4_sessions_and_history_run_one_direct_store_statement(reads, monkeypatch):
    """Round 4: one owner-scoped statement, no per-chat reads, and no column-star projection."""
    native = reads.api.native
    native._SESSION_READY.clear()
    native.session_store_ready('default')
    statements = []
    real = native._store_sql

    def store_sql(db, statement, params=()):
        if statement.startswith('WITH store') and 'FROM sessions s' in statement:
            statements.append(statement)
        return real(db, statement, params)

    monkeypatch.setattr(native, '_store_sql', store_sql)
    with Lookups(reads.stores['default']) as lookups:
        reads.api._read_cache.clear()
        response = reads.client.get('/api/plugins/beacon/mobile/sessions?profile=default')
        assert response.status_code == 200, response.text
        assert len(json.loads(body(response))['sessions']) == CHATS
        assert len(statements) == 1, statements
        assert 's.*' not in statements[0]
        assert not lookups.sessions, lookups.sessions


def test_round4_cold_read_is_warmed_once_per_store(reads, monkeypatch):
    """Round 4: registration prepares the read once; the first phone request pays no schema probe."""
    native = reads.api.native
    native._SESSION_READY.clear()
    prisma = []
    real = native._store_sql

    def store_sql(db, statement, params=()):
        if statement.startswith('PRAGMA table_info(sessions)'):
            prisma.append(statement)
        return real(db, statement, params)

    monkeypatch.setattr(native, '_store_sql', store_sql)
    native.check_session_store(lambda: ({}, ['default']))
    assert len(prisma) == 1, prisma
    reads.api._read_cache.clear()
    response = reads.client.get('/api/plugins/beacon/mobile/sessions?profile=default')
    assert response.status_code == 200, response.text
    assert len(prisma) == 1, 'the first request repeated the schema probe'


def test_round4_a_compression_continuation_is_listed_as_hermes_tip(reads, monkeypatch):
    """Round 4: a thread that compressed is answered at its tip, without leaving the fast read."""
    store = reads.stores['default']
    root = 'chat-default-thread-root'
    tip = 'chat-default-thread-tip'
    store.sessions.create(NewSession(session_id=root, source='android_thread', user_id='basic:owner'))
    store.sessions.end(root, 'compression')
    store.sessions.create(NewSession(session_id=tip, source='android_thread', user_id='basic:owner',
                                    parent_session_id=root))
    reads.api.native.mark_thread('owner', 'default', root)
    expected = thread_oracle(reads, {root, tip})
    assert expected == [tip], expected
    monkeypatch.setattr(reads.api.native, 'conversation_list',
                        lambda *args, **kwargs: pytest.fail('the fast thread read refused the continuation'))
    assert thread_ids(reads) == [tip]
    opened = reads.client.get('/api/plugins/beacon/mobile/sessions/%s?profile=default' % tip)
    assert opened.status_code == 200, opened.text


def test_round4_a_delegate_thread_is_hidden_without_the_long_read(reads, monkeypatch):
    """Round 4: Hermes hides delegate runs; the fast statement does the same and still answers threads."""
    store = reads.stores['default']
    store.sessions.create(NewSession(session_id='chat-default-own-thread', source='android_thread',
                                    user_id='basic:owner'))
    store.sessions.create(NewSession(session_id='chat-default-delegate-thread', source='android_thread',
                                    user_id='basic:owner', parent_session_id='chat-default-00000',
                                    model_config={'_delegate_from': 'chat-default-00000'}))
    monkeypatch.setattr(reads.api.native, 'conversation_list',
                        lambda *args, **kwargs: pytest.fail('the fast thread read refused a delegate marker'))
    assert thread_ids(reads) == ['chat-default-own-thread']


def test_round4_more_than_four_hundred_marks_are_answered_by_the_statement(reads, monkeypatch):
    """Round 4: the old 400-mark refusal is gone; marks are supplied through JSON, not bound one by one."""
    store = reads.stores['default']
    ids = []
    for index in range(430):
        sid = 'chat-default-mark-%03d' % index
        store.sessions.create(NewSession(session_id=sid, source='local', user_id='basic:owner'))
        reads.api.native.mark_thread('owner', 'default', sid)
        ids.append(sid)
    expected = [sid for sid in thread_oracle(reads, set(ids)) if sid in set(ids)][:reads.api.native.THREAD_PAGE]
    assert len(expected) == 200
    monkeypatch.setattr(reads.api.native, 'conversation_list',
                        lambda *args, **kwargs: pytest.fail('more than 400 marks took the long read'))
    assert thread_ids(reads) == expected


def test_round4_a_principal_page_is_complete_beyond_the_newest_window(reads):
    """Root's rule (10 Dec): a fixed newest window may not decide the page.

    Another identity owns more newer rows than any window holds; the caller's older chats are still its page,
    in Hermes' order. Every limit is the whole store's newest owned ids, and a short page is complete only
    because the store ends.
    """
    store = reads.stores['default']
    for index in range(1000):
        store.sessions.create(NewSession(session_id='chat-default-newer-other-%04d' % index,
                                         source='local', user_id=FOREIGN))
    every = perf_home_rows(reads, limit=None)
    owned = [row['id'] for row in every
             if reads.api.native.owns_row('owner', 'basic', 'default', row['id'], row, PRINCIPAL)]
    assert len(owned) >= CHATS
    for limit in (1, 10, 200):
        page = reads.api.native.conversation_list('owner', 'basic', 'default', False, PRINCIPAL, limit)['sessions']
        assert [row['id'] for row in page] == owned[:limit], limit
    client = dashboard_client(reads)
    answered = json.loads(body(client.get('/api/plugins/beacon/mobile/sessions?profile=default')))
    assert [row['id'] for row in answered['sessions']] == owned[:200]


# ── round 5: children on the chat list, the principal token, and the no-lineage thread read ───────────
def round5_release_rows(reads):
    """Hermes' own whole-store listing: the release branch's answer before ownership, tips projected."""
    import perf_home
    return perf_home.listing_rows(reads.stores['default'], include_hidden=False, limit=None)


def round5_owner_ids(reads, limit=200):
    return [row['id'] for row in round5_release_rows(reads)
            if row.get('user_id') == 'basic:owner'][:limit]


def round5_principal_ids(reads, limit=200):
    native = reads.api.native
    return [row['id'] for row in round5_release_rows(reads)
            if native.owns_row('owner', 'basic', 'default', row['id'], row, PRINCIPAL)][:limit]


def round5_page_ids(reads, client=None, headers=None):
    response = (client or reads.client).get('/api/plugins/beacon/mobile/sessions?profile=default', headers=headers)
    assert response.status_code == 200, response.text
    return [row['id'] for row in json.loads(body(response))['sessions']]


def round5_tag(reads, client=None, headers=None):
    response = (client or reads.client).get('/api/plugins/beacon/mobile/sessions?profile=default', headers=headers)
    assert response.status_code == 200, response.text
    return response.headers.get('etag'), [row['id'] for row in json.loads(body(response))['sessions']]


def round5_same_fields(row, truth):
    """The answered row carries Hermes' projected values, field for field."""
    for field in ('title', 'preview', 'message_count', 'started_at', 'last_active', 'source',
                  'created_source', 'model', 'pinned', 'archived', 'hidden'):
        if field in ('title', 'preview', 'source', 'created_source', 'model'):
            same = (row.get(field) or '') == (truth.get(field) or '')
        elif field in ('pinned', 'archived', 'hidden'):
            same = bool(row.get(field)) == bool(truth.get(field))
        else:
            same = row.get(field) == truth.get(field)
        assert same, (row['id'], field, row.get(field), truth.get(field))


def test_round5_chat_list_on_a_store_with_compression_children(children_reads, monkeypatch):
    """Round 5, gap 1: the fast owner statement answers a store whose chats compressed.

    The oracle is Hermes' whole-store listing with its own tip projection: a compression root is surfaced
    as its deepest continuation, keeps the root's started_at, and takes the tip's title, preview and count.
    Both routes must answer that page, at every limit, without the release read or the RPC.
    """
    expected = round5_owner_ids(children_reads)
    assert len(expected) == 200, len(expected)
    assert 'chat-default-compressed-199-c2' in expected          # a three-deep tip
    assert 'chat-default-delegate-000' not in expected
    assert 'chat-default-archived-000' not in expected
    assert 'chat-default-other-0000' not in expected
    oracle = {row['id']: row for row in round5_release_rows(children_reads)}
    monkeypatch.setattr(children_reads.api.native, 'listing_rows',
                        lambda *args, **kwargs: pytest.fail('the children list took the release read'))
    monkeypatch.setattr(children_reads.api.native, 'rpc',
                        lambda *args, **kwargs: pytest.fail('the children list waited on session.list'))
    listed = round5_page_ids(children_reads)
    assert listed == expected
    for limit in (1, 10, 200):
        history = children_reads.client.get('/api/plugins/beacon/mobile/history?profiles=all&limit=%d' % limit)
        assert history.status_code == 200, history.text
        held = json.loads(body(history))['profiles']['default']['sessions']
        assert [row['id'] for row in held] == expected[:limit], limit
    answered = json.loads(body(children_reads.client.get('/api/plugins/beacon/mobile/sessions?profile=default')))
    for row in answered['sessions']:
        round5_same_fields(row, oracle[row['id']])


def test_round5_chat_list_owner_304_on_children(children_reads, monkeypatch):
    """Round 5: the owner's 304 on a compressed store is the cheap token, not the release read."""
    tag, listed = round5_tag(children_reads)
    assert tag and listed
    foreign_chats(children_reads, 1)
    monkeypatch.setattr(children_reads.api.native, 'listing_rows',
                        lambda *args, **kwargs: pytest.fail('the owner 304 took the release read'))
    monkeypatch.setattr(children_reads.api, '_read_response',
                        lambda *args, **kwargs: pytest.fail('the owner 304 encoded a body'))
    again = children_reads.client.get('/api/plugins/beacon/mobile/sessions?profile=default',
                                     headers={'If-None-Match': tag})
    assert again.status_code == 304, again.text
    assert not again.content


def test_round5_principal_parity_with_children(children_reads, monkeypatch):
    """Round 5: a signed-in principal's complete page follows the same chain projection."""
    expected = round5_principal_ids(children_reads)
    assert len(expected) == 200, len(expected)
    oracle = {row['id']: row for row in round5_release_rows(children_reads)}
    client = dashboard_client(children_reads)
    headers = credential(('dashboard',))[0]
    monkeypatch.setattr(children_reads.api.native, 'listing_rows',
                        lambda *args, **kwargs: pytest.fail('the principal read took the release read'))
    monkeypatch.setattr(children_reads.api.native, 'rpc',
                        lambda *args, **kwargs: pytest.fail('the principal read waited on session.list'))
    assert round5_page_ids(children_reads, client, headers) == expected
    for limit in (1, 10, 200):
        page = children_reads.api.native.conversation_list('owner', 'basic', 'default', False, PRINCIPAL, limit)
        assert [row['id'] for row in page['sessions']] == expected[:limit], limit
        for row in page['sessions']:
            round5_same_fields(row, oracle[row['id']])
        history = client.get('/api/plugins/beacon/mobile/history?profiles=all&limit=%d' % limit, headers=headers)
        assert history.status_code == 200, history.text
        held = json.loads(body(history))['profiles']['default']['sessions']
        assert [row['id'] for row in held] == expected[:limit], limit


def test_round5_principal_304_from_the_token_alone(children_reads, monkeypatch):
    """Round 5, gap 2: an unchanged page answers 304 without the completeness scan or a row build."""
    client = dashboard_client(children_reads)
    headers = credential(('dashboard',))[0]
    tag, listed = round5_tag(children_reads, client, headers)
    assert tag and listed
    foreign_chats(children_reads, 1)          # the store file moves; this caller's page does not
    native = children_reads.api.native
    monkeypatch.setattr(native, '_principal_page',
                        lambda *args, **kwargs: pytest.fail('the 304 ran the completeness scan'))
    monkeypatch.setattr(native, 'principal_rows',
                        lambda *args, **kwargs: pytest.fail('the 304 built the principal page'))
    monkeypatch.setattr(native, 'listing_rows',
                        lambda *args, **kwargs: pytest.fail('the 304 took the release read'))
    monkeypatch.setattr(children_reads.api, '_read_response',
                        lambda *args, **kwargs: pytest.fail('the 304 encoded a body'))
    again = client.get('/api/plugins/beacon/mobile/sessions?profile=default',
                       headers={**headers, 'If-None-Match': tag})
    assert again.status_code == 304, again.text
    assert not again.content


def test_round5_principal_304_within_ten_ms_of_the_floor(children_reads):
    """Round 5: the 304 token check sits within 10 ms of a route the plugin does not serve."""
    client = dashboard_client(children_reads)
    headers = credential(('dashboard',))[0]
    tag, _ = round5_tag(children_reads, client, headers)
    assert tag
    cache_millis, floor_millis = [], []
    for _ in range(25):
        started = time.perf_counter()
        assert client.get('/api/plugins/beacon/mobile/round5-no-such-route').status_code == 404
        floor_millis.append((time.perf_counter() - started) * 1000)
        started = time.perf_counter()
        response = client.get('/api/plugins/beacon/mobile/sessions?profile=default',
                              headers={**headers, 'If-None-Match': tag})
        assert response.status_code == 304, response.text
        cache_millis.append((time.perf_counter() - started) * 1000)
    print('principal 304 p50 %.2f p95 %.2f ms; floor p50 %.2f p95 %.2f ms'
          % (statistics.median(cache_millis), p95(cache_millis), statistics.median(floor_millis), p95(floor_millis)))
    assert p95(cache_millis) - p95(floor_millis) < 10, (p95(cache_millis), p95(floor_millis))


def test_round5_token_moves_on_every_page_change(children_reads):
    """Round 5, gap 2: every change that can alter a principal page moves its token.

    A non-page rename does not change the answer, but it still moves the token: the token may pay a 200 it
    did not need, never answer a 304 over a page that changed.
    """
    client = dashboard_client(children_reads)
    headers = credential(('dashboard',))[0]
    store = children_reads.stores['default']
    native = children_reads.api.native
    mobile = children_reads.api.mobile
    tag, page = round5_tag(children_reads, client, headers)
    owner_rows = round5_owner_ids(children_reads, limit=None)
    visible = set(owner_rows)
    assert tag and page

    def moved(label):
        nonlocal tag, page
        now, listed = round5_tag(children_reads, client, headers)
        assert now != tag, label
        tag, page = now, listed
        return listed

    def outside(): return next(sid for sid in owner_rows if sid in visible and sid not in page)

    store.sessions.set_title(page[0], 'Renamed page chat')
    moved('page rename')
    older = outside()
    store.sessions.set_title(older, 'Renamed older chat')
    moved('non-page rename')
    store.sessions.set_archived(page[0], True)
    visible.discard(page[0])
    moved('page archive')
    older = outside()
    store.sessions.set_archived(older, True)
    visible.discard(older)
    moved('non-page archive')
    from persistence.conversation.messages import NewMessage
    store.messages.append(page[0], NewMessage(role='user', content='one more page turn'))
    moved('page message')
    older = outside()
    store.messages.append(older, NewMessage(role='user', content='one more older turn'))
    moved('non-page message')
    store.sessions.delete(page[-1], media_root=str(children_reads.root / 'media'))
    visible.discard(page[-1])
    moved('page delete')
    older = outside()
    store.sessions.delete(older, media_root=str(children_reads.root / 'media'))
    visible.discard(older)
    moved('non-page delete')
    store.sessions.create(NewSession(session_id='chat-default-round5-new', source='local', user_id='basic:owner'))
    store.messages.append('chat-default-round5-new', NewMessage(role='user', content='a new owned chat'))
    visible.add('chat-default-round5-new')
    moved('new chat')

    execution = native.execution_subject('owner', 'basic', PRINCIPAL)
    session = 'chat-default-round5-bound'
    store.sessions.create(NewSession(session_id=session, source='local', user_id=execution))
    store.messages.append(session, NewMessage(role='user', content='a host-stamped chat'))
    assert session not in round5_page_ids(children_reads, client, headers)
    binding = {'home': native.profile_fingerprint('default'), 'profile': 'default', 'session': session,
               'owner': 'owner', 'provider': 'basic', 'principal': PRINCIPAL, 'execution': execution,
               'kind': 'canonical', 'request': 'round5-binding', 'runtime': ''}
    assert mobile.bind_native_conversation(binding)
    moved('new binding')
    assert session in page
    with mobile.connect() as conn:
        conn.execute('DELETE FROM native_conversations WHERE home=? AND profile=? AND session=?',
                     (binding['home'], 'default', session))
    moved('removed binding')
    assert session not in round5_page_ids(children_reads, client, headers)


def test_round5_thread_skips_recursion_without_lineage(reads, monkeypatch):
    """Round 5: a store with no children answers the thread list from one non-recursive statement."""
    native = reads.api.native
    reads.stores['default'].sessions.create(NewSession(session_id='chat-default-round5-thread',
                                                      source='android_thread', user_id='basic:owner'))
    statements = []
    real = native._store_sql

    def store_sql(db, statement, params=()):
        statements.append(statement)
        return real(db, statement, params)

    monkeypatch.setattr(native, '_store_sql', store_sql)
    expected = thread_ids(reads)
    assert expected == ['chat-default-round5-thread']
    page_statements = [statement for statement in statements if 'FROM sessions s' in statement and 'json_each' in statement]
    assert page_statements, statements
    assert not any('WITH RECURSIVE' in statement for statement in page_statements), page_statements


def test_round5_thread_keeps_lineage_with_children(children_reads):
    """Round 5: a compressed thread is still surfaced at its tip on a store that has children."""
    native = children_reads.api.native
    store = children_reads.stores['default']
    root = 'chat-default-thread-round5'
    store.sessions.create(NewSession(session_id=root, source='android_thread', user_id='basic:owner'))
    store.sessions.end(root, 'compression')
    tip = root + '-tip'
    store.sessions.create(NewSession(session_id=tip, source='android_thread', user_id='basic:owner',
                                    parent_session_id=root))
    native.mark_thread('owner', 'default', root)
    assert thread_ids(children_reads) == [tip]


# ── round 6: snapshot tags, thread windows, and work that belongs off the event loop ─────────────
def test_round6_a_rename_answers_the_snapshot_with_its_new_title(reads):
    """R7B 13: a rename changes the snapshot's body, so its tag must change too."""
    path = '/api/plugins/beacon/mobile/sessions/chat-default-00000?profile=default'
    first = reads.client.get(path)
    assert first.status_code == 200, first.text
    tag = first.headers.get('etag')
    assert tag
    reads.stores['default'].sessions.set_title('chat-default-00000', 'Round 6 renamed chat')
    again = reads.client.get(path, headers={'If-None-Match': tag})
    assert again.status_code == 200, 'a rename must not answer the old title from a 304'
    assert json.loads(body(again))['title'] == 'Round 6 renamed chat'


def test_round6_a_busy_principal_thread_page_is_filled_after_ownership(reads, monkeypatch):
    """R7B 10: rows the ownership rule refuses must not consume the caller's page window."""
    native = reads.api.native
    store = reads.stores['default']
    # The statement that answers ownership stamps is the one used on a store with continuation children.
    store.sessions.create(NewSession(session_id='chat-default-lineage-child', source='local', user_id='basic:owner',
                                     parent_session_id='chat-default-00000'))
    store.sessions.create(NewSession(session_id='chat-default-owned-thread', source='android_thread',
                                     user_id='basic:owner'))
    execution = native.execution_subject('owner', 'basic', PRINCIPAL)
    for index in range(3):
        store.sessions.create(NewSession(session_id='chat-default-refused-thread-%d' % index,
                                         source='android_thread', user_id=execution))
    monkeypatch.setattr(native, 'conversation_list',
                        lambda *args, **kwargs: pytest.fail('the thread page fell back to the long read'))
    client = dashboard_client(reads)
    headers = credential(('dashboard',))[0]
    response = client.get('/api/plugins/beacon/mobile/threads?profile=default&limit=2', headers=headers)
    assert response.status_code == 200, response.text
    listed = [row['id'] for row in json.loads(body(response))['threads']]
    assert listed == ['chat-default-owned-thread'], listed


def test_round6_the_long_thread_read_honours_the_requested_page(reads, monkeypatch):
    """R7B 10: when the direct statement refuses, the old reader still answers one page, not the whole store."""
    for index in range(20):
        reads.stores['default'].sessions.create(NewSession(session_id='chat-default-long-thread-%02d' % index,
                                                           source='android_thread', user_id='basic:owner'))
    monkeypatch.setattr(reads.api.native, 'thread_page', lambda *args, **kwargs: None)
    response = reads.client.get('/api/plugins/beacon/mobile/threads?profile=default&limit=5')
    assert response.status_code == 200, response.text
    listed = [row['id'] for row in json.loads(body(response))['threads']]
    assert len(listed) == 5, len(listed)


def test_round6_chat_list_revalidation_runs_off_the_event_loop(reads, monkeypatch):
    """R7B 9: a warm 304 over a moved store checks the token on the worker, never on FastAPI's loop."""
    import threading
    path = '/api/plugins/beacon/mobile/sessions?profile=default'
    first = reads.client.get(path)
    assert first.status_code == 200, first.text
    tag = first.headers.get('etag')
    assert tag
    loop_threads, token_threads = [], []
    real_identity = reads.api.identity_async

    async def identity(request, *args, **kwargs):
        loop_threads.append(threading.get_ident())
        return await real_identity(request, *args, **kwargs)

    monkeypatch.setattr(reads.api, 'identity_async', identity)
    real_token = reads.api.native.session_token

    def token(*args, **kwargs):
        token_threads.append(threading.get_ident())
        return real_token(*args, **kwargs)

    monkeypatch.setattr(reads.api.native, 'session_token', token)
    reads.stores['default'].sessions.create(NewSession(session_id='chat-default-round6-foreign',
                                                       source='local', user_id=FOREIGN))
    again = reads.client.get(path, headers={'If-None-Match': tag})
    assert again.status_code == 304, again.text
    assert token_threads, 'a warm read proves its saved answer with the token'
    assert loop_threads, 'the handler ran, so its loop thread is known'
    assert not set(token_threads) & set(loop_threads), 'the token query ran on the event loop'


def test_a_chat_written_while_the_list_is_read_is_in_the_next_answer(reads, monkeypatch):
    """The store's stamps are taken before its rows: a write between them must not let the stamps prove a stale list."""
    from persistence.conversation.sessions import NewSession
    path = '/api/plugins/beacon/mobile/sessions?profile=default'
    real = reads.api.native.conversation_list

    def read_then_write(*args, **kwargs):
        result = real(*args, **kwargs)
        monkeypatch.setattr(reads.api.native, 'conversation_list', real)
        reads.stores['default'].sessions.create(NewSession(session_id='chat-default-during-read', source='local',
                                                           user_id='basic:owner'))
        return result

    monkeypatch.setattr(reads.api.native, 'conversation_list', read_then_write)
    first = reads.client.get(path)
    assert first.status_code == 200, first.text
    assert 'chat-default-during-read' not in first.text
    again = reads.client.get(path, headers={'If-None-Match': first.headers.get('etag')})
    assert again.status_code == 200, again.status_code
    assert 'chat-default-during-read' in again.text


def test_round6_readiness_and_reads_never_seed_a_profile_without_a_store(reads, monkeypatch):
    """R7B 9: a sibling profile that never ran has no store, and Beacon must not create one for it."""
    import contextlib
    native = reads.api.native
    work_home = reads.root / 'home-work'
    opened = []
    real = reads.server._profile_db

    @contextlib.contextmanager
    def watched(params, writer=False):
        profile = params.get('profile') if isinstance(params, dict) else None
        opened.append(profile)
        if profile == 'work':
            # Hermes' own _profile_db seeds a profile whose store is missing this way.
            work_home.mkdir(parents=True, exist_ok=True)
            (work_home / 'state.db').write_bytes(b'')
        with real(params, writer=writer) as db:
            yield db

    monkeypatch.setattr(reads.server, '_profile_db', watched)
    native._SESSION_READY.clear()
    # A fresh sibling profile exists as a home; only its store is missing, which is what Hermes would seed.
    work_home.mkdir(parents=True, exist_ok=True)
    native.check_session_store(lambda: ({'owner_id': 'owner', 'owner_provider': 'basic'}, ['default', 'work']))
    assert not (work_home / 'state.db').exists(), 'the readiness probe seeded a profile with no store'
    cfg = {'owner_id': 'owner', 'owner_provider': 'basic', 'profiles': ['default', 'work'],
           'scheduled_callback_conversation_id': 'chat-default-00001'}
    monkeypatch.setattr(reads.api.mobile, 'settings', lambda profile=None: cfg)
    history = reads.client.get('/api/plugins/beacon/mobile/history?profiles=all&limit=200')
    assert history.status_code == 200, history.text
    assert json.loads(body(history))['profiles']['default']['sessions']
    assert not (work_home / 'state.db').exists(), 'the history read seeded a profile with no store'
    assert 'work' not in opened, opened
