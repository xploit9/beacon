"""Chat mutes: per-conversation suppression of routine notices, stored in the plugin's SQLite store.

A mute scopes to (owner, profile, conversation) and carries an expiry in epoch seconds;
NULL means until the owner turns it off. Routine notice kinds are suppressed while the
mute is active; safety/action-needed kinds always pass. A missing table or row fails open.

Functions that open their own connection take the ``mobile`` module (loaded as
``beacon_mobile`` by the plugin loader) as their first argument, matching the pattern
``observers.py`` uses. Functions that run inside a caller's existing transaction take
the connection directly.
"""
import sqlite3
import sys
import time

# Notice kinds a mute silences. Everything else (approvals, clarify, incoming_call, test,
# phone_request, agent_phone_*, pairing_request, device_linked, app_update) always reaches the phone.
ROUTINE_KINDS = frozenset({'completion', 'failure', 'task_result', 'activity_end', 'working', 'chat_changed'})


def set_mute(mobile, owner, profile, conversation, expires):
    """Set or replace one mute. [expires] is epoch seconds or None for until-off."""
    with mobile.LOCK, mobile.connect() as conn:
        conn.execute('INSERT OR REPLACE INTO chat_mutes(owner,profile,conversation,expires) VALUES(?,?,?,?)',
                     (owner, profile, conversation, expires))


def clear_mute(mobile, owner, profile, conversation):
    """Remove one mute; a missing row is not an error."""
    with mobile.LOCK, mobile.connect() as conn:
        conn.execute('DELETE FROM chat_mutes WHERE owner=? AND profile=? AND conversation=?',
                     (owner, profile, conversation))


def list_mutes(mobile, owner, profile, now=None):
    """Active mutes for one owner/profile as [{'conversation_id','expires_at'}]. Expired rows are pruned."""
    now = time.time() if now is None else now
    with mobile.LOCK, mobile.connect() as conn:
        conn.execute('DELETE FROM chat_mutes WHERE owner=? AND profile=? AND expires IS NOT NULL AND expires<=?',
                     (owner, profile, now))
        rows = conn.execute('SELECT conversation,expires FROM chat_mutes WHERE owner=? AND profile=? ORDER BY conversation',
                            (owner, profile)).fetchall()
    return [{'conversation_id': r['conversation'],
             'expires_at': int(r['expires']) if r['expires'] is not None else None} for r in rows]


def _active_mutes(conn, owner, profile, now):
    return [row[0] for row in conn.execute('SELECT conversation FROM chat_mutes WHERE owner=? AND profile=? AND (expires IS NULL OR expires>?)',
                                           (owner, profile, now))]


def _same_chat(profile, left, right, cache):
    if left == right:
        return True
    key = (profile, left, right)
    if key not in cache:
        native = sys.modules.get('beacon_native')
        continues = getattr(native, 'continues_chat', None)
        try:
            # Compression continues a saved id under a new one. Check both directions so either
            # alias can be muted; continues_chat excludes branches and helper sessions.
            cache[key] = bool(callable(continues) and
                              (continues(profile, left, right) or continues(profile, right, left)))
        except Exception:
            cache[key] = False  # unknown lineage is not a mute; the direct id check above still stands
    return cache[key]


def _origin_kind(conn, row, cache):
    kind = row['kind']
    event_id = row['id'] if 'id' in row.keys() else ''
    if kind != 'activity_end' or not event_id.startswith('settled-'):
        return kind
    origin_id = event_id[len('settled-'):]
    if origin_id not in cache:
        try:
            origin = conn.execute('SELECT kind FROM notices WHERE id=?', (origin_id,)).fetchone()
        except sqlite3.Error:
            origin = None
        cache[origin_id] = (origin[0] if origin else '') or ''
    return cache[origin_id]


def _row_muted(conn, row, mutes, lineage, origins, origin_kind=None):
    if not mutes or not row['conversation']:
        return False
    if row['kind'] == 'activity_end':
        activity_key = row['activity_key'] if 'activity_key' in row.keys() else ''
        if isinstance(activity_key, str) and activity_key.startswith('bg-') or str(row['id']).startswith('settled-reply-'):
            return False
    kind = origin_kind or _origin_kind(conn, row, origins)
    if kind not in ROUTINE_KINDS:
        return False
    return any(_same_chat(row['profile'], row['conversation'], muted, lineage) for muted in mutes)


def is_muted(conn, owner, profile, conversation, kind, now=None, origin_kind=None):
    """Whether one routine notice is muted, inside the caller's connection.

    Safety kinds, empty conversations, expired or missing rows, a missing table, and
    unavailable compression lineage all answer False (fail open). An activity_end uses
    its originating notice's kind; an unknown origin fails open.
    """
    if (origin_kind or kind) not in ROUTINE_KINDS or not conversation:
        return False
    now = time.time() if now is None else now
    try:
        mutes = _active_mutes(conn, owner, profile, now)
    except sqlite3.Error:
        return False
    row = {'id': '', 'profile': profile, 'conversation': conversation, 'kind': kind}
    return _row_muted(conn, row, mutes, {}, {}, origin_kind)


def visible_rows(conn, rows, now=None):
    """Filter phone-facing notice rows through the same mute decision, with per-batch caches."""
    now = time.time() if now is None else now
    active = {}
    lineage = {}
    origins = {}
    result = []
    for row in rows:
        key = (row['owner'], row['profile'])
        if key not in active:
            try:
                active[key] = _active_mutes(conn, key[0], key[1], now)
            except sqlite3.Error:
                active[key] = ()
        if not _row_muted(conn, row, active[key], lineage, origins):
            result.append(row)
    return result
