"""Row 148: the phone's message search over Hermes' own search, on a real store of this Hermes."""
import sqlite3
import threading
import time

import pytest

from test_mobile import harness  # noqa: F401  (harness is the fixture)
from test_store_generations import gen, seed_receipt, seed_row, session_db  # noqa: F401

ROUTE = '/api/plugins/beacon/mobile/search-messages'


@pytest.fixture(autouse=True)
def real_private_marks(gen):
    """The harness answers "none is private"; here Hermes' own store does."""
    gen.monkeypatch.setattr(gen.api.activity, 'private_chats', gen.api._beacon_original_private_chats)


def say(store, session_id, content, role='user', **fields):
    from persistence.conversation.messages import NewMessage
    store.messages.append(session_id, NewMessage(role=role, content=content, **fields))


def helper(store, session_id, parent, source='subagent'):
    """A helper as Hermes saves one: its own session, named after the asking chat only in its marker."""
    seed_row(store, session_id, source, None, parent_session_id=parent, model_config={'_delegate_from': parent})
    say(store, session_id, f'CONTEXT: the walrus of {parent} TASK: count them')
    say(store, session_id, f'counted the walrus of {parent}', 'assistant')


def goes_on(store, session_id, under, source='android', owner='basic:owner', **fields):
    """The chat compacted into a new session, as Hermes continues one."""
    store.sessions.end(session_id, 'compression')
    seed_row(store, under, source, owner, parent_session_id=session_id, **fields)


def words(hit): return hit['snippet'].replace('>>>', '').replace('<<<', '')


def private(gen, session_id):
    seed_receipt(gen.store, session_id, {'profile_id': str(gen.home.resolve()), 'principal_id': 'basic:owner', 'request_id': 'r-' + session_id,
                                         'session_id': session_id, 'route': 'local:' + session_id, 'entry': {'session_id': session_id},
                                         'policy': {'request_json': '{"ignore_rules":true,"client":{"name":"beacon"}}'},
                                         'lineage': [session_id]})


def seed(gen):
    for sid, source, owner in (('mine', 'android', 'basic:owner'), ('messenger', 'telegram', '7000001'), ('terminal', 'cli', None),
                               ('desktop', 'desktop', 'basic:owner'), ('hidden-private', 'android', 'basic:owner'), ('job', 'cron', None),
                               ('helper', 'tool', None)):
        seed_row(gen.store, sid, source, owner)
        say(gen.store, sid, f'the walrus of {sid}')
    say(gen.store, 'mine', 'a walrus reply', 'assistant')
    private(gen, 'hidden-private')


def found(gen, **params):
    answer = gen.client.get(ROUTE, params={'profile': 'default', 'q': 'walrus', **params})
    assert answer.status_code == 200, answer.text
    return answer.json()['results']


def test_the_owner_finds_the_words_of_every_chat_history_shows(gen):
    seed(gen)
    with session_db(gen) as db:
        db.set_session_title('mine', 'Sea animals')
    hits = found(gen, exclude_sources='cron')
    assert {hit['session_id'] for hit in hits} == {'mine', 'messenger', 'terminal', 'desktop'}
    mine = [hit for hit in hits if hit['session_id'] == 'mine']
    assert sorted(hit['role'] for hit in mine) == ['assistant', 'user']
    for hit in mine:
        assert isinstance(hit['id'], int) and hit['chat_id'] == 'mine' and hit['title'] == 'Sea animals'
        assert 'walrus' in hit['snippet'] and hit['timestamp'] and hit['source'] == 'android'
        assert hit['kind'] == '' and 'messenger' not in hit
        assert hit.get('text') == ('the walrus of mine' if hit['role'] == 'user' else None)


def test_interactive_run_keeps_creation_source_without_changing_search_source(gen):
    seed_row(gen.store, 'interactive-run', 'cron', 'basic:owner')
    with sqlite3.connect(gen.home / 'state.db') as db:
        db.execute("UPDATE sessions SET source='local', created_source='cron' WHERE id='interactive-run'")
    say(gen.store, 'interactive-run', 'walrus from a continued schedule')
    with session_db(gen) as db:
        db.set_session_title('interactive-run', 'Synthetic run · Dec 26 01:15')
    hit, = found(gen, exclude_sources='cron')
    assert (hit['source'], hit['created_source'], hit['title']) == ('local', 'cron', 'Synthetic run · Dec 26 01:15')


def test_a_turn_saved_as_parts_reads_as_its_words(gen):
    seed_row(gen.store, 'mine', 'android', 'basic:owner')
    say(gen.store, 'mine', [{'type': 'text', 'text': 'look at this walrus'}, {'type': 'image_url', 'image_url': {'url': 'data:image/png;base64,AAAA'}}])
    assert [hit['text'] for hit in found(gen)] == ['look at this walrus']


@pytest.mark.parametrize('parts', [False, True])
def test_a_photo_is_found_by_his_words_and_not_by_the_context_behind_them(gen, parts):
    seed_row(gen.store, 'mine', 'android', 'basic:owner')
    typed, context = 'Name the walrus\n\n[Image attached at: C:/pictures/one.png]', 'Notes for this turn: penguins'
    stored = [{'type': 'text', 'text': typed}, {'type': 'text', 'text': context}] if parts else f'{typed}\n[screenshot detail=low]\n{context}'
    say(gen.store, 'mine', stored, display_metadata={'typed_ask': typed})
    assert [hit['text'] for hit in found(gen)] == [typed]
    assert found(gen, q='penguins') == []


def test_the_sources_history_hides_stay_out(gen):
    seed(gen)
    assert {hit['source'] for hit in found(gen, exclude_sources='cron,telegram')} == {'android', 'cli', 'desktop'}
    assert {hit['source'] for hit in found(gen, sources='telegram')} == {'telegram'}


def test_tool_output_and_hermes_own_lines_are_no_hits(gen):
    from session_rules import turns
    seed_row(gen.store, 'mine', 'android', 'basic:owner')
    say(gen.store, 'mine', 'walrus tool output', 'tool')
    say(gen.store, 'mine', 'walrus system prompt', 'system')
    say(gen.store, 'mine', '[System: The active model for this chat has changed to walrus]', display_kind='model_switch')
    say(gen.store, 'mine', 'A background walrus finished', display_kind='async_delegation_complete')
    say(gen.store, 'mine', 'A Hermes walrus note', display_kind='internal_notification')
    say(gen.store, 'mine', '[System note: Your previous turn was interrupted mid-run] walrus')
    say(gen.store, 'mine', turns.SUMMARY_PREFIX + ' walrus summary', 'assistant')
    say(gen.store, 'mine', turns.COMPRESSION_CONTINUATION_USER_CONTENT)
    say(gen.store, 'mine', '[Runtime note: the walrus restarted]')
    assert found(gen) == [] and found(gen, q='conversation') == []


def test_words_said_while_a_reply_ran_are_found_without_hermes_marker(gen):
    from agent.prompt_builder import steer_user_row
    seed_row(gen.store, 'mine', 'android', 'basic:owner')
    row = steer_user_row('steer the walrus')
    say(gen.store, 'mine', row['content'], display_kind=row['display_kind'])
    assert [(hit['text'], hit['kind']) for hit in found(gen)] == [('steer the walrus', 'steer')]


def test_hermes_wording_around_a_correction_takes_no_place(gen):
    from agent.prompt_builder import steer_user_row
    seed_row(gen.store, 'mine', 'android', 'basic:owner')
    for number in range(35):
        row = steer_user_row(f'faster {number}')
        say(gen.store, 'mine', row['content'], display_kind=row['display_kind'])
    say(gen.store, 'mine', 'leave a message for the plumber')
    assert [hit['text'] for hit in found(gen, q='message')] == ['leave a message for the plumber']


def test_a_tool_call_is_not_the_assistants_words(gen):
    seed_row(gen.store, 'mine', 'android', 'basic:owner')
    call = ({'id': 'call_1', 'type': 'function', 'function': {'name': 'terminal', 'arguments': '{"command": "echo walrus"}'}},)
    say(gen.store, 'mine', '', 'assistant', tool_calls=call)
    say(gen.store, 'mine', 'I will look.', 'assistant', tool_calls=call)
    assert found(gen) == []
    say(gen.store, 'mine', 'Counting the walrus now.', 'assistant', tool_calls=call)
    assert [words(hit) for hit in found(gen)] == ['Counting the walrus now.']


def test_a_helpers_words_are_no_hits(gen):
    seed(gen)
    helper(gen.store, 'private-helper', 'hidden-private')
    helper(gen.store, 'second-helper', 'private-helper')
    helper(gen.store, 'old-helper', 'hidden-private', source='android')
    helper(gen.store, 'my-helper', 'mine')
    seed_row(gen.store, 'unmarked-helper', 'subagent')
    gen.store.sessions._store.holder()._execute_write(lambda conn: conn.execute("UPDATE sessions SET source='android' WHERE id='unmarked-helper'"))
    say(gen.store, 'unmarked-helper', 'the walrus of a helper without its mark')
    assert {hit['session_id'] for hit in found(gen)} == {'mine', 'messenger', 'terminal', 'desktop', 'job'}
    # Asked for by name, or after Hermes emptied the parent of an old one, they stay out too.
    assert found(gen, sources='subagent') == []


def test_a_compacted_chat_gives_each_message_once_under_the_chat_that_goes_on(gen):
    seed_row(gen.store, 'mine', 'android', 'basic:owner')
    say(gen.store, 'mine', 'the first walrus')
    say(gen.store, 'mine', 'the last walrus', timestamp=2000.0)
    goes_on(gen.store, 'mine', 'mine-2')
    say(gen.store, 'mine-2', 'the last walrus', timestamp=2000.0)
    hits = found(gen)
    assert sorted((hit['session_id'], hit['chat_id'], hit['text']) for hit in hits) == [
        ('mine', 'mine-2', 'the first walrus'), ('mine-2', 'mine-2', 'the last walrus')]


def test_the_same_words_said_twice_are_two_hits_and_a_repeated_request_is_one(gen):
    from session_rules import turns
    seed_row(gen.store, 'mine', 'android', 'basic:owner')
    say(gen.store, 'mine', 'feed the walrus', timestamp=1000.0)
    say(gen.store, 'mine', 'feed the walrus', timestamp=2000.0)
    assert sorted(hit['timestamp'] for hit in found(gen)) == [1000.0, 2000.0]
    uid = gen.store.sessions._store.holder()._read_all('SELECT message_uid FROM messages ORDER BY id DESC LIMIT 1', [])[0][0]
    say(gen.store, 'mine', turns._INFLIGHT_TASK_REPLAY_HEADER + '\nfeed the walrus', timestamp=3000.0, message_uid=uid,
        display_metadata={turns.INFLIGHT_TASK_RESTATEMENT: True})
    hits = found(gen)
    assert sorted(hit['timestamp'] for hit in hits) == [1000.0, 3000.0] and {hit['text'] for hit in hits} == {'feed the walrus'}


@pytest.mark.parametrize('leading', [True, False])
def test_a_message_that_carries_hermes_summary_is_found_without_it(gen, leading):
    from types import SimpleNamespace
    from agent.context_compressor import ContextCompressor
    from persistence.sqlite.conversation._store import messages as low
    from session_rules import turns
    holder = gen.store.sessions._store.holder()
    seed_row(gen.store, 'mine', 'android', 'basic:owner')
    say(gen.store, 'mine', 'hello')
    say(gen.store, 'mine', 'feed the walrus at noon')
    row = dict(holder._read_all('SELECT timestamp,message_uid FROM messages ORDER BY id DESC LIMIT 1', [])[0])
    tail = {'role': 'user', 'content': 'feed the walrus at noon', **row}
    ContextCompressor._merge_summary_into_tail_row(SimpleNamespace(_summary_has_user_turn=True), tail, turns.SUMMARY_PREFIX + '\nabout penguins',
                                                   'user' if leading else 'assistant', leading)
    low.archive_and_compact(holder, 'mine', [tail], tail_count=1)
    hits = found(gen)
    assert [hit['text'].strip() for hit in hits] == ['feed the walrus at noon'] and '>>>walrus<<<' in hits[0]['snippet']
    assert found(gen, q='penguins') == []


def test_a_compacted_private_chat_stays_out(gen):
    seed_row(gen.store, 'secret', 'android', 'basic:owner', chat_id='secret')
    say(gen.store, 'secret', 'a secret walrus')
    private(gen, 'secret')
    goes_on(gen.store, 'secret', 'secret-2', chat_id='secret')
    say(gen.store, 'secret-2', 'another secret walrus')
    assert found(gen) == []


def test_put_away_chats_are_their_own_view(gen):
    seed_row(gen.store, 'old', 'android', 'basic:owner')
    say(gen.store, 'old', 'an old walrus of long ago, among many other words')
    gen.store.sessions.set_archived('old', True)
    for number in range(4):
        seed_row(gen.store, f'new-{number}', 'android', 'basic:owner')
        say(gen.store, f'new-{number}', 'walrus walrus')
    assert {hit['session_id'] for hit in found(gen, limit='3', archived='1')} == {'old'}
    assert 'old' not in {hit['session_id'] for hit in found(gen)}


def test_search_reply_excludes_only_a_terminal_loop_marker(gen):
    seed_row(gen.store, 'mine', 'android', 'basic:owner')
    say(gen.store, 'mine', 'A pear.\nLOOP_COMPLETE!', role='assistant')
    say(gen.store, 'mine', 'The word LOOP_COMPLETE stays.', role='assistant')
    assert all('LOOP_COMPLETE' not in hit['snippet'] for hit in found(gen, q='pear'))
    hits = found(gen, q='LOOP_COMPLETE')
    assert len(hits) == 1 and 'stays.' in hits[0]['snippet']


def test_a_group_chats_own_facts_come_with_the_hit(gen):
    seed_row(gen.store, 'group', 'telegram', '7000001', chat_id='-100', chat_type='group', session_key='agent:main:telegram:group:-100')
    say(gen.store, 'group', '[Sam] a walrus')
    say(gen.store, 'group', '[Cron delivery: morning]\nthe walrus is awake', display_kind='cron_delivery')
    hits = {hit['kind']: hit for hit in found(gen)}
    assert set(hits) == {'', 'cron_delivery'}
    assert hits['']['chat_id'] == 'group'
    assert hits['']['messenger'] == {'source': 'telegram', 'chat_id': '-100', 'chat_type': 'group', 'thread_id': None,
                                     'session_key': 'agent:main:telegram:group:-100'}


def test_arabic_chinese_and_search_signs(gen):
    seed_row(gen.store, 'mine', 'android', 'basic:owner')
    say(gen.store, 'mine', 'رأيت حيوان الفظ اليوم')
    say(gen.store, 'mine', '今天看到海象了')
    assert [hit['text'] for hit in found(gen, q='الفظ')] == ['رأيت حيوان الفظ اليوم']
    assert [hit['text'] for hit in found(gen, q='海象')] == ['今天看到海象了']
    for query in ('"', '" OR', '((', 'NOT', "a' OR 1=1 --", 'content:*'):
        assert isinstance(found(gen, q=query), list)


def test_part_of_a_word_finds_it_as_in_hermes_own_search(gen):
    seed_row(gen.store, 'mine', 'android', 'basic:owner')
    for text in ('one plan', 'more plans', 'planning ahead', 'الفظان نائمان', 'an unrelated line'): say(gen.store, 'mine', text)
    assert {hit['text'] for hit in found(gen, q='plan')} == {hit['text'] for hit in found(gen, q='pl')} == {'one plan', 'more plans', 'planning ahead'}
    assert [hit['text'] for hit in found(gen, q='الفظ')] == ['الفظان نائمان']
    assert [hit['text'] for hit in found(gen, q='plan ahe')] == ['planning ahead']
    assert [hit['text'] for hit in found(gen, q='"one plan"')] == ['one plan']
    assert found(gen, q='p') == []


def test_a_chat_full_of_the_word_leaves_room_for_the_others(gen):
    for sid in ('full', 'mine', 'terminal'): seed_row(gen.store, sid, 'android', 'basic:owner')
    for number in range(250): say(gen.store, 'full', f'walrus walrus {number}')
    for sid in ('mine', 'terminal'): say(gen.store, sid, f'a single walrus among a good many other words of {sid}')
    chats = [hit['chat_id'] for hit in found(gen)]
    assert sorted(chats) == ['full'] * 3 + ['mine', 'terminal']


def test_a_message_is_read_with_the_words_around_it(gen):
    from agent.prompt_builder import steer_user_row
    seed(gen)
    for number in range(8):
        say(gen.store, 'mine', f'question {number}')
        say(gen.store, 'mine', '', 'assistant', tool_calls=({'id': f'c{number}', 'type': 'function', 'function': {'name': 'terminal', 'arguments': '{}'}},))
        say(gen.store, 'mine', f'answer {number}', 'assistant')
    say(gen.store, 'mine', '[System: a note]')
    row = steer_user_row('one more narwhal')
    say(gen.store, 'mine', row['content'], display_kind=row['display_kind'])
    def around(q, **params):
        hit = found(gen, q=q)[0]
        return gen.client.get(f"{ROUTE}/{hit['id']}", params={'profile': 'default', **params})
    answer = around('"answer 4"')
    assert answer.status_code == 200 and answer.headers['cache-control'] == 'no-store'
    assert [m['content'] for m in answer.json()['messages']] == ['question 2', 'answer 2', 'question 3', 'answer 3', 'question 4', 'answer 4',
                                                                'question 5', 'answer 5', 'question 6', 'answer 6', 'question 7']
    assert answer.json()['chat_id'] == 'mine'
    assert [m['content'] for m in around('narwhal').json()['messages']][-2:] == ['answer 7', 'one more narwhal']


def test_a_message_of_a_compacted_chat_has_its_real_neighbours_once(gen):
    from persistence.sqlite.conversation._store import messages as low
    holder = gen.store.sessions._store.holder()
    seed_row(gen.store, 'mine', 'android', 'basic:owner')
    for number in range(9): say(gen.store, 'mine', f'walrus {number}', timestamp=1000.0 + number)
    rows = [dict(row) for row in holder._read_all('SELECT id,role,content,timestamp,message_uid FROM messages ORDER BY id', [])]
    # Hermes keeps the first three and the last two, and copies them behind the rows it archives.
    keep = [{key: row[key] for key in ('role', 'content', 'timestamp', 'message_uid')} for row in rows[:3] + rows[-2:]]
    low.archive_and_compact(holder, 'mine', keep, tail_count=2)
    def around(number):
        answer = gen.client.get(f"{ROUTE}/{rows[number]['id']}", params={'profile': 'default'}).json()['messages']
        assert rows[number]['id'] in [m['id'] for m in answer]
        return [m['content'] for m in answer]
    assert around(5) == [f'walrus {number}' for number in range(9)]
    assert around(1) == [f'walrus {number}' for number in range(7)]


def test_only_the_signed_in_owner_reads(gen):
    seed(gen)
    message = found(gen)[0]['id']
    def answers(profile='default'):
        return [gen.client.get(path, params={'profile': profile, 'q': 'walrus'}).status_code for path in (ROUTE, f'{ROUTE}/{message}')]
    assert answers() == [200, 200] and answers('someone-else') == [403, 403]
    gen.client.headers['x-fixture-owner'] = 'someone-else'
    assert answers() == [403, 403]
    del gen.client.headers['x-fixture-owner']
    assert answers() == [401, 401]


def test_a_message_of_a_private_chat_a_helper_or_hermes_is_not_read(gen):
    seed(gen)
    helper(gen.store, 'private-helper', 'hidden-private')
    helper(gen.store, 'my-helper', 'mine', source='android')
    say(gen.store, 'mine', '[System: a note]')
    def newest(session_id):
        return gen.store.sessions._store.holder()._read_all('SELECT MAX(id) FROM messages WHERE session_id=?', [session_id])[0][0]
    for session_id in ('hidden-private', 'private-helper', 'my-helper', 'mine'):
        assert gen.client.get(f'{ROUTE}/{newest(session_id)}', params={'profile': 'default'}).status_code == 404, session_id
    assert gen.client.get(f'{ROUTE}/999999', params={'profile': 'default'}).status_code == 404
    assert gen.client.get(f"{ROUTE}/{newest('messenger')}", params={'profile': 'default'}).status_code == 200


def test_one_search_runs_at_a_time(gen):
    seed(gen)
    gen.monkeypatch.setattr(gen.api, 'FEATURE_WAIT_SECONDS', 0.2)
    with gen.api._message_search:
        assert gen.client.get(ROUTE, params={'profile': 'default', 'q': 'walrus'}).status_code == 429
    gen.monkeypatch.setattr(gen.api, 'FEATURE_WAIT_SECONDS', 5)
    gen.api._message_search.acquire()
    threading.Timer(0.3, gen.api._message_search.release).start()
    began = time.monotonic()
    assert found(gen) and time.monotonic() - began >= 0.2
    assert not gen.api._message_search.locked()


def test_a_search_beaten_to_the_free_moment_waits_on_and_one_whose_phone_has_gone_stops(gen):
    seed(gen)
    search, asked = gen.api._search_once, []
    def beaten_once(*args):
        asked.append(args)
        if len(asked) == 1: raise gen.api.HTTPException(429, 'Message search busy')
        return search(*args)
    gen.monkeypatch.setattr(gen.api, '_search_once', beaten_once)
    assert found(gen) and len(asked) == 2
    async def gone(request): return True
    gen.monkeypatch.setattr(gen.api.Request, 'is_disconnected', gone)
    assert gen.client.get(ROUTE, params={'profile': 'default', 'q': 'walrus'}).status_code == 499 and len(asked) == 2


def test_a_private_chat_is_no_hit_and_does_not_eat_the_limit(gen):
    seed(gen)
    say(gen.store, 'hidden-private', 'walrus walrus walrus walrus')
    hits = found(gen, limit='1')
    assert len(hits) == 1 and hits[0]['session_id'] != 'hidden-private'


def test_refusals_leave_the_phone_its_own_search(gen):
    seed(gen)
    get = lambda headers=None, **params: gen.client.get(ROUTE, params={'profile': 'default', 'q': 'walrus', **params}, headers=headers)
    assert get({'x-fixture-owner': 'someone-else'}).status_code == 403
    assert get(profile='someone-else').status_code == 403
    assert get(q='  ').json() == {'results': []}
    gen.monkeypatch.setattr(gen.api.activity, 'private_chats', lambda *args: None)  # this Hermes cannot tell private chats apart
    assert get().status_code == 503
