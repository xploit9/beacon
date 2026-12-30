"""311, owner 14 Dec 2026: Watch for me and Check-in calls would not turn on.

A chat the app registered under the owner's Hermes login is stamped with that login, not the host's owner label
(`native.owns_row`). Every check that turned these features on asked `native.verify` without a login, so the chat
never counted as the owner's. Registration now saves the login with the chat, request paths check with the caller's
login, and background paths (the tick, a watch alert, a scheduled post) check with the saved one.

Evidence for the red run on `f8936997`: the same tests against the base raise `LookupError: Native stored
conversation not owned` (see TRUST-CALLS-S2-REPORT.md).
"""
import json
import sys
from contextlib import nullcontext
from datetime import datetime, timezone
from types import SimpleNamespace

import pytest

from test_mobile import harness, load_private
from test_owner_claim import _native_profiles, _use_real_settings, _write_config

LOGIN = 'basic|https://issuer.example|owner'
CHAT = 'local-20261214-beacon'


def _login(harness_api, monkeypatch, login=LOGIN):
    """The caller's login on every request, and a native verify that only that login can pass."""
    api, client, _, home, _ = harness_api
    _write_config(home, {})
    _use_real_settings(api, monkeypatch)
    _native_profiles(monkeypatch, ['default'])
    monkeypatch.setattr(api, 'voice_principal', lambda request, owner, provider: login)
    seen = []

    def verify(owner, provider, profile, stored, runtime=None, history=True, principal=None):
        seen.append(principal)
        if principal != login:
            raise LookupError('Native stored conversation not owned')
        return {'id': stored, 'messages': []}

    monkeypatch.setattr(api.native, 'verify', verify)
    assert api.mobile.claim_owner('owner', 'basic')
    registered = client.put('/api/plugins/beacon/mobile/assistant-conversation',
                            json={'profile': 'default', 'session_id': CHAT})
    assert registered.status_code == 200, registered.text
    return api, client, seen, verify


def _polled(client):
    """What the phone is handed. A row written without the chat's login is held back from it, and rings nowhere."""
    response = client.get('/api/plugins/beacon/mobile/notifications/events?profile=default&after=0&wait=0')
    assert response.status_code == 200, response.text
    return {event['id']: event['kind'] for event in response.json()['events']}


def _fake_cron(monkeypatch, home):
    jobs = []

    def create(model, profile):
        job = {**vars(model), 'id': 'native' + str(len(jobs))}
        jobs.append(job)
        return job

    module = type(sys)('hermes_cli.web_server_cron')
    module._cron_profile_home = lambda profile: (profile, home)
    module._call_cron_for_profile = lambda profile, action, flag=False: jobs
    module._create_cron_job_sync = create
    monkeypatch.setitem(sys.modules, 'hermes_cli.web_server_cron', module)
    models = type(sys)('hermes_cli.web_models')
    models.CronJobCreate = lambda **kw: type('CronJobCreate', (), kw)()
    monkeypatch.setitem(sys.modules, 'hermes_cli.web_models', models)
    return jobs


def test_registration_saves_the_login_with_the_chat(harness, monkeypatch):
    api, _, _, _ = _login(harness, monkeypatch)
    assert api.mobile.scheduled_callback_principal('owner', 'basic', 'default', CHAT) == LOGIN
    # A different chat, profile or owner has no saved login.
    assert api.mobile.scheduled_callback_principal('owner', 'basic', 'default', 'another-chat') == ''
    assert api.mobile.scheduled_callback_principal('owner', 'basic', 'work', CHAT) == ''
    assert api.mobile.scheduled_callback_principal('other', 'basic', 'default', CHAT) == ''
    # Clearing the saved chat forgets its login with it.
    assert api.mobile.clear_scheduled_callback_conversation('owner', 'basic', 'default', CHAT)
    assert api.mobile.scheduled_callback_principal('owner', 'basic', 'default', CHAT) == ''


def test_watch_for_me_turns_on_for_a_chat_stamped_by_the_login(harness, monkeypatch):
    api, client, seen, _ = _login(harness, monkeypatch)
    enabled = []
    monkeypatch.setattr(api.proactive, 'set_enabled',
                        lambda mobile, owner, profile, value: enabled.append(value) or {'enabled': value})
    response = client.put('/api/plugins/beacon/mobile/proactive?profile=default', json={'enabled': True})
    assert response.status_code == 200, response.text
    assert enabled == [True]
    assert seen and set(seen) == {LOGIN}


def test_check_in_calls_turn_on_for_a_chat_stamped_by_the_login(harness, monkeypatch):
    api, client, seen, _ = _login(harness, monkeypatch)
    _fake_cron(monkeypatch, harness[3])
    monkeypatch.setattr(api.proactive, 'profile_now',
                        lambda profile: datetime(2026, 12, 14, 12, tzinfo=timezone.utc))
    response = client.post('/api/plugins/beacon/mobile/tasks/checkups', json={})
    assert response.status_code == 200, response.text
    assert response.json()['job']['id'] == 'native0'
    assert seen and set(seen) == {LOGIN}


def test_check_in_calls_ask_for_the_assistant_chat_once_when_it_does_not_verify(harness, monkeypatch):
    """The app maps this one sentence to \"Send <assistant> a message first, then turn this on.\" (item 311)."""
    api, client, _, _ = _login(harness, monkeypatch)
    _fake_cron(monkeypatch, harness[3])
    monkeypatch.setattr(api.proactive, 'profile_now',
                        lambda profile: datetime(2026, 12, 14, 12, tzinfo=timezone.utc))
    monkeypatch.setattr(api.native, 'verify',
                        lambda *args, **kwargs: (_ for _ in ()).throw(LookupError('not owned')))
    response = client.post('/api/plugins/beacon/mobile/tasks/checkups', json={})
    assert response.status_code == 409, response.text
    assert response.json()['detail'] == 'Choose an owned assistant conversation before enabling Proactive'


def test_the_check_in_tick_rings_and_keeps_a_chat_stamped_by_the_login(harness, monkeypatch):
    api, client, seen, _ = _login(harness, monkeypatch)
    checkups = sys.modules['beacon_checkups']
    now = datetime(2026, 12, 14, 12, tzinfo=timezone.utc)
    monkeypatch.setattr(checkups, 'slots', lambda *args: [now.hour * 60 + now.minute])
    monkeypatch.setattr(sys.modules['beacon_proactive'], 'profile_now', lambda profile: now)
    cfg = api.mobile.settings(profile='default')
    assert cfg['scheduled_callback_conversation_id'] == CHAT
    result = checkups.tick(api.mobile, api.native, cfg, 'default', now)
    assert result['state'] == 'pending'
    assert _polled(client) == {result['event_id']: 'incoming_call'}
    # The tick verified with the saved login and kept the chat for the next run.
    assert seen and set(seen) == {LOGIN}
    assert api.mobile.settings(profile='default')['scheduled_callback_conversation_id'] == CHAT


def _watch_alert(api, monkeypatch, delivery, calls=True):
    """One matching message found by a Watch for me run."""
    observers = load_private('observers')
    cfg = {**api.mobile.settings(profile='default'), 'callback_tool_enabled': calls, 'scheduled_callbacks_enabled': True}
    setup = {**api.proactive.default_setup(), 'delivery': delivery, 'quiet_start': '00:00', 'quiet_end': '00:00'}
    api.proactive._meta_set(api.mobile, api.proactive._key('owner', 'default', 'setup'), json.dumps(setup))
    api.proactive._meta_set(api.mobile, api.proactive._key('owner', 'default', 'enabled'), '1')
    api.proactive._meta_set(api.mobile, api.proactive._key('owner', 'default', 'setup_complete'), '1')
    now = datetime.now(timezone.utc)
    monkeypatch.setattr(observers, 'time', SimpleNamespace(time=now.timestamp))
    monkeypatch.setattr(api.proactive, 'profile_now', lambda profile: now)
    assert observers.source_observed(api.mobile, cfg, 'default', 'watch-run', 'mcp__mail__read_email',
                                    {'id': 'alert-311'}, 'ok')
    return observers.event_notice(api.mobile, api.native, cfg, 'default', 'watch-run',
                                  {'source': 'email', 'item_id': 'alert-311', 'reason': 'A synthetic alert'}, now)


@pytest.mark.parametrize('delivery,calls,kind', [('notify', True, 'task_result'), ('call', True, 'incoming_call'), ('call', False, 'task_result')],
                         ids=['an alert', 'a call', 'a call that may not ring'])
def test_a_watch_alert_reaches_the_phone_under_the_saved_login(harness, monkeypatch, delivery, calls, kind):
    api, client, seen, _ = _login(harness, monkeypatch)
    result = _watch_alert(api, monkeypatch, delivery, calls)
    assert _polled(client) == {result['event_id']: kind}
    assert seen and set(seen) == {LOGIN}


def test_a_watch_call_that_waited_into_quiet_hours_arrives_as_an_alert(harness, monkeypatch):
    api, client, _, _ = _login(harness, monkeypatch)
    monkeypatch.setattr(api, 'watch', lambda *_: None)
    call = api.mobile.reserve('owner', 'default', CHAT, principal=LOGIN)['call_id']
    waiting = _watch_alert(api, monkeypatch, 'call')['event_id']
    assert waiting not in _polled(client)
    with api.mobile.LOCK, api.mobile.connect() as conn: conn.execute('UPDATE calls SET closed=1 WHERE id=?', (call,))
    monkeypatch.setattr(sys.modules['beacon_observers'], '_inside_quiet', lambda *_: True)
    api.activate('owner', 'default')
    assert list(_polled(client).values()) == ['task_result']


def test_a_scheduled_jobs_call_rings_in_the_saved_chat(harness, monkeypatch):
    api, client, _, _ = _login(harness, monkeypatch)
    plugin = load_private('__init__')
    monkeypatch.setattr(plugin, 'mobile', api.mobile)
    monkeypatch.setattr(plugin, 'native', api.native)
    monkeypatch.setattr(plugin, 'current_profile', lambda cfg: 'default')
    monkeypatch.setattr(plugin, '_cron_fallback_allowed', lambda cfg, row: row['source'] == 'cron')
    monkeypatch.setattr(api.native, 'current_principal', lambda *_: None)
    run = {'user_id': None, 'source': 'cron', 'title': 'Daily brief'}
    monkeypatch.setattr(api.native, 'profile_db', lambda params: nullcontext(SimpleNamespace(get_session=lambda sid: run)))
    settings = api.mobile.settings
    monkeypatch.setattr(api.mobile, 'settings', lambda profile=None: {**settings(profile), 'callback_tool_enabled': True})
    answer = json.loads(plugin.call_user({'reason': 'Your flight is late'}, session_id='cron-run'))
    assert answer.get('status') == 'ringing', answer
    assert list(_polled(client).values()) == ['incoming_call']


def test_alerts_are_read_with_the_callers_login(harness, monkeypatch):
    api, client, seen, _ = _login(harness, monkeypatch)
    monkeypatch.setattr(api.proactive, 'email_alerts',
                        lambda mobile, owner, profile, session, before, limit: {'alerts': [], 'next': None})
    response = client.get('/api/plugins/beacon/mobile/proactive/alerts?profile=default&session_id=' + CHAT)
    assert response.status_code == 200, response.text
    assert set(seen) == {LOGIN}


def test_a_scheduled_post_verifies_with_the_saved_login(harness, monkeypatch):
    api, _, seen, _ = _login(harness, monkeypatch)
    phone_delivery = load_private('phone_delivery')
    monkeypatch.setattr(api.native, 'post', lambda *args, **kwargs: None)
    queued = []
    monkeypatch.setattr(api.mobile, 'enqueue_task_result',
                        lambda owner, profile, conversation, job_id, text, principal, native_job_id, name, notify=None: queued.append(principal) or 'event-1')
    result = phone_delivery._queue_standalone_result('A scheduled result', 'job-1', 'Beacon check-ins', 'phone')
    assert result == 'event-1'
    assert queued == [LOGIN]
    assert set(seen) == {LOGIN}


def _saved_before_its_login_was_recorded(api):
    """A registration from before 1.2.11: the chat is saved, and no login was recorded with it."""
    with api.mobile.LOCK, api.mobile.connect() as conn:
        claim = json.loads(conn.execute("SELECT value FROM meta WHERE key='owner_claim'").fetchone()['value'])
        claim.pop('scheduled_callback_principals', None)
        conn.execute("UPDATE meta SET value=? WHERE key='owner_claim'", (json.dumps(claim),))
    api.mobile._forget_owner_claim()


def _admitted_under(api, login, n):
    with api.mobile.LOCK, api.mobile.connect() as conn:
        conn.execute('INSERT INTO remote_admissions(admission_id,owner,provider,profile,home,session,request,principal,epoch,generation,'
                     'wire_digest,payload_digest,confirmed,expires) VALUES(?,?,?,?,?,?,?,?,1,0,?,?,1,2)',
                     ('adm-%d' % n, 'owner', 'basic', 'default', api.native.profile_fingerprint('default'), CHAT, 'req-%d' % n, login,
                      'wire', 'payload'))


def test_a_chat_saved_before_its_login_was_recorded_proves_under_the_one_login_that_used_it(harness, monkeypatch):
    # The owner's own chat on 1.2.10: saved, used under one login, no login recorded. A Check-in after the update must still reach it.
    api, _, seen, _ = _login(harness, monkeypatch)
    _saved_before_its_login_was_recorded(api)
    assert api.native.saved_login('owner', 'basic', 'default', CHAT) == ''
    _admitted_under(api, LOGIN, 1)
    assert api.native.saved_login('owner', 'basic', 'default', CHAT) == LOGIN
    assert api.native.verify_saved('owner', 'basic', 'default', CHAT) == LOGIN
    assert seen[-1] == LOGIN
    # Two logins used it: no guess between them, so the chat is not proved under either.
    _admitted_under(api, 'basic|https://issuer.example|someone-else', 2)
    assert api.native.saved_login('owner', 'basic', 'default', CHAT) == ''
