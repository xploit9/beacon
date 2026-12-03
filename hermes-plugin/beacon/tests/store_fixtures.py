"""Use Hermes' actual store and authority for synthetic fixtures on both generations."""
from contextlib import contextmanager, closing
from dataclasses import asdict, is_dataclass
from importlib.util import find_spec
from pathlib import Path
import sqlite3


# The on-disk marker names survive both Hermes store generations.
POLICY_PREFIX = 'gateway.local_policy.v1:'
LEGACY_PREFIX = 'gateway.local_legacy.v1:'


def storage_interface():
    return find_spec('persistence_assembly') is not None


class RepositoryDB:
    """Fixture conveniences for assertions and synthetic row setup on a real Hermes store."""

    def __init__(self, path):
        from persistence_assembly import open_persistence, profile_scope
        assert path.name == 'state.db', path
        self.db_path = path
        self.raw = open_persistence(profile_scope(home=path.parent), eager=True)

    def close(self):
        self.raw.close()

    def create_session(self, session_id, source, **fields):
        from persistence.conversation.sessions import NewSession
        return self.raw.sessions.create(NewSession(session_id=session_id, source=source, **fields))

    def get_session(self, session_id):
        row = self.raw.sessions.get(session_id)
        return row.as_session_row() if row else None

    def get_session_by_title(self, title):
        row = self.raw.sessions.get_by_title(title)
        return row.as_session_row() if row else None

    def set_session_title(self, session_id, title):
        return self.raw.sessions.set_title(session_id, title)

    def set_session_pinned(self, session_id, pinned):
        return self.raw.sessions.set_pinned(session_id, pinned)

    def end_session(self, session_id, reason):
        return self.raw.sessions.end(session_id, reason)

    def get_compression_chain(self, session_id):
        return list(self.raw.lineage.chain(session_id))

    def get_messages(self, session_id):
        return [row.as_wire_row() for row in self.raw.messages.read_transcript(session_id)]

    def append_message(self, session_id, role, content):
        from persistence.conversation.messages import NewMessage
        return self.raw.messages.append(session_id, NewMessage(role=role, content=content))

    def resolve_resume_session_id(self, session_id):
        return self.raw.lineage.resolve_resume_target(session_id)

    def delete_session(self, session_id):
        return self.raw.sessions.delete(session_id, media_root=str(self.db_path.parent / 'media'))

    @contextmanager
    def _read_ctx(self):
        with closing(sqlite3.connect(self.db_path.resolve().as_uri() + '?mode=ro', uri=True)) as conn:
            conn.row_factory = sqlite3.Row
            yield conn

    def _execute_write(self, fn):
        """Only fixture corruption tests use SQL to construct a row native writers would refuse."""
        with closing(sqlite3.connect(self.db_path)) as conn, conn:
            return fn(conn)


def open_db(path):
    path = Path(path)
    path.parent.mkdir(parents=True, exist_ok=True)
    if storage_interface():
        return RepositoryDB(path)
    from hermes_state import SessionDB
    return SessionDB(path)


def native_handle(db):
    return db.raw if isinstance(db, RepositoryDB) else db


def session_authority(runner, *, profile_id, instance_id, db, epoch):
    from gateway.session_authority import SessionAuthority
    backend = {'persistence': db.raw} if isinstance(db, RepositoryDB) else {'db': db}
    return SessionAuthority(runner, profile_id=str(Path(profile_id).resolve()), instance_id=instance_id, epoch=epoch, **backend)


def _legacy(name):
    return getattr(__import__('hermes_state_runtime', fromlist=[name]), name)


def _row(value):
    return asdict(value) if is_dataclass(value) else value


def begin_runtime_epoch(db, *, instance_id):
    if isinstance(db, RepositoryDB):
        return db.raw.runtime.begin_epoch(instance_id=instance_id)
    return _legacy('begin_runtime_epoch')(db, instance_id=instance_id)


def admit_session_input(db, **kwargs):
    if isinstance(db, RepositoryDB):
        record, _ = db.raw.admissions.admit(**kwargs)
        return asdict(record)
    return _legacy('admit_session_input')(db, **kwargs)


def _admissions(new, old, db, **kwargs):
    if isinstance(db, RepositoryDB):
        return getattr(db.raw.admissions, new)(**kwargs)
    return _legacy(old)(db, **kwargs)


def claim_session_input(db, **kwargs):
    return _row(_admissions('claim', 'claim_session_input', db, **kwargs))


def settle_session_input(db, **kwargs):
    return _row(_admissions('settle', 'settle_session_input', db, **kwargs))


def cancel_session_input(db, **kwargs):
    return _row(_admissions('cancel', 'cancel_session_input', db, **kwargs))


def get_session_admission(db, **kwargs):
    return _row(_admissions('get', 'get_session_admission', db, **kwargs))


def list_session_admissions(db, **kwargs):
    return [_row(row) for row in _admissions('list', 'list_session_admissions', db, **kwargs)]


def recover_session_inputs(db, **kwargs):
    return _admissions('recover', 'recover_session_inputs', db, **kwargs)


def commit_local_session(db, **kwargs):
    if isinstance(db, RepositoryDB):
        from gateway.session_local import commit_local_session as commit
        from gateway.session_persistence import owner_rule
        if kwargs['receipt'].get('legacy_session_id'):
            kwargs.setdefault('owner', owner_rule())
        commit(db.raw, **kwargs)
        return local_receipt(db, kwargs['receipt']['session_id'])
    from hermes_state_local import commit_local_session as commit
    return commit(db, **kwargs)


def runtime_error():
    if storage_interface():
        from persistence import AuthorityRefusal
        return AuthorityRefusal
    return _legacy('RuntimeStoreError')


def local_receipt(db, session_id):
    if isinstance(db, RepositoryDB):
        import json
        return json.loads(db.raw.state_meta.get(POLICY_PREFIX + session_id))
    from hermes_state_local import local_receipt as read
    return read(db, session_id)
