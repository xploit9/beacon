"""The assistant's chat is called "Beacon chat", not by the first words the person sent (owner, 25 Dec).

Hermes titles a chat from its first message (`derived`) and upgrades it once (`llm`); only a name a person typed (`user`) is never
replaced. A registered assistant chat is the owner's own chat, so the registration gives it the name with Hermes' own rename: the
first message's title stops standing in History, search and the quick switcher, and a name the person typed stays for good.

The store cases run on the real store of both Hermes generations (`store_fixtures`) and call the plugin's own `name_assistant_chat`
directly: the name, its provenance, the uniqueness rule Hermes enforces and the row a compacted chat lists under are all the
store's own. The registration case checks the endpoint names the chat its answer names — not the one the phone opened and dropped.
"""
from contextlib import nullcontext

from store_fixtures import RepositoryDB, native_handle, open_db
from test_mobile import harness, load_private  # noqa: F401  (fixture)
from test_registration_login import LOGIN, PATH, _only_login_proves, _owner_request

TITLE = 'Beacon chat'


def _store(monkeypatch, tmp_path):
    """Hermes' real store for the profile, as the plugin's own ``profile_db`` opens it."""
    from tui_gateway import server
    db = open_db(tmp_path / 'state.db')
    monkeypatch.setattr(server, '_profile_home', lambda profile: tmp_path)
    monkeypatch.setattr(server, '_profile_db', lambda params, **kwargs: nullcontext(native_handle(db)))
    return db


def _held(db):
    """The store handle itself, on either generation: both wrap the secure persistence handle."""
    return db.raw if isinstance(db, RepositoryDB) else db._store


def _title_source(name):
    """Hermes' own title provenance, which its repository takes as the enum rather than the stored word."""
    from persistence.conversation.sessions import TitleSource
    return TitleSource(name)


def _titled_by_first_message(db, session_id, words):
    """The title Hermes' own titler gives a chat after its first turn (``derived``, then ``llm``)."""
    _held(db).sessions.set_auto_title(session_id, words, source=_title_source('derived'))


def _compact(db, parent, child):
    """Hermes' own compression publish: the chat goes on under ``child``, and its lists and search show that row."""
    from persistence.conversation.lineage import CompressionChild
    from persistence.conversation.messages import NewMessage
    held = _held(db)
    assert held.coordination.try_acquire_compression_lock(session_id=parent, holder='case')
    held.lineage.publish_compression_child(parent, CompressionChild(session_id=child, source='local'),
                                           [NewMessage(role='user', content='Synthetic summary')], compression_lock_holder='case')
    held.coordination.release_compression_lock(session_id=parent, holder='case')


def _carried_to_the_tip(db, parent, child):
    """Hermes' own carry across a compaction: the child gets the parent's title and the parent's provenance back, and the
    uniqueness transfer frees the parent's row (agent/conversation_compression.py `_carry_session_state_to_child`)."""
    from types import SimpleNamespace
    from agent.conversation_compression import _carry_session_state_to_child
    agent = SimpleNamespace(session_id=child, persistence=_held(db), _session_db=object(), context_compressor=None)
    _carry_session_state_to_child(agent, parent, db.get_session(parent)['title'])


def test_the_registered_chat_is_named_beacon_chat(monkeypatch, tmp_path):
    """The chat a start registers is named here, whatever title its first message earned, and a second start leaves it be."""
    native = load_private('native')
    db = _store(monkeypatch, tmp_path)
    db.create_session('beacon-chat', 'local', user_id=LOGIN)
    _titled_by_first_message(db, 'beacon-chat', 'Hi')

    native.name_assistant_chat('default', 'beacon-chat')
    native.name_assistant_chat('default', 'beacon-chat')

    row = db.get_session('beacon-chat')
    assert (row['title'], row['title_source']) == (TITLE, 'user')


def test_a_name_the_person_typed_stays(monkeypatch, tmp_path):
    """A chat the person named themselves is theirs: a registration never takes the name away."""
    native = load_private('native')
    db = _store(monkeypatch, tmp_path)
    db.create_session('beacon-chat', 'local', user_id=LOGIN)
    db.set_session_title('beacon-chat', 'Flights to Oslo')

    native.name_assistant_chat('default', 'beacon-chat')

    assert db.get_session('beacon-chat')['title'] == 'Flights to Oslo'


def test_a_chat_hermes_has_not_saved_yet_is_named_at_its_next_registration(monkeypatch, tmp_path):
    """The app registers a chat before its first message exists; the next registration names the row Hermes saved by then."""
    native = load_private('native')
    db = _store(monkeypatch, tmp_path)

    native.name_assistant_chat('default', 'beacon-chat')
    assert db.get_session('beacon-chat') is None  # the naming writes no row of its own

    db.create_session('beacon-chat', 'local', user_id=LOGIN)
    _titled_by_first_message(db, 'beacon-chat', 'Hi')

    native.name_assistant_chat('default', 'beacon-chat')

    assert db.get_session('beacon-chat')['title'] == TITLE


def test_hermes_own_titler_never_replaces_the_name(monkeypatch, tmp_path):
    """The titler runs on the first turn, before and after the registration: its derived/llm write loses to the name."""
    native = load_private('native')
    db = _store(monkeypatch, tmp_path)
    db.create_session('beacon-chat', 'local', user_id=LOGIN)
    native.name_assistant_chat('default', 'beacon-chat')

    _titled_by_first_message(db, 'beacon-chat', 'Hi')
    _held(db).sessions.set_auto_title('beacon-chat', 'Oslo flights', source=_title_source('llm'))

    assert db.get_session('beacon-chat')['title'] == TITLE


def test_a_former_assistant_chat_keeps_its_name_and_the_next_one_is_numbered(monkeypatch, tmp_path):
    """Hermes keeps titles unique: a chat that still holds "Beacon chat" keeps it, and Hermes' own numbering names the next one."""
    native = load_private('native')
    db = _store(monkeypatch, tmp_path)
    db.create_session('last-runs-chat', 'local', user_id=LOGIN)
    db.set_session_title('last-runs-chat', TITLE)
    db.create_session('beacon-chat', 'local', user_id=LOGIN)
    _titled_by_first_message(db, 'beacon-chat', 'Hi')

    native.name_assistant_chat('default', 'beacon-chat')

    assert db.get_session('last-runs-chat')['title'] == TITLE
    assert db.get_session('beacon-chat')['title'] == f'{TITLE} #2'


def test_a_numbered_name_does_not_climb_at_every_start(monkeypatch, tmp_path):
    """The app registers its chat at every start: with the name held by an older chat, the number is taken once and then kept."""
    native = load_private('native')
    db = _store(monkeypatch, tmp_path)
    db.create_session('last-runs-chat', 'local', user_id=LOGIN)
    db.set_session_title('last-runs-chat', TITLE)
    db.create_session('beacon-chat', 'local', user_id=LOGIN)
    _titled_by_first_message(db, 'beacon-chat', 'Hi')

    starts = []
    for _ in range(4):
        native.name_assistant_chat('default', 'beacon-chat')
        starts.append(db.get_session('beacon-chat')['title'])

    assert starts == [f'{TITLE} #2'] * 4


def test_a_numbered_name_goes_back_to_the_plain_one_when_it_is_free(monkeypatch, tmp_path):
    """The older chat that held the name gave it up: the next start claims the plain name again, never a higher number."""
    native = load_private('native')
    db = _store(monkeypatch, tmp_path)
    db.create_session('last-runs-chat', 'local', user_id=LOGIN)
    db.set_session_title('last-runs-chat', TITLE)
    db.create_session('beacon-chat', 'local', user_id=LOGIN)
    _titled_by_first_message(db, 'beacon-chat', 'Hi')
    native.name_assistant_chat('default', 'beacon-chat')
    assert db.get_session('beacon-chat')['title'] == f'{TITLE} #2'

    db.set_session_title('last-runs-chat', 'Runs of 25 Dec')
    native.name_assistant_chat('default', 'beacon-chat')

    row = db.get_session('beacon-chat')
    assert (row['title'], row['title_source']) == (TITLE, 'user')


def test_a_chat_compacted_after_it_was_named_keeps_the_name_on_its_tip(monkeypatch, tmp_path):
    """Hermes carries the name to the row the chat goes on under; the next start finds it there and never numbers it out of the
    older row that held it."""
    native = load_private('native')
    db = _store(monkeypatch, tmp_path)
    db.create_session('beacon-chat', 'local', user_id=LOGIN)
    native.name_assistant_chat('default', 'beacon-chat')
    _compact(db, 'beacon-chat', 'beacon-chat-tip')
    _carried_to_the_tip(db, 'beacon-chat', 'beacon-chat-tip')

    tip = db.get_session('beacon-chat-tip')
    assert (tip['title'], tip['title_source']) == (TITLE, 'user')
    assert db.get_session('beacon-chat')['title'] is None  # the transfer freed the older row

    native.name_assistant_chat('default', 'beacon-chat')

    assert db.get_session('beacon-chat-tip')['title'] == TITLE


def test_the_name_stands_on_the_compacted_chats_tip(monkeypatch, tmp_path):
    """A compacted chat goes on under a newer id, and that row is the one the phone lists and opens: the name belongs there."""
    native = load_private('native')
    db = _store(monkeypatch, tmp_path)
    db.create_session('beacon-chat', 'local', user_id=LOGIN)
    _titled_by_first_message(db, 'beacon-chat', 'Hi')
    _compact(db, 'beacon-chat', 'beacon-chat-tip')

    native.name_assistant_chat('default', 'beacon-chat')

    tip = native.session_store().session_db(_held(db)).resolve_resume_session_id('beacon-chat')
    assert tip == 'beacon-chat-tip'
    assert db.get_session(tip)['title'] == TITLE


def test_a_compacted_chat_the_person_named_keeps_their_name(monkeypatch, tmp_path):
    """A name typed before the compaction belongs to the whole chat, and its newer rows carry it: a registration leaves it be."""
    native = load_private('native')
    db = _store(monkeypatch, tmp_path)
    db.create_session('beacon-chat', 'local', user_id=LOGIN)
    db.set_session_title('beacon-chat', 'Flights to Oslo')
    _compact(db, 'beacon-chat', 'beacon-chat-tip')

    native.name_assistant_chat('default', 'beacon-chat')

    assert db.get_session('beacon-chat')['title'] == 'Flights to Oslo'
    assert db.get_session('beacon-chat-tip')['title'] in (None, 'Flights to Oslo')


def test_a_hidden_bot_chat_keeps_its_name(monkeypatch, tmp_path):
    """The canonical Bot Chat's name is its identity: Hermes refuses the rename, and a refused rename is no error here."""
    native = load_private('native')
    db = _store(monkeypatch, tmp_path)
    db.create_session('bot-chat', 'local', user_id=LOGIN)
    db.set_session_title('bot-chat', 'Bot Chat')
    _held(db).sessions.set_hidden('bot-chat', True)

    native.name_assistant_chat('default', 'bot-chat')

    assert db.get_session('bot-chat')['title'] == 'Bot Chat'


def test_a_store_that_refuses_the_rename_is_not_an_error(monkeypatch, tmp_path):
    """A store busy past its own lock is not the person's problem: the registration stands and the next start tries again."""
    from contextlib import contextmanager

    native = load_private('native')

    @contextmanager
    def busy(params, writer=False):
        raise RuntimeError('database is locked')
        yield

    monkeypatch.setattr(native, 'profile_db', busy)

    assert native.name_assistant_chat('default', 'beacon-chat') is None


def test_the_registration_names_the_chat_its_answer_names(harness, monkeypatch):
    """The endpoint names the chat it registered — the one saved before when a phone adopts it — and its answer is unchanged."""
    api, client = _owner_request(harness, monkeypatch, LOGIN, _only_login_proves(LOGIN))
    named = []
    monkeypatch.setattr(api.native, 'name_assistant_chat', lambda profile, stored: named.append((profile, stored)))
    assert client.put(PATH, json={'profile': 'default', 'session_id': 'saved-chat'}).status_code == 200

    response = client.put(PATH, json={'profile': 'default', 'session_id': 'opened-later'})

    assert response.json() == {'registered': True, 'conversation_id': 'saved-chat'}
    assert named == [('default', 'saved-chat')] * 2
