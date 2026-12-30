"""What one request, hook and watcher pass costs, counted: profile scans, store reads, lock takes and waits."""
import asyncio
import sys
import threading
import time
from types import SimpleNamespace

import pytest

from test_mobile import harness, load_private, phone, reserve  # noqa: F401  (harness is a fixture)
from test_profile_rename import beacon  # noqa: F401  (a fixture: the dashboard over a real, temporary Hermes home)


@pytest.fixture
def scans(beacon, monkeypatch):
    """Hermes' full profile list, which also reads every config, gateway record and wrapper file."""
    from hermes_cli import profiles
    made, scan = [], profiles.list_profiles
    monkeypatch.setattr(profiles, 'list_profiles', lambda **kwargs: made.append(kwargs) or scan(**kwargs))
    return made


def test_a_request_and_a_hook_read_the_profile_names_without_the_full_scan(beacon, scans):
    beacon.make('work')
    assert beacon.get('/mobile/history-retention', 'work').status_code == 200
    assert beacon.proactive.current_profile({'owner_id': 'owner'}) == 'default'
    assert [bot['profile'] for bot in beacon.get('/admin/bots', 'work').json()['bots']] == ['default', 'work']
    assert beacon.client.post(API + '/admin/profile/release', json={'profile': 'work'}).status_code == 200
    assert scans == []
    # Nothing is held: a profile counts, and stops counting, with the next request.
    beacon.make('later')
    assert beacon.get('/mobile/history-retention', 'later').status_code == 200
    beacon.delete('later')
    assert beacon.get('/mobile/history-retention', 'later').status_code == 403


def test_the_light_rows_say_what_the_full_list_says(beacon):
    from hermes_cli import profiles
    beacon.make('work')
    beacon.rename('work', 'office')
    profiles.set_profile_display_name('office', 'The office')
    said = lambda rows: [(row.name, row.path, row.previous_names, row.display_name) for row in rows]
    assert said(beacon.mobile.profile_rows()) == said(profiles.list_profiles(lazy_skill_count=True))


def test_a_profile_folder_that_cannot_be_read_is_unavailable_and_not_a_refusal(beacon, monkeypatch):
    from hermes_cli import profiles
    beacon.make('work')
    def broken(**kwargs): raise OSError('the disk did not answer')
    monkeypatch.setattr(profiles, '_iter_named_profile_dirs', broken)
    assert beacon.get('/mobile/history-retention', 'work').status_code == 503


def test_a_hermes_without_the_light_reads_is_asked_for_its_full_list(beacon, monkeypatch):
    from hermes_cli import profiles
    monkeypatch.delattr(profiles, '_iter_named_profile_dirs')
    monkeypatch.setattr(profiles, 'list_profiles', lambda **kwargs: [SimpleNamespace(name='default'), SimpleNamespace(name='work')])
    assert beacon.get('/mobile/history-retention', 'work').status_code == 200


@pytest.fixture
def evidence(harness, monkeypatch):
    """The plugin's tool hook with Hermes' own answer to "is a scheduled run on", the settings reads it makes and what it keeps."""
    from cron.execution_identity import current_cron_execution
    plugin, seen = load_private('__init__'), SimpleNamespace(settings=0, kept=[])
    def settings(profile=None):
        seen.settings += 1
        return {'owner_id': 'owner', 'owner_provider': 'basic', 'profiles': ['default']}
    monkeypatch.setattr(plugin.mobile, 'settings', settings)
    monkeypatch.setattr(plugin, 'current_profile', lambda cfg: 'default')
    monkeypatch.setattr(plugin, '_watch_context', lambda *args: {'id': 'watch_email', 'job_id': 'job-1'})
    monkeypatch.setattr(plugin.observers, 'source_observed', lambda mobile, cfg, profile, session, tool, *rest: seen.kept.append(tool))
    monkeypatch.setattr(plugin, '_ctx', SimpleNamespace(current_cron_execution=current_cron_execution))
    seen.plugin, seen.hook = plugin, lambda: plugin.native_mailbox_observation('mcp__mail__list', '{}', 'ok', 'chat-1')
    return seen


def test_a_tool_call_of_an_ordinary_chat_costs_the_watch_hook_no_read(evidence):
    for _ in range(30): evidence.hook()
    assert (evidence.settings, evidence.kept) == (0, [])


def test_a_watch_run_leaves_its_evidence_also_from_a_tool_hermes_runs_in_parallel(evidence):
    from cron.execution_identity import enter_cron_execution, exit_cron_execution
    from tools.context import propagate_context_to_thread
    token = enter_cron_execution({'id': 'job-1', 'name': 'Watch'}, 'run-1', {})
    try:
        evidence.hook()
        worker = threading.Thread(target=propagate_context_to_thread(evidence.hook))
        worker.start(); worker.join(10)
    finally: exit_cron_execution(token)
    assert evidence.kept == ['mcp__mail__list'] * 2


@pytest.mark.parametrize('context', [None, SimpleNamespace(), SimpleNamespace(current_cron_execution=lambda: 1 / 0)],
                         ids=['no context', 'an older Hermes', 'an error'])
def test_a_hermes_that_cannot_say_whether_a_run_is_on_is_looked_up_as_before(evidence, monkeypatch, context):
    monkeypatch.setattr(evidence.plugin, '_ctx', context)
    evidence.hook()
    assert evidence.kept == ['mcp__mail__list']


API = '/api/plugins/beacon'


class CountedLock:
    """The process-wide lock with the number of times it was taken."""

    def __init__(self, lock): self.lock, self.taken = lock, 0
    def __enter__(self): self.taken += 1; return self.lock.__enter__()
    def __exit__(self, *exc): return self.lock.__exit__(*exc)


@pytest.fixture
def lock(harness, monkeypatch):
    counted = CountedLock(harness[0].mobile.LOCK)
    monkeypatch.setattr(harness[0].mobile, 'LOCK', counted)
    return counted


@pytest.mark.parametrize('path', ['/devices', '/mobile/history-retention'])
def test_a_read_takes_no_process_wide_lock_and_does_not_wait_for_who_holds_it(harness, lock, path):
    api, client, *_ = harness
    headers = phone(client)
    lock.taken = 0
    held, done = threading.Event(), threading.Event()
    def pass_in_progress():
        with lock.lock: held.set(); done.wait(20)
    holder = threading.Thread(target=pass_in_progress)
    holder.start(); held.wait(5)
    try: assert client.get(API + path, headers=headers).status_code == 200
    finally: done.set(); holder.join(5)
    assert lock.taken == 0


def test_the_phones_own_row_is_written_under_the_lock_once_a_minute(harness, lock):
    api, client, *_ = harness
    headers = phone(client)
    with api.mobile.connect() as conn: conn.execute('UPDATE beacon_devices SET last_seen=?', (time.time() - 120,))
    lock.taken = 0
    for _ in range(3): client.get(API + '/devices', headers=headers)
    assert lock.taken == 1
    # A phone that is removed is refused by the very next read.
    api.mobile.remove_device('owner', headers['x-beacon-device-id'])
    refused = client.get(API + '/devices', headers=headers)
    assert (refused.status_code, refused.json()['detail']) == (403, 'device_removed')


def test_status_callback_finalize_and_hang_up_do_not_wait_for_the_watcher_pass(harness, monkeypatch):
    import httpx
    api, client, _, _, app = harness
    call_id = reserve(client)
    release, passes = threading.Event(), []
    monkeypatch.setattr(api, 'watch', lambda *args: passes.append(args) or release.wait(30))
    with api.mobile.connect() as conn:
        conn.execute("INSERT INTO jobs(id,call_id,owner,profile,stored,runtime,request,title,callback,status) VALUES('job','%s','owner','default','native-stored','runtime','request','Job',0,'completed')" % call_id)
    call = API + '/mobile/calls/' + call_id

    async def scenario():
        async with httpx.AsyncClient(transport=httpx.ASGITransport(app=app), base_url='http://testserver', headers={'x-fixture-owner': 'owner'}) as phone:
            try:
                for method, path, body in (('GET', '', None), ('POST', '/callback', {}), ('POST', '/finalize', {}), ('DELETE', '', {})):
                    answer = await asyncio.wait_for(phone.request(method, call + path, json=body), 10)
                    assert answer.status_code == 200, answer.text
                    assert len(passes) == 1  # one pass at a time, however many ask
            finally: release.set()
    asyncio.run(scenario())
    # What was asked for during a pass is looked at once more, so the closed call is seen.
    assert passes == [('owner', 'basic', 'default')] * 2 and api._passes == {}


def test_a_pass_that_fails_is_over_and_the_next_request_starts_another(harness, monkeypatch):
    api, client, *_ = harness
    call_id, passes = reserve(client), []
    monkeypatch.setattr(api, 'watch', lambda *args: passes.append(args) or 1 / 0)
    for _ in range(2): assert client.get(API + '/mobile/calls/' + call_id).status_code == 200
    assert len(passes) == 2 and api._passes == {}


@pytest.fixture
def writes(harness, monkeypatch):
    """The write transactions opened on Beacon's database: SQLite lets one be open at a time, the gateway's own included."""
    api, client, *_ = harness
    phone(client)
    assert client.request('DELETE', API + '/mobile/calls/' + reserve(client), json={}).status_code == 200
    opened, connect = [], api.mobile.connect
    def traced(*args, **kwargs):
        conn = connect(*args, **kwargs)
        conn.set_trace_callback(lambda statement: opened.append(statement) if statement.startswith('BEGIN') else None)
        return conn
    monkeypatch.setattr(api.mobile, 'connect', traced)
    return opened


def idle_pass(api):
    api._posts_until.clear()
    api.watch('owner', 'basic', 'default')
    api.push('owner', 'default', False)
    api.flush_held_posts('owner', 'basic', 'default')
    api.mobile.phone_requests_sweep()
    sys.modules['beacon_agent_phone_api'].sweep_approvals()


def test_an_idle_watcher_pass_opens_no_write_transaction(harness, writes):
    api = harness[0]
    with api.mobile.connect() as conn:  # the agent phone was used today: its line stays thirty days
        conn.execute("INSERT INTO agent_phone_activity(owner,profile,at,app,action,label,approved,outcome) VALUES('owner','default',?,'app','tap','Tap',1,'done')", (time.time(),))
    idle_pass(api)  # the once-a-minute part of the upkeep
    writes.clear()
    idle_pass(api)
    assert writes == []


def test_the_upkeep_still_runs_as_soon_as_something_is_due(harness, writes):
    api = harness[0]
    idle_pass(api)
    now = time.time()
    with api.mobile.connect() as conn:
        conn.execute("INSERT INTO notices(id,owner,profile,kind,created,expires) VALUES('old','owner','default','test',?,?)", (now - 9, now - 1))
        conn.execute("INSERT INTO calls(id,owner,profile,conversation,created,closed) VALUES('left-open','owner','default','native-stored',?,0)", (now - 86400,))
        conn.execute("INSERT INTO agent_phone_activity(owner,profile,at,app,action,label,approved,outcome) VALUES('owner','default',?,'app','tap','Tap',1,'done')", (now - 31 * 86400,))
    idle_pass(api)
    with api.mobile.connect() as conn:
        assert conn.execute("SELECT COUNT(*) FROM notices WHERE id='old'").fetchone()[0] == 0
        assert conn.execute("SELECT closed FROM calls WHERE id='left-open'").fetchone()[0] == 1
        assert conn.execute('SELECT COUNT(*) FROM agent_phone_activity').fetchone()[0] == 0


def test_a_pass_checks_in_the_store_only_the_chats_that_run_or_ask(harness, monkeypatch):
    api = harness[0]
    chats = {'idle-%d' % n: {'session_key': 'chat-%d' % n} for n in range(20)}
    chats['live'] = {'session_key': 'chat-live', 'running': True, '_submit_user_row': {'_row_id': 7}}
    server = SimpleNamespace(_sessions_lock=threading.RLock(), _sessions=chats, _session_auth_user_id=lambda record: 'basic:owner')
    monkeypatch.setitem(sys.modules, 'tui_gateway', SimpleNamespace(server=server, server_requests=SimpleNamespace(open_requests=lambda sid: [])))
    checked = []
    monkeypatch.setattr(api.native, 'verify', lambda *args: checked.append(args[3]) or {})
    assert [work['stored'] for work in api.activity.snapshot(api.native, 'owner', 'basic', 'default')] == ['chat-live']
    assert checked == ['chat-live']


@pytest.mark.parametrize('watch_fails', [False, True])
def test_a_watcher_pass_rings_what_was_deferred_once_also_when_its_watch_fails(harness, monkeypatch, watch_fails):
    api, _, cfg, *_ = harness
    rung, done = [], threading.Event()
    monkeypatch.setattr(api, 'activate', lambda *args: rung.append(args))
    monkeypatch.setattr(api, 'watch', lambda owner, provider, profile: 1 / 0 if watch_fails else api.activate(owner, profile))
    monkeypatch.setattr(api, '_watch_scope', lambda: (cfg, ['default']))
    monkeypatch.setattr(api.admin, 'turn_on_for_profiles', lambda *args: None)
    for name in ('check_hermes', '_watch_chats', 'sweep_unended_calls'): monkeypatch.setattr(api, name, lambda *args: None)
    monkeypatch.setattr(api, 'flush_held_posts', lambda *args: done.set())

    async def one_pass():
        await api.start_watcher()
        assert await asyncio.to_thread(done.wait, 10)
        await api.stop_watcher()
    asyncio.run(one_pass())
    assert rung == [('owner', 'default')]


def test_an_answer_asks_hermes_about_each_chat_once_however_many_rows_tell_of_it(harness, monkeypatch):
    api, client, *_ = harness
    now, asked = time.time(), []
    with api.mobile.connect() as conn:
        conn.executemany("INSERT INTO notices(id,owner,profile,kind,conversation,created,expires) VALUES(?,'owner','default','completion',?,?,?)",
                         [('row-%d' % n, 'chat-%d' % (n % 3), now, now + 900) for n in range(60)])
    def ask(name, answer):
        return lambda *args: asked.append((name, *(value for value in args if str(value).startswith('chat-')))) or answer
    monkeypatch.setattr(api.native, 'verify', ask('owned', {}))
    monkeypatch.setattr(api.native, 'continues_chat', ask('continues', False))
    monkeypatch.setattr(api.activity, 'private_chat', ask('private', False))
    monkeypatch.setattr(api.native, 'conversation_snapshot', ask('words', {'title': 'Trip', 'messages': [{'role': 'assistant', 'text': 'Booked.'}]}))
    once = sorted((name, 'chat-%d' % n) for name in ('owned', 'continues', 'private', 'words') for n in range(3))
    for _ in range(2):  # the next answer asks again: nothing is held between two
        asked.clear()
        events = client.get(API + '/mobile/notifications/events?profile=default').json()['events']
        assert sorted(asked) == once
        assert len(events) == 60 and all(event['preview'] == {'title': 'Trip', 'body': 'Booked.'} for event in events)


def test_a_chat_that_is_no_longer_owned_hides_all_its_rows_from_the_next_answer(harness, monkeypatch):
    api, client, *_ = harness
    now, foreign = time.time(), set()
    with api.mobile.connect() as conn:
        conn.executemany("INSERT INTO notices(id,owner,profile,kind,conversation,created,expires) VALUES(?,'owner','default','failure',?,?,?)",
                         [('row-%d' % n, 'chat-%d' % (n % 2), now, now + 900) for n in range(4)])
    def verify(owner, provider, profile, stored, *rest):
        if stored in foreign: raise LookupError('not owned')
        return {}
    monkeypatch.setattr(api.native, 'verify', verify)
    monkeypatch.setattr(api.native, 'continues_chat', lambda *args: False)
    shown = lambda: [event['id'] for event in client.get(API + '/mobile/notifications/events?profile=default').json()['events']]
    assert shown() == ['row-0', 'row-1', 'row-2', 'row-3']
    foreign.add('chat-1')
    assert shown() == ['row-0', 'row-2']


def test_no_file_and_no_store_is_touched_on_the_event_loop(harness, monkeypatch):
    api, client, *_ = harness
    call_id = reserve(client)
    with api.mobile.connect() as conn:
        conn.execute("""INSERT INTO jobs(id,call_id,owner,provider,profile,stored,runtime,request,title,callback,callback_consent,status,admission,principal)
            VALUES('job',?,'owner','basic','default','native-stored','runtime','request','Job',1,'requested','watching','adm','')""", (call_id,))
    where = []
    def noted(name, work):
        def run(*args, **kwargs):
            try: asyncio.get_running_loop(); where.append((name, 'loop'))
            except RuntimeError: where.append((name, 'worker'))
            return work(*args, **kwargs)
        return run
    monkeypatch.setattr(sys.modules['beacon_agent_phone_api'], 'touch_call_activity', noted('activity file', lambda profile: True))
    monkeypatch.setattr(sys.modules['beacon_voice_models'], 'selected', noted('voice provider', lambda *args: {'provider': 'gemini'}))
    monkeypatch.setattr(api.native, 'saved_login', noted('saved login', lambda *args: ''))
    monkeypatch.setattr(api.mobile, 'connect', noted('store', api.mobile.connect))
    monkeypatch.setattr(sys.modules['beacon_canonical_transport'], 'session_client', lambda *args: 1 / 0)
    call = API + '/mobile/calls/' + call_id
    asked = [('GET', call, None), ('GET', call + '/updates?wait_ms=0', None),
             ('POST', call + '/events', {'events': [{'event_id': 'e1', 'type': 'state', 'at_ms': 1}]}),
             ('GET', API + '/mobile/health?profile=default', None),
             ('PUT', API + '/mobile/assistant-conversation', {'profile': 'default', 'session_id': 'native-stored'}),
             ('POST', API + '/mobile/callback-jobs/job/cancel?profile=default', {})]
    answered = [client.request(method, path, json=body).status_code for method, path, body in asked]
    assert answered[0] == answered[1] == answered[3] == 200 and answered[5] == 503
    assert {name for name, _ in where} == {'activity file', 'voice provider', 'saved login', 'store'}
    assert [name for name, place in where if place == 'loop'] == []


@pytest.mark.parametrize('watcher', [True, False], ids=['with the watcher', 'inside the gateway'])
def test_the_poll_reads_first_and_keeps_its_upkeep_for_after_where_a_watcher_runs(harness, monkeypatch, watcher):
    import httpx
    api, _, _, _, app = harness
    steps, read, answered = [], api._notices_after, threading.Event()
    def step(name, answer=None): return lambda *args: steps.append(name) or answer
    monkeypatch.setattr(api, '_watch_task', SimpleNamespace(done=lambda: False) if watcher else None)
    monkeypatch.setattr(api, 'watch', step('watch'))
    monkeypatch.setattr(api, '_notices_after', lambda *args: steps.append('read') or read(*args))
    # Upkeep that waits for the answer: a poll that waited for it would never answer.
    monkeypatch.setattr(api.mobile, 'prune_history', lambda owner: (not watcher or answered.wait(10)) and steps.append('upkeep'))
    monkeypatch.setattr(sys.modules['beacon_callbacks'], 'prune_expired', step('expired callbacks'))

    async def poll():
        async with httpx.AsyncClient(transport=httpx.ASGITransport(app=app), base_url='http://testserver', headers={'x-fixture-owner': 'owner'}) as phone:
            answer = await asyncio.wait_for(phone.get(API + '/mobile/notifications/events?profile=default'), 8)
            answered.set()
            return answer.status_code
    assert asyncio.run(poll()) == 200
    assert steps == (['read', 'upkeep', 'expired callbacks'] if watcher else ['upkeep', 'expired callbacks', 'watch', 'read'])


@pytest.fixture
def checks(harness, monkeypatch):
    """How often one request reads the settings, the phone's row and the chat's owner."""
    api, client, cfg, *_ = harness
    cfg['profiles'] = ['default', 'work', 'home']
    client.headers.update(phone(client))
    made = []
    def counted(owner, name, label):
        real = getattr(owner, name)
        monkeypatch.setattr(owner, name, lambda *args, **kwargs: made.append(label) or real(*args, **kwargs))
    counted(api.mobile, 'settings', 'settings')
    counted(api.mobile, 'touch_device', 'phone')
    counted(api.native, 'verify', 'chat')
    counted(api, 'reject_unowned_conversation', 'chat row')
    monkeypatch.setattr(api, 'start_watch', lambda *args: None)
    return made


def test_a_call_request_checks_the_login_the_phone_and_the_chat_once(harness, checks):
    api, client, *_ = harness
    path = API + '/mobile/calls/' + reserve(client)
    api._call_authority.clear()
    for expected in (['settings', 'phone', 'chat row', 'chat'], ['settings', 'phone', 'chat']):  # a call's first request, and the next
        checks.clear()
        assert client.get(path).status_code == 200
        assert checks == expected


def test_a_poll_for_several_profiles_checks_the_phone_once(harness, checks):
    _, client, *_ = harness
    checks.clear()
    assert client.get(API + '/mobile/notifications/events?profiles=default,work,home&after=0,0,0').status_code == 200
    assert checks.count('phone') == 1


@pytest.mark.parametrize('held', [False, True], ids=['first request', 'held'])
def test_a_call_request_is_still_refused_for_a_removed_phone_a_dropped_profile_or_a_foreign_login(harness, checks, held):
    api, client, cfg, *_ = harness
    path = API + '/mobile/calls/' + reserve(client)
    def refused():
        if not held: api._call_authority.clear()
        answer = client.get(path)
        return answer.status_code, answer.json()['detail']
    cfg['profiles'] = ['work']
    assert refused() == (403, 'Profile not authorized')
    cfg['profiles'] = ['default', 'work']
    client.headers['x-fixture-owner'] = 'foreign'
    assert refused() == (403, 'Owner not authorized')
    client.headers['x-fixture-owner'] = 'owner'
    api.mobile.remove_device('owner', client.headers['x-beacon-device-id'])
    assert refused() == (403, 'device_removed')
