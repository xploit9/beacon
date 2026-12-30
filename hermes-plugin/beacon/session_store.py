"""Hermes' session store as Beacon reads it, on both store generations.

Hermes up to its 5 Nov 2026 releases hands Beacon a ``SessionDB`` and the ``hermes_state_*`` helpers. Upstream be3d6aff
("refactor(state)!: remove the old session store", 17 Nov 2026) removed both: ``tui_gateway.server._profile_db`` and a gateway
session authority (``authority.persistence``) now hold a store handle, one public repository per capability
(``persistence/core/backend.py`` ``PersistenceStore``). Beacon picks by what the handle offers, never by a version string: an old
``SessionDB`` passes through untouched, a store handle is read through its repositories behind the method names Beacon calls.

This module imports no private Hermes name (upstream ``hermes_cli/plugin_validate_private_imports.py`` reports none here). An old
helper is imported only where an old ``SessionDB`` reached it, inside ``except ImportError``, so Beacon's compat check reads it as
optional; if it is missing there, the read fails with ``StoreUnavailable`` naming what is missing instead of quietly finding nothing.
"""
from contextlib import closing, contextmanager
from dataclasses import asdict
from datetime import datetime
from pathlib import Path
import hashlib
import json
import re
import uuid

REPOSITORIES = ('sessions', 'lineage', 'messages', 'admissions', 'bindings', 'runtime', 'state_meta', 'routing')
# Hermes' stable scheduler principal: hermes_state_keys.py:15 before the storage interface, persistence/authority/vocabulary.py:36 after.
CRON_PRINCIPAL_ID = 'cron-owner'
# The same three derivations in both generations (hermes_state_keys.py:17-74 and hermes_state_ids.py:56 on 5 Nov;
# persistence/authority/bindings.py:44-75 and session_rules/session_ids.py:61 upstream), so Beacon computes them itself.
_LEGACY_CRON_RUN_ID = re.compile(r'^cron_(.+)_\d{8}_\d{6}$')
# The sources a legacy local chat carries: hermes_state_local_migration.py:16 on 5 Nov, persistence/authority/vocabulary.py:40 upstream.
LEGACY_LOCAL_SOURCES = frozenset({'cli', 'tui', 'gui', 'desktop', 'oneshot', 'tool', 'acp'})
# The state_meta key of a creation receipt: hermes_state_local.POLICY_PREFIX on 5 Nov, persistence/authority/bindings.py:3 upstream.
RECEIPT_PREFIX = 'gateway.local_policy.v1:'


class StoreUnavailable(RuntimeError):
    """A store read Beacon needs cannot be answered on this Hermes; the message names the missing capability. Not a LookupError:
    Beacon reads those as 'not found' or 'not owned', and a missing capability is neither."""


def is_store(handle):
    """A storage-interface handle (it carries the repositories Beacon reads), not an old SessionDB."""
    return handle is not None and not isinstance(handle, StoreSessions) and all(hasattr(handle, name) for name in REPOSITORIES)


def session_db(handle):
    """What Beacon calls its session database: an old SessionDB (or None) as is, a store handle behind the old method names."""
    return StoreSessions(handle) if is_store(handle) else handle


def authority_db(authority):
    """A gateway session authority's session database: ``persistence`` on the storage interface, ``db`` before it."""
    store = getattr(authority, 'persistence', None)
    return StoreSessions(store) if is_store(store) else authority.db


def store_owner_name(home):
    """Derive the owner of an explicit store home on either Hermes generation."""
    try:
        from persistence_assembly import store_owner_name as native_name
    except ImportError:
        native_name = None
    if native_name is not None:
        return native_name(home)
    from hermes_constants import get_default_hermes_root
    root = get_default_hermes_root().resolve()
    folder = Path(home).resolve()
    if folder == root:
        return 'default'
    if folder.parent == root / 'profiles' and re.fullmatch(r'[a-z0-9][a-z0-9_-]{0,63}', folder.name):
        return folder.name
    return None


@contextmanager
def read_only(path):
    """A read-only view of one ``state.db`` that never creates, migrates or repairs it: the storage interface's reader
    (``persistence_assembly.open_persistence_reader``), else ``SessionDB(read_only=True)``, which probes with SELECTs."""
    try:
        from persistence_assembly import open_persistence_reader
    except ImportError:
        open_persistence_reader = None
    if open_persistence_reader is None:
        from hermes_state import SessionDB
        with closing(SessionDB(path, read_only=True)) as db:
            yield db
        return
    with open_persistence_reader(Path(path)) as store:
        yield StoreSessions(store)


def _records():
    """The storage interface's public record modules (persistence/conversation/sessions.py, messages.py); only a store handle needs them."""
    try:
        from persistence.conversation import messages, sessions
    except ImportError:
        raise StoreUnavailable('This Hermes has no persistence.conversation records') from None
    return sessions, messages


def _row(record):
    """A store record as the dict row the old helpers returned (upstream reads them the same way, gateway/platforms/webhook_ingress.py:270)."""
    return None if record is None else asdict(record)


class StoreSessions:
    """The old SessionDB methods Beacon calls, each answered by the store's public repository named in it."""

    def __init__(self, store):
        self.store = store

    @property
    def CANONICAL_BOT_CHAT_TITLE(self):
        return _records()[0].CANONICAL_BOT_CHAT_TITLE

    @property
    def db_path(self):
        try:
            from persistence_assembly import store_location
        except ImportError:
            raise StoreUnavailable('This Hermes has no persistence_assembly.store_location') from None
        return store_location(self.store.scope)

    def get_session(self, session_id):
        record = self.store.sessions.get(session_id)
        return None if record is None else record.as_session_row()

    def create_session(self, session_id, source, user_id=None):
        return self.store.sessions.create(_records()[0].NewSession(session_id=session_id, source=source, user_id=user_id))

    def set_session_title(self, session_id, title):
        return self.store.sessions.set_title(session_id, title)

    def next_title_in_lineage(self, base_title):
        """The next free name in a lineage ("Beacon chat" -> "Beacon chat #2"), as Hermes numbers it."""
        return self.store.sessions.next_title_in_lineage(base_title)

    def set_session_pinned(self, session_id, pinned):
        return self.store.sessions.set_pinned(session_id, pinned)

    def resolve_session_by_title(self, title):
        return self.store.sessions.resolve_by_title(title)

    def cron_run_identity(self, session_id):
        return _row(self.store.sessions.cron_run_identity(session_id))

    def get_meta(self, key):
        return self.store.state_meta.get(key)

    def get_conversation_root(self, session_id):
        return self.store.lineage.conversation_root(session_id)

    def get_compression_chain(self, session_id):
        return list(self.store.lineage.chain(session_id))

    def resume_lineage(self, session_id):
        return list(self.store.lineage.resume_lineage_ids(session_id))

    def resolve_resume_session_id(self, session_id):
        return self.store.lineage.resolve_resume_target(session_id)

    def get_messages(self, session_id, include_inactive=False, include_compacted=False, limit=None, offset=0, latest=False,
                     after_id=None, include_ancestors=False):
        messages = _records()[1]
        view = messages.TranscriptView.ALL if include_inactive else messages.TranscriptView.DISPLAY if include_compacted else messages.TranscriptView.ACTIVE
        read = messages.TranscriptRead(view=view, limit=limit, offset=offset, latest=latest, after_id=after_id, include_lineage=include_ancestors)
        return [row.as_wire_row() for row in self.store.messages.read_transcript(session_id, read)]

    def get_messages_as_conversation(self, session_id, include_ancestors=False, include_inactive=False, repair_alternation=False,
                                     include_row_ids=False, include_compacted=False):
        messages = _records()[1]
        view = messages.TranscriptView.ALL if include_inactive else messages.TranscriptView.DISPLAY if include_compacted else messages.TranscriptView.ACTIVE
        request = messages.ConversationRequest(view=view, include_lineage=include_ancestors, repair_alternation=repair_alternation,
                                      include_row_ids=include_row_ids)
        return [message.as_openai_message() for message in self.store.messages.read_conversation(session_id, request)]

    def append_completion_note(self, session_id, admission_id, content, display_kind, metadata):
        return self.store.messages.append_completion_note(session_id, admission_id, content, display_kind, metadata)

    # Reads a 5 Nov SessionDB answers only through its private connection; native.py keeps those for it.
    def current_epoch(self):
        """The store's current runtime epoch, or None before the first gateway start."""
        return self.store.runtime.current_epoch()

    def lineage_owner(self, session_id):
        """The creation id whose receipt lineage holds the physical segment ``session_id``, else ``session_id``."""
        return self.store.bindings.lineage_owner(session_id)

    def lineage_root(self, receipt):
        """The receipt's creation id once Hermes has checked it (identity, legacy binding, lineage); raises when it does not."""
        binding = self.store.bindings.receipt(receipt['session_id'])
        self.store.bindings.validate_lineage(binding)
        return binding.session_id

    def routing_entry(self, route):
        """The stored gateway routing entry JSON for ``route`` in the default scope, or None."""
        return self.store.routing.load_routing_entries(routing_scope='').get(route)

    @property
    def profile_name(self):
        """The profile name the store stamps on rows it creates."""
        return self.store.scope.name


def _old(module, name, what):
    """``module.name`` from a Hermes before the storage interface, for an old SessionDB only."""
    try:
        return getattr(__import__(module, fromlist=[name]), name)
    except (ImportError, AttributeError):
        raise StoreUnavailable(f'This Hermes has neither the storage interface nor {module}.{name} ({what})') from None


# ---- reads the old helper modules answered ------------------------------------------------------------------------------

def find_admission(db, principal_id, session_id, request_id):
    """The admission at its exact durable identity (principal, target session, request), as a dict row, or None."""
    if isinstance(db, StoreSessions):
        return _row(db.store.admissions.find(principal_id=principal_id, session_id=session_id, request_id=request_id))
    find = _old('hermes_state_runtime', 'find_session_admission', 'session admissions')
    return find(db, principal_id=principal_id, session_id=session_id, request_id=request_id)


def get_admission(db, admission_id):
    if isinstance(db, StoreSessions):
        return _row(db.store.admissions.get(admission_id=admission_id))
    return _old('hermes_state_runtime', 'get_session_admission', 'session admissions')(db, admission_id=admission_id)


def list_admissions(db, session_id, pending_only=True):
    """The session's admissions in FIFO order; pending ones only (queued, started, unknown) unless told otherwise."""
    if isinstance(db, StoreSessions):
        return [_row(record) for record in db.store.admissions.list(session_id=session_id, pending_only=pending_only)]
    read = _old('hermes_state_runtime', 'list_session_admissions', 'session admissions')
    return read(db, session_id=session_id) if pending_only else read(db, session_id=session_id, pending_only=False)


def local_receipt(db, session_id):
    """The session's stored creation receipt as a dict, the old ``hermes_state_local.local_receipt`` shape; raises without one."""
    if isinstance(db, StoreSessions):
        receipt = asdict(db.store.bindings.receipt(session_id))
        if receipt.get('legacy_session_id') is None:
            receipt.pop('legacy_session_id', None)  # the stored receipt holds the key only for a legacy binding
        receipt['lineage'] = list(receipt['lineage'])
        return receipt
    return _old('hermes_state_local', 'local_receipt', 'creation receipts')(db, session_id)


def has_creation_receipt(db, session_id):
    """Whether ``session_id`` holds a creation receipt (canonical ``session.mutate`` then owns the row)."""
    if isinstance(db, StoreSessions):
        return bool(db.store.bindings.binding_marks(session_id).policy)
    return db.get_meta(RECEIPT_PREFIX + session_id) is not None


def refusal(reason):
    """Hermes' own store refusal with its wire ``reason``: ``persistence.AuthorityRefusal`` on the storage interface
    (persistence/core/errors.py:314), ``hermes_state_runtime.RuntimeStoreError`` before it; both are ValueErrors."""
    try:
        from persistence import AuthorityRefusal
    except ImportError:
        AuthorityRefusal = None
    return (AuthorityRefusal or _old('hermes_state_runtime', 'RuntimeStoreError', 'store refusals'))(reason)


def local_identity(profile_id, principal_id, request_id):
    """The id a bound local session carries: ``local-`` + sha256 of the compact JSON ``[profile, principal, request]``."""
    identity = json.dumps([profile_id, principal_id, request_id], separators=(',', ':'))
    return 'local-' + hashlib.sha256(identity.encode()).hexdigest()


def new_session_id():
    """A fresh ``YYYYMMDD_HHMMSS_<6 hex>`` session id, Hermes' interactive shape."""
    return f"{datetime.now().strftime('%Y%m%d_%H%M%S')}_{uuid.uuid4().hex[:6]}"


def legacy_cron_run_job(session_id):
    """The job id a pre-unified ``cron_{job}_{YYYYmmdd_HHMMSS}`` run session names, else None."""
    match = _LEGACY_CRON_RUN_ID.match(str(session_id or ''))
    return match.group(1) if match else None
