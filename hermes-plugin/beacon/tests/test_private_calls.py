"""Row 300: a call in a private chat knows nothing Hermes remembers, adds nothing to it and reaches no other chat. An ordinary call keeps all of it."""
import json
import sys
import threading
import time
from datetime import datetime, timedelta, timezone
from types import SimpleNamespace

import pytest
from test_call_memory import Manager, provider_environment, say
from test_calls_v3 import V3, row, warm
from test_mobile import grant, harness  # noqa: F401
from test_native_owner_compat import bound  # noqa: F401
from test_notice_preview import _phone_chat

BASE = '/api/plugins/beacon/mobile'
MEMORY = 'Synthetic memory: the owner prefers tea.'
INLINE = {'memory': 'memory', 'session_search': 'session_search', 'mnemo_search': 'provider'}


@pytest.fixture(params=['private', 'continued', 'cannot tell', 'ordinary'])
def talk(bound, monkeypatch, request):
    """One chat, a profile with a memory, a remembered name and a memory provider, and the tools for them."""
    b = bound
    b.kind, b.private = request.param, request.param != 'ordinary'
    sid = _phone_chat(b, {'client': {'name': 'beacon'}, **({'ignore_rules': True} if request.param in ('private', 'continued') else {})})
    b.chat = 'continued' if request.param == 'continued' else sid
    if request.param == 'cannot tell': monkeypatch.setattr(b.native, '_store_sql', lambda *args: None)
    voice = b.voice = b.api.voice_context
    b.made, provider = provider_environment(monkeypatch, voice)
    b.asked = []
    monkeypatch.setattr(Manager, 'queue_prefetch_all', lambda self, words, *, session_id: b.asked.append(words), raising=False)
    provider.prefetch = lambda words, *, session_id: b.asked.append(words) or 'Synthetic recalled fact'
    monkeypatch.setattr(b.api, 'voice_principal', lambda *args: b.login)
    # This fixture writes privacy marks without publishing a native compression.
    monkeypatch.setattr(b.api, 'reject_unowned_conversation', lambda *args: args[3])
    monkeypatch.setattr(b.api, 'voice_conversation', lambda *args: args[3])
    monkeypatch.setattr(b.api, 'verify_voice_stored', lambda *args: None)
    monkeypatch.setattr(b.native, 'reserve_conversation', lambda *args: None)
    monkeypatch.setattr(voice, 'verified_stored', lambda *args: {'source': 'android'})
    monkeypatch.setattr(voice, '_verify_saved_or_draft', lambda *args: {'source': 'android'})
    monkeypatch.setattr(voice, 'history', lambda *args: [])
    monkeypatch.setattr(voice, 'scoped', lambda profile, fn, **kwargs: fn(b.home))
    monkeypatch.setattr(voice, 'personality', lambda root: 'Warm and brief.')
    monkeypatch.setattr(voice, 'builtin_memory', lambda *args: MEMORY)
    monkeypatch.setattr(voice, 'owner_name_in_memory', lambda *args: 'Sam')
    monkeypatch.setattr(voice, 'prefetch_tools', lambda profile: True)
    monkeypatch.setattr(voice, 'CALL_MEMORY', {})
    b.rows = [row('read_file', True, 'hermes')] + [{**row(name, True, 'hermes', toolset='memory'), '_inline': kind} for name, kind in INLINE.items()] + [row('skill_view', True, 'hermes', toolset='skills')]
    g = sys.modules['beacon_gateway_tools']
    monkeypatch.setitem(g.LAST_CATALOG, 'default', b.rows)
    monkeypatch.setitem(voice.TOOLS_READY, 'default', (voice._clock(), g.fitted_sources(b.rows, g.MAX_CATALOGUE_BYTES)))
    monkeypatch.setattr(g.Gateway, 'catalog', lambda *args, **kwargs: b.rows)
    warm(b.api, 'default', b.rows)
    yield b
    g.CATALOG_CACHE.pop(('default', 'synthetic-key'), None)


def start(b, request_id=''):
    answer = grant(b.client, request_id, b.chat)
    assert answer.status_code == 200, answer.text
    return answer.json()['call_id']


def answered(b):
    ring = b.api.mobile.invitation('owner', 'default', b.chat, principal=b.login)
    answer = b.client.post(f'{BASE}/callbacks/{ring}/answer', json={'voice_provider': 'gemini', 'client_key': True})
    assert answer.status_code == 200, answer.text
    return answer.json()['call_id']


def finished_threads():
    for thread in threading.enumerate():
        if thread.name in ('beacon-call-recall', 'beacon-call-hand-over'): thread.join(5)


def test_what_a_call_is_told(talk, monkeypatch):
    b = talk
    call_id = start(b)
    contexts = [b.client.get(f'{BASE}/voice/context', params={'session': b.chat}), b.client.get(f'{BASE}/calls/{call_id}/context')]
    for answer in contexts:  # what the phone reads before he presses, and what the call itself reads
        assert answer.status_code == 200, answer.text
        told, text = answer.json(), answer.text
        assert 'Warm and brief.' in text and 'read_file' in text  # the personality and the other tools stay
        for known in (MEMORY, 'Sam', 'session_search', 'mnemo', 'check hermes_memory', 'skill_view'):
            assert (known not in text) is b.private, (known, b.kind)
        assert told['capabilities']['memory_recall'] is not b.private and told['capabilities']['skills'] is not b.private
        assert ('in a private chat' in told['system_instruction']) is (b.kind in ('private', 'continued'))  # only what is known is said
        assert {tool['name'] for tool in told['tool_declarations']} == ({'read_file'} if b.private else {r['name'] for r in b.rows})
    told = b.client.post(f'{BASE}/calls/{call_id}/profile-context', json={'query': 'who am I'}).text
    assert 'Warm and brief.' in told and (MEMORY not in told) is b.private and ('hermes_memory' not in told) is b.private
    monkeypatch.setattr(b.voice, 'skills', lambda *args, scope=None: {'summary': 'Synthetic skill'})
    looked = b.client.post(f'{BASE}/calls/{call_id}/skills', json={'query': 'tea'})
    assert looked.status_code == 200 and (looked.json()['summary'] != 'Synthetic skill') is b.private, looked.text


@pytest.mark.parametrize('begin', [start, answered])
def test_what_a_call_reads_writes_and_leaves_behind(talk, begin):
    b = talk
    call_id = begin(b)
    told = b.client.get(f'{BASE}/calls/{call_id}/context').text
    assert (MEMORY not in told) is b.private and ('session_search' not in told) is b.private
    say(b.api, call_id, [(1, 'user', 'What tea do I like?', True), (1, 'assistant', 'Tell me.', True)])
    b.voice.warm_recall('owner', 'basic', 'default', b.chat, call_id, 'What tea do I like?', b.login)
    assert b.asked == ([] if b.private else ['What tea do I like?']) and bool(b.made) is not b.private
    answer = b.client.post(f'{BASE}/calls/{call_id}/memory', json={'query': 'tea'})
    assert answer.status_code == 200, answer.text
    assert ('nothing said here is remembered' in answer.json()['summary']) is b.private
    assert b.client.post(f'{BASE}/calls/{call_id}/finalize', json={}).status_code == 200
    finished_threads()
    assert not (b.private and (b.asked or b.made))  # the provider was never even opened
    assert [turn[:2] for manager in b.made for turn in manager.synced] == ([] if b.private else [('What tea do I like?', 'Tell me.')])


def test_the_tools_a_call_finds_and_runs(talk, monkeypatch):
    b = talk
    ran = []
    monkeypatch.setattr(sys.modules['beacon_gateway_tools'].Gateway, '_start', lambda self, scope, request, tool, *args, **kwargs: ran.append(tool['name']))
    call_id = start(b)
    found = b.client.get(f'{BASE}/calls/{call_id}/tools')
    assert found.status_code == 200, found.text
    assert {tool['name'] for tool in found.json()['tools']} == ({'read_file'} if b.private else {r['name'] for r in b.rows})
    for index, name in enumerate(INLINE):
        asked = b.client.post(f'{BASE}/calls/{call_id}/tools/invoke', headers=V3, json={
            'request_id': f'{index:032d}', 'tool': name, 'arguments': {'query': 'tea'}})
        assert asked.status_code == 200, asked.text
        assert (asked.json().get('error_code') == 'tool_unknown') is b.private, asked.text
    assert ran == ([] if b.private else list(INLINE))


def test_the_mark_is_decided_once_and_kept_when_the_call_is_picked_up_again(talk, monkeypatch):
    b = talk
    call_id = start(b, '1' * 32)
    assert b.client.request('DELETE', f'{BASE}/calls/{call_id}', json={'failed': True}).status_code == 200
    monkeypatch.setattr(b.api.activity, 'private_chats', lambda *args: [] if b.private else [b.chat])  # what a second look would say
    assert start(b, '1' * 32) == call_id
    assert (MEMORY not in b.client.get(f'{BASE}/calls/{call_id}/context').text) is b.private


def test_one_failed_read_does_not_make_an_ordinary_call_private(talk, monkeypatch):
    b = talk
    real, answers = b.api.activity.private_chats, [None]
    monkeypatch.setattr(b.api.activity, 'private_chats', lambda *args: answers.pop() if answers else real(*args))
    call_id = start(b)
    assert not answers and (MEMORY not in b.client.get(f'{BASE}/calls/{call_id}/context').text) is b.private


def test_a_brief_made_while_the_store_could_not_be_read_is_not_kept(talk, monkeypatch):
    b = talk
    real, answers = b.api.activity.private_chats, [None, None]
    monkeypatch.setattr(b.api.activity, 'private_chats', lambda *args: answers.pop() if answers else real(*args))
    read = lambda: b.client.get(f'{BASE}/voice/context', params={'session': b.chat}).text
    unsure = read()
    assert not answers and MEMORY not in unsure and 'private_chat' not in unsure  # not even as the reason in its details
    assert (MEMORY not in read()) is b.private


@pytest.mark.parametrize('waited', [False, True], ids=['late', 'after another call'])
def test_a_missed_scheduled_call_names_no_reason_of_a_private_chat(talk, monkeypatch, waited):
    b, target = talk, datetime(2026, 10, 20, 12, tzinfo=timezone.utc)
    late, key = target + timedelta(minutes=10), 'scheduled-callback:' + 'c' * 64
    callbacks = sys.modules['beacon_callbacks']
    monkeypatch.setattr(callbacks, '_verify', lambda *args: None)  # whose chat it is has tests of its own
    monkeypatch.setattr(callbacks, '_authority', lambda *args: True)
    record = {'owner': 'owner', 'provider': 'basic', 'profile': 'default', 'conversation': b.chat, 'principal': b.login,
              'scheduled_at': target.isoformat(), 'reason': 'Synthetic private work', 'status': 'scheduled'}
    with b.api.mobile.connect() as conn: conn.execute('INSERT INTO meta(key,value) VALUES(?,?)', (key, json.dumps(record).encode()))
    if waited:
        monkeypatch.setattr(b.api.mobile, 'active_calls', lambda *args: True)
        assert callbacks.deliver(b.api.mobile, b.native, key, target)['status'] == 'pending'
        monkeypatch.setattr(b.api.mobile, 'active_calls', lambda *args: False)
        monkeypatch.setattr(b.api, 'datetime', SimpleNamespace(now=lambda tz: late))
        b.api.activate('owner', 'default')
    else:
        assert callbacks.deliver(b.api.mobile, b.native, key, late)['status'] == 'skipped_expired'
    with b.api.mobile.connect() as conn: said = [row[0] for row in conn.execute('SELECT reason FROM notices')]
    assert said == ['Missed scheduled callback' + ('' if b.private else ': Synthetic private work')]


def test_a_call_the_phone_never_ended_is_handed_over_later_only_when_ordinary(talk, monkeypatch):
    b = talk
    handed = []
    monkeypatch.setattr(b.api, 'hand_over', lambda owner, provider, row, failed=False: handed.append(row['id']))
    monkeypatch.setattr(b.api, '_swept_until', {})
    monkeypatch.setattr(b.api, '_swept_calls', set())
    call_id = start(b)
    say(b.api, call_id, [(1, 'user', 'Hello', True), (1, 'assistant', 'Hi', True)])
    with b.api.mobile.connect() as conn: conn.execute("UPDATE calls SET closed=1,status='failed',ended=? WHERE id=?", (time.time(), call_id))
    b.api.sweep_unended_calls('owner', 'basic', 'default')
    assert handed == ([] if b.private else [call_id])


def test_a_store_from_before_the_mark_opens_and_its_calls_are_ordinary(harness):
    mobile = harness[0].mobile
    call_id = mobile.reserve('owner', 'default', 'native-stored')['call_id']
    with mobile.connect() as conn:
        conn.execute('ALTER TABLE calls DROP COLUMN private')
        mobile._initialize_schema(conn)
    assert not mobile.private_call(call_id)
    assert mobile.private_call(mobile.reserve('owner', 'default', 'native-stored', private=1)['call_id'])
