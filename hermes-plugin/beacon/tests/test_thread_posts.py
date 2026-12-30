"""A scheduled job can post into one of the owner's threads (`deliver: phone:<thread id>`)."""
import asyncio
from contextlib import contextmanager
import importlib
import os
from pathlib import Path
import sys
import time
from types import SimpleNamespace

import pytest
from test_mobile import harness, load_private  # noqa: F401  (fixture)

THREAD = '20261026_083012_abcdef'
GONE = 'That thread is no longer available'
UNCHECKED = "That thread couldn't be checked"
BASE = '/api/plugins/beacon/mobile/threads'


def envelope(job_id='news', name='Cybersecurity news'):
    return f'Cronjob Response: {name}\n(job_id: {job_id})\n---\nThree new advisories.'


def notices(api):
    with api.mobile.connect() as conn:
        return [dict(row) for row in conn.execute('SELECT conversation,kind,reason,job_id FROM notices')]


@pytest.fixture
def poster(harness, monkeypatch):
    api, client, cfg, _, _ = harness
    phone = load_private('phone_delivery')
    from gateway.platform_registry import PlatformEntry, PlatformRegistry
    registry = PlatformRegistry()
    monkeypatch.setattr(importlib.import_module('gateway.platform_registry'), 'platform_registry', registry)
    monkeypatch.setenv('PHONE_HOME_CHANNEL', 'phone')
    phone.register(SimpleNamespace(register_platform=lambda **kwargs: registry.register(PlatformEntry(**kwargs))))
    monkeypatch.setattr(phone, '_modules', lambda: (api.mobile, api.native, api.proactive))
    monkeypatch.setattr(phone, '_profile_state', lambda: (api.mobile, cfg, 'default'))
    posts = []
    monkeypatch.setattr(api.native, 'post', lambda *args: posts.append(args) or 1)
    return SimpleNamespace(api=api, client=client, cfg=cfg, phone=phone, posts=posts)


def test_a_job_posts_into_its_thread_and_the_phone_opens_it(poster):
    sent = asyncio.run(poster.phone.standalone_send({}, THREAD, envelope()))

    assert sent['success'] is True
    (owner, provider, profile, stored, key, text, name, native_job_id), = poster.posts
    assert (owner, provider, profile, stored, text, name) == (
        'owner', 'basic', 'default', THREAD, 'Three new advisories.', 'Cybersecurity news')
    assert native_job_id == 'news'
    assert notices(poster.api) == [{'conversation': THREAD, 'kind': 'task_result', 'reason': 'Three new advisories.', 'job_id': key}]


def test_a_retry_keeps_one_key_and_one_notice(poster):
    first = asyncio.run(poster.phone.BeaconPhoneAdapter({}).send(THREAD, envelope()))
    again = asyncio.run(poster.phone.standalone_send({}, THREAD, envelope()))

    assert first.success and again['message_id'] == first.message_id
    assert len(poster.posts) == 2 and poster.posts[0][4] == poster.posts[1][4]  # Hermes keeps one row per key
    assert len(notices(poster.api)) == 1


def test_two_runs_inside_one_time_window_keep_their_own_post_and_notice(poster, monkeypatch):
    monkeypatch.setattr(poster.phone, 'time', SimpleNamespace(time=lambda: 1_700_000_000))

    def send(run):
        return asyncio.run(poster.phone.BeaconPhoneAdapter({}).send(
            THREAD, envelope(), metadata={'job_id': 'news', 'session_id': run}))

    first = send('run-1')
    again = send('run-1')
    second = send('run-2')

    assert first.success and again.success and second.success
    assert first.message_id == again.message_id != second.message_id
    assert len(poster.posts) == 3 and len({post[4] for post in poster.posts}) == 2
    assert len(notices(poster.api)) == 2 and len({row['job_id'] for row in notices(poster.api)}) == 2


@pytest.mark.parametrize('chat_id', ['phone', '', ' phone ', None])
def test_the_home_channel_posts_into_the_beacon_chat(poster, chat_id):
    """Its notice was the only copy of the words: a tap opened a chat that did not hold them."""
    sent = asyncio.run(poster.phone.standalone_send({}, chat_id, envelope()))

    assert sent['success'] is True and [(row[3], row[5], row[6]) for row in poster.posts] == [
        ('assistant-chat', 'Three new advisories.', 'Cybersecurity news')]
    assert [row['conversation'] for row in notices(poster.api)] == ['assistant-chat']


def test_a_thread_the_owner_does_not_hold_gets_nothing(poster, monkeypatch):
    def verify(owner, provider, profile, stored):
        if stored == 'foreign':
            raise LookupError('Native stored conversation not owned')

    monkeypatch.setattr(poster.api.native, 'verify', verify)

    for target in ('foreign', '../etc', 'x' * 161):
        assert asyncio.run(poster.phone.standalone_send({}, target, envelope())) == {'error': UNCHECKED}
    assert poster.posts == [] and notices(poster.api) == []


class SessionTurnLeaseLostError(RuntimeError):
    """Hermes' refusal while the thread's own turn runs (same class name as hermes_state_errors)."""


def test_a_post_that_arrives_mid_turn_waits_and_lands_with_its_notice_after_the_turn(poster, monkeypatch):
    busy = [True]

    def post(*args):
        if busy[0]:
            raise SessionTurnLeaseLostError('Session has an active turn lease')
        poster.posts.append(args)

    monkeypatch.setattr(poster.api.native, 'post', post)
    monkeypatch.setattr(poster.api, '_posts_until', {})

    sent = asyncio.run(poster.phone.standalone_send({}, THREAD, envelope()))
    assert sent['success'] is True and sent['message_id'].startswith('held-')
    assert notices(poster.api) == [] and len(poster.api.mobile.held_posts('owner', 'default')) == 1
    poster.api.flush_held_posts('owner', 'basic', 'default')
    assert poster.posts == [] and len(poster.api.mobile.held_posts('owner', 'default')) == 1  # still mid-turn: kept

    busy[0] = False
    monkeypatch.setattr(poster.api, '_posts_until', {})
    poster.api.flush_held_posts('owner', 'basic', 'default')

    assert len(poster.posts) == 1 and poster.posts[0][5] == 'Three new advisories.'
    assert [row['conversation'] for row in notices(poster.api)] == [THREAD]
    assert poster.api.mobile.held_posts('owner', 'default') == []


def test_a_quiet_post_that_waited_for_its_thread_is_still_quiet(poster, monkeypatch):
    """cron.delivery.notify: false rides beside a held post (held_post_quiet), so a busy thread does not cost it its quiet."""
    busy = mid_turn(poster, monkeypatch)
    sent = asyncio.run(poster.phone.standalone_send({}, THREAD, envelope(), notify=False))
    assert sent['success'] is True and sent['message_id'].startswith('held-')
    busy[0] = False
    monkeypatch.setattr(poster.api, '_posts_until', {})
    poster.api.flush_held_posts('owner', 'basic', 'default')
    with poster.api.mobile.connect() as conn:
        assert [row['quiet'] for row in conn.execute('SELECT quiet FROM notices')] == [1]


def mid_turn(poster, monkeypatch):
    """Every thread is mid-turn until the returned flag is cleared."""
    busy = [True]

    def post(*args):
        if busy[0]:
            raise SessionTurnLeaseLostError('Session has an active turn lease')
        poster.posts.append(args)

    monkeypatch.setattr(poster.api.native, 'post', post)
    monkeypatch.setattr(poster.api, '_posts_until', {})
    return busy


def held(api):
    with api.mobile.connect() as conn:
        return sorted((row['profile'], row['conversation']) for row in conn.execute('SELECT profile,conversation FROM held_posts'))


def test_one_run_delivering_to_two_threads_holds_a_post_for_each(poster, monkeypatch):
    # Strix 1c4f37e vuln-0008: the second thread's post shared the first one's key and was silently dropped.
    mid_turn(poster, monkeypatch)
    other = '20261026_083012_fedcba'

    def send(thread):
        return asyncio.run(poster.phone.BeaconPhoneAdapter({}).send(
            thread, envelope(), metadata={'job_id': 'news', 'session_id': 'run-1'}))

    sent = [send(THREAD), send(other)]

    assert all(result.success for result in sent) and sent[0].message_id != sent[1].message_id
    assert held(poster.api) == [('default', THREAD), ('default', other)]
    send(THREAD)  # a retry of one delivery still lands on its row
    assert held(poster.api) == [('default', THREAD), ('default', other)]


def test_two_runs_wait_on_their_own_held_posts(poster, monkeypatch):
    busy = mid_turn(poster, monkeypatch)
    monkeypatch.setattr(poster.phone, 'time', SimpleNamespace(time=lambda: 1_700_000_000))

    def send(run):
        return asyncio.run(poster.phone.BeaconPhoneAdapter({}).send(
            THREAD, envelope(), metadata={'job_id': 'news', 'session_id': run}))

    first = send('run-1')
    again = send('run-1')
    second = send('run-2')

    assert first.success and again.success and second.success
    assert first.message_id == again.message_id != second.message_id
    assert len(poster.api.mobile.held_posts('owner', 'default')) == 2
    busy[0] = False
    monkeypatch.setattr(poster.api, '_posts_until', {})
    poster.api.flush_held_posts('owner', 'basic', 'default')

    rows = notices(poster.api)
    assert len(poster.posts) == 2 and len(rows) == 2 and len({row['job_id'] for row in rows}) == 2


def test_one_job_in_two_profiles_holds_a_post_for_each_and_a_flush_keeps_the_other(poster, monkeypatch):
    busy = mid_turn(poster, monkeypatch)
    profile = ['default']
    monkeypatch.setattr(poster.phone, '_profile_state', lambda: (poster.api.mobile, poster.cfg, profile[0]))

    for name in ('default', 'work'):
        profile[0] = name
        sent = asyncio.run(poster.phone.BeaconPhoneAdapter({}).send(
            THREAD, envelope(), metadata={'job_id': 'news', 'session_id': 'run-1'}))
        assert sent.success is True

    assert held(poster.api) == [('default', THREAD), ('work', THREAD)]
    busy[0] = False
    poster.api.flush_held_posts('owner', 'basic', 'default')
    assert [post[2] for post in poster.posts] == ['default'] and held(poster.api) == [('work', THREAD)]


def test_dropping_a_held_post_needs_its_owner_and_profile(poster):
    mobile = poster.api.mobile
    key = 'phone-cron-' + 'a' * 32
    mobile.hold_post('owner', 'basic', 'default', THREAD, key, 'News', 'News')

    mobile.drop_held_post('owner', 'work', key)
    mobile.drop_held_post('someone-else', 'default', key)
    assert held(poster.api) == [('default', THREAD)]

    mobile.drop_held_post('owner', 'default', key)
    assert held(poster.api) == []


def test_held_posts_created_in_the_same_instant_come_back_in_insert_order(poster):
    """A scheduled queue sends in the order the posts were held, not by their random keys when created ties."""
    mobile = poster.api.mobile
    keys = ['phone-cron-' + letter * 32 for letter in ('c', 'b', 'a')]
    for index, key in enumerate(keys):
        mobile.hold_post('owner', 'basic', 'default', THREAD, key, 'Post %d' % index, 'News')
    with mobile.connect() as conn:
        conn.execute('UPDATE held_posts SET created=?', (time.time(),))
    assert [row['text'] for row in mobile.held_posts('owner', 'default')] == ['Post 0', 'Post 1', 'Post 2']


def test_a_thread_post_notification_shows_the_thread_name_over_the_post(poster, monkeypatch):
    monkeypatch.setattr(poster.api.native, 'threads', lambda *args: [{'id': THREAD, 'title': '🛡️ Cybersecurity news'}])
    sent = asyncio.run(poster.phone.standalone_send({}, THREAD, envelope()))

    detail = poster.client.get('/api/plugins/beacon/mobile/notifications/events/' + sent['message_id']).json()

    assert detail['preview'] == {'title': '🛡️ Cybersecurity news', 'body': 'Three new advisories.'}
    assert detail['session_id'] == THREAD


def test_a_held_post_for_a_thread_that_is_gone_never_lands_and_expires(poster, monkeypatch):
    poster.api.mobile.hold_post('owner', 'basic', 'default', THREAD, 'phone-cron-' + 'a' * 32, 'Late news', 'News')

    def verify(owner, provider, profile, stored):
        raise LookupError('Native stored conversation not owned')

    monkeypatch.setattr(poster.api.native, 'verify', verify)
    monkeypatch.setattr(poster.api, '_posts_until', {})
    poster.api.flush_held_posts('owner', 'basic', 'default')
    assert poster.posts == [] and notices(poster.api) == []

    monkeypatch.setattr(poster.api.mobile, 'HELD_POST_SECONDS', -1)
    assert poster.api.mobile.held_posts('owner', 'default') == []
    with poster.api.mobile.connect() as conn:
        assert conn.execute('SELECT COUNT(*) FROM held_posts').fetchone()[0] == 0  # gone from the host, not just hidden


def test_the_event_watch_keeps_activity_while_the_store_cannot_be_opened(harness, monkeypatch):
    api = harness[0]

    def unavailable(*args, **kwargs):
        raise RuntimeError('Native conversation store unavailable')

    monkeypatch.setattr(api.activity, 'sync', unavailable)
    api.watch('owner', 'basic', 'default')  # no 500 on the phone's event poll or end-call


def test_a_held_post_survives_a_store_that_is_briefly_unavailable(poster, monkeypatch):
    poster.api.mobile.hold_post('owner', 'basic', 'default', THREAD, 'phone-cron-' + 'b' * 32, 'Late news', 'News')

    def unavailable(*args):
        raise RuntimeError('Native conversation store unavailable')

    monkeypatch.setattr(poster.api.native, 'verify', unavailable)
    monkeypatch.setattr(poster.api, '_posts_until', {})
    poster.api.flush_held_posts('owner', 'basic', 'default')
    assert len(poster.api.mobile.held_posts('owner', 'default')) == 1 and notices(poster.api) == []

    monkeypatch.setattr(poster.api.native, 'verify', lambda *args: {'id': THREAD})
    monkeypatch.setattr(poster.api, '_posts_until', {})
    poster.api.flush_held_posts('owner', 'basic', 'default')
    assert len(poster.posts) == 1 and [row['conversation'] for row in notices(poster.api)] == [THREAD]


def test_any_other_refusal_stays_a_retryable_failure_without_a_notice(poster, monkeypatch):
    def post(*args):
        raise RuntimeError('Native conversation store unavailable')

    monkeypatch.setattr(poster.api.native, 'post', post)

    failed = asyncio.run(poster.phone.standalone_send({}, THREAD, envelope()))

    assert failed == {'error': 'Native conversation store unavailable'} and notices(poster.api) == []
    assert poster.api.mobile.held_posts('owner', 'default') == []


@pytest.fixture
def store(monkeypatch):
    notes, opened = [], []
    state = SimpleNamespace(db=SimpleNamespace(append_completion_note=lambda *args: notes.append(args) or 9))

    @contextmanager
    def profile_db(params, *, writer=False):
        opened.append((params['profile'], writer))
        yield state.db

    monkeypatch.setitem(sys.modules, 'tui_gateway', SimpleNamespace(server=SimpleNamespace(_profile_db=profile_db)))
    return load_private('native'), notes, opened, state


def test_post_records_one_labelled_user_row_for_the_key(store):
    native, notes, opened, _ = store

    assert native.post('owner', 'basic', 'work', THREAD, 'phone-cron-k', 'Three new advisories.', 'Cybersecurity news') == 9
    assert notes == [(THREAD, 'phone-cron-k', '[Cron delivery: Cybersecurity news]\nThree new advisories.',
                      'cron_delivery', {'job': 'Cybersecurity news'})]
    assert opened == [('work', True)]


def test_post_records_the_native_job_id_when_hermes_sends_one(store):
    native, notes, _, _ = store

    native.post('owner', 'basic', 'work', THREAD, 'phone-cron-k', 'Three new advisories.', 'Cybersecurity news', 'job-42')
    assert notes[-1][4] == {'job': 'Cybersecurity news', 'job_id': 'job-42'}
    native.post('owner', 'basic', 'work', THREAD, 'phone-cron-k', 'Three new advisories.', 'Cybersecurity news')
    assert notes[-1][4] == {'job': 'Cybersecurity news'}


def test_post_does_not_follow_an_unproved_redirect(store):
    native, notes, _, state = store
    state.db.resolve_resume_session_id = lambda stored: 'continued-' + stored

    with pytest.raises(LookupError, match='lineage not owned'):
        native.post('owner', 'basic', 'work', THREAD, 'phone-cron-k', 'text', 'name')
    state.db.resolve_resume_session_id = lambda stored: 1 / 0  # a failed lookup keeps the thread's own id
    native.post('owner', 'basic', 'work', THREAD, 'phone-cron-k', 'text', 'name')

    assert [note[0] for note in notes] == [THREAD]


def test_post_fails_closed_without_a_store_or_the_native_row_writer(store):
    native, notes, _, state = store
    state.db = None
    with pytest.raises(RuntimeError, match='store unavailable'):
        native.post('owner', 'basic', 'work', THREAD, 'k', 'text', 'name')
    state.db = SimpleNamespace()
    with pytest.raises(RuntimeError, match='newer Hermes'):
        native.post('owner', 'basic', 'work', THREAD, 'k', 'text', 'name')
    assert notes == []


def test_threads_are_the_beacon_and_relay_threads_only(monkeypatch):
    native = load_private('native')
    # The long read, which is what a store without the fast read's columns answers (round 3).
    monkeypatch.setattr(native, 'thread_page', lambda *args, **kwargs: None)
    native.conversation_list = lambda owner, provider, profile: {'sessions': [
        {'id': 'a', 'title': 'Cybersecurity news', 'source': 'android_thread'},
        {'id': 'b', 'title': '', 'source': 'phone'},
        {'id': 'c', 'title': 'Beacon', 'source': 'android'},
        {'id': 'd', 'title': 'A cron run', 'source': 'cron'}]}

    assert native.threads('owner', 'basic', 'default') == [
        {'id': 'a', 'title': 'Cybersecurity news'}, {'id': 'b', 'title': ''}]


def test_the_thread_list_is_owner_and_profile_scoped(harness, monkeypatch):
    api, client, cfg, _, _ = harness
    # The route now forwards the caller's own window (round 3), so the stand-in takes the call's shape.
    monkeypatch.setattr(api.native, 'threads', lambda *args: [{'id': THREAD, 'title': 'Cybersecurity news'}])

    assert client.get(BASE).json() == {'threads': [{'id': THREAD, 'title': 'Cybersecurity news'}]}
    assert client.get(BASE, headers={'x-fixture-owner': 'foreign'}).status_code == 403


def test_hermes_hands_the_thread_id_to_the_phone_platform(harness, monkeypatch):
    monkeypatch.syspath_prepend(str(Path(os.environ.get('HERMES_AGENT_SOURCE') or Path.home() / 'AppData' / 'Local' / 'hermes' / 'hermes-agent')))
    import hermes_cli.plugins as native_plugins
    from cron.scheduler_delivery import _resolve_delivery_targets
    from gateway.platform_registry import PlatformEntry, PlatformRegistry
    registry_module = importlib.import_module('gateway.platform_registry')
    registry = PlatformRegistry()
    monkeypatch.setattr(registry_module, 'platform_registry', registry)
    monkeypatch.setattr(native_plugins, 'discover_plugins', lambda: None)
    monkeypatch.delenv('PHONE_HOME_CHANNEL', raising=False)
    load_private('phone_delivery').register(SimpleNamespace(register_platform=lambda **kwargs: registry.register(PlatformEntry(**kwargs))))

    targets = _resolve_delivery_targets({'deliver': 'phone:' + THREAD})

    assert [(target['platform'], target['chat_id'], target['thread_id']) for target in targets] == [('phone', THREAD, None)]


@pytest.fixture
def app_thread(poster, monkeypatch, tmp_path):
    """A thread made in the app on a stock Hermes: Hermes stamps its row with the host's owner, and Beacon binds it to the phone's login.
    Real Hermes store, Beacon's real ownership check and real post; only the profile lookup is pinned to this store."""
    from gateway.session_identity import authenticated_subject
    from store_fixtures import native_handle, open_db
    api = poster.api
    spec = importlib.util.spec_from_file_location('thread_posts_real_native', Path(api.native.__file__))
    real = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(real)
    monkeypatch.setattr(api.native, 'verify', real.verify)
    monkeypatch.setattr(api.native, 'StoredConversationMissing', real.StoredConversationMissing)
    monkeypatch.setattr(api.native, 'post', lambda *args: poster.posts.append(args) or real.post(*args))
    db = open_db(tmp_path / 'state.db')

    @contextmanager
    def profile_db(params, writer=False):
        yield native_handle(db)
    monkeypatch.setattr(sys.modules['tui_gateway'].server, '_profile_db', profile_db, raising=False)
    principal = authenticated_subject({'provider': 'basic', 'issuer': 'https://issuer.example', 'user_id': 'owner'})
    execution = api.native.execution_subject('owner', 'basic', principal)
    assert execution != principal and execution != 'basic:owner'  # the host's owner: a login is proven only by Beacon's binding

    def make(thread, owner='owner', profile='default'):
        db.create_session(thread, 'local', user_id=execution)
        assert api.mobile.bind_native_conversation({'home': api.native.profile_fingerprint(profile), 'profile': profile, 'session': thread,
            'owner': owner, 'provider': 'basic', 'principal': authenticated_subject({'provider': 'basic', 'issuer': 'https://issuer.example', 'user_id': owner}),
            'execution': execution, 'kind': 'canonical', 'request': 'synthetic-create-' + thread, 'runtime': ''})
    make(THREAD)
    try:
        yield SimpleNamespace(api=api, phone=poster.phone, posts=poster.posts, db=db, principal=principal, make=make)
    finally:
        db.close()


def thread_posts(db, thread):
    return [m['content'] for m in db.get_messages(thread) if m.get('display_kind') == 'cron_delivery']


@pytest.mark.parametrize('live_first', [False, True])
def test_hermes_scheduler_keeps_one_receipt_per_execution(app_thread, monkeypatch, live_first):
    from cron import scheduler_delivery
    from cron.execution_identity import enter_cron_execution, exit_cron_execution
    from gateway.config import GatewayConfig, Platform
    from gateway.outbound import send as outbound
    from hermes_cli import plugins, profiles

    phone = app_thread.phone
    monkeypatch.setattr(phone, 'time', SimpleNamespace(time=lambda: 1_700_000_000))
    monkeypatch.setattr(outbound, '_live_adapter', lambda *args, **kwargs: (None, None))
    monkeypatch.setattr(plugins, 'discover_plugins', lambda: None)
    monkeypatch.setattr(profiles, 'current_profile_name', lambda default=None: 'default')
    adapter = phone.BeaconPhoneAdapter(SimpleNamespace(extra={}))
    real_send = adapter.send

    async def lose_live_receipt(*args, **kwargs):
        assert (await real_send(*args, **kwargs)).success
        raise RuntimeError('Synthetic lost live receipt')

    monkeypatch.setattr(adapter, 'send', lose_live_receipt)
    job, platform = {'id': 'news'}, Platform('phone')

    async def deliver():
        target = scheduler_delivery._TargetDelivery(
            job=job, platform=platform, platform_name='phone', chat_id=THREAD, thread_id=None,
            transport=None, pconfig=None, runtime_adapter=adapter, target_adapters={platform: adapter},
            config=GatewayConfig(), loop=asyncio.get_running_loop(), notify_delivery=True,
            origin={}, origin_target=False, origin_user_id=None, is_dm_target=True, mirror_text='',
            mirror_this_target=False, in_channel_surface=False, inchannel_continuable=False,
            opened_thread_id=None)
        for number in (1, 2):
            token = enter_cron_execution(job, f'execution-{number}', {})
            try:
                if live_first:
                    with pytest.raises(RuntimeError, match='Synthetic lost live receipt'):
                        await asyncio.to_thread(
                            scheduler_delivery._live_send_text, target, envelope(), None,
                            {'job_id': 'news', 'session_id': f'live-session-{number}'},
                            target_errors=[], delivery_errors=[], unverified_targets=[])
                sent, error = scheduler_delivery._standalone_send(target, envelope(), [])
                assert error is None and sent['success']
                assert len(thread_posts(app_thread.db, THREAD)) == len(notices(app_thread.api)) == number
            finally:
                exit_cron_execution(token)

    asyncio.run(deliver())


@pytest.mark.parametrize('permanent', [False, True])
def test_refused_held_notice_does_not_block_the_next_result(app_thread, monkeypatch, permanent):
    api = app_thread.api
    api.mobile.hold_post('owner', 'basic', 'default', THREAD, 'first', 'First report', 'First')
    api.mobile.hold_post('owner', 'basic', 'default', THREAD, 'second', 'Second report', 'Second')
    enqueue = api.mobile.enqueue_task_result

    def enqueue_notice(*args, **kwargs):
        if args[3] == 'first':
            raise (ValueError if permanent else OSError)('Synthetic notice refusal')
        return enqueue(*args, **kwargs)

    monkeypatch.setattr(api, '_posts_until', {})
    monkeypatch.setattr(api.mobile, 'enqueue_task_result', enqueue_notice)
    api.flush_held_posts('owner', 'basic', 'default')

    assert thread_posts(app_thread.db, THREAD) == [
        '[Cron delivery: First]\nFirst report', '[Cron delivery: Second]\nSecond report']
    assert [row['job_id'] for row in notices(api)] == ['second']
    assert [row['key'] for row in api.mobile.held_posts('owner', 'default')] == ([] if permanent else ['first'])


def test_held_result_title_is_valid_for_its_notice(poster, monkeypatch):
    busy = mid_turn(poster, monkeypatch)
    sent = asyncio.run(poster.phone.standalone_send({}, THREAD, envelope(name='News\x00 today')))
    assert sent['success']
    busy[0] = False
    poster.api.flush_held_posts('owner', 'basic', 'default')

    assert poster.posts[0][6] == 'News today'
    with poster.api.mobile.connect() as conn:
        assert conn.execute('SELECT job_name FROM notices').fetchone()[0] == 'News today'


def test_a_post_lands_in_a_thread_made_in_the_app(app_thread):
    sent = asyncio.run(app_thread.phone.standalone_send({}, THREAD, envelope()))

    assert sent.get('success') is True, sent
    assert thread_posts(app_thread.db, THREAD) == ['[Cron delivery: Cybersecurity news]\nThree new advisories.']
    with app_thread.api.mobile.connect() as conn:
        (row,) = [dict(r) for r in conn.execute('SELECT * FROM notices')]
    assert (row['conversation'], row['kind'], row['principal']) == (THREAD, 'task_result', app_thread.principal)
    # The phones of that login see the notice (events route and push use this check); another login's do not.
    assert app_thread.api._visible_notice(row, 'owner', 'basic', 'default', app_thread.principal)
    other = app_thread.principal.replace('issuer.example', 'other.example')
    assert not app_thread.api._visible_notice(row, 'owner', 'basic', 'default', other)


@pytest.mark.parametrize('target,notify,muted,hold_fails', [
    ('phone', None, False, False),
    (THREAD, False, False, False),
    (THREAD, None, True, False),
    ('phone', None, False, True),
])
def test_notice_storage_failure_keeps_the_committed_result(
        app_thread, monkeypatch, target, notify, muted, hold_fails):
    api = app_thread.api
    chat = 'assistant-chat' if target == 'phone' else THREAD
    if target == 'phone':
        app_thread.make(chat)
    if muted:
        api.mobile.chat_mutes().set_mute(api.mobile, 'owner', 'default', chat, None)

    def full(*args, **kwargs):
        raise RuntimeError('Synthetic queue full')

    metadata = {'job_id': 'news', 'session_id': 'run-1', 'notify': notify}
    with monkeypatch.context() as patch:
        patch.setattr(api.mobile, 'enqueue_task_result', full)
        if hold_fails:
            patch.setattr(api.mobile, 'hold_post', full)
        sent = asyncio.run(app_thread.phone.BeaconPhoneAdapter({}).send(target, envelope(), metadata=metadata))
        if not sent.success:  # Hermes falls through to the standalone lane without the run session.
            asyncio.run(app_thread.phone.standalone_send({}, target, envelope(), notify=notify))

    expected = ['[Cron delivery: Cybersecurity news]\nThree new advisories.']
    assert thread_posts(app_thread.db, chat) == expected
    assert sent.success, sent.error
    assert notices(api) == []
    monkeypatch.setattr(api, '_posts_until', {})
    api.flush_held_posts('owner', 'basic', 'default')
    assert thread_posts(app_thread.db, chat) == expected
    assert not api.mobile.held_posts('owner', 'default')
    with api.mobile.connect() as conn:
        rows = [tuple(row) for row in conn.execute('SELECT conversation,quiet,push FROM notices')]
    assert rows == ([] if hold_fails else [(chat, int(notify is False), 'none' if muted else 'pending')])
    if not hold_fails:
        assert len(app_thread.posts) == 2 and app_thread.posts[0][4] == app_thread.posts[1][4]


def test_a_held_post_lands_in_a_thread_made_in_the_app_after_its_turn(app_thread, monkeypatch):
    real_post = app_thread.api.native.post
    busy = [True]

    def post(*args):
        if busy[0]:
            raise SessionTurnLeaseLostError('Session has an active turn lease')
        return real_post(*args)
    monkeypatch.setattr(app_thread.api.native, 'post', post)
    monkeypatch.setattr(app_thread.api, '_posts_until', {})

    sent = asyncio.run(app_thread.phone.standalone_send({}, THREAD, envelope()))
    assert sent.get('success') is True and sent['message_id'].startswith('held-'), sent
    busy[0] = False
    app_thread.api.flush_held_posts('owner', 'basic', 'default')

    assert thread_posts(app_thread.db, THREAD) == ['[Cron delivery: Cybersecurity news]\nThree new advisories.']
    assert app_thread.api.mobile.held_posts('owner', 'default') == []
    assert [(r['conversation'], r['kind']) for r in notices(app_thread.api)] == [(THREAD, 'task_result')]
    with app_thread.api.mobile.connect() as conn:
        assert conn.execute('SELECT principal FROM notices').fetchone()[0] == app_thread.principal


def test_a_long_held_result_matches_the_direct_transcript_and_preview(app_thread, monkeypatch):
    api = app_thread.api
    body = 'x' * 50_000 + '\nEnd of the brief.'
    message = envelope().replace('Three new advisories.', body)
    send = app_thread.phone.BeaconPhoneAdapter({}).send

    assert asyncio.run(send(THREAD, message, metadata={'session_id': 'direct'})).success
    with monkeypatch.context() as patch:
        def busy(*args):
            raise SessionTurnLeaseLostError('Session has an active turn lease')
        patch.setattr(api.native, 'post', busy)
        held = asyncio.run(send(THREAD, message, metadata={'session_id': 'held'}))
    assert held.success and held.message_id.startswith('held-')
    monkeypatch.setattr(api, '_posts_until', {})
    api.flush_held_posts('owner', 'basic', 'default')

    assert thread_posts(app_thread.db, THREAD) == ['[Cron delivery: Cybersecurity news]\n' + body] * 2
    assert [row['reason'] for row in notices(api)] == [body[:4000]] * 2


def test_a_deleted_app_thread_gets_nothing(app_thread):
    app_thread.db.delete_session(THREAD)

    assert asyncio.run(app_thread.phone.standalone_send({}, THREAD, envelope())) == {'error': GONE}
    assert app_thread.posts == [] and notices(app_thread.api) == []


@pytest.mark.parametrize('owner,profile', [('someone-else', 'default'), ('owner', 'work')])
def test_an_app_thread_of_another_owner_or_profile_gets_nothing(app_thread, owner, profile):
    other = '20261026_083012_0th3r0'
    app_thread.make(other, owner=owner, profile=profile)

    assert asyncio.run(app_thread.phone.standalone_send({}, other, envelope())) == {'error': UNCHECKED}
    assert app_thread.posts == [] and notices(app_thread.api) == [] and thread_posts(app_thread.db, other) == []
def test_schedule_result_keeps_native_job_id_and_name(poster):
    sent = asyncio.run(poster.phone.standalone_send({}, THREAD, envelope('native-job-123', 'Fixture schedule')))
    assert sent['success'] is True
    detail = poster.client.get('/api/plugins/beacon/mobile/notifications/events/' + sent['message_id'])
    assert detail.status_code == 200
    assert detail.json()['native_job_id'] == 'native-job-123'
    assert detail.json()['job_name'] == 'Fixture schedule'
    assert poster.posts[0][7] == 'native-job-123'
    assert notices(poster.api)[0]['job_id'].startswith('phone-cron-')


def test_a_held_schedule_keeps_its_native_job_id_when_it_lands(poster, monkeypatch):
    busy = [True]
    def post(*args):
        if busy[0]:
            raise SessionTurnLeaseLostError('Session has an active turn lease')
        poster.posts.append(args)
    monkeypatch.setattr(poster.api.native, 'post', post)
    monkeypatch.setattr(poster.api, '_posts_until', {})
    sent = asyncio.run(poster.phone.standalone_send({}, THREAD, envelope('native-held-123', 'Held schedule')))
    assert sent['success'] and sent['message_id'].startswith('held-')
    busy[0] = False
    poster.api.flush_held_posts('owner', 'basic', 'default')
    with poster.api.mobile.connect() as conn:
        notice = dict(conn.execute("SELECT * FROM notices WHERE kind='task_result'").fetchone())
    assert notice['native_job_id'] == 'native-held-123'
    assert notice['job_name'] == 'Held schedule'
    assert poster.posts[0][7] == 'native-held-123'


def test_held_schedule_keeps_old_positional_insert_compatible(poster):
    mobile = poster.api.mobile
    key = 'phone-cron-' + 'd' * 32
    mobile.hold_post('owner', 'basic', 'default', THREAD, key, 'Saved', 'News', 'native-job')
    with mobile.connect() as conn:
        columns = [row[1] for row in conn.execute('PRAGMA table_info(held_posts)')]
        assert columns == ['key', 'owner', 'provider', 'profile', 'conversation', 'name', 'text', 'created']
        conn.execute('INSERT INTO held_posts VALUES(?,?,?,?,?,?,?,?)',
                     ('phone-cron-' + 'e' * 32, 'owner', 'basic', 'default', THREAD, 'Old', 'Legacy', time.time()))
    rows = mobile.held_posts('owner', 'default')
    assert next(row for row in rows if row['key'] == key)['native_job_id'] == 'native-job'
    assert next(row for row in rows if row['text'] == 'Legacy')['native_job_id'] == ''
