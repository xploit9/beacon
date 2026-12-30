import importlib.util
import sys
import time
from pathlib import Path

import pytest
from test_mobile import harness, load_private  # noqa: F401  (fixture)
from test_native_owner_compat import bound  # noqa: F401  (fixture: a real Hermes store behind server._profile_db)


def test_reply_preview_is_the_newest_assistant_reply_as_plain_text(harness):
    api = harness[0]
    # Hermes' projection (tui_gateway _history_to_messages) carries each reply as `text`.
    messages = [{"role": "user", "text": "Plan my week"},
                {"role": "assistant", "text": "Old reply"},
                {"role": "assistant", "text": "## Plan\n**Monday:** dentist at 17:30\n```code\nx=1\n```\nThen gym."}]
    assert api.reply_preview(messages) == "Plan Monday: dentist at 17:30 Then gym."
    assert api.reply_preview([{"role": "assistant", "text": "x" * 400}], limit=20).endswith("…")
    assert api.reply_preview([{"role": "user", "text": "only me"}]) == ""
    # Only this turn: an earlier reply never stands in for one that has no text yet.
    assert api.reply_preview([{"role": "assistant", "text": "Yesterday's answer"}, {"role": "user", "text": "And today?"}]) == ""
    tool_only = [{"role": "user", "text": "Clean the folder"}, {"role": "assistant", "text": "Let me check that."},
                 {"role": "tool", "name": "terminal"}, {"role": "assistant", "text": ""}]
    assert api.reply_preview(tool_only) == ""
    # A failed-turn notice is not a reply, and Hermes' cleaned copy wins over the raw text.
    assert api.reply_preview([{"role": "user", "text": "Hi"}, {"role": "assistant", "display_kind": "failed_turn", "text": "Your request was not processed."}]) == ""
    assert api.reply_preview([{"role": "assistant", "text": "token sk-raw", "display_content": "token [redacted]"}]) == "token [redacted]"


@pytest.mark.parametrize(('saved', 'shown'), [
    ('All done.\n loop_complete ! \n', 'All done.'),
    ('LOOP_COMPLETE', ''),
    ('The word LOOP_COMPLETE stays.', 'The word LOOP_COMPLETE stays.'),
    ('LOOP_COMPLETE\nMore words.', 'LOOP_COMPLETE More words.'),
])
def test_reply_preview_omits_only_a_final_standalone_loop_marker(harness, saved, shown):
    row = {'role': 'assistant', 'text': saved}
    assert harness[0].reply_preview([row]) == shown
    assert row['text'] == saved


def test_the_hermes_under_test_projects_replies_as_the_preview_reads_them():
    # Pins the two Hermes facts 1.1.16 rests on, against the installed or upstream source this run tests with.
    import os
    root = os.environ.get("HERMES_AGENT_SOURCE", "")
    source = Path(root) / "tui_gateway" / "session_history.py"
    if not root or not source.is_file():
        pytest.skip("no Hermes source on this run")
    text = source.read_text(encoding="utf-8")
    assert "def _history_to_messages(" in text
    assert '"text": content_text' in text, "assistant rows no longer carry the reply as text"
    native = (Path(__file__).parents[1] / "native.py").read_text(encoding="utf-8")
    if "bind_module(globals(), server" in text:
        assert "getattr(server, '_history_to_messages'" in native, "the module copy cannot run outside server's binding"


def test_completion_notice_detail_carries_the_reply(harness, monkeypatch):
    api, client, _, _, _ = harness
    monkeypatch.setattr(api.native, "conversation_snapshot",
                        lambda *args: {"title": "Weekend in Lisbon", "messages": [{"role": "assistant", "text": "Here is a two-day plan."}]})
    import time
    event = "c" * 32
    with api.mobile.connect() as conn:
        conn.execute("INSERT INTO notices(id,owner,profile,kind,conversation,created,expires) VALUES(?,?,?,?,?,?,?)",
                     (event, "owner", "default", "completion", "native-stored", time.time(), time.time() + 300))
    detail = client.get(f"/api/plugins/beacon/mobile/notifications/events/{event}").json()
    assert detail["preview"] == {"title": "Weekend in Lisbon", "body": "Here is a two-day plan."}


@pytest.mark.parametrize("kind", ["approval", "clarify"])
def test_poll_detail_and_firebase_share_the_prompt_reference(harness, bound, monkeypatch, kind):
    import asyncio
    from test_push_payload import push, register

    api, client = register(harness)
    monkeypatch.setattr(api, "activate", lambda *args: None)
    bound.db.create_session("saved-chat", "local", user_id="basic:owner")
    bound.db.end_session("saved-chat", "compression")
    bound.db.create_session("continued-chat", "local", user_id="basic:owner", parent_session_id="saved-chat")
    original_settings = api.mobile.settings
    monkeypatch.setattr(api.mobile, "settings", lambda profile=None: {**original_settings(profile), "scheduled_callback_conversation_id": "saved-chat"})
    event = "e" * 32
    with api.mobile.connect() as conn:
        conn.execute("INSERT INTO notices(id,owner,profile,kind,conversation,created,expires) VALUES(?,?,?,?,?,?,?)",
                     (event, "owner", "default", kind, "continued-chat", time.time(), time.time() + 300))
        row = dict(conn.execute("SELECT * FROM notices WHERE id=?", (event,)).fetchone())
    polled, = asyncio.run(api.poll_events([row], "owner", "fixture"))
    detail = client.get(f"/api/plugins/beacon/mobile/notifications/events/{event}").json()
    sent = []
    push(api, monkeypatch, sent)
    message, = sent
    assert message["data"]["event_id"] == event
    assert polled["session_id"] == detail["session_id"] == "saved-chat"
    assert polled["conversation_ref"] == detail["conversation_ref"] == message["data"]["conversation_ref"]
    assert polled["conversation_ref"] == api.mobile.refs("owner", "default", api.mobile.notice_ref(row))["conversation_ref"]


def test_completion_preview_reads_newest_page(harness, monkeypatch):
    """183: filling one alert line read the whole conversation, with its ancestors, while the phone's radio waited."""
    import contextlib
    import time
    from types import SimpleNamespace
    api, client, _, _, _ = harness
    row = {'id': 'native-stored', 'user_id': 'basic:owner', 'title': 'Weekend in Lisbon', 'model': 'model', 'cwd': '/workspace'}
    touched = []
    def newest_page(session_id, **kwargs):
        touched.append(('page', session_id, kwargs))
        return [{'role': 'assistant', 'content': 'Here is a two-day plan.'}]
    def whole_chat(*args, **kwargs):
        touched.append(('whole', args, kwargs))
        return [{'role': 'assistant', 'content': 'Here is a two-day plan.'}]
    db = SimpleNamespace(get_session=lambda session_id: row, get_messages=newest_page, get_messages_as_conversation=whole_chat)
    server = sys.modules['tui_gateway'].server
    monkeypatch.setattr(server, '_profile_db', lambda *a, **k: contextlib.nullcontext(db), raising=False)
    # Hermes projects each stored row to the display row the preview reads (tui_gateway/session_history.py _history_to_messages).
    monkeypatch.setattr(server, '_history_to_messages',
                        lambda history, **kwargs: [{'role': m['role'], 'text': m.get('content')} for m in history], raising=False)
    event = 'f' * 32
    with api.mobile.connect() as conn:
        conn.execute("INSERT INTO notices(id,owner,profile,kind,conversation,created,expires) VALUES(?,?,?,?,?,?,?)",
                     (event, "owner", "default", "completion", "native-stored", time.time(), time.time() + 300))

    detail = client.get(f"/api/plugins/beacon/mobile/notifications/events/{event}").json()

    assert detail["preview"] == {"title": "Weekend in Lisbon", "body": "Here is a two-day plan."}
    assert touched == [('page', 'native-stored', {'limit': api.native.REPLY_PREVIEW_ROWS, 'latest': True, 'include_compacted': True})], touched


def _stored_turn(db, session_id):
    """One turn as Hermes writes it, on either store generation: the ask, the tool calls, their results, then the reply."""
    from persistence.conversation.messages import NewMessage
    rows = ({'role': 'user', 'content': 'Plan my weekend'},
            {'role': 'assistant', 'content': 'Let me check the forecast.',
             'tool_calls': [{'id': 'call-1', 'type': 'function',
                             'function': {'name': 'terminal', 'arguments': '{"command": "date"}'}}]},
            {'role': 'tool', 'content': 'Sat 14', 'tool_name': 'terminal', 'tool_call_id': 'call-1'},
            {'role': 'assistant', 'content': 'Here is a two-day plan.'})
    for row in rows:
        if hasattr(db, 'raw'):
            db.raw.messages.append(session_id, NewMessage(**row))
        else:
            db.append_message(session_id, **row)


def test_completion_preview_reads_the_reply_after_tool_rows_from_a_real_store(bound):
    """183: Hermes' own store and its own projection, not a fake: the reply after a turn's tool rows is what the alert shows."""
    from importlib import import_module
    b = bound
    # Hermes' own bound projection, as server.py makes it at import (session_history.py:552 register -> method_ctx.bind_module):
    # it reads server's names, so the module's bare copy raises NameError and a reply alert fell back to its generic text.
    b.server._history_to_messages = import_module('tui_gateway.server')._history_to_messages
    b.db.create_session('reply-chat', 'telegram', user_id='basic:owner')
    b.db.set_session_title('reply-chat', 'Weekend in Lisbon')
    _stored_turn(b.db, 'reply-chat')

    snapshot = b.native.conversation_snapshot('owner', 'basic', 'default', 'reply-chat', None, True)

    assert snapshot['title'] == 'Weekend in Lisbon'
    # The store's newest page reaches the preview through _history_to_messages: the tool row keeps its own projection.
    assert [message['role'] for message in snapshot['messages']].count('tool') == 1
    assert snapshot['messages'][-1]['role'] == 'assistant'
    assert b.api.reply_preview(snapshot['messages']) == 'Here is a two-day plan.'


def _phone_chat(b, request):
    """A chat the phone created on ``request``, with Hermes' own stamp and the plugin's claim, and that went on under a second id."""
    import json
    from store_fixtures import POLICY_PREFIX, local_receipt
    from test_native_owner_compat import native_creation
    _, _, pending, response = native_creation(b)
    sid = response['session_id']
    assert b.native.confirm_created(b.api.mobile, pending, response)
    b.db.create_session('continued', 'desktop', chat_id=sid, parent_session_id=sid)
    receipt = local_receipt(b.db, sid)
    receipt['policy']['request_json'] = json.dumps(request)
    receipt['lineage'] = [sid, 'continued']
    b.db._execute_write(lambda conn: conn.execute('UPDATE state_meta SET value=? WHERE key=?', (json.dumps(receipt), POLICY_PREFIX + sid)))
    return sid


@pytest.mark.parametrize('request_json, private', [
    ({'client': {'name': 'beacon'}, 'ignore_rules': True}, True), ({'client': {'name': 'beacon'}}, False),
    ({'client': {'name': 'cli'}, 'ignore_rules': True}, False)])
def test_the_lists_say_which_chats_are_private(bound, monkeypatch, request_json, private):
    """The phone keeps no copy of a private chat, also of one another phone made: the lists it reads name them, by both ids."""
    b = bound
    sid = _phone_chat(b, request_json)
    monkeypatch.setattr(b.api, 'voice_principal', lambda *args: b.login)
    monkeypatch.setattr(b.native, 'conversation_list', lambda *args: {'sessions': [{'id': name} for name in (sid, 'continued', 'other')]})
    def told(*ids): return b.client.get('/api/plugins/beacon/mobile/threads', params={'ids': ','.join(ids)}).json()

    history = b.client.get('/api/plugins/beacon/mobile/history').json()['profiles']['default']['sessions']

    for asked in ([sid, 'other'], ['continued']):  # either id is enough
        assert told(*asked)['private'] == (sorted([sid, 'continued']) if private else [])
    assert told('other')['private'] == [] and 'private' not in told()
    assert [row['id'] for row in history if row.get('ignore_rules')] == ([sid, 'continued'] if private else [])
    b.db._execute_write(lambda conn: conn.execute('UPDATE sessions SET user_id=? WHERE id=?', ('basic:other', sid)))
    assert told(sid)['private'] == []  # whose it is stays theirs
    monkeypatch.setattr(b.native, '_store_sql', lambda *args: None)
    assert told(sid)['private'] is None  # a store that cannot tell does not say "none"


@pytest.mark.parametrize('private', [True, False])
def test_a_private_chats_phone_request_says_so(bound, monkeypatch, private):
    """The phone's activity list then keeps the tool and the answer, not the words. The chat's id stays on the server."""
    from test_mobile import phone
    from test_phone_requests import open_requests, turn_on
    b = bound
    sid = _phone_chat(b, {'client': {'name': 'beacon'}, **({'ignore_rules': True} if private else {})})
    headers = phone(b.client)
    turn_on(b.client, headers)
    for chat in (sid, 'continued', 'other'):
        b.api.mobile.phone_request_create('owner', 'default', chat, 'phone_contacts_search', {'query': 'Synthetic name'})
    listed = open_requests(b.client, headers)
    assert [row.get('private') for row in listed] == ([True, True, None] if private else [None] * 3)
    assert not any('session' in row for row in listed)
    monkeypatch.setattr(b.native, '_store_sql', lambda *args: None)
    assert [row.get('private') for row in open_requests(b.client, headers)] == [True] * 3  # the store cannot tell


@pytest.mark.parametrize('private', [True, False])
def test_no_notice_carries_a_private_chats_title_or_words(bound, monkeypatch, private):
    """A phone's private chat is the one it created with ignore_rules. Its alerts stay the plain line on every linked phone, also
    under the id Hermes continued the chat with. Any other chat's keep their words."""
    import json
    b = bound
    sid = _phone_chat(b, {'client': {'name': 'beacon'}, **({'ignore_rules': True} if private else {})})
    monkeypatch.setattr(b.api.activity, 'private_chat', b.api._beacon_original_private_chat)
    monkeypatch.setattr(b.api, 'verify_voice_stored', lambda *args: None)  # whose chat it is has tests of its own
    monkeypatch.setattr(b.native, 'conversation_snapshot',
                        lambda *args: {'title': 'Synthetic title', 'messages': [{'role': 'assistant', 'text': 'Synthetic reply'}]})
    monkeypatch.setattr(b.api.activity, 'pending', lambda *args: {'id': 'ask', 'method': 'clarify',
                        'params': {'question': 'Synthetic question', 'choices': ['Synthetic choice']}})
    for number, (kind, conversation, key) in enumerate([('completion', sid, None), ('completion', 'continued', None),
                                                        ('activity_end', sid, 'bg-job'), ('clarify', sid, 'ask')]):
        event = str(number) * 32
        with b.api.mobile.connect() as conn:
            conn.execute("INSERT INTO notices(id,owner,profile,kind,conversation,created,expires,activity_key,request_id) VALUES(?,?,?,?,?,?,?,?,?)",
                         (event, 'owner', 'default', kind, conversation, time.time(), time.time() + 300, key, 'ask' if kind == 'clarify' else None))
        detail = b.client.get(f'{EVENTS}/{event}').json()
        assert ('Synthetic' in json.dumps(detail)) is not private, (kind, conversation, detail)
        assert detail['private'] is private  # the phone then knows the chat, also one of the other phone, and asks nothing more
    polled = {row['event_id']: row for row in b.client.get(EVENTS).json()['events']}
    assert [('preview' in polled[str(number) * 32]) for number in (0, 1)] == [not private] * 2
    monkeypatch.setattr(b.native, '_store_sql', lambda *args: None)
    assert b.client.get(f"{EVENTS}/{'0' * 32}").json()['private'] is None  # the store cannot tell: the phone names nothing


def test_a_reply_in_the_beacon_chat_says_so_so_the_phone_titles_it_with_the_assistants_name(harness, monkeypatch):
    # Owner, 4 Nov: a reply notice from the Beacon chat showed the chat's auto title ("hi"); the phone names it after the assistant.
    api, client, cfg, _, _ = harness
    monkeypatch.setattr(api.native, "conversation_snapshot", lambda *args: {"title": "hi", "messages": [{"role": "assistant", "text": "Alarm set."}]})
    import time
    for event, conversation in (("a" * 32, cfg["scheduled_callback_conversation_id"]), ("b" * 32, "native-stored")):
        with api.mobile.connect() as conn:
            conn.execute("INSERT INTO notices(id,owner,profile,kind,conversation,created,expires) VALUES(?,?,?,?,?,?,?)",
                         (event, "owner", "default", "completion", conversation, time.time(), time.time() + 300))
    assert client.get(f"/api/plugins/beacon/mobile/notifications/events/{'a' * 32}").json()["assistant_chat"] is True
    assert client.get(f"/api/plugins/beacon/mobile/notifications/events/{'b' * 32}").json()["assistant_chat"] is False


def test_legacy_alert_notice_detail_uses_generic_title_and_keeps_feedback_marker(harness):
    import time
    api, client, _, _, _ = harness
    event = "e" * 32
    with api.mobile.connect() as conn:
        conn.execute("INSERT INTO notices(id,owner,profile,kind,conversation,created,expires,reason) VALUES(?,?,?,?,?,?,?,?)",
                     (event, "owner", "default", "task_result", "native-stored", time.time(), time.time() + 300,
                      "Daniel moved the client review to 09:00 tomorrow"))
        conn.execute("INSERT INTO meta(key,value) VALUES(?,?)", ("proactive-email-notice:" + event, b"1"))
    detail = client.get(f"/api/plugins/beacon/mobile/notifications/events/{event}").json()
    assert detail["email_alert"] is True
    assert detail["preview"] == {"title": "Important update", "body": "Daniel moved the client review to 09:00 tomorrow"}


@pytest.mark.asyncio
async def test_phone_delivery_keeps_cron_title_and_rejects_unwrapped_standalone(harness,monkeypatch):
    api,client,cfg,_,_=harness
    cfg['scheduled_callback_conversation_id']='assistant-chat'
    phone=load_private('phone_delivery')
    from types import SimpleNamespace
    from gateway import platform_registry as registry_module
    registry = registry_module.PlatformRegistry()
    monkeypatch.setattr(registry_module, 'platform_registry', registry)
    monkeypatch.delenv('PHONE_HOME_CHANNEL', raising=False)
    phone.register(SimpleNamespace(register_platform=lambda **values: registry.register(registry_module.PlatformEntry(**values))))
    monkeypatch.setattr(phone,'_modules',lambda:(api.mobile,api.native,api.proactive))
    monkeypatch.setattr(phone,'_profile_state',lambda:(api.mobile,cfg,'default'))
    monkeypatch.setattr(api.native,'verify',lambda *args:{'messages':[]})
    monkeypatch.setattr(api.native,'post',lambda *args:1)

    envelope='Cronjob Response: Daily brief\n(job_id: daily-brief)\n---\nYour task result.'
    cron=await phone.BeaconPhoneAdapter({}).send('phone',envelope)
    retry=await phone.standalone_send({},'phone',envelope)
    standalone=await phone.standalone_send({},'phone','Hermes is shutting down.')

    assert cron.success and retry['success'] and retry['message_id']==cron.message_id
    assert standalone.get('error') and not standalone.get('success')
    with api.mobile.connect() as conn:
        cron_job=conn.execute('SELECT job_id FROM notices WHERE id=?',(cron.message_id,)).fetchone()['job_id']
        assert conn.execute('SELECT COUNT(*) FROM notices').fetchone()[0]==1
    assert cron_job.startswith('phone-cron-')
    cron_detail=client.get(f"/api/plugins/beacon/mobile/notifications/events/{cron.message_id}").json()
    assert cron_detail['preview']['title']=='Task finished'



def _chat_store(monkeypatch, chains):
    """The saved chats of a fake Hermes store: `chains` maps a chat's first id to the ids Hermes continued it under (compression)."""
    import contextlib
    from types import SimpleNamespace
    db = SimpleNamespace(get_compression_chain=lambda sid: [sid, *chains.get(sid, [])])
    server = sys.modules["tui_gateway"].server
    monkeypatch.setattr(server, "_profile_db", lambda *a, **k: contextlib.nullcontext(db), raising=False)


def _notice(api, event, conversation, kind="completion"):
    import time
    with api.mobile.connect() as conn:
        conn.execute("INSERT INTO notices(id,owner,profile,kind,conversation,created,expires) VALUES(?,?,?,?,?,?,?)",
                     (event, "owner", "default", kind, conversation, time.time(), time.time() + 300))
    return f"/api/plugins/beacon/mobile/notifications/events/{event}"


def test_a_reply_after_hermes_moved_the_beacon_chat_to_a_new_session_still_says_so(harness, monkeypatch):
    # Hermes ends a chat's session and continues it under a new id when it compresses the history; the turn then finishes under the new id
    # (agent/turn_finalizer.py on_session_end session_id=agent.session_id), the chat's saved id stays the first one.
    api, client, cfg, _, _ = harness
    monkeypatch.setattr(api.native, "conversation_snapshot", lambda *args: {"title": "hi", "messages": [{"role": "assistant", "text": "Alarm set."}]})
    stored = cfg["scheduled_callback_conversation_id"]
    _chat_store(monkeypatch, {stored: ["assistant-chat-2", "assistant-chat-3"], "other-chat": ["other-chat-2"]})
    for event, conversation, expected in (("1" * 32, "assistant-chat-2", True), ("2" * 32, "assistant-chat-3", True), ("3" * 32, stored, True),
                                          ("4" * 32, "other-chat-2", False), ("5" * 32, "native-stored", False)):
        detail = client.get(_notice(api, event, conversation)).json()
        assert detail["assistant_chat"] is expected, conversation
        # The phone opens and answers the chat by the id it saved it under, not by the one the turn happened to finish under.
        assert detail["session_id"] == (stored if expected else conversation), conversation
        assert detail["conversation_id"] == detail["session_id"]


def test_a_notice_of_the_beacon_chat_stays_named_when_hermes_cannot_read_the_chat_lineage(harness, monkeypatch):
    api, client, cfg, _, _ = harness
    monkeypatch.setattr(api.native, "conversation_snapshot", lambda *args: {"title": "hi", "messages": [{"role": "assistant", "text": "Done."}]})
    monkeypatch.setattr(sys.modules["tui_gateway"].server, "_profile_db", lambda *a, **k: (_ for _ in ()).throw(RuntimeError("store busy")), raising=False)
    stored = cfg["scheduled_callback_conversation_id"]
    assert client.get(_notice(api, "6" * 32, stored)).json()["assistant_chat"] is True
    assert client.get(_notice(api, "7" * 32, "assistant-chat-2")).json()["assistant_chat"] is False  # unknown stays unnamed, never an error


EVENTS = "/api/plugins/beacon/mobile/notifications/events"


def _completion_notice(api, event, conversation="native-stored", kind="completion"):
    import time
    with api.mobile.connect() as conn:
        conn.execute("INSERT INTO notices(id,owner,profile,kind,conversation,created,expires) VALUES(?,?,?,?,?,?,?)",
                     (event, "owner", "default", kind, conversation, time.time(), time.time() + 300))


def test_the_poll_answer_carries_the_reply_so_the_alert_needs_no_read(harness, monkeypatch):
    """182: the phone posted a placeholder and then made a second round trip for the reply. The hold's answer carries it."""
    api, client, _, _, _ = harness
    monkeypatch.setattr(api.native, "conversation_snapshot",
                        lambda *args: {"title": "Weekend in Lisbon", "messages": [{"role": "assistant", "text": "Here is a two-day plan."}]})
    event = "a" * 32
    _completion_notice(api, event)

    answer = client.get(EVENTS).json()
    row = next(r for r in answer["events"] if r["event_id"] == event)
    assert row["preview"] == {"title": "Weekend in Lisbon", "body": "Here is a two-day plan."}
    # The generic line is still there for a client that reads no preview.
    assert row["title"] == "Reply ready"

    # The stored row carries no reply text: the words are computed when the poll answers, never kept.
    with api.mobile.connect() as conn:
        stored = dict(conn.execute("SELECT * FROM notices WHERE id=?", (event,)).fetchone())
    assert "Here is a two-day plan." not in str(stored)


def test_the_polls_preview_is_three_hundred_characters_or_fewer(harness, monkeypatch):
    api, client, _, _, _ = harness
    monkeypatch.setattr(api.native, "conversation_snapshot",
                        lambda *args: {"title": "Long one", "messages": [{"role": "assistant", "text": "x" * 900}]})
    event = "b" * 32
    _completion_notice(api, event)

    row = next(r for r in client.get(EVENTS).json()["events"] if r["event_id"] == event)
    assert len(row["preview"]["body"]) == 300 and row["preview"]["body"].endswith("…")


def test_the_polls_preview_keeps_the_generic_line_when_there_is_no_reply(harness, monkeypatch):
    # A turn with no reply text yet (the owner spoke last) or a read that failed keeps the top-level generic line
    # and carries no preview. The old wire repeated the generic pair under preview, making the phone mistake it for words.
    api, client, _, _, _ = harness
    monkeypatch.setattr(api.native, "conversation_snapshot",
                        lambda *args: {"title": "Weekend", "messages": [{"role": "user", "text": "and then?"}]})
    event = "c" * 32
    _completion_notice(api, event)
    row = next(r for r in client.get(EVENTS).json()["events"] if r["event_id"] == event)
    assert row["title"] == "Reply ready" and row["body"] == "A reply is ready."
    assert "preview" not in row

    def unavailable(*args):
        raise RuntimeError("store busy")
    monkeypatch.setattr(api.native, "conversation_snapshot", unavailable)
    other = "d" * 32
    _completion_notice(api, other)
    row = next(r for r in client.get(EVENTS).json()["events"] if r["event_id"] == other)
    assert row["title"] == "Reply ready" and row["body"] == "A reply is ready."
    assert "preview" not in row

def _slow_snapshot(seconds, label='reply'):
    def read(*args):
        time.sleep(seconds)
        return {'title': label, 'messages': [{'role': 'assistant', 'text': label}]}
    return read


def test_the_alerting_completions_are_read_at_once_inside_one_budget(harness, monkeypatch):
    """182: five completions were read one chat after another with a six-second timeout each, so every alert in the answer waited."""
    api, client, _, _, _ = harness
    monkeypatch.setattr(api.native, 'conversation_snapshot', _slow_snapshot(0.4))
    events = ['%02x' % number * 16 for number in range(5)]
    for event in events:
        _completion_notice(api, event)

    started = time.monotonic()
    rows = client.get(EVENTS).json()['events']
    elapsed = time.monotonic() - started

    mine = [row for row in rows if row['event_id'] in events]
    assert len(mine) == 5 and all(row['preview']['body'] == 'reply' for row in mine)
    # Five reads of 0.4 s: one after another is 2 s; at once they cost about 0.8 s, four lookups sharing the pool's places.
    assert elapsed < 1.4, 'the five reads share one budget instead of one following the last'


def test_a_preview_that_misses_the_budget_goes_out_without_one(harness, monkeypatch):
    """182: a row whose read misses the answer's budget leaves the generic line, and the phone reads the detail route as before."""
    api, client, _, _, _ = harness
    monkeypatch.setattr(api.native, 'conversation_snapshot', _slow_snapshot(0.6, 'too late'))
    monkeypatch.setattr(api, 'PREVIEW_BUDGET_SECONDS', 0.25)
    event = 'ab' * 16
    _completion_notice(api, event)

    started = time.monotonic()
    row = next(r for r in client.get(EVENTS).json()['events'] if r['event_id'] == event)
    assert time.monotonic() - started < 0.9
    assert row['title'] == 'Reply ready' and row['body'] == 'A reply is ready.'
    assert 'preview' not in row


def test_only_a_completion_that_alerts_is_read(harness, monkeypatch):
    """182: a row that posts nothing is not worth a read of its chat."""
    api, client, _, _, _ = harness
    reads = []
    monkeypatch.setattr(api.native, 'conversation_snapshot',
                        lambda *args: reads.append(args) or {'messages': [{'role': 'assistant', 'text': 'hi'}]})
    _completion_notice(api, 'cd' * 16, kind='failure')
    _completion_notice(api, 'ef' * 16)

    rows = {row['event_id']: row for row in client.get(EVENTS).json()['events']}

    assert len(reads) == 1
    assert 'preview' not in rows['cd' * 16]
    assert rows['ef' * 16]['preview']['body'] == 'hi'
