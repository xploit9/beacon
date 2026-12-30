"""Real-Hermes profile forwarding: every enabled profile runs the one Beacon copy.

Each scenario runs in its own Python process with a temporary HERMES_HOME and real Hermes
profiles, plugin managers, stores and hook dispatch.  No phone, gateway service or owner home
is used.
"""
import hashlib
import importlib.util
import json
import logging
import os
from pathlib import Path
import shutil
import subprocess
import sys
import time
from contextlib import contextmanager

import pytest

ROOT = Path(__file__).resolve().parents[1]
_RESULT = 'PROFILE_FORWARD_PROBE_RESULT '


def _run_probe(tmp_path, scenario):
    source = os.environ.get('HERMES_AGENT_SOURCE')
    if not source:
        import pytest
        pytest.skip('Set HERMES_AGENT_SOURCE and PYTHONPATH to a Hermes source tree')
    home = tmp_path / 'hermes-root'
    tmp = tmp_path / 'tmp'
    tmp.mkdir()
    env = dict(os.environ)
    env.update({
        'HERMES_HOME': str(home),
        'HERMES_AGENT_SOURCE': source,
        'HERMES_DISABLE_LAZY_INSTALLS': '1',
        'PYTHONDONTWRITEBYTECODE': '1',
        'TMP': str(tmp),
        'TEMP': str(tmp),
    })
    env['PYTHONPATH'] = os.pathsep.join(
        part for part in (source, env.get('PYTHONPATH', '')) if part)
    result = subprocess.run(
        [sys.executable, '-X', 'utf8', str(Path(__file__).resolve()), '--probe', scenario, str(home)],
        cwd=str(ROOT), env=env, capture_output=True, text=True, timeout=240)
    assert result.returncode == 0, result.stdout + '\n' + result.stderr
    output = result.stdout + '\n' + result.stderr
    marker = output.rfind(_RESULT)
    assert marker >= 0, output
    return json.loads(output[marker + len(_RESULT):].splitlines()[0])


def test_real_hermes_forwarding_folder_loads_root_code_and_matches_root(tmp_path):
    result = _run_probe(tmp_path, 'forwarding')
    assert result['before'] == 'missing'
    assert result['after'] == 'loaded'
    assert result['tools'] == 29 and result['hooks'] == 21, result
    assert result['root_kept_after_profile_delete'] is True
    assert result['half_made_finished'] is True
    assert result['fresh_order'] == ['__init__.py', 'plugin.yaml']
    assert result['rewrite_order'] == ['__init__.py', 'plugin.yaml']
    assert result['init_comment'] == '# Written by Beacon. Changes here may be replaced; disable Beacon for this profile to stop.'
    assert result['bytes_first'] is True
    assert result['deleted_home_kept_gone'] is True
    assert result['deleted_write_kept_gone'] is True
    assert result['delete_warnings'] == 0


def test_real_hermes_second_profile_hooks_write_one_notice_per_event(tmp_path):
    result = _run_probe(tmp_path, 'notices')
    assert result == {'work': 3, 'default': 3, 'duplicates': 0}


def test_real_old_copy_is_moved_whole_and_the_profile_runs_the_root(tmp_path):
    result = _run_probe(tmp_path, 'oldcopy')
    assert result['moved'] is True
    assert result['parked_version'] == '1.2.10'
    assert result['bytes_same'] is True
    assert result['root_loaded'] is True
    assert result['dashboard_root'] is True


def test_git_copy_link_and_stranger_folder_are_left_alone_without_warning(tmp_path):
    result = _run_probe(tmp_path, 'guards')
    assert result == {'untouched': True, 'warnings': 0}


@pytest.mark.parametrize('shared_copy', ['main', 'third', 'third-forwarder'])
@pytest.mark.parametrize('link_kind', ['symlink', 'junction'] if os.name == 'nt' else ['symlink'])
def test_shared_plugins_directory_keeps_the_installed_copy(tmp_path, monkeypatch, shared_copy, link_kind):
    from hermes_constants import get_default_hermes_root
    from test_mobile import load_private

    root = tmp_path / 'main'
    monkeypatch.setattr(sys.modules[get_default_hermes_root.__module__], 'get_default_hermes_root', lambda: root)
    mobile = load_private('mobile')

    def install(home):
        folder = home / 'plugins' / 'beacon'
        (folder / 'dashboard').mkdir(parents=True)
        (folder / 'dashboard' / 'plugin_api.py').write_text('# installed copy\n', encoding='utf-8')
        (folder / 'plugin.yaml').write_text('name: beacon\nversion: 1.2.10\n', encoding='utf-8')
        return folder

    main = install(root)
    target = main if shared_copy == 'main' else install(tmp_path / 'shared')
    if shared_copy == 'third-forwarder':
        target.joinpath('dashboard', 'plugin_api.py').unlink()
        for name, data in mobile._PROFILE_FORWARD_FILES:
            target.joinpath(name).write_bytes(data.encode('utf-8'))
    before = _tree_digest(target)
    for name in ('one', 'two'):
        profile = tmp_path / name
        profile.mkdir()
        link = profile / 'plugins'
        if link_kind == 'junction':
            import _winapi
            _winapi.CreateJunction(str(target.parent), str(link))
        else:
            try:
                link.symlink_to(target.parent, target_is_directory=True)
            except OSError as exc:
                if getattr(exc, 'winerror', None) != 1314:
                    raise
                pytest.skip('Windows denied directory symlinks')
        assert (link / 'beacon').samefile(target)
        assert mobile.ensure_profile_plugin(profile) is False
        assert not mobile.profile_forwards(profile)
    assert _tree_digest(target) == before
    assert not (root / 'plugin-data' / 'beacon' / 'replaced-copies').exists()


def test_move_refusal_and_write_failure_keep_and_restore_the_old_copy(tmp_path):
    result = _run_probe(tmp_path, 'failures')
    assert result == {'good': True, 'bad_kept': True, 'bad_warned_once': 1, 'bad_retried': True,
                      'restored': True, 'order': ['__init__.py', 'plugin.yaml'], 'write_warned_once': 1,
                      'write_retried': True, 'early_failed_before_folder': True,
                      'early_order': ['__init__.py'], 'early_retried': True}


def test_real_hermes_export_import_and_default_clone_reconcile(tmp_path):
    result = _run_probe(tmp_path, 'transfer')
    assert result == {'export_import': True, 'clone_reconciled': True, 'clone_loaded_root': True}


def test_missing_root_beacon_leaves_the_profile_loading_without_error(tmp_path):
    result = _run_probe(tmp_path, 'rootmissing')
    assert result == {'loaded_without_error': True, 'no_hooks': True, 'warnings': 0}


def test_after_load_runs_every_time_for_own_home_and_only_record_for_another_profile(tmp_path):
    result = _run_probe(tmp_path, 'afterload')
    assert result == {'own_runs': 2, 'other_steps': ['version'], 'other_unloads': 0}


def test_gateway_refusal_retries_once_a_pass_until_the_gateway_loads_the_hooks(tmp_path):
    result = _run_probe(tmp_path, 'gateway')
    assert result == {'go_live_calls': 1, 'in_process_clean': True, 'reloads': 5,
                      'hooks_loaded': True, 'later_reloads': 0}


def test_a_root_version_change_reloads_unchanged_forwarding_profiles_once(tmp_path):
    result = _run_probe(tmp_path, 'version')
    assert result == {'initial_reloads': 2, 'version_reloads': 1, 'version_scopes': ['work'],
                      'same_version_reloads': 0, 'restart_reloads': 0, 'recorded': '9999.88.77',
                      'failed_reloads': 1, 'failed_recorded': '9999.88.77', 'failed_pending': True,
                      'restart_failure_reloads': 1, 'restart_failure_recorded': '9999.88.78',
                      'skip_reloads': 0, 'skip_recorded': '9999.88.78',
                      'unparked_reloads': 1, 'unparked_recorded': '9999.88.79',
                      'down_reloads': 1, 'down_recorded': '9999.88.80', 'down_pending': False,
                      'down_later_reloads': 0}


def _copy_plugin(destination):
    destination.parent.mkdir(parents=True, exist_ok=True)
    shutil.copytree(ROOT, destination, ignore=shutil.ignore_patterns(
        'tests', '__pycache__', '.unlazy', '*.pyc'))


def _install_old_copy(profile_home, version='1.2.10'):
    copy = profile_home / 'plugins' / 'beacon'
    _copy_plugin(copy)
    manifest = copy / 'plugin.yaml'
    lines = [('version: ' + version) if line.startswith('version:') else line
             for line in manifest.read_text(encoding='utf-8').splitlines()]
    manifest.write_text('\n'.join(lines) + '\n', encoding='utf-8')
    assert version in manifest.read_text(encoding='utf-8')
    return copy


def _root_config(home, profiles):
    lines = [
        'plugins:',
        '  enabled:',
        '    - beacon',
        '  disabled: []',
        '  entries:',
        '    beacon:',
        '      settings:',
        '        owner_id: owner',
        '        owner_provider: basic',
        '        profiles:',
    ]
    lines.extend('          - ' + name for name in profiles)
    (home / 'config.yaml').write_text('\n'.join(lines) + '\n', encoding='utf-8')


def _profile_config(home, *, enabled=True, disabled=False):
    lines = ['plugins:']
    lines.append('  enabled:')
    if enabled:
        lines.append('    - beacon')
    else:
        lines.append('    []')
    lines.append('  disabled:')
    if disabled:
        lines.append('    - beacon')
    else:
        lines.append('    []')
    (home / 'config.yaml').write_text('\n'.join(lines) + '\n', encoding='utf-8')


def _prepare_home(home, profiles=(), states=None):
    home.mkdir(parents=True)
    (home / '.profile-forward-probe').write_text('owned by the profile-forward probe\n', encoding='utf-8')
    os.environ['HERMES_HOME'] = str(home)
    profiles = list(profiles)
    _root_config(home, ['default', *profiles])
    from hermes_cli import profiles as hermes_profiles
    homes = {}
    for name in profiles:
        homes[name] = Path(hermes_profiles.create_profile(name, no_alias=True, no_skills=True))
    _copy_plugin(home / 'plugins' / 'beacon')
    states = states or {}
    for name, profile_home in homes.items():
        _profile_config(profile_home, **states.get(name, {'enabled': True}))
    return home, homes


def _remove_owned(path, home):
    """Only the profile-forward probe's own folders, with its marker checked right before the delete."""
    if not (home / '.profile-forward-probe').is_file():
        raise RuntimeError('refusing to delete a folder without the probe marker')
    resolved = path.resolve()
    owner = home.resolve()
    if resolved != owner and owner not in resolved.parents:
        raise RuntimeError('refusing to delete outside the probe home')
    shutil.rmtree(path)


@contextmanager
def _scope(home):
    from hermes_constants import reset_hermes_home_override, set_hermes_home_override
    token = set_hermes_home_override(home)
    try:
        yield
    finally:
        reset_hermes_home_override(token)


def _discover_for(home):
    from hermes_cli import plugins
    with _scope(home):
        plugins.discover_plugins()
        return plugins.get_plugin_manager()


def _beacon_loaded(manager):
    for loaded in manager._plugins.values():
        manifest = getattr(loaded, 'manifest', None)
        if getattr(manifest, 'name', '') == 'beacon':
            return loaded
    return None


def _require_beacon(manager):
    loaded = _beacon_loaded(manager)
    assert loaded is not None and loaded.enabled and not loaded.error
    return loaded


def _is_link(path):
    return path.is_symlink() or getattr(path, 'is_junction', lambda: False)()


def _tree_digest(path):
    digest = hashlib.sha256()
    for item in sorted(path.rglob('*')):
        if not item.is_file():
            continue
        digest.update(item.relative_to(path).as_posix().encode())
        digest.update(item.read_bytes())
    return digest.hexdigest()


def _hook_shape(manager):
    return {
        name: sorted(getattr(callback, '__name__', type(callback).__name__) for callback in callbacks)
        for name, callbacks in manager._hooks.items()
        if callbacks
    }


def _after_load_thread(module):
    thread = getattr(module, '_after_load_thread', None)
    if thread is None:
        register = getattr(module, 'register', None)
        thread = getattr(register, '__globals__', {}).get('_after_load_thread') if register else None
    return thread


def _wait_after_load(*modules):
    threads = [thread for thread in (_after_load_thread(module) for module in modules) if thread is not None]
    for thread in threads:
        thread.join(15)
        assert not thread.is_alive()
    return len(threads)


def _assert_forwarding(path, mobile_module):
    assert os.path.lexists(path) and path.is_dir()
    assert not _is_link(path), 'a forwarding folder is a real directory, not a link'
    files = {item.name for item in path.iterdir() if item.is_file()}
    assert files == {'__init__.py', 'plugin.yaml'}, files
    assert (path / '__init__.py').read_text(encoding='utf-8') == mobile_module._PROFILE_FORWARD_INIT
    assert (path / 'plugin.yaml').read_text(encoding='utf-8') == mobile_module._PROFILE_FORWARD_MANIFEST


class _Capture(logging.Handler):
    def __init__(self):
        super().__init__()
        self.messages = []

    def emit(self, record):
        self.messages.append(record.getMessage())


@contextmanager
def _warnings():
    logger = logging.getLogger('beacon_mobile')
    handler = _Capture()
    old_level = logger.level
    logger.addHandler(handler)
    logger.setLevel(logging.WARNING)
    try:
        yield handler.messages
    finally:
        logger.removeHandler(handler)
        logger.setLevel(old_level)


@contextmanager
def _infos():
    logger = logging.getLogger('beacon_mobile')
    handler = _Capture()
    old_level = logger.level
    logger.addHandler(handler)
    logger.setLevel(logging.INFO)
    try:
        yield handler.messages
    finally:
        logger.removeHandler(handler)
        logger.setLevel(old_level)


def _root_loaded(home):
    manager = _discover_for(home)
    _require_beacon(manager)
    return manager


def _probe_forwarding(home):
    root, homes = _prepare_home(home, ['work', 'empty', 'partial', 'gone', 'late'])
    work, empty, partial, gone, late = homes['work'], homes['empty'], homes['partial'], homes['gone'], homes['late']
    from hermes_cli import plugins

    baseline = _discover_for(work)
    assert _beacon_loaded(baseline) is None
    assert not baseline._hooks.get('on_session_end')
    assert not os.path.lexists(work / 'plugins' / 'beacon')
    plugins._reset_plugin_managers_for_tests()

    root_manager = _root_loaded(root)
    mobile = sys.modules['beacon_mobile']
    atomic = mobile._atomic_write()
    real_write = atomic.write
    written = []

    def record(path, data, mode=None, parents=True):
        written.append(Path(path).name)
        return real_write(path, data, mode) if parents else real_write(path, data, mode, parents=False)

    try:
        atomic.write = record
        assert mobile.ensure_profile_plugin(work) is True
        fresh_order = list(written)
        assert fresh_order == ['__init__.py', 'plugin.yaml']
        written.clear()
        assert mobile.ensure_profile_plugin(work) is False and written == []
        assert mobile.ensure_profile_plugin(root) is False
        _assert_forwarding(work / 'plugins' / 'beacon', mobile)

        empty_folder = empty / 'plugins' / 'beacon'
        empty_folder.mkdir(parents=True)
        assert mobile.ensure_profile_plugin(empty) is True
        assert written == ['__init__.py', 'plugin.yaml'], written
        _assert_forwarding(empty_folder, mobile)

        folder = partial / 'plugins' / 'beacon'
        folder.mkdir(parents=True)
        (folder / '__init__.py').write_bytes(mobile._PROFILE_FORWARD_INIT.encode('utf-8'))
        written.clear()
        assert mobile.ensure_profile_plugin(partial) is True
        assert written == ['plugin.yaml'], written
        assert mobile.ensure_profile_plugin(partial) is False and written == ['plugin.yaml']
        written.clear()
        (folder / '__init__.py').write_text('old stub\n', encoding='utf-8')
        assert mobile.ensure_profile_plugin(partial) is True
        assert written == ['__init__.py'], written
        (folder / '__init__.py').write_text('old stub\n', encoding='utf-8')
        (folder / 'plugin.yaml').write_text(
            'name: beacon\nmanifest_version: 1\n'
            'description: Runs the Beacon installed in the main Hermes folder.\n'
            'kind: standalone\nplatforms: [windows, linux, macos]\nauthor: old\n', encoding='utf-8')
        written.clear()
        assert mobile.ensure_profile_plugin(partial) is True
        rewrite_order = list(written)
        assert rewrite_order == ['__init__.py', 'plugin.yaml']
        _assert_forwarding(folder, mobile)
    finally:
        atomic.write = real_write

    init_comment = mobile._PROFILE_FORWARD_INIT.splitlines()[0]
    assert init_comment == '# Written by Beacon. Changes here may be replaced; disable Beacon for this profile to stop.'
    assert (partial / 'plugins' / 'beacon' / '__init__.py').read_text(encoding='utf-8').startswith(init_comment + '\n')
    real_yaml = mobile.read_yaml

    def no_yaml(path):
        raise AssertionError('read plugin.yaml before the fixed forwarding bytes')

    mobile.read_yaml = no_yaml
    try:
        assert mobile._profile_forward_kind(work / 'plugins' / 'beacon') == 'ours'
        assert mobile.profile_forwards(work) is True
    finally:
        mobile.read_yaml = real_yaml

    # S6: a home removed between classification and the first write is not recreated and skips without a warning.
    with _warnings() as deletion_warnings:
        gone_folder = gone / 'plugins' / 'beacon'
        gone_folder.mkdir(parents=True)
        real_kind = mobile._profile_forward_kind
        classified = []

        def classify_then_remove(folder):
            kind = real_kind(folder)
            if folder == gone_folder:
                classified.append(kind)
                _remove_owned(gone, root)
            return kind

        mobile._profile_forward_kind = classify_then_remove
        try:
            assert mobile.ensure_profile_plugin(gone) is False
        finally:
            mobile._profile_forward_kind = real_kind
        assert classified == ['ours'], classified
        assert not gone.exists(), 'the removed home was recreated'

        late_write = []

        def remove_before_write(path, data, mode=None, parents=True):
            if not late_write:
                late_write.append(Path(path).name)
                _remove_owned(late, root)
            return real_write(path, data, mode) if parents else real_write(path, data, mode, parents=False)

        atomic.write = remove_before_write
        try:
            assert mobile.ensure_profile_plugin(late) is False
        finally:
            atomic.write = real_write
        assert late_write == ['__init__.py'], late_write
        assert not late.exists(), 'a write recreated the removed home'
    assert deletion_warnings == [], deletion_warnings

    work_manager = _discover_for(work)
    root_loaded = _require_beacon(root_manager)
    work_loaded = _require_beacon(work_manager)

    assert root_manager._plugin_tool_names == work_manager._plugin_tool_names
    assert {'beacon_call_user', 'agent_phone'} <= work_manager._plugin_tool_names
    assert _hook_shape(root_manager) == _hook_shape(work_manager)
    assert 'on_session_end' in work_manager._hooks and 'on_human_input_request' in work_manager._hooks
    assert 'phone' in work_manager._plugin_platform_names
    assert 'beacon' in work_manager._approval_transports
    assert 'beacon-files' in work_manager._system_prompt_sections

    root_module = root_loaded.module
    work_root_module = work_loaded.module._beacon
    assert Path(work_loaded.module.register.__code__.co_filename).resolve() == (root / 'plugins' / 'beacon' / '__init__.py').resolve()
    assert root_module is not work_root_module
    assert root_module.mobile is work_root_module.mobile
    for name in root_module._MODULE_NAMES:
        module = sys.modules['beacon_' + name]
        assert Path(module.__file__).resolve().parent == (root / 'plugins' / 'beacon').resolve()
    root_completion = next(cb for cb in root_manager._hooks['on_session_end']
                           if getattr(cb, '__name__', '') == 'native_completion')
    work_completion = next(cb for cb in work_manager._hooks['on_session_end']
                           if getattr(cb, '__name__', '') == 'native_completion')
    assert root_completion.__globals__['_ctx'] is root_module._ctx
    assert work_completion.__globals__['_ctx'] is work_root_module._ctx
    assert root_module._ctx is not work_root_module._ctx
    assert _wait_after_load(root_module, work_loaded.module) == 2

    from hermes_cli.plugins_activation import activation_summaries, find_activation
    root_summary = find_activation(activation_summaries(root_manager), 'beacon')
    work_summary = find_activation(activation_summaries(work_manager), 'beacon')
    assert root_summary and work_summary
    assert root_summary['activated_now'] == work_summary['activated_now']
    assert root_summary['deferred'] == work_summary['deferred']
    assert work_summary['activated_now'].get('hooks') and work_summary['deferred'].get('tools')

    root_digest = _tree_digest(root / 'plugins' / 'beacon')
    _remove_owned(work, root)
    root_kept = _tree_digest(root / 'plugins' / 'beacon') == root_digest
    return {
        'before': 'missing',
        'after': 'loaded',
        'tools': len(work_manager._plugin_tool_names),
        'hooks': sum(len(values) for values in work_manager._hooks.values()),
        'root_kept_after_profile_delete': root_kept,
        'half_made_finished': True,
        'fresh_order': fresh_order,
        'rewrite_order': rewrite_order,
        'init_comment': init_comment,
        'bytes_first': True,
        'deleted_home_kept_gone': not gone.exists(),
        'deleted_write_kept_gone': not late.exists(),
        'delete_warnings': len(deletion_warnings),
    }


def _notice_rows(mobile):
    with mobile.connect() as conn:
        return [dict(row) for row in conn.execute(
            'SELECT id, owner, profile, kind, conversation, principal FROM notices')]


def _probe_notices(home):
    root, homes = _prepare_home(home, ['work'])
    work = homes['work']
    from tui_gateway import server as _server  # bind the launch home before entering a profile scope
    root_manager = _root_loaded(root)
    mobile = sys.modules['beacon_mobile']
    assert mobile.ensure_profile_plugin(work) is True
    work_manager = _discover_for(work)
    root_loaded = _require_beacon(root_manager)
    work_loaded = _require_beacon(work_manager)
    _wait_after_load(root_loaded.module, work_loaded.module)

    from gateway.session_identity import authenticated_subject
    from store_fixtures import open_db
    for profile_home, chat in ((root, 'root-chat'), (work, 'work-chat')):
        db = open_db(profile_home / 'state.db')
        db.create_session(chat, 'android', user_id='basic:owner')
        db.close()

    native = sys.modules['beacon_native']
    proactive = sys.modules['beacon_proactive']
    principal = authenticated_subject(
        {'provider': 'basic', 'issuer': 'https://issuer.example', 'user_id': 'owner'})

    def invoke_all(manager, profile, chat, prefix):
        for _ in range(2):
            manager.invoke_hook(
                'on_session_end', session_id=chat, turn_id=prefix + '-turn', completed=True)
        original = native.current_principal
        native.current_principal = lambda *args, **kwargs: principal
        try:
            for kind, request_id in (
                ('clarify', prefix + '-question'),
                ('approval', prefix + '-approval'),
            ):
                for _ in range(2):
                    manager.invoke_hook(
                        'on_human_input_request', kind=kind, request_id=request_id, session_id=chat)
        finally:
            native.current_principal = original

    with _scope(work):
        cfg = mobile.settings()
        assert mobile.home().resolve() == root.resolve()
        assert (cfg.get('owner_id'), cfg.get('owner_provider')) == ('owner', 'basic')
        assert proactive.current_profile(cfg) == 'work'
        with native.profile_db({'profile': 'work'}) as db:
            assert db.get_session('work-chat')['user_id'] == 'basic:owner'
        invoke_all(work_manager, 'work', 'work-chat', 'work')
    with _scope(root):
        assert proactive.current_profile(mobile.settings()) == 'default'
        invoke_all(root_manager, 'default', 'root-chat', 'root')

    rows = _notice_rows(mobile)
    assert len(rows) == 6, rows
    assert len({row['id'] for row in rows}) == len(rows)
    counts = {}
    for row in rows:
        assert row['owner'] == 'owner'
        assert row['kind'] in {'completion', 'clarify', 'approval'}
        counts.setdefault(row['profile'], []).append(row['kind'])
    assert sorted(counts['work']) == ['approval', 'clarify', 'completion']
    assert sorted(counts['default']) == ['approval', 'clarify', 'completion']
    return {
        'work': len(counts['work']),
        'default': len(counts['default']),
        'duplicates': len(rows) - len({row['id'] for row in rows}),
    }


def _probe_old_copy(home):
    root, homes = _prepare_home(home, ['work'])
    work = homes['work']
    copy = _install_old_copy(work)
    digest = _tree_digest(copy)
    root_digest = _tree_digest(root / 'plugins' / 'beacon')
    _root_loaded(root)
    mobile = sys.modules['beacon_mobile']
    before = int(time.time())
    with _infos() as infos:
        assert mobile.ensure_profile_plugin(work) is True
        assert mobile.ensure_profile_plugin(work) is False
    forwarded = work / 'plugins' / 'beacon'
    assert os.path.lexists(forwarded) and copy == forwarded
    _assert_forwarding(forwarded, mobile)
    replaced = root / 'plugin-data' / 'beacon' / 'replaced-copies'
    parked = list(replaced.iterdir())
    assert len(parked) == 1, parked
    name = parked[0].name
    prefix = 'work-1.2.10-'
    assert name.startswith(prefix) and name[len(prefix):].isdigit() and int(name[len(prefix):]) >= before, name
    assert _tree_digest(parked[0]) == digest
    assert _tree_digest(root / 'plugins' / 'beacon') == root_digest
    assert len(list(replaced.iterdir())) == 1, 'a second call writes and moves nothing'
    assert len(infos) == 1 and 'work' in infos[0] and str(parked[0]) in infos[0], infos
    work_manager = _discover_for(work)
    work_loaded = _require_beacon(work_manager)
    assert Path(work_loaded.module.register.__code__.co_filename).resolve() == (root / 'plugins' / 'beacon' / '__init__.py').resolve()
    assert work_loaded.module._beacon.mobile is mobile
    from hermes_cli.web_server_plugin_profiles import _scan_profile_plugins
    entries = [(p.get('name'), p.get('_dir')) for p in _scan_profile_plugins(work) if p.get('name') == 'beacon']
    assert len(entries) == 1, entries
    assert Path(entries[0][1]).resolve() == (root / 'plugins' / 'beacon' / 'dashboard').resolve()
    return {'moved': True, 'parked_version': '1.2.10', 'bytes_same': True, 'root_loaded': True, 'dashboard_root': True}


def _probe_guards(home):
    root, homes = _prepare_home(home, ['gitcopy', 'linked', 'own', 'dead', 'stranger'])
    _root_loaded(root)
    mobile = sys.modules['beacon_mobile']
    with _warnings() as messages:
        gitcopy = _install_old_copy(homes['gitcopy'])
        (gitcopy / '.git').write_text('gitdir: elsewhere\n', encoding='utf-8')
        git_before = _tree_digest(gitcopy)
        linked = homes['linked'] / 'plugins' / 'beacon'
        linked.parent.mkdir(parents=True, exist_ok=True)
        target = root / 'plugins' / 'beacon'
        dead_target = root / 'old-target'
        dead_target.mkdir()
        (dead_target / 'marker.txt').write_text('old target', encoding='utf-8')
        dead = homes['dead'] / 'plugins' / 'beacon'
        dead.parent.mkdir(parents=True, exist_ok=True)
        if os.name == 'nt':
            import _winapi
            _winapi.CreateJunction(str(target), str(linked))
            _winapi.CreateJunction(str(dead_target), str(dead))
        else:
            os.symlink(str(target), str(linked), target_is_directory=True)
            os.symlink(str(dead_target), str(dead), target_is_directory=True)
        _remove_owned(dead_target, root)
        assert os.path.lexists(dead) and _is_link(dead) and not dead.exists()
        own = homes['own'] / 'plugins' / 'beacon'
        own.mkdir(parents=True)
        (own / 'mine.txt').write_text('keep me', encoding='utf-8')
        own_before = _tree_digest(own)
        stranger = homes['stranger'] / 'plugins' / 'beacon'
        stranger.mkdir(parents=True)
        (stranger / 'plugin.yaml').write_text('name: beacon\nmanifest_version: 1\nversion: 9.9.9\n', encoding='utf-8')
        (stranger / '__init__.py').write_text('def register(ctx):\n    raise RuntimeError("not ours")\n', encoding='utf-8')
        stranger_before = _tree_digest(stranger)
        results = {name: mobile.ensure_profile_plugin(homes[name]) for name in ('gitcopy', 'linked', 'own', 'dead', 'stranger')}
        assert results == {'gitcopy': False, 'linked': False, 'own': False, 'dead': False, 'stranger': False}, results
        assert _tree_digest(gitcopy) == git_before and (_is_link(linked) and linked.exists())
        assert linked.resolve() == target.resolve()
        assert _is_link(dead) and not dead.exists()
        assert _tree_digest(own) == own_before and (own / 'mine.txt').read_text(encoding='utf-8') == 'keep me'
        assert _tree_digest(stranger) == stranger_before
    return {'untouched': True, 'warnings': len(messages)}


def _probe_failures(home):
    root, homes = _prepare_home(home, ['bad', 'good', 'fragile', 'early'])
    _root_loaded(root)
    mobile = sys.modules['beacon_mobile']
    bad, good, fragile, early = (_install_old_copy(homes[name]) for name in ('bad', 'good', 'fragile', 'early'))
    digests = {path: _tree_digest(path) for path in (bad, good, fragile, early)}
    replaced = root / 'plugin-data' / 'beacon' / 'replaced-copies'
    real_replace, atomic = os.replace, mobile._atomic_write()
    real_write, calls, early_calls = atomic.write, [], []

    def refuse(src, dst):
        if Path(src).resolve() == bad.resolve():
            raise PermissionError('synthetic move refusal')
        return real_replace(src, dst)

    def fail_manifest(path, data, mode=None, parents=True):
        calls.append(Path(path).name)
        if Path(path).name == 'plugin.yaml':
            raise OSError('synthetic write failure')
        return real_write(path, data, mode) if parents else real_write(path, data, mode, parents=False)

    def fail_early(path, data, mode=None, parents=True):
        early_calls.append(Path(path).name)
        raise OSError('synthetic early write failure')

    with _warnings() as messages:
        os.replace = refuse
        try:
            assert mobile.ensure_profile_plugin(homes['bad']) is False
            assert mobile.ensure_profile_plugin(homes['bad']) is False
            assert mobile.ensure_profile_plugin(homes['good']) is True
        finally:
            os.replace = real_replace
        assert bad.exists() and _tree_digest(bad) == digests[bad]
        parked = list(replaced.iterdir())
        assert len(parked) == 1 and parked[0].name.startswith('good-1.2.10-') and _tree_digest(parked[0]) == digests[good]
        assert mobile.ensure_profile_plugin(homes['bad']) is True
        assert len(list(replaced.iterdir())) == 2
        atomic.write = fail_manifest
        try:
            assert mobile.ensure_profile_plugin(homes['fragile']) is False
        finally:
            atomic.write = real_write
        assert calls == ['__init__.py', 'plugin.yaml'], calls
        assert fragile.exists() and (fragile / 'dashboard' / 'plugin_api.py').is_file() and _tree_digest(fragile) == digests[fragile]
        assert len(list(replaced.iterdir())) == 2
        assert mobile.ensure_profile_plugin(homes['fragile']) is True
        atomic.write = fail_early
        try:
            assert mobile.ensure_profile_plugin(homes['early']) is False
        finally:
            atomic.write = real_write
        assert early_calls == ['__init__.py'], early_calls
        assert early.exists() and (early / 'dashboard' / 'plugin_api.py').is_file() and _tree_digest(early) == digests[early]
        assert len(list(replaced.iterdir())) == 3
        assert mobile.ensure_profile_plugin(homes['early']) is True
    _assert_forwarding(fragile, mobile)
    _assert_forwarding(early, mobile)
    after = sorted(item.name for item in replaced.iterdir())
    assert len(after) == 4 and any(name.startswith('fragile-1.2.10-') for name in after), after
    assert any(name.startswith('early-1.2.10-') for name in after), after
    fragile_parked = next(item for item in replaced.iterdir() if item.name.startswith('fragile-1.2.10-'))
    early_parked = next(item for item in replaced.iterdir() if item.name.startswith('early-1.2.10-'))
    assert _tree_digest(fragile_parked) == digests[fragile]
    assert _tree_digest(early_parked) == digests[early]
    assert len([message for message in messages if 'bad' in message]) == 1, messages
    assert len([message for message in messages if 'fragile' in message]) == 1, messages
    assert len([message for message in messages if 'early' in message]) == 1, messages
    return {'good': True, 'bad_kept': True, 'bad_warned_once': 1, 'bad_retried': True,
            'restored': True, 'order': calls, 'write_warned_once': 1, 'write_retried': True,
            'early_failed_before_folder': True, 'early_order': early_calls, 'early_retried': True}


def _enabled_plugins(home):
    from hermes_yaml import safe_load
    value = safe_load((home / 'config.yaml').read_text(encoding='utf-8')) or {}
    return list(((value.get('plugins') or {}).get('enabled') or []))


def _probe_transfer(home):
    root, homes = _prepare_home(home, ['work'])
    work = homes['work']
    from hermes_cli import profiles as hermes_profiles
    _root_loaded(root)
    mobile = sys.modules['beacon_mobile']
    assert mobile.ensure_profile_plugin(work) is True
    archive = hermes_profiles.export_profile('work', str(root / 'work-export'))
    imported = Path(hermes_profiles.import_profile(str(archive), name='copy'))
    _assert_forwarding(imported / 'plugins' / 'beacon', mobile)
    _profile_config(imported, enabled=True)
    imported_manager = _discover_for(imported)
    imported_loaded = _require_beacon(imported_manager)
    assert Path(imported_loaded.module.register.__code__.co_filename).resolve() == (root / 'plugins' / 'beacon' / '__init__.py').resolve()

    clone_home = Path(hermes_profiles.create_profile('cloned', clone_from='default', clone_config=True, no_alias=True))
    copied = clone_home / 'plugins' / 'beacon'
    assert (copied / 'dashboard' / 'plugin_api.py').is_file() and not _is_link(copied)
    assert 'beacon' in _enabled_plugins(clone_home)
    copied_digest = _tree_digest(copied)
    spec = importlib.util.spec_from_file_location('beacon_admin_transfer', root / 'plugins' / 'beacon' / 'admin_api.py')
    admin = importlib.util.module_from_spec(spec)
    sys.modules['beacon_admin_transfer'] = admin
    spec.loader.exec_module(admin)
    admin.update_in_progress = lambda: False
    asked = []
    admin._activate_profile_plugin = lambda profile, key, profile_home: asked.append((profile, key))
    try:
        assert admin.turn_on_for_profiles(['cloned']) == []
    finally:
        if admin._profile_pass_fd is not None:
            os.close(admin._profile_pass_fd)
    assert asked == [('cloned', 'beacon')], asked
    _assert_forwarding(copied, mobile)
    replaced = root / 'plugin-data' / 'beacon' / 'replaced-copies'
    parked = list(replaced.iterdir())
    version = mobile.read_plugin_version(root / 'plugins' / 'beacon' / 'plugin.yaml')
    assert len(parked) == 1 and version and parked[0].name.startswith(f'cloned-{version}-') and _tree_digest(parked[0]) == copied_digest
    clone_loaded = _require_beacon(_discover_for(clone_home))
    assert Path(clone_loaded.module.register.__code__.co_filename).resolve() == (root / 'plugins' / 'beacon' / '__init__.py').resolve()
    return {'export_import': True, 'clone_reconciled': True, 'clone_loaded_root': True}


def _probe_root_missing(home):
    root, homes = _prepare_home(home, ['work', 'old'])
    _root_loaded(root)
    mobile = sys.modules['beacon_mobile']
    assert mobile.ensure_profile_plugin(homes['work']) is True
    old_copy = _install_old_copy(homes['old'])
    old_digest = _tree_digest(old_copy)
    uninstalled = root / 'uninstalled-beacon'
    os.replace(root / 'plugins' / 'beacon', uninstalled)
    with _warnings() as messages:
        assert mobile.ensure_profile_plugin(homes['old']) is False
        assert old_copy.exists() and _tree_digest(old_copy) == old_digest
        assert mobile.ensure_profile_plugin(homes['work']) is False
    work_manager = _discover_for(homes['work'])
    loaded = _beacon_loaded(work_manager)
    assert loaded is not None and loaded.enabled and not loaded.error, getattr(loaded, 'error', None)
    no_hooks = not any(work_manager._hooks.values())
    return {'loaded_without_error': True, 'no_hooks': no_hooks, 'warnings': len(messages)}


def _probe_after_load(home):
    root, homes = _prepare_home(home, ['work'])
    work = homes['work']
    root_manager = _root_loaded(root)
    plugin = _require_beacon(root_manager).module
    _wait_after_load(plugin)
    from hermes_constants import reset_hermes_home_override, set_hermes_home_override

    class Context:
        def __init__(self):
            self.hooks, self.tools, self.sections, self.unloads = [], [], [], []

        def register_tool(self, **kwargs):
            self.tools.append(kwargs.get('name'))

        def register_hook(self, *args):
            self.hooks.append(args)

        def register_system_prompt_section(self, *args):
            self.sections.append(args)

        def on_unload(self, callback):
            self.unloads.append(callback)

    calls = []
    labels = {'_record_gateway_plugin_version': 'version', '_recover_background_jobs': 'recover',
              '_restart_stale_dashboard': 'dashboard', '_follow_agent_phone_keeper': 'keeper'}
    original = {name: getattr(plugin, name) for name in labels}
    for name, label in labels.items():
        setattr(plugin, name, lambda key=label: calls.append(key))
    try:
        own = Context()
        plugin.register(own)
        _wait_after_load(plugin)
        first = list(calls)
        assert own.unloads, 'own home registers its unload'
        calls.clear()
        plugin.register(Context())
        _wait_after_load(plugin)
        second = list(calls)
        calls.clear()
        other = Context()
        token = set_hermes_home_override(work)
        try:
            plugin.register(other)
            _wait_after_load(plugin)
        finally:
            reset_hermes_home_override(token)
        other_steps = list(calls)
    finally:
        for name, value in original.items():
            setattr(plugin, name, value)
    assert first == ['version', 'recover', 'dashboard', 'keeper'], first
    assert second == ['version', 'recover', 'dashboard', 'keeper'], second
    assert other_steps == ['version'], other_steps
    return {'own_runs': 2, 'other_steps': other_steps, 'other_unloads': len(other.unloads)}


def _probe_gateway(home):
    root, homes = _prepare_home(home, ['work'])
    work = homes['work']
    root_manager = _root_loaded(root)
    mobile = sys.modules['beacon_mobile']
    from hermes_cli import plugins, plugins_activation
    spec = importlib.util.spec_from_file_location('beacon_admin_gateway', root / 'plugins' / 'beacon' / 'admin_api.py')
    admin = importlib.util.module_from_spec(spec)
    sys.modules['beacon_admin_gateway'] = admin
    spec.loader.exec_module(admin)
    admin.update_in_progress = lambda: False
    real_reload, real_go_live = plugins_activation.reload_running_gateway, plugins_activation.load_and_go_live
    go_live_results, reload_count = [], [0]
    gateway_answers = [
        {'reloaded': True, 'home': str(work), 'plugins': [], 'activations': []},
        {'reloaded': True, 'home': str(work), 'plugins': ['beacon'], 'activations': [
            {'name': 'beacon', 'key': 'beacon', 'activated_now': {}, 'deferred': {},
             'missing_dependencies': ['beacon-demo-dependency']}]},
        {'reloaded': True, 'home': str(work), 'plugins': ['beacon'], 'activations': [
            {'name': 'beacon', 'key': 'beacon', 'activated_now': {}, 'deferred': {},
             'load_error': 'load timed out after 10s (import + register() never returned)'}]},
        {'reloaded': True, 'home': str(work), 'plugins': [], 'activations': []},
    ]

    def go_live(name):
        result = real_go_live(name)
        go_live_results.append(result)
        return result

    def reload_gateway():
        from hermes_constants import get_hermes_home
        assert Path(get_hermes_home()).resolve() == work.resolve(), 'the reload runs in the profile scope'
        reload_count[0] += 1
        if gateway_answers:
            return gateway_answers.pop(0)
        plugins.discover_plugins(force=True)
        manager = plugins.get_plugin_manager()
        return {'reloaded': True, 'home': str(work), 'plugins': sorted(manager._plugins),
                'activations': plugins_activation.activation_summaries(manager)
                + plugins_activation.dependency_blocked_summaries(manager)}

    plugins_activation.load_and_go_live = go_live
    plugins_activation.reload_running_gateway = reload_gateway
    try:
        assert admin.turn_on_for_profiles(['work']) == []
        assert admin.PROFILES_RELOADS.get('work') is not None, 'a clean in-process load with no gateway Beacon keeps retrying'
        for expected in (2, 3, 4):
            assert admin.turn_on_for_profiles(['work']) == []
            assert admin.PROFILES_RELOADS.get('work') is not None
            assert reload_count[0] == expected, (expected, reload_count[0])
        assert admin.turn_on_for_profiles(['work']) == []
        assert admin.PROFILES_RELOADS.get('work') is None
        later = reload_count[0]
        assert admin.turn_on_for_profiles(['work']) == []
        assert reload_count[0] == later
    finally:
        plugins_activation.load_and_go_live = real_go_live
        plugins_activation.reload_running_gateway = real_reload
        if admin._profile_pass_fd is not None:
            os.close(admin._profile_pass_fd)
    with _scope(work):
        manager = plugins.get_plugin_manager()
    loaded = _require_beacon(manager)
    hooks = sum(len(v) for v in manager._hooks.values())
    assert hooks == 21, hooks
    assert len(go_live_results) == 1 and isinstance(go_live_results[0], dict), go_live_results
    assert 'activated_now' in go_live_results[0] and not go_live_results[0].get('load_error'), go_live_results[0]
    assert not go_live_results[0].get('missing_dependencies'), go_live_results[0]
    assert reload_count[0] == 5, reload_count[0]
    assert admin.PROFILES_RELOADS.get('work') is None
    return {'go_live_calls': len(go_live_results), 'in_process_clean': True, 'reloads': reload_count[0],
            'hooks_loaded': hooks == 21, 'later_reloads': reload_count[0] - later}


def _probe_version(home):
    root, homes = _prepare_home(home, ['work', 'plain', 'off'])
    work, plain, off = homes['work'], homes['plain'], homes['off']
    _profile_config(off, enabled=True, disabled=True)
    _root_loaded(root)
    mobile = sys.modules['beacon_mobile']
    from hermes_cli import plugins_activation
    spec = importlib.util.spec_from_file_location('beacon_admin_version', root / 'plugins' / 'beacon' / 'admin_api.py')
    admin = importlib.util.module_from_spec(spec)
    sys.modules['beacon_admin_version'] = admin
    spec.loader.exec_module(admin)
    admin.update_in_progress = lambda: False
    clean = {'name': 'beacon', 'key': 'beacon', 'activated_now': {}, 'deferred': {}}
    manifest = root / 'plugins' / 'beacon' / 'plugin.yaml'
    current = mobile.read_plugin_version(manifest)
    future = '9999.88.77'
    assert current and current != future
    scopes, reloads, go_live_calls = [], [0], []
    activations = [clean]
    gateway_up = [True]
    real_reload, real_go_live = plugins_activation.reload_running_gateway, plugins_activation.load_and_go_live

    def reload_gateway():
        from hermes_constants import get_hermes_home
        scopes.append(Path(get_hermes_home()).name)
        reloads[0] += 1
        if not gateway_up[0]:
            return None
        return {'reloaded': True, 'home': str(get_hermes_home()), 'plugins': ['beacon'], 'activations': list(activations)}

    def go_live(name):
        go_live_calls.append(name)
        return dict(clean, live_now={'mcp_servers': [], 'skills': []})

    plugins_activation.reload_running_gateway = reload_gateway
    plugins_activation.load_and_go_live = go_live
    try:
        assert admin.turn_on_for_profiles(['work', 'plain', 'off']) == []
        initial = reloads[0]
        assert initial == 2, initial
        assert mobile.forwarded_profiles_version() == current, mobile.forwarded_profiles_version()
        # plain stops forwarding before the root update; off is disabled for its profile.
        _remove_owned(plain / 'plugins' / 'beacon', root)
        (plain / 'plugins' / 'beacon').mkdir()
        (plain / 'plugins' / 'beacon' / 'mine.txt').write_text('owner folder', encoding='utf-8')
        (off / 'plugins' / 'beacon').mkdir(parents=True)
        (off / 'plugins' / 'beacon' / '__init__.py').write_text('edited\n', encoding='utf-8')
        scopes.clear()
        reloads[0] = 0
        go_live_calls.clear()
        manifest.write_text(manifest.read_text(encoding='utf-8').replace('version: ' + current, 'version: ' + future), encoding='utf-8')
        assert admin.turn_on_for_profiles(['work', 'plain', 'off']) == []
        version_scopes = list(scopes)
        version_reloads = reloads[0]
        assert version_reloads == 1 and version_scopes == ['work'], (version_reloads, version_scopes)
        assert mobile.forwarded_profiles_version() == future
        assert (off / 'plugins' / 'beacon' / '__init__.py').read_text(encoding='utf-8') == 'edited\n'
        scopes.clear()
        reloads[0] = 0
        assert admin.turn_on_for_profiles(['work', 'plain', 'off']) == []
        same_version = reloads[0]
        scopes.clear()
        reloads[0] = 0
        admin.PROFILES_RELOADS = {}  # a dashboard restart keeps only the store and the disk
        assert admin.turn_on_for_profiles(['work', 'plain', 'off']) == []
        restart = reloads[0]
        assert go_live_calls == [], go_live_calls

        # A gateway that answered without Beacon loaded nothing: keep the old marker and the pending reload.
        later = '9999.88.78'
        manifest.write_text(manifest.read_text(encoding='utf-8').replace('version: ' + future, 'version: ' + later), encoding='utf-8')
        activations.clear()
        scopes.clear()
        reloads[0] = 0
        assert admin.turn_on_for_profiles(['work', 'plain', 'off']) == []
        failed_reloads = reloads[0]
        failed_recorded = mobile.forwarded_profiles_version()
        failed_pending = admin.PROFILES_RELOADS.get('work') is not None
        assert (failed_reloads, failed_recorded, failed_pending) == (1, future, True), (failed_reloads, failed_recorded, failed_pending)
        # A dashboard restart before the clean answer reads the old marker and asks the gateway again.
        admin.PROFILES_RELOADS = {}
        activations.append(clean)
        scopes.clear()
        reloads[0] = 0
        assert admin.turn_on_for_profiles(['work', 'plain', 'off']) == []
        restart_failure_reloads = reloads[0]
        restart_failure_recorded = mobile.forwarded_profiles_version()
        assert (restart_failure_reloads, restart_failure_recorded) == (1, later), (restart_failure_reloads, restart_failure_recorded)
        assert admin.PROFILES_RELOADS == {}
        # A skipped forwarding profile holds the marker; its return gets the one ask, not the profiles already loaded.
        skipped = '9999.88.79'
        manifest.write_text(manifest.read_text(encoding='utf-8').replace('version: ' + later, 'version: ' + skipped), encoding='utf-8')
        admin.PROFILES_REFUSED['work'] = time.monotonic()
        scopes.clear()
        reloads[0] = 0
        assert admin.turn_on_for_profiles(['work', 'plain', 'off']) == []
        skip_reloads = reloads[0]
        skip_recorded = mobile.forwarded_profiles_version()
        assert (skip_reloads, skip_recorded) == (0, later), (skip_reloads, skip_recorded)
        admin.PROFILES_REFUSED.clear()
        scopes.clear()
        reloads[0] = 0
        assert admin.turn_on_for_profiles(['work', 'plain', 'off']) == []
        unparked_reloads = reloads[0]
        unparked_recorded = mobile.forwarded_profiles_version()
        assert (unparked_reloads, unparked_recorded) == (1, skipped), (unparked_reloads, unparked_recorded)
        # A gateway that is not running needs no reload: the marker can move and a dashboard restart does not ask again.
        down = '9999.88.80'
        manifest.write_text(manifest.read_text(encoding='utf-8').replace('version: ' + skipped, 'version: ' + down), encoding='utf-8')
        gateway_up[0] = False
        scopes.clear()
        reloads[0] = 0
        assert admin.turn_on_for_profiles(['work', 'plain', 'off']) == []
        down_reloads = reloads[0]
        down_recorded = mobile.forwarded_profiles_version()
        down_pending = admin.PROFILES_RELOADS.get('work') is not None
        assert (down_reloads, down_recorded, down_pending) == (1, down, False), (down_reloads, down_recorded, down_pending)
        gateway_up[0] = True
        scopes.clear()
        reloads[0] = 0
        assert admin.turn_on_for_profiles(['work', 'plain', 'off']) == []
        down_later_reloads = reloads[0]
        assert down_later_reloads == 0, down_later_reloads
    finally:
        plugins_activation.reload_running_gateway = real_reload
        plugins_activation.load_and_go_live = real_go_live
        if admin._profile_pass_fd is not None:
            os.close(admin._profile_pass_fd)
    return {'initial_reloads': initial, 'version_reloads': version_reloads, 'version_scopes': version_scopes,
            'same_version_reloads': same_version, 'restart_reloads': restart, 'recorded': future,
            'failed_reloads': failed_reloads, 'failed_recorded': failed_recorded, 'failed_pending': failed_pending,
            'restart_failure_reloads': restart_failure_reloads, 'restart_failure_recorded': restart_failure_recorded,
            'skip_reloads': skip_reloads, 'skip_recorded': skip_recorded,
            'unparked_reloads': unparked_reloads, 'unparked_recorded': unparked_recorded,
            'down_reloads': down_reloads, 'down_recorded': down_recorded, 'down_pending': down_pending,
            'down_later_reloads': down_later_reloads}


def _probe_main(argv):
    if len(argv) != 3 or argv[0] != '--probe':
        raise SystemExit('usage: --probe <scenario> <hermes-root>')
    scenario, home = argv[1], Path(argv[2])
    handlers = {
        'forwarding': _probe_forwarding,
        'notices': _probe_notices,
        'oldcopy': _probe_old_copy,
        'guards': _probe_guards,
        'failures': _probe_failures,
        'transfer': _probe_transfer,
        'rootmissing': _probe_root_missing,
        'afterload': _probe_after_load,
        'gateway': _probe_gateway,
        'version': _probe_version,
    }
    result = handlers[scenario](home)
    print(_RESULT + json.dumps(result, sort_keys=True))
    return 0


if __name__ == '__main__':
    raise SystemExit(_probe_main(sys.argv[1:]))
