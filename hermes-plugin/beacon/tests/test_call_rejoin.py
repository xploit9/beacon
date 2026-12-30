from contextlib import contextmanager
import json
import time

import pytest

from test_mobile import GRANT_FIELDS, grant, harness


def transcript(call_id, text='before the drop'):
    return {'event_id': 'before-drop', 'turn_id': '1', 'type': 'transcript',
            'role': 'user', 'text': text, 'final': True, 'at_ms': 10,
            'display_event_id': call_id + ':user:1'}


def close(client, call_id, failed):
    answer = client.request('DELETE', f'/api/plugins/beacon/mobile/calls/{call_id}', json={'failed': failed})
    assert answer.status_code == 200, answer.text
    return answer.json()


def test_a_dropped_call_replays_the_same_grant_and_accepts_more_events(harness):
    api, client, _, _, _ = harness
    request_id = '1' * 32
    first = grant(client, request_id)
    assert first.status_code == 200, first.text
    call_id = first.json()['call_id']
    event = transcript(call_id)
    assert client.post(f'/api/plugins/beacon/mobile/calls/{call_id}/events', json={'events': [event]}).status_code == 200
    dropped = close(client, call_id, True)
    assert dropped['closed'] and dropped['failed'] is True

    rejoined = grant(client, request_id)

    assert rejoined.status_code == 200, rejoined.text
    assert rejoined.json() == dict(first.json(), next_transcript_turn=2)
    assert set(rejoined.json()) == GRANT_FIELDS | {'next_transcript_turn'}
    assert rejoined.json()['call_id'] == call_id
    continuation = {'event_id': 'after-drop', 'turn_id': '2', 'type': 'transcript',
                    'role': 'user', 'text': 'after the drop', 'final': True, 'at_ms': 20,
                    'display_event_id': call_id + ':user:2'}
    assert client.post(f'/api/plugins/beacon/mobile/calls/{call_id}/events', json={'events': [continuation]}).status_code == 200
    with api.mobile.connect() as conn:
        rows = conn.execute('SELECT event_id FROM timeline WHERE call_id=? ORDER BY rowid', (call_id,)).fetchall()
        assert [row[0] for row in rows] == ['before-drop', 'after-drop']
        assert conn.execute('SELECT COUNT(*) FROM calls').fetchone()[0] == 1


@pytest.mark.parametrize('voice_token', [None, False, True])
def test_a_refused_rejoin_answers_409_and_a_fresh_start_answers_a_new_call(harness, voice_token):
    api, client, _, _, _ = harness
    old_id = '2' * 32
    body = {'profile': 'default', 'voice_provider': 'gemini', 'client_key': True}
    if voice_token is not None:
        body['voice_token'] = voice_token

    def start(request_id):
        return client.post('/api/plugins/beacon/mobile/calls', json={**body, 'client_request_id': request_id})

    first = start(old_id)
    assert first.status_code == 200, first.text
    call_id = first.json()['call_id']
    close(client, call_id, True)
    with api.mobile.connect() as conn:
        row = conn.execute('SELECT created FROM calls WHERE id=?', (call_id,)).fetchone()
        conn.execute('UPDATE calls SET ended=? WHERE id=?', (time.time() - 121, call_id))

    refused = start(old_id)
    fresh = start('3' * 32)

    assert refused.status_code == 409, refused.text
    assert fresh.status_code == 200, fresh.text
    assert fresh.json()['call_id'] != call_id
    with api.mobile.connect() as conn:
        assert conn.execute('SELECT COUNT(*) FROM calls').fetchone()[0] == 2


@pytest.mark.parametrize('provider', ['gemini', 'grok'])
def test_rejoins_continue_above_the_timeline_even_when_the_phone_has_no_seed(harness, provider):
    api, client, _, _, _ = harness
    body = {'profile': 'default', 'voice_provider': provider, 'client_key': True, 'client_request_id': 'a' * 32}
    path = '/api/plugins/beacon/mobile/calls'
    first = client.post(path, json=body)
    assert first.status_code == 200, first.text
    call_id, chat = (first.json()[key] for key in ('call_id', 'conversation_id'))
    for turn, text in ((0, 'before'), (3, 'after first rejoin'), (6, 'after second rejoin')):
        if turn:
            reopened = client.post(path, json=body).json()
            assert reopened['call_id'] == call_id and reopened['next_transcript_turn'] == turn
        event = dict(transcript(call_id, text), role='assistant', turn_id=str(turn), event_id=f'delivery-{turn}',
                     display_event_id=f'{call_id}:assistant:{turn}')
        cut = {'event_id': f'cut-{turn}', 'turn_id': str(turn + 2), 'type': 'interruption', 'at_ms': 15}
        events = {'events': [event, cut]}
        for _ in range(2):
            assert client.post(f'{path}/{call_id}/events', json=events).json()['stored']
        close(client, call_id, True)
    rows = api.mobile.voice_history('owner', 'default', chat, call_id=call_id)['events']
    assert [(row['turn_id'], row['text'], row['interrupted']) for row in rows] == [
        ('0', 'before', False), ('3', 'after first rejoin', False), ('6', 'after second rejoin', False)]


def test_hung_up_caption_can_arrive_late_without_reopening_or_turning_into_a_new_line(harness):
    api, client, _, _, _ = harness
    answer = grant(client, 'b' * 32).json()
    call_id, chat = (answer[key] for key in ('call_id', 'conversation_id'))
    path = f'/api/plugins/beacon/mobile/calls/{call_id}'
    close(client, call_id, False)
    event = dict(transcript(call_id, 'last words'), at_ms=900, caption_at_ms=1700000000000)
    body = {'events': [event], 'late_transcript': True, 'conversation_id': chat}
    assert client.post(path + '/events', json=dict(body, conversation_id='wrong-chat')).status_code == 409
    partial = client.post(path + '/events', json=dict(body, events=[dict(event, final=False)]))
    assert partial.status_code == 409 and partial.json()['detail'] == 'Late events must be final captions'
    for _ in range(2):
        assert client.post(path + '/events', json=body).json()['stored']
    assert client.get(path).json()['closed'] is True
    assert grant(client, 'b' * 32).status_code == 409
    rows = api.mobile.voice_history('owner', 'default', chat, call_id=call_id)['events']
    assert [(row['event_id'], row['text'], row['caption_at_ms']) for row in rows] == [
        (f'{call_id}:user:1', 'last words', 1700000000000)]


def test_a_hung_up_call_is_not_replayed_as_a_drop(harness):
    api, client, _, _, _ = harness
    request_id = '4' * 32
    first = grant(client, request_id)
    assert first.status_code == 200, first.text
    call_id = first.json()['call_id']
    close(client, call_id, False)

    refused = grant(client, request_id)
    fresh = grant(client, '5' * 32)

    assert refused.status_code == 409, refused.text
    assert fresh.status_code == 200 and fresh.json()['call_id'] != call_id


def test_a_finalized_failed_call_can_still_be_rejoined_inside_the_window(harness):
    api, client, _, _, _ = harness
    request_id = '6' * 32
    first = grant(client, request_id)
    assert first.status_code == 200, first.text
    call_id = first.json()['call_id']
    api.mobile.events(call_id, 'owner', {'events': [transcript(call_id)]})
    final = client.post(f'/api/plugins/beacon/mobile/calls/{call_id}/finalize', json={'failed': True})
    assert final.status_code == 200 and final.json()['failed'] is True, final.text

    rejoined = grant(client, request_id)

    assert rejoined.status_code == 200, rejoined.text
    assert rejoined.json()['call_id'] == call_id
    assert client.get(f'/api/plugins/beacon/mobile/calls/{call_id}').json()['call_id'] == call_id


def test_a_rejoined_call_reopens_and_stays_writable_after_the_drop_window(harness):
    api, client, _, _, _ = harness
    request_id = '8' * 32
    first = grant(client, request_id)
    call_id = first.json()['call_id']
    close(client, call_id, True)

    rejoined = grant(client, request_id)
    assert rejoined.status_code == 200 and rejoined.json()['call_id'] == call_id
    with api.mobile.connect() as conn:
        row = conn.execute('SELECT closed,ended,status,receipt FROM calls WHERE id=?', (call_id,)).fetchone()
        assert tuple(row) == (0, None, 'pending', '{}')
        # Even past two minutes after the original drop, the reopened call stays writable.
        conn.execute('UPDATE calls SET ended=? WHERE id=?', (time.time() - 121, call_id))

    continuation = transcript(call_id, 'after the drop')
    continuation.update(event_id='after-reopen', turn_id='2', display_event_id=call_id + ':user:2')
    assert client.post(f'/api/plugins/beacon/mobile/calls/{call_id}/events',
                       json={'events': [continuation]}).status_code == 200
    hung_up = close(client, call_id, False)
    assert hung_up['closed'] is True and hung_up.get('failed') is not True
    assert grant(client, request_id).status_code == 409


def test_the_watch_pass_leaves_a_call_open_that_was_just_rejoined(harness):
    api, client, _, _, _ = harness
    request_id = 'c' * 32
    call_id = grant(client, request_id).json()['call_id']
    close(client, call_id, True)
    now = time.time()
    with api.mobile.connect() as conn:  # the call was last looked at before the drop; the phone itself is in touch
        conn.execute('UPDATE calls SET seen=? WHERE id=?', (now - 80, call_id))
        conn.execute('INSERT INTO beacon_devices(id,owner,provider,profile,name,created,last_seen) VALUES(?,?,?,?,?,?,?)',
                     ('phone', 'owner', 'basic', 'default', 'phone', now - 900, now))
    assert grant(client, request_id).json()['call_id'] == call_id

    with api.mobile.connect() as conn: api.mobile.prune_notices(conn)

    after = dict(transcript(call_id, 'after the drop'), event_id='after-drop', turn_id='2', display_event_id=call_id + ':user:2')
    assert client.post(f'/api/plugins/beacon/mobile/calls/{call_id}/events', json={'events': [after]}).status_code == 200
    ended = close(client, call_id, False)
    assert ended['closed'] is True and ended.get('failed') is not True


def test_a_rejoined_call_reads_its_updates_on_and_hears_a_later_end(harness):
    api, client, _, _, _ = harness
    request_id = 'd' * 32
    call_id = grant(client, request_id).json()['call_id']
    updates = lambda: client.get(f'/api/plugins/beacon/mobile/calls/{call_id}/updates', params={'after': 0, 'wait_ms': 0}).json()
    close(client, call_id, True)
    assert updates()['closed'] is True
    assert grant(client, request_id).json()['call_id'] == call_id

    page = updates()
    assert page['closed'] is False and page['events'] == []

    close(client, call_id, False)
    page = updates()
    assert page['closed'] is True and [event['type'] for event in page['events']] == ['call']


def test_an_updates_poll_started_before_rejoin_cannot_put_back_the_old_close(harness, monkeypatch):
    api, client, _, _, _ = harness
    request_id = 'e' * 32
    call_id = grant(client, request_id).json()['call_id']
    close(client, call_id, True)
    connect = api.mobile.connect
    with connect() as conn:
        row = api.mobile.owned(conn, call_id, 'owner')
    assert row['closed']

    @contextmanager
    def rejoin_after_first_read():
        with connect() as conn:
            yield conn
        monkeypatch.setattr(api.mobile, 'connect', connect)
        rejoined = api.mobile.existing_grant('owner', 'default', request_id, rejoin=True)
        assert rejoined['call_id'] == call_id

    monkeypatch.setattr(api.mobile, 'connect', rejoin_after_first_read)
    page = api.updates_cycle(row, 'owner', 'basic', 0)

    assert page['closed'] is False and page['events'] == []
    assert api.updates_cycle(row, 'owner', 'basic', 0)['events'] == []


def test_the_same_dropped_request_id_remains_profile_isolated(harness):
    api, client, cfg, _, _ = harness
    cfg['profiles'] = ['default', 'work']
    request_id = '7' * 32
    first = grant(client, request_id)
    assert first.status_code == 200, first.text
    call_id = first.json()['call_id']
    close(client, call_id, True)
    body = {'profile': 'work', 'voice_provider': 'gemini', 'client_key': True,
            'client_request_id': request_id}

    other = client.post('/api/plugins/beacon/mobile/calls', json=body)

    assert other.status_code == 200, other.text
    assert other.json()['call_id'] != call_id
    assert other.json()['profile'] == 'work'
    with api.mobile.connect() as conn:
        rows = conn.execute('SELECT id, profile FROM calls WHERE client_request=? ORDER BY profile', (request_id,)).fetchall()
        assert [(row['id'], row['profile']) for row in rows] == sorted([(call_id, 'default'), (other.json()['call_id'], 'work')], key=lambda row: row[1])


def test_a_dropped_call_rejects_writes_until_its_grant_is_replayed_and_after_hangup(harness):
    api, client, _, _, _ = harness
    request_id = '9' * 32
    first = grant(client, request_id)
    assert first.status_code == 200, first.text
    call_id = first.json()['call_id']
    close(client, call_id, True)
    continuation = transcript(call_id, 'stale work')
    continuation.update(event_id='after-drop', turn_id='2', display_event_id=call_id + ':user:2')

    refused = client.post(f'/api/plugins/beacon/mobile/calls/{call_id}/events', json={'events': [continuation]})
    assert refused.status_code == 409, refused.text

    rejoined = grant(client, request_id)
    assert rejoined.status_code == 200 and rejoined.json()['call_id'] == call_id
    accepted = client.post(f'/api/plugins/beacon/mobile/calls/{call_id}/events', json={'events': [continuation]})
    assert accepted.status_code == 200, accepted.text

    hung_up = close(client, call_id, False)
    assert hung_up['closed'] is True and hung_up.get('failed') is not True
    after = transcript(call_id, 'after hang-up')
    after.update(event_id='after-close', turn_id='3', display_event_id=call_id + ':user:3')
    assert client.post(f'/api/plugins/beacon/mobile/calls/{call_id}/events', json={'events': [after]}).status_code == 409
    assert grant(client, request_id).status_code == 409
