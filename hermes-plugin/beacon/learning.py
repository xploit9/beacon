"""The chat lines a successful Hermes learning write earns, in Hermes' own review wording.

Hermes builds its self-improvement summary in ``agent/background_review.py`` from the review
fork's notify-tool results (``display.review.*``). A plugin cannot subscribe to that summary,
but the fork's tool calls carry the parent chat's session id through the public
``post_tool_call`` hook (``tools/calls.py``, ``agent/tool_executor.py``). This module turns the
same successful results into the same user-level lines, using only Hermes' own keys. It reads
nothing and writes nothing in Hermes.
"""
import json

_VERBS = {'create': 'created', 'patch': 'patched', 'edit': 'rewritten',
          'write_file': 'written', 'remove_file': 'removed', 'delete': 'deleted'}
_SKILL_WORDS = ('created', 'updated', 'patched', 'deleted', 'written')


def _t(key, **values):
    from agent.i18n import t
    return t(key, **values)


def _object(result):
    if isinstance(result, dict):
        return result
    if isinstance(result, str) and len(result) <= 200_000:
        try:
            value = json.loads(result)
        except ValueError:
            return None
        return value if isinstance(value, dict) else None
    return None


def notes(tool, args, result):
    """Each review line with its own facts. A skill batch is read row by row, every applied row as the single call it stands for."""
    data = _object(result)
    rows = data.get('results') if tool == 'skill_manage' and data and data.get('success') is not False and not data.get('staged') and data.get('operations_applied') else None
    calls = [(args, data)] if not isinstance(rows, list) else [
        (row, row) for row in rows
        if isinstance(row, dict) and row.get('success') is True and _VERBS.get(row.get('action')) and isinstance(row.get('name'), str) and row['name']]
    return [(line, details(tool, call, outcome)) for call, outcome in calls for line in lines(tool, call, outcome)]


def lines(tool, args, result):
    """The review lines one successful ``memory`` or single ``skill_manage`` call earns (empty otherwise)."""
    data = _object(result)
    if not data or data.get('success') is False:
        return []
    if data.get('staged'):
        message = data.get('message')
        return [message] if data.get('proposal_staged') and isinstance(message, str) and message.strip() else []
    if tool == 'memory':
        target = str(data.get('target') or (args or {}).get('target') or 'memory')
        if target not in ('memory', 'user'):
            return []
        label = _t('display.review.label.user' if target == 'user' else 'display.review.label.memory')
        return [_t('display.review.label_updated', label=label)]
    if tool == 'skill_manage':
        action = str((args or {}).get('action') or '')
        name = str((args or {}).get('name') or data.get('name') or '')
        verb = _VERBS.get(action)
        if verb and name:
            path = f" ({data['file_path']})" if isinstance(data.get('file_path'), str) and data.get('file_path') else ''
            return [_t('display.review.skill_result', name=name, verb=_t(f'display.review.skill_verb.{verb}'), path=path)]
        message = data.get('message')
        if isinstance(message, str) and any(word in message.lower() for word in _SKILL_WORDS):
            return [message]
    return []


def details(tool, args, result):
    """The event's own facts for one successful write, or {} when the result carries none.

    The card needs to know which skill, which action and which staged write the line is about, not
    only the sentence Hermes printed. Everything here comes from the same result ``lines`` reads
    (``review.summary``'s payload, Hermes' ``memory``/``skill_manage`` tool results), so a line and
    its details never disagree: ``action``/``name`` from the args and ``file_path`` from the result
    (``tools/skill_manager_tool.py``), ``target`` from the memory tool's own target
    (``tools/memory_tool.py``), and ``pending_id`` from a write the gate staged
    (``approval/write_approval.py``).
    """
    data = _object(result)
    if not data or data.get('success') is False:
        return {}
    kept = {}
    pending = data.get('pending_id')
    if isinstance(pending, str) and pending.strip():
        # A staged write is waiting for the owner: the card offers Apply and Discard on this id.
        kept['pending_id'] = pending.strip()
    if data.get('staged'):
        kept['action'] = 'staged'
        message = data.get('message')
        if isinstance(message, str) and message.strip():
            kept['description'] = ' '.join(message.split())[:200]
    if tool == 'memory':
        target = str(data.get('target') or (args or {}).get('target') or 'memory')
        if target in ('memory', 'user'):
            kept['target'] = target
        action = str((args or {}).get('action') or '')
        if action:
            kept['action'] = action
        # The line Hermes kept, so the phone's "Remembered" row shows the fact itself, not only that something changed.
        content = (args or {}).get('content')
        if isinstance(content, str) and content.strip():
            kept['content'] = content.strip()
        return kept
    if tool != 'skill_manage':
        return {}
    action = str((args or {}).get('action') or '')
    name = str((args or {}).get('name') or data.get('name') or '')
    if action: kept['action'] = action
    if name: kept['name'] = name
    if isinstance(data.get('file_path'), str) and data.get('file_path'):
        kept['path'] = data['file_path']
    # A patch's own before and after, when the call carried them, so the card shows both lines without reading the skill again.
    old = (args or {}).get('old_text') or (args or {}).get('old_string')
    new = (args or {}).get('new_text') or (args or {}).get('new_string')
    if isinstance(old, str) and old.strip(): kept['old'] = old.strip()
    if isinstance(new, str) and new.strip(): kept['new'] = new.strip()
    # What the phone opens a changed skill at: compared here, before anything is cut, and only for a patch of the instructions.
    if isinstance(new, str) and str((args or {}).get('file_path') or 'SKILL.md').replace('\\', '/').split('/')[-1] == 'SKILL.md':
        quoted = old if isinstance(old, str) else ''
        added = '\n'.join(line for line in new.splitlines() if line.strip() not in quoted).strip()
        if added: kept['added'] = added
    return kept
