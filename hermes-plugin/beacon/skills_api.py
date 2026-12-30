"""Profile-scoped installed skill requirements and revision-checked native edits."""
import asyncio
import hashlib
import json
import logging
from pathlib import Path
from fastapi import APIRouter, HTTPException, Request

MAX_BYTES = 512 * 1024


def requirements(frontmatter, env_snapshot):
    from agent.skill_utils import skill_matches_platform, skill_matches_environment
    from tools.skills_tool_setup import _get_required_environment_variables, _is_env_var_persisted
    from hermes_platform import declaration
    from hermes_platform.resolver.availability import availability
    notes, secrets = [], {}
    if not skill_matches_platform(frontmatter):
        notes.append('Host platform does not match: ' + str(frontmatter.get('platforms')))
    if not skill_matches_environment(frontmatter):
        notes.append('Not offered in this environment: ' + str(frontmatter.get('environments')))
    apps = frontmatter.get('requires_apps') or []
    for name in apps if isinstance(apps, list) else [apps]:
        decl = declaration.lookup(str(name).strip())
        state = availability(decl) if decl is not None and decl.app is not None else None
        if state is None:
            notes.append(f'App {name}: no registered host setup')
        elif not state.offerable:
            notes.append(f'App {name}: {state.state.replace("_", " ")}' + (f'; needs version {state.min_version}' if state.min_version else ''))
    for entry in _get_required_environment_variables(frontmatter):
        if not entry.get('optional') and not _is_env_var_persisted(entry['name'], env_snapshot):
            note = f"Set {entry['name']} in this profile’s host secrets"
            if entry.get('required_for'):
                note += f" for {entry['required_for']}"
            if entry.get('help'):
                note += '. ' + entry['help']
            notes.append(note)
            # The phone says it in its own language from these; the sentence stays for an older app and for a call.
            secrets[note] = {'name': entry['name'], 'note': '. '.join(filter(None, (entry.get('required_for'), entry.get('help'))))}
    return notes, secrets


MAX_NAME = 120


def _count(value):
    return int(value) if isinstance(value, int) and 0 <= value < 2 ** 31 else 0


def _stamp(value):
    """An ISO timestamp Hermes wrote, bounded; None when it wrote none, so the phone never invents a date."""
    return value[:40] if isinstance(value, str) and value.strip() else None


def activity(record, locked=False):
    """One skill's own record, read from Hermes' usage sidecar and narrowed to what the phone shows.

    ``tools/skill_usage.py:353`` is the record (``use_count``, ``view_count``, ``patch_count``,
    ``last_used_at``, ``last_patched_at``, ``created_at``, ``created_by``, ``state``, ``pinned``); ``locked``
    is the same record's (:601) flag. Nothing here is derived: the counters, the lifecycle word and both
    switches are Hermes' own, so the page can show them without a second read.
    """
    record = record if isinstance(record, dict) else {}
    state = record.get('state')
    return {
        'uses': _count(record.get('use_count')), 'views': _count(record.get('view_count')),
        'patches': _count(record.get('patch_count')),
        'last_used_at': _stamp(record.get('last_used_at')), 'last_patched_at': _stamp(record.get('last_patched_at')),
        'created_at': _stamp(record.get('created_at')),
        'created_by': (record.get('created_by') if isinstance(record.get('created_by'), str) else '')[:16],
        'state': (state if isinstance(state, str) and state in ('active', 'stale', 'archived') else 'active'),
        'pinned': record.get('pinned') is True, 'locked': bool(locked) or record.get('locked') is True,
    }


def usage_records():
    """Hermes' whole usage map, its locked directory names, and one origin word per skill (idea 373).

    ``provenance`` reads the three name sets once and checks the selected catalogue tier for local collisions. Asking
    ``tools.skill_usage.provenance`` per skill instead rereads the bundled manifest, the hub lock and the suppressed
    list each time, and for every agent-made skill walks every SKILL.md (``skill_usage.py:714-719``): about 1,800 opens
    for sixty skills, on a route a call's skills tool also reads (``voice_context.py:617``), where tools must answer at
    once. An older Hermes without these helpers reads as empty, which the page draws as no mark.
    """
    from tools import skill_usage
    try:
        usage = skill_usage.load_usage()
        locked = set(skill_usage.locked_skill_names())
    except Exception:
        usage, locked = {}, set()
    return usage, locked, _provenance(skill_usage)


def _provenance(skill_usage):
    """The origin of the selected catalogue entry, with three set reads for the whole list."""
    try:
        bundled = set(skill_usage._read_bundled_names())
        hub = set(skill_usage._read_hub_installed_names())
        external = set(skill_usage._external_skill_names()) - bundled - hub
    except Exception:
        return lambda name, local: ''

    def label(name, local):
        if name in hub: return 'hub'
        if name in bundled: return 'bundled'
        if name in external and not local: return 'external'
        return 'agent'

    return label


def inventory(root):
    from agent.skill_utils import ESSENTIAL_SKILLS, TIER_LOCAL, is_disabled_entry
    from hermes_cli.config import load_config
    from hermes_cli.skills_config import get_disabled_skills
    from tools import skills_tool as native
    disabled = get_disabled_skills(load_config())
    env = native.load_env()
    usage, locked, provenance = usage_records()
    rows, warnings = [], []
    for skill in native._skill_catalog(skip_disabled=True, include_hidden=True):
        name = skill['load_name']
        if not name:
            continue
        path = skill['path']
        try:
            frontmatter, _ = native._parse_frontmatter(native._read_skill_text(path)[:4000])
            needs, secrets = requirements(frontmatter, env)
            rows.append({'name': name, 'description': skill['description'] or '',
                         'category': skill['category'], 'enabled': not is_disabled_entry(skill, disabled),
                         'essential': skill['name'] in ESSENTIAL_SKILLS, 'requirements': needs, 'missing_secrets': secrets,
                         # Where the skill came from, in Hermes' own four words; the page draws the mark from it (373).
                         'provenance': provenance(skill['name'], skill['tier'] == TIER_LOCAL),
                         # Locks are keyed by the skill's directory, not its frontmatter name (skills.py:409).
                         'usage': activity(usage.get(name), path.parent.name in locked),
                         'readiness': 'setup_needed' if needs else 'requirements_met'})
        except Exception:
            warnings.append(f'Could not inspect skill {path.parent.name}; check its SKILL.md on the host.')
    return {'items': rows, 'warnings': warnings}


def add_changes(result, connect, owner, profile):
    """Idea 375: give each skill the lines its newest kept patch added, so the phone opens the skill there.

    Hermes' usage record counts patches and keeps no diff (skill_usage.py ``bump_patch``), so this comes from the plugin's own
    learning lines. A newest line without one (a full rewrite, a new skill) says nothing rather than pointing at an older change.
    """
    try:
        with connect() as conn:
            rows = conn.execute("SELECT detail FROM session_notes WHERE owner=? AND profile=? AND kind='skill' AND detail!='' "
                                'ORDER BY at DESC,id DESC LIMIT 200', (owner, profile)).fetchall()
        newest = {}
        for row in rows:
            detail = json.loads(row['detail'])
            # learning.details compared the whole texts; old and new are cut here. One still waiting is not in the skill, so the phone shows nothing.
            newest.setdefault(detail.get('name'), detail.get('added') or '')
        for item in result['items']:
            item['changed'] = newest.get(item['name'], '')
    except Exception:
        # A side record must never fail the skills list.
        logging.debug('Beacon skill changes unavailable', exc_info=True)
    return result


def _read_document(name, path, edit_name):
    with path.open('rb') as source:
        raw = source.read(MAX_BYTES + 1)
    if len(raw) > MAX_BYTES:
        raise HTTPException(413, 'Skill is too large for the phone editor')
    try:
        content = raw.decode('utf-8-sig').replace('\r\n', '\n')
    except UnicodeDecodeError:
        raise HTTPException(409, 'Skill instructions have invalid text encoding; repair them on the computer') from None
    return {'name': name, 'content': content, 'revision': hashlib.sha256(raw).hexdigest(), 'edit_name': edit_name}


def set_pinned(root, payload):
    """Pin keeps the curator from tidying a skill away: the same record ``/curator pin <name>`` writes.

    Hermes gates the command itself on ``is_agent_created`` (hermes_cli/curator.py:229), so a bundled or
    hub-installed skill is refused here in Hermes' own words instead of recording a pin nothing honours.
    """
    from tools import skill_usage
    name, pinned = payload.get('name'), payload.get('pinned')
    if not isinstance(name, str) or not name.strip() or len(name) > MAX_NAME or not isinstance(pinned, bool):
        raise HTTPException(400, 'Choose a skill and whether to pin it')
    if not skill_usage.is_agent_created(name):
        raise HTTPException(409, 'Only skills Hermes made can be pinned')
    if not skill_usage.set_pinned(name, pinned):
        raise HTTPException(409, 'Hermes did not keep this pin')
    return {'ok': True, 'name': name, 'pinned': pinned}


def restore(root, payload):
    from tools.skill_manager_tool import _skill_mutation_lock, _validate_name
    from tools import skill_usage
    from hermes_cli.web_routers.skills import _clear_skills_prompt_cache
    name = payload.get('name') if isinstance(payload, dict) else None
    # Hermes' own validator (tools/skill_manager_tool.py:124, 64-char cap at :106) decides the name and its
    # reason travels to the phone unchanged; the route adds no rule of its own and never accepts a path.
    reason = _validate_name(name if isinstance(name, str) else None)
    if reason:
        raise HTTPException(400, reason)
    with _skill_mutation_lock(name):
        ok, message = skill_usage.restore_skill(name)
    if not ok:
        text = str(message).casefold()
        if 'no archive directory' in text or 'not found' in text:
            raise HTTPException(404, 'skill_restore_not_found')
        if any(token in text for token in ('already exists', 'now hub-installed', 'now bundled', 'restore would shadow')):
            raise HTTPException(409, 'skill_restore_collision')
        # Refusals answer in code-class words on purpose: Hermes' own text can name host paths (skill_usage.py:706).
        raise HTTPException(400, 'skill_restore_refused')
    _clear_skills_prompt_cache()
    return {'ok': True, 'name': name, 'state': 'active'}


def document(root, name):
    from tools.skill_manager_tool import _find_skill, _validate_name
    from tools import skills_tool as native
    # Every segment is a native identifier: a category folder may precede the name, but '..', backslashes and rooted paths never pass.
    if not isinstance(name, str) or not name or any(_validate_name(part) for part in name.split('/')):
        raise HTTPException(400, 'Choose a valid skill name')
    catalog = native._skill_catalog(skip_disabled=True, include_hidden=True)
    skill = next((entry for entry in catalog if entry['load_name'] == name), None)
    if skill:
        path = skill['path']
    else:
        if any(entry['status'] == 'ambiguous' and name in (entry['name'], entry['relative_path'], entry['path'].parent.name)
               for entry in catalog):
            raise HTTPException(409, 'More than one skill has that name. Choose its qualified name.')
        found = _find_skill(name)
        if not found:
            raise HTTPException(404, 'Skill not found in this profile')
        path = found['path'] / 'SKILL.md'
    try:
        edit_name = path.parent.relative_to(native._skills_dir()).as_posix()
    except ValueError:
        edit_name = path.parent.name
    editable = _find_skill(edit_name)
    if not editable or editable['path'].resolve() != path.parent.resolve():
        edit_name = None
    return _read_document(name, path, edit_name)


def update(root, payload):
    from tools.skill_manager_tool import _edit_skill, _skill_mutation_lock
    from hermes_cli.web_routers.skills import _clear_skills_prompt_cache
    name, content, revision = payload.get('name'), payload.get('content'), payload.get('revision')
    original = document(root, name) # validate and resolve the native lock key
    if not isinstance(content, str) or not content.strip() or len(content.encode('utf-8')) > MAX_BYTES or not isinstance(revision, str):
        raise HTTPException(400, 'Nonempty instructions and the original revision are required')
    with _skill_mutation_lock(original['edit_name'] or name):
        current = document(root, name)
        if current['revision'] != revision:
            raise HTTPException(409, 'Skill changed elsewhere. Keep your draft, reload and merge before saving.')
        if not current['edit_name']:
            raise HTTPException(409, 'Another installed skill shadows this directory. Adjust it on the host after resolving the duplicate name.')
        result = _edit_skill(current['edit_name'], content.replace('\r\n', '\n'))
        if not result.get('success'):
            raise HTTPException(400, result.get('error', 'Hermes rejected the skill instructions'))
        _clear_skills_prompt_cache()
        # Editing the frontmatter may change the alias that resolved before the write.
        written = result.get('path')
        saved = _read_document(name, Path(written) / 'SKILL.md', current['edit_name']) if written else document(root, name)
        return {'success': True, 'document': saved}


def build_router(identity, read_body, scoped, connect):
    router = APIRouter()

    @router.get('/skills')
    async def list_skills(request: Request):
        owner, _, profile, _ = await asyncio.to_thread(identity, request)
        rows = await asyncio.to_thread(scoped, profile, inventory)
        # Read outside the profile scope: the plugin's own store is not the profile's.
        return await asyncio.to_thread(add_changes, rows, connect, owner, profile)

    @router.get('/skills/content')
    async def read(request: Request, name: str):
        _, _, profile, _ = await asyncio.to_thread(identity, request)
        return await asyncio.to_thread(scoped, profile, lambda root: document(root, name))

    @router.put('/skills/content')
    async def write(request: Request):
        _, _, profile, _ = await asyncio.to_thread(identity, request)
        payload = await read_body(request, limit=MAX_BYTES * 2)
        return await asyncio.to_thread(scoped, profile, lambda root: update(root, payload))

    @router.put('/skills/pin')
    async def pin(request: Request):
        _, _, profile, _ = await asyncio.to_thread(identity, request)
        payload = await read_body(request, limit=4096)
        return await asyncio.to_thread(scoped, profile, lambda root: set_pinned(root, payload))

    @router.post('/learning/restore')
    async def restore_learned(request: Request):
        _, _, profile, _ = await asyncio.to_thread(identity, request)
        payload = await read_body(request, limit=4096)
        return await asyncio.to_thread(scoped, profile, lambda root: restore(root, payload))

    return router
