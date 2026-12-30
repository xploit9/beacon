import base64
import json
import logging
import os
from pathlib import Path
import sqlite3
import sys
import time
from types import ModuleType

import pytest

from test_mobile import harness


RESTORE = '/api/plugins/beacon/mobile/learning/restore'
SKILLS = '/api/plugins/beacon/mobile/skills'
SKILL_NAME = 'learned-review'


@pytest.fixture
def native_home(tmp_path, monkeypatch):
    source = Path(os.environ.get('HERMES_AGENT_SOURCE') or Path.home() / 'AppData' / 'Local' / 'hermes' / 'hermes-agent')
    if not source.is_dir():
        pytest.skip('Installed native Hermes source required')
    monkeypatch.syspath_prepend(str(source))
    monkeypatch.setenv('HERMES_HOME', str(tmp_path))
    (tmp_path / 'skills').mkdir(exist_ok=True)
    (tmp_path / 'config.yaml').write_text('skills:\n  disabled: []\n', encoding='utf-8')
    gateway = ModuleType('tui_gateway')
    gateway.__path__ = []
    gateway.server = sys.modules['tui_gateway'].server
    policy = ModuleType('tui_gateway.launch_profile_policy')
    policy.activate_multi_profile_hosting = lambda: None
    policy.launch_secret_scope = lambda home: {}
    monkeypatch.setitem(sys.modules, 'tui_gateway', gateway)
    monkeypatch.setitem(sys.modules, 'tui_gateway.launch_profile_policy', policy)
    from tools import skill_manager_tool, skills_tool
    for module in (skills_tool, skill_manager_tool):
        if hasattr(module, 'HERMES_HOME'):
            monkeypatch.setattr(module, 'HERMES_HOME', tmp_path)
        if hasattr(module, 'SKILLS_DIR'):
            monkeypatch.setattr(module, 'SKILLS_DIR', tmp_path / 'skills')
    yield tmp_path


def create_skill(root, name=SKILL_NAME):
    directory = root / 'skills' / name
    directory.mkdir()
    path = directory / 'SKILL.md'
    path.write_text(f'---\nname: {name}\ndescription: Synthetic learned skill\n---\nReview the synthetic inbox.\n', encoding='utf-8')
    from tools import skill_usage
    skill_usage.record_created(name, agent_created=True)
    return path


def archive_skill(root, name=SKILL_NAME):
    create_skill(root, name)
    from tools import skill_usage
    ok, message = skill_usage.archive_skill(name)
    assert ok, message
    archived = root / 'skills' / '.archive' / name / 'SKILL.md'
    assert archived.is_file()
    return archived


def watch_restore(monkeypatch):
    from tools import skill_usage
    calls = []
    real = skill_usage.restore_skill
    def checked(name):
        calls.append(name)
        return real(name)
    monkeypatch.setattr(skill_usage, 'restore_skill', checked)
    return calls


def watch_prompt_cache(monkeypatch):
    from hermes_cli.web_routers import skills as native_skills
    calls = []
    real = native_skills._clear_skills_prompt_cache
    def checked():
        calls.append(True)
        return real()
    monkeypatch.setattr(native_skills, '_clear_skills_prompt_cache', checked)
    return calls


def test_restore_route_uses_hermes_and_lists_the_restored_skill(harness, native_home, monkeypatch):
    _, client, _, _, _ = harness
    archived = archive_skill(native_home)
    restores = watch_restore(monkeypatch)
    clears = watch_prompt_cache(monkeypatch)

    response = client.post(RESTORE, json={'name': SKILL_NAME})

    assert response.status_code == 200, response.text
    assert response.json() == {'ok': True, 'name': SKILL_NAME, 'state': 'active'}
    assert restores == [SKILL_NAME]
    assert len(clears) == 1
    assert not archived.exists()
    restored = native_home / 'skills' / SKILL_NAME / 'SKILL.md'
    assert restored.is_file()
    assert restored.read_text(encoding='utf-8').endswith('Review the synthetic inbox.\n')
    from tools import skill_usage
    assert skill_usage.get_record(SKILL_NAME)['state'] == 'active'
    inventory = client.get(SKILLS)
    assert inventory.status_code == 200, inventory.text
    assert SKILL_NAME in {row['name'] for row in inventory.json()['items']}


def test_restore_route_uses_hermes_name_validator_and_its_64_char_cap(harness, native_home, monkeypatch):
    _, client, _, _, _ = harness
    from tools.skill_manager_tool import _validate_name
    restores = watch_restore(monkeypatch)
    accepted = 'a' * 64
    too_long = 'a' * 65
    archive_skill(native_home, accepted)
    archive_skill(native_home, too_long)

    ok = client.post(RESTORE, json={'name': accepted})
    assert ok.status_code == 200, ok.text
    refused = client.post(RESTORE, json={'name': too_long})

    # Root, 19 Dec 2026: a 65-char name gets Hermes' own 400 reason through unchanged, and restore_skill
    # is never called for it — the route adds no rule of its own.
    assert refused.status_code == 400
    assert _validate_name(too_long) == 'Skill name exceeds 64 characters.'
    assert refused.json() == {'detail': _validate_name(too_long)}
    assert restores == [accepted]
    assert (native_home / 'skills' / '.archive' / too_long / 'SKILL.md').is_file()
    assert not (native_home / 'skills' / too_long).exists()


def test_restore_route_refuses_a_non_owner_before_calling_hermes(harness, native_home, monkeypatch):
    _, client, _, _, _ = harness
    archived = archive_skill(native_home)
    restores = watch_restore(monkeypatch)

    client.headers['x-fixture-owner'] = 'foreign'
    assert client.post(RESTORE, json={'name': SKILL_NAME}).status_code == 403
    del client.headers['x-fixture-owner']
    assert client.post(RESTORE, json={'name': SKILL_NAME}).status_code == 401

    assert restores == []
    assert archived.is_file()
    assert not (native_home / 'skills' / SKILL_NAME).exists()


@pytest.mark.parametrize('name', [
    '', '   ', '.', '..', '../learned-review', '..\\learned-review',
    '/tmp/learned-review', 'C:/tmp/learned-review', 'category/learned-review',
    'category\\learned-review', 'x' * 65, 'x' * 121, 'Upper-Case', 'with space',
])
def test_restore_rejects_invalid_and_path_names_with_hermes_reason(harness, native_home, monkeypatch, name):
    _, client, _, _, _ = harness
    from tools.skill_manager_tool import _validate_name
    assert _validate_name(name) is not None
    restores = watch_restore(monkeypatch)

    response = client.post(RESTORE, json={'name': name})

    assert response.status_code == 400
    assert response.json() == {'detail': _validate_name(name)}
    assert restores == []


@pytest.mark.parametrize('payload', [{}, {'name': None}, {'name': 123}, {'name': ['learned-review']}])
def test_restore_rejects_a_missing_or_non_string_name_with_hermes_reason(harness, native_home, monkeypatch, payload):
    _, client, _, _, _ = harness
    from tools.skill_manager_tool import _validate_name
    restores = watch_restore(monkeypatch)

    response = client.post(RESTORE, json=payload)

    assert response.status_code == 400
    assert response.json() == {'detail': _validate_name(None)}
    assert restores == []


def test_restore_maps_a_missing_archive_to_404_without_host_paths(harness, native_home):
    _, client, _, _, _ = harness

    response = client.post(RESTORE, json={'name': 'missing-skill'})

    assert response.status_code == 404
    assert response.json() == {'detail': 'skill_restore_not_found'}
    assert str(native_home) not in response.text

    # An archive that exists but does not hold the name is the same 404.
    archive_skill(native_home, 'another-skill')
    response = client.post(RESTORE, json={'name': 'missing-skill'})
    assert response.status_code == 404
    assert response.json() == {'detail': 'skill_restore_not_found'}
    assert str(native_home) not in response.text


@pytest.mark.parametrize('collision', ['destination', 'bundled', 'hub'])
def test_restore_maps_install_collisions_to_409_without_host_paths(harness, native_home, monkeypatch, collision):
    _, client, _, _, _ = harness
    archived = archive_skill(native_home)
    skills = native_home / 'skills'
    if collision == 'destination':
        destination = skills / SKILL_NAME
        destination.mkdir()
        (destination / 'SKILL.md').write_text('---\nname: learned-review\n---\nExisting destination.\n', encoding='utf-8')
    elif collision == 'bundled':
        (skills / '.bundled_manifest').write_text(SKILL_NAME + ':synthetic\n', encoding='utf-8')
    else:
        (skills / '.hub').mkdir()
        (skills / '.hub' / 'lock.json').write_text(json.dumps({'installed': {SKILL_NAME: {}}}), encoding='utf-8')
    clears = watch_prompt_cache(monkeypatch)

    response = client.post(RESTORE, json={'name': SKILL_NAME})

    assert response.status_code == 409
    assert response.json() == {'detail': 'skill_restore_collision'}
    assert str(native_home) not in response.text
    assert archived.is_file()
    assert clears == []


def test_restore_refusal_is_sanitized_and_has_no_direct_file_fallback(harness, native_home, monkeypatch):
    _, client, _, _, _ = harness
    archived = archive_skill(native_home)
    from tools import skill_usage
    monkeypatch.setattr(skill_usage, 'restore_skill', lambda name: (False, f'failed to restore: {native_home}\\private'))

    response = client.post(RESTORE, json={'name': SKILL_NAME})

    assert response.status_code == 400
    assert response.json() == {'detail': 'skill_restore_refused'}
    assert str(native_home) not in response.text
    assert archived.is_file()
    assert not (native_home / 'skills' / SKILL_NAME).exists()


def test_restore_only_uses_the_callers_profile_home(harness, native_home):
    _, client, cfg, _, _ = harness
    archived = archive_skill(native_home)
    from hermes_cli import profiles
    work = profiles.create_profile('work', no_alias=True, no_skills=True)
    cfg['profiles'] = ['default', 'work']

    refused = client.post(RESTORE + '?beacon_profile=work', json={'name': SKILL_NAME})

    assert refused.status_code == 404, refused.text
    assert archived.is_file()
    assert not (native_home / 'skills' / SKILL_NAME).exists()
    assert not (work / 'skills' / SKILL_NAME).exists()

    restored = client.post(RESTORE + '?beacon_profile=default', json={'name': SKILL_NAME})

    assert restored.status_code == 200, restored.text
    assert (native_home / 'skills' / SKILL_NAME / 'SKILL.md').is_file()
    assert not (work / 'skills' / SKILL_NAME).exists()


LEASE = '/api/plugins/beacon/mobile/cache/lease'
DEVICES = '/api/plugins/beacon/devices'
LEASE_SECONDS = 30 * 86400


def link_phone(client, name='Pixel'):
    response = client.post(DEVICES + '/link', json={'device_name': name})
    assert response.status_code == 200, response.text
    return response.json()['device_id']


def post_lease(client, device=None, profile=None):
    headers = {} if device is None else {'x-beacon-device-id': device}
    url = LEASE + (f'?beacon_profile={profile}' if profile else '')
    return client.post(url, headers=headers)


def stored_lease(api, device):
    with api.mobile.connect() as conn:
        return conn.execute('SELECT cache_lease,cache_lease_issued,cache_lease_expires FROM beacon_devices WHERE id=?', (device,)).fetchone()


def test_cache_lease_route_mints_a_bounded_random_key_without_logging_it(harness, caplog):
    api, client, _, _, _ = harness
    caplog.set_level(logging.DEBUG)
    device = link_phone(client)
    before = int(time.time())

    response = post_lease(client, device)

    after = int(time.time())
    assert response.status_code == 200, response.text
    assert response.headers['cache-control'] == 'no-store'
    body = response.json()
    assert set(body) == {'lease', 'issued_at', 'expires_at', 'days'}
    assert body['days'] == 30
    assert type(body['issued_at']) is int and type(body['expires_at']) is int
    assert before <= body['issued_at'] <= after
    assert body['expires_at'] == body['issued_at'] + LEASE_SECONDS
    key = body['lease']
    assert key.isascii() and key.replace('-', '').replace('_', '').isalnum()
    assert len(base64.urlsafe_b64decode(key + '=' * (-len(key) % 4))) >= 32
    stored = stored_lease(api, device)
    assert stored['cache_lease'] == key
    assert int(stored['cache_lease_issued']) == body['issued_at']
    assert int(stored['cache_lease_expires']) == body['expires_at']
    assert key not in caplog.text

    other = post_lease(client, link_phone(client, 'Second phone'))
    assert other.status_code == 200
    assert other.json()['lease'] != key


def test_cache_lease_renewal_reuses_the_key_and_moves_only_expiry_with_the_clock(harness):
    api, _, _, _, _ = harness
    device = api.mobile.link_device('owner', 'basic', 'Pixel')['device_id']

    first = api.mobile.renew_cache_lease('owner', 'basic', device, now=1_000_000)
    second = api.mobile.renew_cache_lease('owner', 'basic', device, now=1_000_100)

    assert first['issued_at'] == 1_000_000
    assert first['expires_at'] == 1_000_000 + LEASE_SECONDS
    assert second['lease'] == first['lease']
    # Root, 19 Dec 2026: issued_at stays the original mint time; only expires_at slides.
    assert second['issued_at'] == first['issued_at'] == 1_000_000
    assert second['expires_at'] == 1_000_100 + LEASE_SECONDS
    assert second['expires_at'] > first['expires_at']
    assert second['days'] == 30
    stored = stored_lease(api, device)
    assert int(stored['cache_lease_issued']) == first['issued_at']
    assert int(stored['cache_lease_expires']) == second['expires_at']


def test_cache_lease_route_renews_the_same_phone_on_another_profile(harness):
    _, client, cfg, _, _ = harness
    cfg['profiles'] = ['default', 'work']
    device = link_phone(client)
    first = post_lease(client, device, 'default')
    second = post_lease(client, device, 'work')

    assert first.status_code == 200 and second.status_code == 200
    assert second.json()['lease'] == first.json()['lease']
    assert second.json()['issued_at'] == first.json()['issued_at']
    assert second.json()['expires_at'] >= first.json()['expires_at']


def test_cache_lease_refuses_missing_foreign_and_removed_devices(harness):
    api, client, _, _, _ = harness
    foreign = api.mobile.link_device('someone-else', 'basic', 'Foreign')['device_id']
    other_provider = api.mobile.link_device('owner', 'other-provider', 'Other provider')['device_id']
    removed = link_phone(client, 'Removed')
    assert client.delete(f'{DEVICES}/{removed}').status_code == 200

    for device in (None, 'f' * 32, 'bad id!', foreign, other_provider):
        response = post_lease(client, device)
        assert response.status_code == 403, device
        assert response.json() == {'detail': 'device_required'}
    gone = post_lease(client, removed)
    assert gone.status_code == 403
    assert gone.json() == {'detail': 'device_removed'}
    for device in (foreign, other_provider, removed):
        stored = stored_lease(api, device)
        assert stored['cache_lease'] == '' and stored['cache_lease_issued'] == 0 and stored['cache_lease_expires'] == 0


def test_cache_lease_refuses_a_non_owner_without_returning_a_key(harness):
    api, client, _, _, _ = harness
    device = link_phone(client)
    client.headers['x-fixture-owner'] = 'foreign'

    refused = post_lease(client, device)

    assert refused.status_code == 403
    assert 'lease' not in refused.json()
    assert stored_lease(api, device)['cache_lease'] == ''
    del client.headers['x-fixture-owner']
    assert post_lease(client, device).status_code == 401


def test_removing_a_phone_revokes_its_lease_and_blocks_renewal(harness, caplog):
    api, client, _, _, _ = harness
    caplog.set_level(logging.DEBUG)
    device = link_phone(client)
    key = post_lease(client, device).json()['lease']

    assert client.delete(f'{DEVICES}/{device}').status_code == 200

    stored = stored_lease(api, device)
    assert stored['cache_lease'] == '' and stored['cache_lease_issued'] == 0 and stored['cache_lease_expires'] == 0
    refused = post_lease(client, device)
    assert refused.status_code == 403
    assert key not in refused.text and key not in caplog.text
    with pytest.raises(LookupError, match='device_removed'):
        api.mobile.renew_cache_lease('owner', 'basic', device, now=2_000_000)
    assert stored_lease(api, device)['cache_lease'] == ''


def test_removing_other_phones_revokes_only_their_leases(harness):
    api, client, _, _, _ = harness
    kept = link_phone(client, 'Kept')
    other = link_phone(client, 'Other')
    kept_key = post_lease(client, kept).json()['lease']
    other_key = post_lease(client, other).json()['lease']

    response = client.delete(DEVICES, headers={'x-beacon-device-id': kept})

    assert response.status_code == 200 and response.json() == {'removed': 1}
    assert stored_lease(api, kept)['cache_lease'] == kept_key
    assert stored_lease(api, other)['cache_lease'] == ''
    assert stored_lease(api, other)['cache_lease_issued'] == 0
    assert stored_lease(api, other)['cache_lease_expires'] == 0
    refused = post_lease(client, other)
    assert refused.status_code == 403 and other_key not in refused.text
    renewed = post_lease(client, kept)
    assert renewed.status_code == 200 and renewed.json()['lease'] == kept_key


def test_cache_lease_migration_preserves_a_preexisting_device_row(harness):
    api, client, _, tmp, _ = harness
    root = tmp / 'plugin-data' / 'beacon'
    root.mkdir(parents=True, exist_ok=True)
    legacy = sqlite3.connect(root / 'mobile.sqlite')
    legacy.execute('''CREATE TABLE beacon_devices(
        id TEXT PRIMARY KEY,owner TEXT NOT NULL,provider TEXT NOT NULL,profile TEXT NOT NULL,
        name TEXT NOT NULL,created REAL NOT NULL,last_seen REAL NOT NULL,
        removed INTEGER NOT NULL DEFAULT 0,app_version TEXT NOT NULL DEFAULT '')''')
    legacy.execute('INSERT INTO beacon_devices VALUES(?,?,?,?,?,?,?,?,?)',
                   ('legacy-phone', 'owner', 'basic', '', 'Legacy phone', 123, 456, 0, ''))
    legacy.commit()
    legacy.close()

    response = post_lease(client, 'legacy-phone')

    assert response.status_code == 200, response.text
    with api.mobile.connect() as conn:
        row = conn.execute('''SELECT id,owner,provider,profile,name,created,removed,cache_lease,cache_lease_issued,cache_lease_expires
                              FROM beacon_devices WHERE id='legacy-phone' ''').fetchone()
    assert row['id'] == 'legacy-phone' and row['owner'] == 'owner' and row['provider'] == 'basic'
    assert row['profile'] == '' and row['name'] == 'Legacy phone' and row['created'] == 123 and row['removed'] == 0
    assert row['cache_lease'] == response.json()['lease']
    assert int(row['cache_lease_issued']) == response.json()['issued_at']
    assert int(row['cache_lease_expires']) == response.json()['expires_at']
