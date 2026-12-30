"""cron.delivery.notify: false is "delivered, quiet": the result still lands in its chat and its feed, and its push makes no sound.

Hermes resolves the flag per target (cron/scheduler_delivery.py:1114-1120) and hands it to the phone platform as `notify`
(route_metadata :1311-1323, gateway/delivery.py:335-370, gateway/outbound/senders.py:_optional_sender_kwargs). Only an explicit False is
quiet: a missing flag or True rings as today, a muted chat stays feed-only, and a quiet row is still a row the phone reads.
"""
import asyncio
import sys
from types import SimpleNamespace

from test_mobile import harness, load_private, phone  # noqa: F401  (harness fixture, the phone's own headers)


def envelope(body):
    return 'Cronjob Response: Daily brief\n(job_id: daily-brief)\n---\n' + body


def delivery(harness, monkeypatch):
    """The plugin's phone platform over the fixture store, wired the way test_notice_preview wires it."""
    api, _, cfg, _, _ = harness
    cfg['scheduled_callback_conversation_id'] = 'assistant-chat'
    module = load_private('phone_delivery')
    from gateway import platform_registry as registry_module
    registry = registry_module.PlatformRegistry()
    monkeypatch.setattr(registry_module, 'platform_registry', registry)
    monkeypatch.delenv('PHONE_HOME_CHANNEL', raising=False)
    module.register(SimpleNamespace(register_platform=lambda **values: registry.register(registry_module.PlatformEntry(**values))))
    monkeypatch.setattr(module, '_modules', lambda: (api.mobile, api.native, api.proactive))
    monkeypatch.setattr(module, '_profile_state', lambda: (api.mobile, cfg, 'default'))
    monkeypatch.setattr(api.native, 'verify', lambda *args: {'messages': []})
    monkeypatch.setattr(api.native, 'post', lambda *args: 1)
    return api, module


def pushes(api, monkeypatch):
    sent = []
    messaging = SimpleNamespace(Message=lambda **kwargs: kwargs, AndroidConfig=lambda **kwargs: kwargs,
                                send=lambda message, app=None: sent.append(message))
    monkeypatch.setitem(sys.modules, 'firebase_admin', SimpleNamespace(
        get_app=lambda name: object(), credentials=SimpleNamespace(), messaging=messaging))
    api.push('owner', 'default')
    return [message['data'] for message in sent]


def test_only_an_explicit_false_is_quiet(harness, monkeypatch):
    api, module = delivery(harness, monkeypatch)
    client = harness[1]
    absent = asyncio.run(module.BeaconPhoneAdapter({}).send('phone', envelope('Rings as today.'), metadata={'job_id': 'daily-brief'}))
    flagged = asyncio.run(module.BeaconPhoneAdapter({}).send('phone', envelope('The flag says true.'),
                                                          metadata={'job_id': 'daily-brief', 'notify': True}))
    quiet = asyncio.run(module.standalone_send({}, 'phone', envelope('Delivered quietly.'), notify=False))
    assert absent.success and flagged.success and quiet['success']
    with api.mobile.connect() as conn:
        # The mark rides beside the push state, so 'sent' or a poll for another phone never takes it away.
        states = {row['id']: (row['push'], row['quiet']) for row in conn.execute('SELECT id,push,quiet FROM notices')}
    assert states == {absent.message_id: ('pending', 0), flagged.message_id: ('pending', 0), quiet['message_id']: ('pending', 1)}
    # A quiet row is still waiting for the phone: the counts see it, or the app would read an empty queue.
    assert client.get('/api/plugins/beacon/mobile/notifications/status').json()['delivery']['pending'] == 3


def test_a_quiet_row_reaches_the_phone_marked_without_a_sound(harness, monkeypatch):
    api, module = delivery(harness, monkeypatch)
    client, cfg = harness[1], harness[2]
    cfg['firebase_credentials'] = 'fixture-private-file'
    assert client.post('/api/plugins/beacon/mobile/notifications/targets',
                       json={'id': 'device', 'token': 'fixture-synthetic-token-' + 'x' * 24},
                       headers=phone(client)).status_code == 200
    loud = asyncio.run(module.standalone_send({}, 'phone', envelope('Rings as today.')))
    quiet = asyncio.run(module.standalone_send({}, 'phone', envelope('Delivered quietly.'), notify=False))

    data = pushes(api, monkeypatch)
    assert {row['event_id'] for row in data if row.get('quiet') == '1'} == {quiet['message_id']}
    assert {row['event_id'] for row in data if 'quiet' not in row} == {loud['message_id']}


def test_a_muted_chat_stays_feed_only_even_when_the_job_asks_for_quiet(harness):
    api = harness[0]
    api.mobile.chat_mutes().set_mute(api.mobile, 'owner', 'default', 'assistant-chat', None)
    event = api.mobile.enqueue_task_result('owner', 'default', 'assistant-chat', 'job-1', notify=False)
    with api.mobile.connect() as conn:
        assert conn.execute('SELECT push FROM notices WHERE id=?', (event,)).fetchone()['push'] == 'none'


def test_muting_the_chat_stops_a_quiet_result_still_waiting(harness):
    """A quiet row is a push like any other, so the chat's later mute makes it feed-only before it goes out."""
    api = harness[0]
    event = api.mobile.enqueue_task_result('owner', 'default', 'assistant-chat', 'job-1', notify=False)
    api.mobile.chat_mutes().set_mute(api.mobile, 'owner', 'default', 'assistant-chat', None)
    # The job's retry finds the row it already queued; the mute is what takes the sound away.
    assert api.mobile.enqueue_task_result('owner', 'default', 'assistant-chat', 'job-1', notify=False) == event
    with api.mobile.connect() as conn:
        assert conn.execute('SELECT push FROM notices WHERE id=?', (event,)).fetchone()['push'] == 'none'


def test_the_poll_answer_keeps_the_mark_after_another_phone_took_the_push(harness, monkeypatch):
    """A Keep-connected phone never sees the push: it polls, so the row itself must say it was quiet, before and after 'sent'."""
    api, module = delivery(harness, monkeypatch)
    client = harness[1]
    quiet = asyncio.run(module.standalone_send({}, 'phone', envelope('Delivered quietly.'), notify=False))
    loud = asyncio.run(module.standalone_send({}, 'phone', envelope('Rings as today.')))
    def marks():
        events = client.get('/api/plugins/beacon/mobile/notifications/events').json()['events']
        return {row['event_id']: row.get('quiet') for row in events}
    assert marks() == {quiet['message_id']: 1, loud['message_id']: None}
    # Another phone of the owner had a token and took the push first: 'sent' overwrites the push state, never the mark.
    with api.mobile.connect() as conn:
        conn.execute("UPDATE notices SET push='sent' WHERE id=?", (quiet['message_id'],))
    assert marks() == {quiet['message_id']: 1, loud['message_id']: None}
