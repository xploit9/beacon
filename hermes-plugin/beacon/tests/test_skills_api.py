import json
import os
import sqlite3
import importlib.util
from pathlib import Path
import pytest
from fastapi import HTTPException

spec = importlib.util.spec_from_file_location('beacon_skills_test', Path(__file__).resolve().parents[1] / 'skills_api.py')
api = importlib.util.module_from_spec(spec)
spec.loader.exec_module(api)


@pytest.fixture
def native_home(tmp_path, monkeypatch):
    native = Path(os.environ.get('HERMES_AGENT_SOURCE') or Path.home()/'AppData'/'Local'/'hermes'/'hermes-agent')
    if not native.is_dir():
        pytest.skip('Installed native Hermes source required')
    monkeypatch.syspath_prepend(str(native))
    monkeypatch.setenv('HERMES_HOME', str(tmp_path))
    (tmp_path / 'skills').mkdir()
    (tmp_path / 'config.yaml').write_text('skills:\n  disabled: [mail]\n', encoding='utf-8')
    from tools import skills_tool, skill_manager_tool
    for module in (skills_tool, skill_manager_tool):
        if hasattr(module, 'HERMES_HOME'):
            monkeypatch.setattr(module, 'HERMES_HOME', tmp_path)
        if hasattr(module, 'SKILLS_DIR'):
            monkeypatch.setattr(module, 'SKILLS_DIR', tmp_path / 'skills')
    yield tmp_path


def create(root, name='mail', extra=''):
    directory = root / 'skills' / name
    directory.mkdir()
    content = f'---\nname: {name}\ndescription: Read work mail\n{extra}---\nSign in first.\n'
    (directory / 'SKILL.md').write_text(content, encoding='utf-8')
    return directory / 'SKILL.md'


def test_two_distinct_same_tier_skills_use_qualified_load_names(native_home):
    for area in ('ops', 'sales'):
        path = native_home / 'skills' / area / 'agenda' / 'SKILL.md'
        path.parent.mkdir(parents=True)
        path.write_text(f'---\nname: agenda\n---\nThe {area} agenda.\n', encoding='utf-8')
    assert {row['name'] for row in api.inventory(native_home)['items']} >= {'ops/agenda', 'sales/agenda'}
    assert api.document(native_home, 'ops/agenda')['content'].endswith('The ops agenda.\n')
    assert api.document(native_home, 'sales/agenda')['content'].endswith('The sales agenda.\n')
    with pytest.raises(HTTPException) as error:
        api.document(native_home, 'agenda')
    assert error.value.status_code == 409


def test_local_skill_provenance_wins_over_a_mounted_copy(native_home, monkeypatch):
    from agent import skill_utils
    from tools import skill_usage
    create(native_home, 'inbox-review')
    mount = native_home / 'mounted-skills'
    for name in ('inbox-review', 'mounted-only'):
        path = mount / name / 'SKILL.md'
        path.parent.mkdir(parents=True)
        path.write_text(f'---\nname: {name}\n---\nMounted instructions.\n', encoding='utf-8')
    monkeypatch.setattr(skill_utils, 'get_external_skills_dirs', lambda: [mount])
    monkeypatch.setattr(skill_usage, '_external_skill_names', lambda: {'inbox-review', 'mounted-only'})
    origins = {row['name']: row['provenance'] for row in api.inventory(native_home)['items']}
    assert origins['inbox-review'] == 'agent'
    assert origins['mounted-only'] == 'external'


def test_inventory_includes_disabled_incompatible_skills_and_names_missing_secret(native_home):
    create(native_home, extra='platforms: [not-a-real-os]\nrequired_environment_variables:\n  - name: BEACON_TEST_MISSING_SECRET\n    required_for: work mail\n')
    rows = api.inventory(native_home)['items']
    row = next(row for row in rows if row['name'] == 'mail')
    assert not row['enabled']
    assert row['readiness'] == 'setup_needed'
    assert any('not-a-real-os' in note for note in row['requirements'])
    sentence = next(note for note in row['requirements'] if 'BEACON_TEST_MISSING_SECRET' in note)
    assert row['missing_secrets'] == {sentence: {'name': 'BEACON_TEST_MISSING_SECRET', 'note': 'work mail'}}
    assert 'content' not in row


def test_skill_search_contracts_keep_project_quarantine(native_home, monkeypatch):
    from agent import skill_utils
    create(native_home)
    project = native_home / 'project-skills'
    project.mkdir()
    hidden = project / 'hidden'
    hidden.mkdir()
    (hidden / 'SKILL.md').write_text('---\nname: hidden\ndescription: Quarantined\n---\nBody', encoding='utf-8')
    # Project files must pass through Hermes' quarantine iterator.
    calls = []
    monkeypatch.setattr(skill_utils, 'iter_project_skill_files', lambda directory: calls.append(directory) or iter(()))
    monkeypatch.setattr(skill_utils, 'get_project_skills_dirs', lambda: [project])
    monkeypatch.setattr(skill_utils, 'get_all_skills_dirs', lambda: [native_home / 'skills'])
    rows = api.inventory(native_home)['items']
    assert [row['name'] for row in rows] == ['mail']
    assert calls == [project]
    # Exercise the fallback lookup too; the manager may not index a project's alias.
    from tools import skill_manager_tool
    original = skill_manager_tool._find_skill
    monkeypatch.setattr(skill_manager_tool, '_find_skill', lambda name: None if name == 'missing' else original(name))
    with pytest.raises(HTTPException) as error:
        api.document(native_home, 'missing')
    assert error.value.status_code == 404
    assert calls and set(calls) == {project}


def test_alias_lookup_skips_unreadable_skill(native_home, monkeypatch):
    from tools import skill_manager_tool, skills_tool
    broken = native_home / 'skills' / 'broken' / 'SKILL.md'
    alias_dir = native_home / 'skills' / 'alias'
    alias_file = alias_dir / 'SKILL.md'
    broken.parent.mkdir();alias_dir.mkdir()
    alias_file.write_text('---\nname: mail-alias\n---\nAlias body\n', encoding='utf-8')
    monkeypatch.setattr(skill_manager_tool, '_find_skill', lambda name: None)
    monkeypatch.setattr(skill_manager_tool, '_validate_name', lambda name: None)
    monkeypatch.setattr(skills_tool, '_read_skill_text', lambda path: (_ for _ in ()).throw(OSError()) if path == broken else '---\nname: mail-alias\n---\nAlias body')
    monkeypatch.setattr(skills_tool, '_parse_frontmatter', lambda text: ({'name': 'mail-alias'}, 'Alias body'))

    result = api.document(native_home, 'mail-alias')

    assert result['name'] == 'mail-alias' and result['content'].endswith('Alias body\n')


def test_native_edit_validates_and_revision_preserves_concurrent_write(native_home):
    path = create(native_home)
    before = api.document(native_home, 'mail')
    path.write_text(before['content'] + 'Concurrent host edit.\n', encoding='utf-8')
    concurrent = path.read_bytes()
    with pytest.raises(HTTPException) as error:
        api.update(native_home, {'name': 'mail', 'content': before['content'], 'revision': before['revision']})
    assert error.value.status_code == 409
    assert path.read_bytes() == concurrent
    current = api.document(native_home, 'mail')
    with pytest.raises(HTTPException) as error:
        api.update(native_home, {'name': 'mail', 'content': 'Invalid frontmatter', 'revision': current['revision']})
    assert error.value.status_code == 400
    assert path.read_bytes() == concurrent
    result = api.update(native_home, {'name': 'mail', 'content': current['content'] + 'مرحبا\n', 'revision': current['revision']})
    assert result['success']
    assert result['document']['content'].endswith('مرحبا\n')
    assert result['document']['revision'] != current['revision']
    path.write_text(result['document']['content'].replace('name: mail', 'name: mail-alias'), encoding='utf-8')
    alias = api.document(native_home, 'mail-alias')
    assert alias['edit_name'] == 'mail'
    assert api.update(native_home, {'name': 'mail-alias', 'content': alias['content'] + 'Alias edit.\n', 'revision': alias['revision']})['success']


def test_skill_alias_rename_returns_the_document_hermes_just_wrote(native_home):
    path = create(native_home)
    path.write_text(path.read_text(encoding='utf-8').replace('name: mail\n', 'name: old-alias\n'), encoding='utf-8')
    before = api.document(native_home, 'old-alias')
    edited = before['content'].replace('name: old-alias\n', 'name: new-alias\n')

    result = api.update(native_home, {'name': 'old-alias', 'content': edited, 'revision': before['revision']})

    current = api.document(native_home, 'new-alias')
    assert result['success']
    assert result['document'] == {**current, 'name': 'old-alias'}
    assert current['content'] == edited
    assert current['revision'] != before['revision']


def test_skill_save_reads_saved_name_when_native_write_reports_no_path(native_home, monkeypatch):
    from tools import skill_manager_tool

    create(native_home)
    previous = api.document(native_home, 'mail')
    edited = previous['content'] + 'Use the fixture mailbox.\n'
    native_edit = skill_manager_tool._edit_skill

    def edit_without_path(name, content):
        result = native_edit(name, content)
        result.pop('path', None)
        return result

    monkeypatch.setattr(skill_manager_tool, '_edit_skill', edit_without_path)
    result = api.update(native_home, {'name': 'mail', 'content': edited, 'revision': previous['revision']})

    assert result['success']
    assert result['document'] == api.document(native_home, 'mail')
    assert result['document']['content'] == edited
    assert result['document']['revision'] != previous['revision']


def test_native_toggles_persist_and_essential_skill_cannot_report_disabled(native_home):
    import asyncio
    create(native_home, 'hermes-agent')
    create(native_home)
    row = next(row for row in api.inventory(native_home)['items'] if row['name'] == 'hermes-agent')
    assert row['essential'] and row['enabled']
    from hermes_cli.skills_config import save_disabled_skills
    from hermes_cli.config import load_config
    save_disabled_skills(load_config(), {'hermes-agent', 'mail'})
    assert next(row for row in api.inventory(native_home)['items'] if row['name'] == 'hermes-agent')['enabled']
    from hermes_cli.web_models import SkillToggle
    from hermes_cli.web_routers.skills import toggle_skill
    asyncio.run(toggle_skill(SkillToggle(name='mail', enabled=True)))
    assert next(row for row in api.inventory(native_home)['items'] if row['name'] == 'mail')['enabled']
    asyncio.run(toggle_skill(SkillToggle(name='mail', enabled=False)))
    assert not next(row for row in api.inventory(native_home)['items'] if row['name'] == 'mail')['enabled']
    asyncio.run(toggle_skill(SkillToggle(name='hermes-agent', enabled=False)))
    assert next(row for row in api.inventory(native_home)['items'] if row['name'] == 'hermes-agent')['enabled']


from test_mobile import harness


def test_router_rejects_foreign_owner_and_profile(harness, native_home):
    host, client, _, _, app = harness
    app.include_router(api.build_router(host.identity, host.body, lambda profile, fn: fn(native_home), lambda: sqlite3.connect(':memory:')), prefix='/api/plugins/beacon/mobile')
    create(native_home)
    url = '/api/plugins/beacon/mobile/skills'
    assert client.get(url).status_code == 200
    assert client.get(url + '/content?name=mail').status_code == 200
    client.headers['x-fixture-owner'] = 'foreign'
    assert client.get(url).status_code == 403
    assert client.put(url + '/content', json={}).status_code == 403
    client.headers['x-fixture-owner'] = 'owner'
    assert client.get(url + '?profile=foreign').status_code == 403
    del client.headers['x-fixture-owner']
    assert client.get(url).status_code == 401


@pytest.mark.parametrize('content, status', [(b'x' * (api.MAX_BYTES + 1), 413), (b'\xff\xfeinvalid', 409)], ids=['oversized', 'invalid-text'])
def test_uneditable_skill_content_is_bounded_and_actionable(native_home, content, status):
    path = create(native_home)
    path.write_bytes(content)
    with pytest.raises(HTTPException) as error:
        api.document(native_home, 'mail')
    assert error.value.status_code == status
    assert path.read_bytes() == content


# Strix 1c4f37e 0016: the whole name is checked.
FOREIGN_SKILL = '---\nname: payroll\ndescription: d\n---\n'


@pytest.mark.parametrize('name', ['../work/skills/payroll', '..\\work\\skills\\payroll', '/work/skills/payroll',
                                  'C:/work/skills/payroll', 'tools/../../work/skills/payroll', 'tools//mail',
                                  '.', '..', 'mail/', ''])
def test_a_skill_name_cannot_leave_the_profiles_skills_folder(native_home, monkeypatch, name):
    create(native_home)
    foreign = native_home / 'work' / 'skills' / 'payroll' / 'SKILL.md'
    foreign.parent.mkdir(parents=True)
    foreign.write_text(FOREIGN_SKILL + 'WORK-PROFILE-SECRET\n', encoding='utf-8')
    before = foreign.read_bytes()
    from tools import skill_manager_tool
    # The worst native lookup joins the name onto the skills folder; the name check must stop the request first.
    monkeypatch.setattr(skill_manager_tool, '_find_skill', lambda value: {'path': (native_home / 'skills' / value).resolve()})
    with pytest.raises(HTTPException) as error:
        api.document(native_home, name)
    assert error.value.status_code == 400
    with pytest.raises(HTTPException) as error:
        api.update(native_home, {'name': name, 'content': FOREIGN_SKILL + 'HIJACKED\n', 'revision': 'x'})
    assert error.value.status_code == 400
    assert foreign.read_bytes() == before


def test_a_category_folder_may_precede_the_skill_name(native_home):
    nested = native_home / 'skills' / 'tools' / 'mail'
    nested.mkdir(parents=True)
    (nested / 'SKILL.md').write_text('---\nname: mail\ndescription: Read work mail\n---\nSign in first.\n', encoding='utf-8')
    result = api.document(native_home, 'tools/mail')
    assert result['name'] == 'tools/mail' and result['edit_name'] == 'tools/mail' and result['content'].endswith('Sign in first.\n')


# --- Idea 375/376: the usage sidecar Hermes already keeps (tools/skill_usage.py), read not invented ---
def test_inventory_carries_hermes_own_usage_state_and_figures(native_home):
    import json
    create(native_home)
    (native_home / 'skills' / '.usage.json').write_text(json.dumps({'mail': {
        'use_count': 12, 'view_count': 3, 'patch_count': 2,
        'last_used_at': '2026-12-14T10:00:00+00:00', 'last_patched_at': '2026-12-13T09:00:00+00:00',
        'created_at': '2026-12-01T08:00:00+00:00', 'created_by': 'agent', 'state': 'stale', 'pinned': True}}),
        encoding='utf-8')
    row = next(row for row in api.inventory(native_home)['items'] if row['name'] == 'mail')
    assert row['usage'] == {'uses': 12, 'views': 3, 'patches': 2, 'last_used_at': '2026-12-14T10:00:00+00:00',
                            'last_patched_at': '2026-12-13T09:00:00+00:00', 'created_at': '2026-12-01T08:00:00+00:00',
                            'created_by': 'agent', 'state': 'stale', 'pinned': True, 'locked': False}


def test_a_skill_without_a_record_reads_quiet_and_invents_no_date(native_home):
    create(native_home)
    usage = next(row for row in api.inventory(native_home)['items'] if row['name'] == 'mail')['usage']
    assert usage['uses'] == 0 and usage['state'] == 'active' and usage['pinned'] is False
    assert usage['last_used_at'] is None and usage['created_at'] is None and usage['created_by'] == ''


def test_provenance_is_built_once_per_list_and_labels_every_kind(native_home, monkeypatch):
    """One read of the bundled manifest, the hub lock and the external dirs for the whole list, not three per skill.

    Hermes' own ``/api/skills`` classifies from those three sets (web_routers/skills.py:379-388) precisely because asking
    ``skill_usage.provenance`` per skill rereads the manifest and, for every agent-made skill, walks every SKILL.md: about
    1,800 opens for sixty skills, on a route a call's skills tool also reads. The order is hub > bundled > external > agent,
    so a name in two sets reads as the stronger one.
    """
    from agent import skill_utils
    from tools import skill_usage
    reads = []
    monkeypatch.setattr(skill_usage, '_read_bundled_names', lambda: reads.append('bundled') or {'mail', 'hermes-agent'})
    monkeypatch.setattr(skill_usage, '_read_hub_installed_names', lambda: reads.append('hub') or {'weekly-review'})
    monkeypatch.setattr(skill_usage, '_external_skill_names', lambda: reads.append('external') or {'mounted-skill', 'mail'})
    for name in ('mail', 'weekly-review', 'inbox-triage'):
        create(native_home, name=name)
    mounted = native_home / 'mount'
    path = mounted / 'mounted-skill' / 'SKILL.md'
    path.parent.mkdir(parents=True)
    path.write_text('---\nname: mounted-skill\n---\nMounted instructions.\n', encoding='utf-8')
    monkeypatch.setattr(skill_utils, 'get_external_skills_dirs', lambda: [mounted])

    rows = api.inventory(native_home)['items']
    labels = {row['name']: row['provenance'] for row in rows}

    assert labels['mail'] == 'bundled'
    assert labels['weekly-review'] == 'hub'
    assert labels['mounted-skill'] == 'external'
    assert labels['inbox-triage'] == 'agent'
    assert sorted(reads) == ['bundled', 'external', 'hub'], f'each name set is read once for the whole list, not per skill: {reads}'


def test_an_older_hermes_without_the_name_sets_reads_as_no_mark(native_home, monkeypatch):
    """A Hermes with no set-based helpers classifies nothing rather than failing the page that lists the skills."""
    from tools import skill_usage
    for missing in ('_read_bundled_names', '_read_hub_installed_names', '_external_skill_names'):
        monkeypatch.delattr(skill_usage, missing, raising=False)
    create(native_home)

    row = next(row for row in api.inventory(native_home)['items'] if row['name'] == 'mail')

    assert row['provenance'] == ''


def test_pin_records_hermes_own_flag_and_refuses_a_bundled_skill(native_home, monkeypatch):
    create(native_home)
    assert api.set_pinned(native_home, {'name': 'mail', 'pinned': True}) == {'ok': True, 'name': 'mail', 'pinned': True}
    from tools import skill_usage
    assert skill_usage.get_record('mail')['pinned'] is True
    # Hermes' own command gates on is_agent_created (hermes_cli/curator.py:229); the phone route does too.
    monkeypatch.setattr(skill_usage, 'is_bundled', lambda name: True)
    with pytest.raises(HTTPException) as error:
        api.set_pinned(native_home, {'name': 'mail', 'pinned': False})
    assert error.value.status_code == 409 and 'Hermes made' in error.value.detail
    assert skill_usage.get_record('mail')['pinned'] is True


@pytest.mark.parametrize('payload', [{}, {'name': ''}, {'name': 'mail'}, {'name': 'mail', 'pinned': 'yes'}, {'name': 'x' * 400, 'pinned': True}])
def test_a_pin_needs_a_skill_and_a_choice(native_home, payload):
    create(native_home)
    with pytest.raises(HTTPException) as error:
        api.set_pinned(native_home, payload)
    assert error.value.status_code == 400


def test_each_skill_carries_the_text_its_newest_kept_patch_put_in(tmp_path):
    """Row 375: the phone opens a changed skill at what the newest patch added, approved ones too, never at a line it only quoted."""
    def connect():
        db = sqlite3.connect(tmp_path / 'notes.sqlite')
        db.row_factory = sqlite3.Row
        return db

    with connect() as db:
        db.execute('CREATE TABLE session_notes(owner TEXT,profile TEXT,session TEXT,id TEXT,kind TEXT,text TEXT,at REAL,detail TEXT)')
        notes = [('owner', 'mail', 1, {'name': 'mail', 'added': 'Old advice'}),
                 ('owner', 'mail', 2, {'name': 'mail', 'added': 'Check the label first'}),
                 ('owner', 'agenda', 3, {'name': 'agenda', 'added': 'Older patch'}),
                 ('owner', 'agenda', 4, {'name': 'agenda', 'action': 'edit'}),
                 ('owner', 'ledger', 5, {'name': 'ledger', 'added': 'Approved with Apply', 'pending_id': 'p1'}),
                 ('owner', 'notes', 6, {'name': 'notes', 'new': 'Kept before the added lines were'}),
                 ('other', 'travel', 7, {'name': 'travel', 'added': 'Someone else'})]
        for index, (owner, name, at, detail) in enumerate(notes):
            db.execute('INSERT INTO session_notes VALUES(?,?,?,?,?,?,?,?)', (owner, 'default', 's', str(index), 'skill', name, at, json.dumps(detail)))
    rows = {'items': [{'name': name} for name in ('mail', 'agenda', 'ledger', 'notes', 'travel')], 'warnings': []}
    changed = {row['name']: row['changed'] for row in api.add_changes(rows, connect, 'owner', 'default')['items']}
    assert changed == {'mail': 'Check the label first', 'agenda': '', 'ledger': 'Approved with Apply', 'notes': '', 'travel': ''}


def test_a_missing_note_store_leaves_the_skills_list_as_it_was():
    def connect():
        raise sqlite3.OperationalError('no store')

    rows = {'items': [{'name': 'mail'}], 'warnings': []}
    assert api.add_changes(rows, connect, 'owner', 'default') == {'items': [{'name': 'mail'}], 'warnings': []}
