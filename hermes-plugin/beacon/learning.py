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


def lines(tool, args, result):
    """The review lines one successful ``memory``/``skill_manage`` result earns (empty otherwise)."""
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
        results = data.get('results')
        if data.get('operations_applied') and isinstance(results, list):
            out = []
            for row in results:
                if not isinstance(row, dict) or row.get('success') is not True:
                    continue
                verb = _VERBS.get(row.get('action'))
                name = row.get('name')
                if verb and isinstance(name, str) and name:
                    path = f" ({row['file_path']})" if isinstance(row.get('file_path'), str) and row.get('file_path') else ''
                    out.append(_t('display.review.skill_result', name=name, verb=_t(f'display.review.skill_verb.{verb}'), path=path))
            return out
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
