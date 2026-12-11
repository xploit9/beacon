"""Synthetic Hermes homes for the read benchmark: three sizes, a real store, synthetic ids only.

The benchmark needs a ``state.db`` the plugin's own reads accept, so the homes are built through Hermes' public store
(``persistence_assembly.open_persistence``), exactly as ``store_fixtures.open_db`` does, not by hand-writing SQL.
Every id, title and body is synthetic (``chat-<profile>-<n>``); no real chat, path or name reaches a benchmark or its
transcripts.

Sizes (the brief's three): small is one profile with a few chats; medium is two profiles; large is three profiles,
2,000 chats and 100,000 messages in total, with long tool output rows, which is the size every read must stay fast at.
"""
import contextlib
import importlib
import threading
from pathlib import Path
from types import SimpleNamespace

# body characters of a long tool output row in the large home: ~8 KB each, so a chat's read is dominated by tool text.
SIZES = {
    'small': {'profiles': 1, 'chats': 20, 'messages': 5, 'tool_chars': 200},
    'medium': {'profiles': 2, 'chats': 300, 'messages': 20, 'tool_chars': 2000},
    'large': {'profiles': 3, 'chats': 2000, 'messages': 50, 'tool_chars': 8000},
    # The shape live found on the demo: another identity's chats are the newest, this owner's are older than the window.
    'crowded': {'profiles': 1, 'chats': 150, 'messages': 6, 'tool_chars': 2000, 'foreign': 1850},
    # Round 5: a real store's shape, where most long chats have compressed at least once.
    'crowded-children': {'profiles': 1, 'chats': 2000, 'messages': 6, 'tool_chars': 2000},
}
OWNER = 'basic:owner'
FOREIGN = 'basic:someone-else'


def profile_names(size):
    return ['default'] + ['profile-%d' % index for index in range(1, SIZES[size]['profiles'])]


def build(size, root, **overrides):
    """Build the synthetic home for ``size`` under ``root``; returns ``{profile: home directory}``.

    Each profile owns its own directory and ``state.db``; the launch profile is ``default``. A chat named
    ``chat-<profile>-<n>`` holds ``messages`` turns, every tenth one a long tool output row.
    """
    if size not in SIZES: raise ValueError('unknown benchmark size')
    if size == 'crowded-children': return build_crowded_children(root)
    plan = {**SIZES[size], **overrides}
    root = Path(root)
    if _built(size, root, plan): return homes(size, root)
    stores = open_stores(size, root)
    per_profile = -(-plan['chats'] // len(stores))
    records = importlib.import_module('persistence.conversation.messages')
    sessions = importlib.import_module('persistence.conversation.sessions')
    for index, (profile, db) in enumerate(stores.items()):
        for chat in range(per_profile):
            if index * per_profile + chat >= plan['chats']: break
            session_id = 'chat-%s-%05d' % (profile, chat)
            db.sessions.create(sessions.NewSession(session_id=session_id, source='local', user_id=OWNER))
            db.sessions.set_title(session_id, 'Synthetic chat %d on %s' % (chat, profile))
            db.messages.append_batch(session_id, _rows(records, plan, session_id, chat))
        # Another identity's chats, created after this owner's so they are the newest in the store.
        for index in range(plan.get('foreign') or 0):
            db.sessions.create(sessions.NewSession(session_id='chat-%s-other-%04d' % (profile, index),
                                                   source='local', user_id=FOREIGN))
    close_stores(stores)
    return homes(size, root)


def build_crowded_children(root):
    """Round 5's shape: owner chats with compression chains, delegates, cron, archived and foreign rows.

    About 1,940 sessions: 200 plain owner chats, 200 compression roots (120 one deep, 50 two deep, 30 three
    deep), 30 cron rows, 40 archived rows, 40 delegate runs, 1,100 foreign roots and 20 foreign chains. The
    foreign rows land last, so this owner's rows sit below the newest window. One three-deep chain keeps its
    title on the middle segment and leaves the tip untitled, which is Hermes' own title fallback.
    """
    root = Path(root)
    marker = root / 'crowded-children.built'
    if marker.is_file(): return homes('crowded-children', root)
    stores = open_stores('crowded-children', root)
    records = importlib.import_module('persistence.conversation.messages')
    sessions = importlib.import_module('persistence.conversation.sessions')
    store = stores['default']

    def create(session_id, source='local', **fields):
        store.sessions.create(sessions.NewSession(session_id=session_id, source=source, user_id=OWNER, **fields))
        store.sessions.set_title(session_id, 'Synthetic %s' % session_id)
        store.messages.append(session_id, records.NewMessage(role='user', content='preview of %s' % session_id))
        store.messages.append(session_id, records.NewMessage(role='assistant', content='answer for %s' % session_id))

    def chain(root_id, depth, title_on_middle=False):
        create(root_id)
        store.sessions.end(root_id, 'compression')
        parent = root_id
        for step in range(depth):
            child = '%s-c%d' % (root_id, step)
            store.sessions.create(sessions.NewSession(session_id=child, source='local', user_id=OWNER,
                                                      parent_session_id=parent))
            if not title_on_middle or step != depth - 2:
                store.sessions.set_title(child, 'Synthetic %s' % root_id)
            store.messages.append(child, records.NewMessage(role='user', content='continuation %d of %s' % (step, root_id)))
            if step < depth - 1:
                store.sessions.end(child, 'compression')
            parent = child
        return parent

    tips = []
    for index in range(200):
        session_id = 'chat-default-plain-%05d' % index
        create(session_id)
    for index in range(30):
        create('chat-default-cron-%03d' % index, source='cron')
    for index in range(40):
        session_id = 'chat-default-archived-%03d' % index
        create(session_id)
        store.sessions.set_archived(session_id, True)
    for index in range(40):
        session_id = 'chat-default-delegate-%03d' % index
        store.sessions.create(sessions.NewSession(
            session_id=session_id, source='subagent', user_id=OWNER, parent_session_id='chat-default-plain-00000',
            model_config={'_delegate_from': 'chat-default-plain-00000'}))
        store.messages.append(session_id, records.NewMessage(role='user', content='delegate run %d' % index))
    for index in range(200):
        depth = 1 if index < 120 else 2 if index < 170 else 3
        tips.append(chain('chat-default-compressed-%03d' % index, depth,
                          title_on_middle=index == 199))
    for index in range(1100):
        store.sessions.create(sessions.NewSession(session_id='chat-default-other-%04d' % index, source='local',
                                                  user_id=FOREIGN))
        if index % 20 == 0:
            store.messages.append('chat-default-other-%04d' % index,
                                  records.NewMessage(role='user', content='foreign turn %d' % index))
    for index in range(20):
        foreign_root = 'chat-default-other-chain-%02d' % index
        store.sessions.create(sessions.NewSession(session_id=foreign_root, source='local', user_id=FOREIGN))
        store.sessions.end(foreign_root, 'compression')
        store.sessions.create(sessions.NewSession(session_id=foreign_root + '-c0', source='local', user_id=FOREIGN,
                                                  parent_session_id=foreign_root))
    # A few owner chains are the newest thing in the store, so the owner page mixes with the foreign top.
    for tip in tips[::20]:
        store.messages.append(tip, records.NewMessage(role='user', content='fresh owner turn on %s' % tip))
    for index in range(0, 200, 40):
        store.messages.append('chat-default-plain-%05d' % index,
                              records.NewMessage(role='user', content='fresh owner turn'))
    close_stores(stores)
    marker.write_text('1', encoding='utf-8')
    return homes('crowded-children', root)


def _built(size, root, plan):
    """Whether this root already holds a complete home, so a before/after pair can share one build."""
    first = homes(size, root)[profile_names(size)[0]] / 'state.db'
    if not first.is_file(): return False
    import sqlite3
    with contextlib.closing(sqlite3.connect(first.resolve().as_uri() + '?mode=ro', uri=True)) as conn:
        try: found = conn.execute('SELECT COUNT(*) FROM sessions').fetchone()[0]
        except sqlite3.Error: return False
    return found >= plan['chats'] // len(profile_names(size))


def _rows(records, plan, session_id, chat):
    """One chat's transcript: alternating turns and a tool call with its long output, all synthetic."""
    rows = []
    for number in range(plan['messages']):
        if number % 10 == 3:
            # A tool output the display projection keeps (a file write), long enough to dominate the chat's payload.
            lines = ['line %04d: synthetic file body for example.com written by the benchmark' % count
                     for count in range(plan['tool_chars'] // 64)]
            rows.append(records.NewMessage(role='tool', content='\n'.join(lines), tool_name='write_file',
                                           tool_call_id='call-%s-%d' % (session_id, number)))
        else:
            role = 'user' if number % 2 == 0 else 'assistant'
            rows.append(records.NewMessage(role=role, content='synthetic %s turn %d of %s' % (role, number, session_id)))
    return rows


def homes(size, root):
    """The profile directories of a built home, keyed by profile name."""
    root = Path(root)
    return {profile: (root / 'home' if profile == 'default' else root / ('home-' + profile))
            for profile in profile_names(size)}


def open_stores(size, root):
    """Open (creating when missing) the profile store of every profile of ``size`` under ``root``."""
    from persistence_assembly import open_persistence, profile_scope
    stores = {}
    for profile, directory in homes(size, root).items():
        directory.mkdir(parents=True, exist_ok=True)
        stores[profile] = open_persistence(profile_scope(home=directory), eager=True)
    return stores


def close_stores(stores):
    for store in stores.values():
        try: store.close()
        except Exception: pass


def server_for(size, root):
    """A ``tui_gateway.server`` stand-in whose stores are the real ones the builder wrote.

    Only what ``native.py`` asks of the real server is provided (``_profile_home``, ``_profile_db``, ``_sessions``,
    ``_sessions_lock``, ``_session_auth_user_id``), so the statement counts a benchmark prints are the plugin's own SQL.
    """
    root = Path(root)
    directories = homes(size, root)
    stores = open_stores(size, root)
    lock = threading.RLock()

    def profile_home(profile):
        # A profile whose store was never created resolves to a path that is not there, as a real Hermes profile does.
        return directories.get(profile, root / ('home-' + profile))

    @contextlib.contextmanager
    def profile_db(params, writer=False):
        # Hermes hands out its raw store handle (None for a profile with no store); native.profile_db wraps it.
        yield stores.get(params['profile'])

    real = importlib.import_module('tui_gateway.server')
    server = SimpleNamespace(_profile_db=profile_db, _profile_home=profile_home,
                             _sessions_lock=lock, _sessions={}, _session_auth_user_id=lambda row: row.get('auth_user_id'),
                             _open_requests=lambda sid: [], _pending_approval_request_payload=lambda sid: None,
                             # The bound history projection Hermes publishes on its server module, which the plugin reads
                             # first (its own module copy cannot run without server's globals on this Hermes).
                             _history_to_messages=real._history_to_messages)
    return server, stores


def listing_rows(store, include_hidden=False, limit=400):
    """Hermes' own bulk listing (``tui_gateway.methods_session._listing_rows``), the benchmark's stand-in for RPC.

    ``session.list`` is one window read of the store; the plugin cannot change it, and this is the same call it makes,
    so the base and the fixed plugin are measured on top of an identical listing.
    """
    from persistence.conversation.sessions import SessionOrder, SessionQuery, SessionWindow
    entries = store.sessions.list_sessions(SessionQuery(order=SessionOrder.LAST_ACTIVE, include_hidden=include_hidden),
                                           SessionWindow(limit=limit), compact_rows=True)
    return [entry.as_list_row() for entry in entries]


def session_list(store, params):
    """Hermes' ``session.list`` answer: the same window and the same row projection the RPC returns.

    The projection is imported from Hermes rather than re-written, so a benchmark cannot drift from what the phone
    really receives: over-fetch ``max(limit*2, 200)``, truncate to ``limit``, then ``_session_row_summary`` per row.
    """
    from tui_gateway.methods_session import _session_row_summary
    limit = int(params.get('limit') or 200)
    rows = listing_rows(store, include_hidden=bool(params.get('include_hidden')), limit=max(limit * 2, 200))[:limit]
    return {'sessions': [_session_row_summary(row) for row in rows]}


def session_ids(store, limit=None):
    """The ids the stand-in listing would return, newest activity first."""
    ids = [row['id'] for row in listing_rows(store)]
    return ids[:limit] if limit else ids
