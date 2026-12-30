"""The one route that writes the owner's memory: Hermes' own approve, its lines, and the reason a failure carries."""
import json
from pathlib import Path

import pytest

from test_mobile import harness


@pytest.mark.parametrize(('payload', 'expected'), [
    ({'action': 'add', 'target': 'memory', 'content': 'Keep Fridays free.\n' + 'A longer note. ' * 20 + 'Ending.'},
     [{'op': 'add', 'old': '', 'new': 'Keep Fridays free.\n' + 'A longer note. ' * 20 + 'Ending.'}]),
    ({'action': 'patch', 'target': 'user', 'old_text': 'tea ', 'content': 'coffee ', 'matched_entry': 'Likes tea with lunch.'},
     [{'op': 'change', 'old': 'Likes tea with lunch.', 'new': 'Likes coffee with lunch.'}]),
    ({'action': 'replace', 'target': 'memory', 'old_text': 'Fridays', 'matched_entry': 'Keep Fridays free. Make an exception in June.', 'content': 'Keep Mondays free.'},
     [{'op': 'change', 'old': 'Keep Fridays free. Make an exception in June.', 'new': 'Keep Mondays free.'}]),
    ({'action': 'remove', 'target': 'user', 'old_text': 'tea', 'matched_entry': 'Likes tea with lunch.'},
     [{'op': 'remove', 'old': 'Likes tea with lunch.', 'new': ''}]),
    ({'action': 'batch', 'target': 'user', 'operations': [
        {'action': 'remove', 'old_text': 'tea', 'matched_entry': 'Likes tea with lunch.'},
        {'action': 'patch', 'old_text': 'Fridays', 'new_text': 'Mondays', 'matched_entry': 'Keep Fridays free.'},
        {'action': 'remove', 'old_text': 'June', 'matched_entry': 'Takes calls in June.'},
        {'action': 'add', 'content': 'Prefers short replies.'},
    ]}, [
        {'op': 'remove', 'old': 'Likes tea with lunch.', 'new': ''},
        {'op': 'change', 'old': 'Keep Fridays free.', 'new': 'Keep Mondays free.'},
        {'op': 'remove', 'old': 'Takes calls in June.', 'new': ''},
        {'op': 'add', 'old': '', 'new': 'Prefers short replies.'},
    ]),
])
def test_waiting_memory_shows_what_hermes_will_write(harness, payload, expected):
    from approval.write_approval import stage_write
    summary = ('background review consolidation: ' + 'patch span ' * 16)[:200].strip()
    record = stage_write('memory', payload, summary=summary, origin='background_review')
    row = _waiting_row(harness, record)

    assert row == {
        'id': record['id'], 'subsystem': 'memory', 'action': payload['action'], 'summary': summary,
        'origin': 'background_review', 'created_at': record['created_at'], 'name': '', 'gist': '',
        'target': payload['target'], 'changes': expected, 'changes_incomplete': False,
    }


def test_waiting_memory_add_then_patch_shows_the_entry_it_applies(harness):
    from approval.write_approval import stage_write
    from tools.memory_tool import _pin_matched_entries, load_on_disk_store

    payload = {'action': 'batch', 'target': 'memory', 'operations': [
        {'action': 'add', 'content': 'Meet Alex on Tuesday'},
        {'action': 'patch', 'old_text': 'Tuesday', 'new_text': 'Friday'},
    ]}
    assert _pin_matched_entries(load_on_disk_store(), payload) is None
    record = stage_write('memory', payload, summary='Add and patch one note', origin='foreground')
    row = _waiting_row(harness, record)
    body = _decide(harness[1], record)

    assert body['ok'], body
    assert _memory_file(harness[3]).read_text(encoding='utf-8').strip() == 'Meet Alex on Friday'
    assert row['changes_incomplete'] is False
    assert row['changes'] == [
        {'op': 'add', 'old': '', 'new': 'Meet Alex on Tuesday'},
        {'op': 'change', 'old': 'Meet Alex on Tuesday', 'new': 'Meet Alex on Friday'},
    ]


def _waiting_row(harness, record):
    response = harness[1].get('/api/plugins/beacon/mobile/pending-changes')
    assert response.status_code == 200, response.text
    return next(row for row in response.json()['rows'] if row['id'] == record['id'])


@pytest.mark.parametrize('payload', [
    {'action': 'rename', 'target': 'user'},
    {'action': 'remove', 'target': 'memory', 'old_text': 'Only a selector, no pin'},
    {'action': 'patch', 'target': 'memory', 'old_text': 'Different span', 'matched_entry': 'An unrelated note.', 'content': 'New words.'},
    {'action': 'add', 'target': 'elsewhere', 'content': 'An unknown target.'},
    {'action': 'batch', 'target': 'memory', 'operations': 'broken'},
    ['broken'],
])
def test_waiting_memory_does_not_guess_at_missing_details(harness, payload):
    from approval.write_approval import stage_write
    record = stage_write('memory', payload if isinstance(payload, dict) else {'action': 'add'},
                         summary='Technical summary', origin='foreground')
    if not isinstance(payload, dict):
        # stage_write only accepts a dict; simulate a damaged record, still readable by list_pending.
        path = Path(harness[3]) / 'pending' / 'memory' / f"{record['id']}.json"
        path.write_text(json.dumps({**record, 'payload': payload}), encoding='utf-8')

    row = _waiting_row(harness, record)
    assert row['summary'] == 'Technical summary'
    assert row['changes'] == []
    assert row['changes_incomplete'] is True


def test_waiting_memory_bounds_text_and_operations_without_claiming_a_full_preview(harness):
    from approval.write_approval import stage_write
    for operations in ([{'action': 'add', 'content': 'ν' * 70_000}],
                       [{'action': 'add', 'content': str(i)} for i in range(2100)]):
        record = stage_write('memory', {'action': 'batch', 'target': 'memory', 'operations': operations},
                             summary='Technical summary', origin='foreground')
        row = _waiting_row(harness, record)
        assert row['changes_incomplete'] is True
        assert len(row['changes']) <= 2048
        assert sum(len(c['old']) + len(c['new']) for c in row['changes']) <= 64_000
        if len(operations) > 1:
            assert [c['new'] for c in row['changes']] == [str(i) for i in range(len(row['changes']))]


def test_waiting_memory_uses_the_pin_even_when_hermes_matched_folded_punctuation(harness):
    from approval.write_approval import stage_write
    from tools.memory_tool import _pin_matched_entries, load_on_disk_store

    old = 'Keep Friday’s calls short.'
    _memory_file(harness[3]).write_text(old, encoding='utf-8')
    payload = {'action': 'remove', 'target': 'memory', 'old_text': "Friday's calls"}
    assert _pin_matched_entries(load_on_disk_store(), payload) is None
    record = stage_write('memory', payload, summary='Remove note', origin='background_review')
    row = _waiting_row(harness, record)
    assert not row['changes_incomplete']
    assert row['changes'] == [{'op': 'remove', 'old': old, 'new': ''}]


def test_waiting_memory_shows_a_complete_rewrite_of_a_full_store(harness):
    from approval.write_approval import stage_write
    from tools.memory_tool import _pin_matched_entries, load_on_disk_store
    from tools.memory_tool_store import ENTRY_DELIMITER

    old = [chr(0x4e00 + i) for i in range(550)]
    new = [chr(0x5200 + i) for i in range(550)]
    # A full 2,200-character store, including separators, with the most possible entries.
    old[-1] += 'abc'
    new[-1] += 'def'
    text = ENTRY_DELIMITER.join(old)
    assert len(text) == 2200
    _memory_file(harness[3]).write_text(text, encoding='utf-8')
    payload = {'action': 'batch', 'target': 'memory', 'operations': (
        [{'action': 'remove', 'old_text': entry} for entry in old] +
        [{'action': 'add', 'content': entry} for entry in new]
    )}
    assert _pin_matched_entries(load_on_disk_store(), payload) is None
    record = stage_write('memory', payload, summary='Rewrite memory', origin='background_review')
    row = _waiting_row(harness, record)
    assert not row['changes_incomplete']
    assert row['changes'] == ([{'op': 'remove', 'old': entry, 'new': ''} for entry in old] +
                              [{'op': 'add', 'old': '', 'new': entry} for entry in new])


def test_skill_names_and_gists_remain_usable(harness):
    from approval.write_approval import skill_gist, stage_write
    for action, values, expected in (
        ('create', {'content': '---\nname: weekly-report\ndescription: Summarizes the week.\n---\n'}, 'Summarizes the week.'),
        ('patch', {'file_path': 'SKILL.md', 'old_string': 'Before', 'new_string': 'After'}, "patch 'weekly-report' SKILL.md (+1/-1 lines)"),
    ):
        gist = skill_gist(action, 'weekly-report', **values)
        record = stage_write('skills', {'action': action, 'name': 'weekly-report', **values}, summary=gist, origin='foreground')
        row = _waiting_row(harness, record)
        assert row['name'] == 'weekly-report'
        assert row['summary'] == row['gist'] == gist
        assert expected in row['gist']
        assert 'changes' not in row


def test_waiting_skill_patch_and_batch_offer_plain_details_without_changing_legacy_fields(harness):
    from approval.write_approval import GateDecision
    from tools.skill_manager_tool import skill_manage
    from unittest.mock import patch
    content = '---\nname: weekly-report\ndescription: Summarizes the week.\n---\n'
    with patch('approval.write_approval.evaluate_gate', return_value=GateDecision(stage=True)):
        rewrite = json.loads(skill_manage(action='patch', name='weekly-report', content=content))
        patch_file = json.loads(skill_manage(action='patch', name='weekly-report', file_path='references/a.md', old_string='A', new_string='AA'))
        files = json.loads(skill_manage('', '', operations=[
            {'action': 'write_file', 'name': 'weekly-report', 'file_path': 'references/a.md', 'file_content': 'A'},
            {'action': 'write_file', 'name': 'weekly-report', 'file_path': 'references/b.md', 'file_content': 'B'},
            {'action': 'patch', 'name': 'weekly-report', 'file_path': 'references/a.md', 'old_string': 'A', 'new_string': 'AA'},
        ]))
        skills = json.loads(skill_manage('', '', operations=[
            {'action': 'create', 'name': 'weekly-report', 'content': content},
            {'action': 'create', 'name': 'daily-report', 'content': content.replace('weekly-report', 'daily-report')},
        ]))
    for result, detail in ((rewrite, {'description': 'Summarizes the week.'}),
                           (patch_file, {'description': 'references/a.md'}),
                           (files, {'names': ['weekly-report/references/a.md', 'weekly-report/references/b.md'], 'count': 2, 'files': True}),
                           (skills, {'names': ['weekly-report', 'daily-report'], 'count': 2, 'files': False})):
        assert result['staged'], result
        row = _waiting_row(harness, {'id': result['pending_id']})
        assert row['summary'] == result['gist']
        assert row['skill_review'] == detail


@pytest.mark.parametrize('shape', ['batch', 'mixed', 'remove_file', 'delete'])
def test_waiting_skill_names_the_whole_removal_and_only_lists_other_changes(harness, shape):
    from approval.write_approval import GateDecision
    from tools.skill_manager_tool import skill_manage
    from unittest.mock import patch

    path = 'references/' + '/'.join(['long-folder' * 4] * 3) + '/old.md'
    removal = {'action': 'delete', 'name': 'weekly-report'} if shape == 'delete' else {
        'action': 'remove_file', 'name': 'weekly-report', 'file_path': path}
    operations = [removal]
    if shape == 'mixed':
        operations.append({'action': 'write_file', 'name': 'daily-report', 'file_path': 'references/new.md', 'file_content': 'New info'})
    with patch('approval.write_approval.evaluate_gate', return_value=GateDecision(stage=True)):
        result = json.loads(skill_manage('', '', operations=operations) if shape in ('batch', 'mixed') else skill_manage(**removal))
    assert result['staged'], result
    row = _waiting_row(harness, {'id': result['pending_id']})
    review = row['skill_review']
    assert review['removals'] == ['weekly-report' if shape == 'delete' else 'weekly-report/' + path]
    assert review['names'] == (['daily-report'] if shape == 'mixed' else [])
    assert not row.get('changes_incomplete')


@pytest.mark.parametrize('path', [{}, {'file_path': ' \t'}], ids=['missing', 'blank'])
def test_waiting_file_removal_without_a_path_is_incomplete(harness, path):
    from approval.write_approval import GateDecision
    from tools.skill_manager_tool import skill_manage
    from unittest.mock import patch

    with patch('approval.write_approval.evaluate_gate', return_value=GateDecision(stage=True)):
        result = json.loads(skill_manage(action='remove_file', name='weekly-report', **path))
    assert result['staged'], result
    row = _waiting_row(harness, {'id': result['pending_id']})
    assert (row.get('changes_incomplete'), row['skill_review'].get('removals')) == (True, None)


def test_waiting_skill_removal_budget_never_returns_a_partial_path(harness):
    from approval.write_approval import stage_write
    name = 'weekly-report'
    prefix = 'references/' + ('long-folder/' * 6_000)
    for size in (64_000, 64_001):
        path = prefix[:size - len(name) - 1 - len('/old.md')] + '/old.md'
        rec = stage_write('skills', {'action': 'remove_file', 'name': name, 'file_path': path},
                          summary='Synthetic removal', origin='foreground')
        row = _waiting_row(harness, rec)
        if size == 64_000:
            assert row['skill_review']['removals'] == [name + '/' + path]
            assert not row.get('changes_incomplete')
        else:
            assert row['changes_incomplete'] is True
            assert not row['skill_review'].get('removals')


def _memory_file(home):
    directory = Path(home) / "memories"
    directory.mkdir(parents=True, exist_ok=True)
    return directory / "MEMORY.md"


def _stage_replace(matched, content):
    """A real staged memory write, in the shape Hermes' own memory tool stages (#117952)."""
    from approval import write_approval
    return write_approval.stage_write(
        "memory",
        {"action": "replace", "target": "memory", "old_text": matched, "content": content, "matched_entry": matched},
        summary="Replace 1 entry", origin="foreground",
    )


def _decide(client, record, decision="approve"):
    return client.post(
        "/api/plugins/beacon/mobile/pending-changes/decision",
        json={"subsystem": "memory", "id": record["id"], "decision": decision},
    ).json()


def test_an_approved_memory_replace_applies_and_reports_what_it_overwrote(harness):
    """The phone's Apply runs Hermes' own handler, and Hermes' account of the replaced entry comes back with it."""
    api, client, cfg, home, _ = harness
    memory = _memory_file(home)
    memory.write_text("Prefers short replies.\n§\nKeep Fridays free.\n", encoding="utf-8")
    record = _stage_replace("Keep Fridays free.", "Keep Fridays free for the family.")

    body = _decide(client, record)

    assert body["ok"] is True
    assert body["message"] == ""
    # Hermes' own headline, then the entry a replace overwrote: the approver is the last person who can notice a lost clause.
    assert body["detail"] == "Approved 1 memory write(s)."
    assert body["lines"][0] == "Approved 1 memory write(s)."
    assert any("Overwrote entire entry" in line for line in body["lines"])
    assert any("Keep Fridays free." in line for line in body["lines"][1:])
    # The write landed in the store Hermes reads, and the record it was approved from is gone.
    assert "Keep Fridays free for the family." in memory.read_text(encoding="utf-8")
    assert all(row["id"] != record["id"] for row in body["rows"])


def test_a_refused_memory_apply_returns_the_reason_hermes_gave(harness):
    """A refusal is not "Hermes didn't accept that": Hermes' own reason is what the phone says."""
    api, client, cfg, home, _ = harness
    _memory_file(home).write_text("Prefers short replies.\n", encoding="utf-8")
    record = _stage_replace("Keep Fridays free.", "Keep Fridays free for the family.")

    body = _decide(client, record)

    assert body["ok"] is False
    # Hermes refused because the entry it was pinned to is not in the store any more, and says so in its own words: the card
    # carries the reason, not the pending id Hermes prefixes it with (write_approval_commands.py:106).
    assert body["message"]
    assert not body["message"].startswith(f"{record['id']}: ")
    assert body["message"] == body["lines"][-1]
    assert all(not line.startswith(f"{record['id']}: ") for line in body["lines"])
    assert "Failed:" in body["lines"]
    assert body["detail"] == "Approved 0 memory write(s)."
    # Nothing was written, and the change is still waiting rather than silently dropped.
    assert "Keep Fridays free for the family." not in _memory_file(home).read_text(encoding="utf-8")
    assert any(row["id"] == record["id"] for row in body["rows"])


def test_a_discarded_change_leaves_the_store_alone(harness):
    """Discard is Hermes' own reject: the record goes and the memory it wanted to change does not."""
    api, client, cfg, home, _ = harness
    memory = _memory_file(home)
    memory.write_text("Keep Fridays free.\n", encoding="utf-8")
    record = _stage_replace("Keep Fridays free.", "Keep Fridays free for the family.")

    body = _decide(client, record, decision="discard")

    assert body["ok"] is True
    assert memory.read_text(encoding="utf-8").strip() == "Keep Fridays free."
    assert all(row["id"] != record["id"] for row in body["rows"])


def test_an_answer_keeps_the_entry_and_drops_the_id_hermes_prefixed_it_with(harness):
    """Hermes writes "  <id>: <text>" for every entry a write changed; the card is about the text, so the id is stripped.

    The id is the record's own key (``uuid4().hex[:8]``, approval/write_approval.py:82) and Hermes accepts any 1-64 character
    id, so a line already written without one - or under some other prefix - comes through as it is.
    """
    api = harness[0]
    detail = (
        "Approved 1 memory write(s).\n"
        "Overwrote entire entry (re-add anything you still need):\n"
        "  b3f19c4a: Keep Fridays free.\n"
        "Failed:\n"
        "  b3f19c4a: that entry is not there any more"
    )

    lines = api._pending_lines(detail, "memory")

    assert lines[0] == "Approved 1 memory write(s)."
    assert lines[1] == "Overwrote entire entry (re-add anything you still need):"
    assert lines[2] == "Keep Fridays free."
    assert lines[3] == "Failed:"
    assert lines[4] == "that entry is not there any more"
    assert api._pending_reason(lines) == "that entry is not there any more"


def test_an_answer_is_bounded_once_by_its_line_and_whole_text_limits(harness):
    """One pass holds both bounds: lines at most 400 characters, at most twenty of them, inside 2,400 for the answer."""
    api = harness[0]

    lines = api._pending_lines("\n".join(["x" * 500] * 40), "memory")

    assert lines and all(len(line) <= api.PENDING_LINE_MAX for line in lines)
    assert len(lines) <= api.PENDING_LINES_MAX
    assert sum(len(line) + 1 for line in lines) <= api.PENDING_TEXT_MAX
    # A line that is already short and carries no id is kept whole, so the bound is a bound and not a trim.
    assert api._pending_lines("Keep Fridays free.", "memory") == ["Keep Fridays free."]


def test_two_answers_at_once_reach_hermes_once(harness, monkeypatch):
    """Hermes applies a staged write before it deletes the record, so a second answer in between would count as well."""
    import threading
    import time
    from concurrent.futures import ThreadPoolExecutor
    from fastapi import HTTPException
    from hermes_cli import write_approval_commands
    api, client, cfg, home, _ = harness
    _memory_file(home).write_text("Keep Fridays free.\n", encoding="utf-8")
    record = _stage_replace("Keep Fridays free.", "Keep Fridays free for the family.")
    real, reached = write_approval_commands.handle_pending_subcommand, []

    def slow(*args, **kwargs):
        reached.append(args[1][0])
        time.sleep(0.3)
        return real(*args, **kwargs)

    monkeypatch.setattr(write_approval_commands, "handle_pending_subcommand", slow)
    start = threading.Barrier(2)

    def answer(decision):
        start.wait()
        try:
            return api._decide_change("default", "memory", record["id"], decision)["ok"]
        except HTTPException as refused:
            return refused.status_code

    with ThreadPoolExecutor(2) as pool:
        answers = list(pool.map(answer, ("approve", "discard")))

    assert len(reached) == 1
    assert sorted(answers, key=str) == [404, True]
