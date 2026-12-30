"""Everything Beacon uses from Hermes exists in the Hermes under test (HERMES_AGENT_SOURCE), read from source.

The plugin's needs come from its own imports and attribute uses (compat.py); the app's from its native method
names and HTTP addresses. A Hermes release that renames any of them fails here first, by name.

shortcut: addresses are compared by path, not HTTP verb (the app often picks the verb at run time); add verbs if Hermes changes one.
"""
import importlib.util
import inspect
import os
import re
import json
import subprocess
import sys
import textwrap
import types
from pathlib import Path

import pytest

PLUGIN = Path(__file__).resolve().parents[1]
APP = PLUGIN.parents[1] / 'beacon-android' / 'app' / 'src' / 'main' / 'java'


def _compat():
    spec = importlib.util.spec_from_file_location('beacon_compat_under_test', PLUGIN / 'compat.py')
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


@pytest.fixture(scope='module')
def hermes():
    location = os.environ.get('HERMES_AGENT_SOURCE')
    if not location:
        pytest.skip('Set HERMES_AGENT_SOURCE to check against a Hermes source tree')
    return Path(location)


@pytest.fixture(scope='module')
def app_source():
    if not APP.is_dir():
        pytest.skip('No Beacon app source beside this plugin')
    return '\n'.join(p.read_text(encoding='utf-8') for p in sorted(APP.rglob('*.kt')))


def _routes(files, prefix=''):
    found = set()
    for path in files:
        text = path.read_text(encoding='utf-8-sig', errors='replace')
        found |= {prefix + r for r in re.findall(r'@\w+\.(?:get|post|put|patch|delete|api_route|websocket)\(\s*[\'"]([^\'"]+)[\'"]', text)}
    return found


def _beacon_routes():
    """The plugin's own routes as the dashboard mounts them, with each sub-router's include prefix."""
    mount = (PLUGIN / 'dashboard' / 'plugin_api.py').read_text(encoding='utf-8')
    prefixes = dict(re.findall(r"include_router\(sys\.modules\['beacon_(\w+)'\][^\n]*?prefix='([^']+)'", mount))
    return set().union(*(_routes([p], '/api/plugins/beacon' + prefixes.get(p.stem, ''))
                         for p in PLUGIN.rglob('*.py') if 'tests' not in p.relative_to(PLUGIN).parts))


def _matches(path, routes):
    """An app part built at run time ($x, ${…}) or a route parameter ({x}) matches any segment; an address the app
    extends at run time (a trailing '/' or a built last part) matches the routes below it."""
    parts = path.split('?')[0].rstrip('/').split('/')
    open_ended = path.endswith('/') or '$' in parts[-1]
    for route in routes:
        segments = route.rstrip('/').split('/')
        if len(segments) < len(parts) or len(segments) > len(parts) and not open_ended:
            continue
        if all('$' in p or s.startswith('{') or p == s for p, s in zip(parts, segments)):
            return True
    return False


def test_every_hermes_name_the_plugin_uses_exists(hermes):
    compat = _compat()
    assert compat.missing(compat.needs(), hermes) == []


def test_sessions_only_accepts_the_health_gateway_arguments(hermes):
    source = hermes / 'gateway' / 'run_sessions_only.py'
    if not source.is_file():
        pytest.skip('This Hermes source has no optional gateway.run_sessions_only module')
    # Load the selected file: the current venv can expose its module even with an older PYTHONPATH.
    spec = importlib.util.spec_from_file_location('gateway.run_sessions_only', source)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    inspect.signature(module.owner_is_sessions_only).bind(Path('.'), expected_pid=1)


def test_startup_does_not_report_the_optional_voice_validator_as_a_missing_hermes_name(hermes, monkeypatch):
    monkeypatch.setitem(sys.modules, 'jsonschema', None)
    compat = _compat()
    assert not any(gap.startswith('jsonschema') for gap in compat.missing(compat.needs(), hermes))


def test_every_private_hermes_name_is_documented():
    location = os.environ.get('HERMES_PLUGIN_VALIDATOR_SOURCE') or os.environ.get('HERMES_AGENT_SOURCE')
    if not location or not (Path(location) / 'hermes_cli' / 'data' / 'plugin_api.json').is_file():
        pytest.fail('Set HERMES_PLUGIN_VALIDATOR_SOURCE to an upstream Hermes checkout containing hermes_cli/data/plugin_api.json.')
    validator = Path(location)
    # Let the unmodified upstream validator classify the plugin, isolated from test doubles.
    script = (
        'import json,sys; from pathlib import Path; sys.path.insert(0,sys.argv[1]); '
        'from hermes_cli.plugin_validate_private_imports import private_import_findings,private_attribute_findings; '
        'root=Path(sys.argv[2]); print(json.dumps(private_import_findings(root)+private_attribute_findings(root)))'
    )
    actual = json.loads(subprocess.check_output(
        [sys.executable, '-X', 'utf8', '-c', script, str(validator), str(PLUGIN)], text=True))
    compat = _compat()
    documented = [name for names in compat.PRIVATE_HERMES.values() for name in names]
    # Duplicate imports of one name share its documented contract, wherever they are used.
    assert len(documented) == len(set(documented))
    # A moved module keeps its documented entry under the old spelling; the validator of an older Hermes
    # does not know the new top-level package, so both it and the newest one compare equal here.
    assert {compat.documented(finding.split(' ', 1)[1]) for finding in actual} == set(documented)


def test_missing_optional_estop_is_not_an_incompatibility(tmp_path):
    compat = _compat()
    missing = compat.missing_private(compat.Source(tmp_path), compat.needs())
    assert not any(gap.startswith('agent.estop.get_state ') for gap in missing)


def test_missing_optional_automation_is_not_an_incompatibility(tmp_path):
    compat = _compat()
    missing = compat.missing_private(compat.Source(tmp_path), compat.needs())
    for name in ('hermes_cli.loops.LoopState', 'hermes_cli.loops.response_signals_complete', 'hermes_cli.heartbeat.HeartbeatState',
                 'tui_gateway.methods_session_control._safe_loop_snapshot',
                 'tui_gateway.methods_session_control._safe_heartbeat_snapshot', 'gateway.restart_when_idle.cancel_update_pause',
                 'hermes_cli.web_server_gateway._gateway_subcommand', 'hermes_cli.web_server_gateway._profile_action_environment'):
        assert not any(gap.startswith(name + ' ') for gap in missing)


def test_kept_gateway_control_name_is_reported_with_its_feature(tmp_path):
    compat = _compat()
    (tmp_path / 'gateway').mkdir()
    module = tmp_path / 'gateway' / 'control_socket.py'
    module.write_text('def renamed_gateway_control(): pass\n', encoding='utf-8')
    assert ('gateway.control_socket.query_gateway_control (Gateway restart, update and plugin administration)'
            in compat.missing_private(compat.Source(tmp_path)))
    module.write_text('def query_gateway_control(): pass\n', encoding='utf-8')
    assert not any(gap.split(' ', 1)[0] == 'gateway.control_socket.query_gateway_control'
                   for gap in compat.missing_private(compat.Source(tmp_path)))
    module.write_text('def query_gateway_control_checked(): pass\n', encoding='utf-8')
    assert not any(gap.split(' ', 1)[0] == 'gateway.control_socket.query_gateway_control_checked'
                   for gap in compat.missing_private(compat.Source(tmp_path)))


def test_kept_legacy_method_is_checked_only_when_the_legacy_store_is_used(tmp_path):
    compat = _compat()
    (tmp_path / 'hermes_state.py').write_text('class SessionDB: pass\n', encoding='utf-8')
    assert any('SessionDB._read_ctx' in gap for gap in compat.missing_private(compat.Source(tmp_path)))
    (tmp_path / 'persistence_assembly.py').write_text('def open_persistence_reader(): pass\n', encoding='utf-8')
    assert not any('SessionDB._read_ctx' in gap for gap in compat.missing_private(compat.Source(tmp_path)))


def test_startup_records_the_private_contract_once_even_when_both_entry_points_check(hermes, monkeypatch, caplog):
    compat = _compat()
    gap = 'gateway.control_socket.query_gateway_control (Gateway restart, update and plugin administration)'
    reads = []
    monkeypatch.setattr(compat, 'hermes_source', lambda: hermes)
    monkeypatch.setattr(compat, 'requirements_and_hooks', lambda: reads.append('parse') or ([], []))
    monkeypatch.setattr(compat, 'missing_private', lambda source, requirements=(): [gap])
    assert compat.observed_status()['state'] == 'unknown'
    compat.check_hermes()
    compat.check_hermes()
    assert reads == ['parse']
    assert compat.observed_status() == {'state': 'incompatible', 'missing': [gap]}
    assert sum(gap in record.getMessage() for record in caplog.records) == 1


def test_startup_names_unmounted_and_renamed_native_routes(tmp_path, monkeypatch, caplog):
    compat = _compat()
    routers = tmp_path / 'hermes_cli' / 'web_routers'
    routers.mkdir(parents=True)
    (routers / 'files.py').write_text(
        '@router.get("/api/fs/read-text")\ndef fs_read_text(): pass\n', encoding='utf-8',
    )
    (routers / 'actions.py').write_text(
        '@status_router.get("/api/renamed/{name}/status")\ndef get_action_status(): pass\n', encoding='utf-8',
    )
    (routers.parent / 'web_server.py').write_text(
        'from hermes_cli.web_routers import files, actions\napp.include_router(actions.status_router)\n', encoding='utf-8',
    )
    monkeypatch.setattr(compat, 'hermes_source', lambda: tmp_path)
    monkeypatch.setattr(compat, 'requirements_and_hooks', lambda: ([], []))
    monkeypatch.setattr(compat, 'missing_private', lambda source, requirements=(): [])
    monkeypatch.setattr(compat, 'missing_hooks', lambda *args: [])
    compat.check_hermes()
    status = compat.observed_status()
    assert status['state'] == 'incompatible'
    for route in ('/api/fs/read-text', '/api/actions/{name}/status'):
        assert any(route in entry for entry in status['missing'])
        assert route in caplog.text


def test_a_private_name_the_plugin_reads_only_when_hermes_has_it_is_not_a_gap(tmp_path):
    # 316: an older Hermes has no sessions-only mode. Its import is guarded, so the mode is reported as unknown rather than as a gap:
    # naming the name here would tell the owner to update Beacon for a feature that fails open and shows nothing.
    compat = _compat()
    gateway = tmp_path / 'gateway'
    gateway.mkdir()
    (gateway / 'status.py').write_text('', encoding='utf-8')
    (gateway / 'run_sessions_only.py').write_text('def owner_is_sessions_only(home): return False\n', encoding='utf-8')
    (tmp_path / 'health_api.py').write_text(
        'def _sessions_only():\n'
        '    try:\n'
        '        from gateway.run_sessions_only import owner_is_sessions_only\n'
        '    except ImportError:\n'
        '        return None\n'
        '    return owner_is_sessions_only("home")\n', encoding='utf-8')
    requirements = compat.needs(tmp_path)
    assert [entry[1] for group in requirements for entry in group if entry[4]] == ['owner_is_sessions_only']
    (gateway / 'run_sessions_only.py').unlink()
    assert not any('owner_is_sessions_only' in gap
                   for gap in compat.missing_private(compat.Source(tmp_path), requirements))


def test_the_mcp_package_layout_reports_a_missing_packaged_binding(tmp_path):
    compat = _compat()
    package = tmp_path / 'tools' / 'mcp'
    package.mkdir(parents=True)
    (package / '__init__.py').touch()
    (package / 'client.py').touch()
    missing = compat.missing_private(compat.Source(tmp_path))
    assert any(entry.startswith('tools.mcp.config._load_mcp_config ') for entry in missing)


def test_startup_checks_parse_each_plugin_file_once(tmp_path, monkeypatch):
    from unittest.mock import Mock
    compat = _compat()
    (tmp_path / 'first.py').write_text("from pathlib import Path\nctx.register_hook('wake', cb)\n")
    (tmp_path / 'second.py').write_text("import sys\nctx.register_hook('end', cb)\n")
    (tmp_path / 'tests').mkdir()
    (tmp_path / 'tests' / 'ignored.py').write_text('invalid python')
    expected = compat.needs(tmp_path), compat.hooks(tmp_path)
    assert expected[0] and expected[1] == [('end', 'second.py'), ('wake', 'first.py')]
    parse = Mock(wraps=compat.ast.parse)
    monkeypatch.setattr(compat.ast, 'parse', parse)
    assert compat.requirements_and_hooks(tmp_path) == expected
    assert parse.call_count == 2


def test_hermes_still_words_its_live_session_refusal_the_way_the_restart_code_reads_it(hermes):
    # admin_api.restart_error_code tells `live_sessions` from `failed` by this wording; a Hermes that rewords it needs a new match.
    guards = hermes.joinpath('hermes_cli', 'gateway_lifecycle_guards.py').read_text(encoding='utf-8-sig')
    assert 'live session' in guards
    assert "'restart_error'" in hermes.joinpath('hermes_cli', 'web_server_gateway.py').read_text(encoding='utf-8-sig').replace('"', "'")


def test_hermes_still_offers_its_forced_gateway_restart(hermes):
    # admin_api.native_plugin_restart forces the owner's restart through _spawn_gateway_restart(profile, interrupt=True).
    server = hermes.joinpath('hermes_cli', 'web_server.py').read_text(encoding='utf-8-sig')
    assert re.search(r'def _spawn_gateway_restart\(profile[^)]*\*, interrupt: bool = False\)', server)
    assert '"--interrupt"' in server


def _text(hermes, *parts):
    return hermes.joinpath(*parts).read_text(encoding='utf-8-sig')


def _hermes_text(hermes, *parts):
    """A Hermes file at its current module spelling, or the old spelling before Hermes moved it."""
    compat = _compat()
    relative = Path(*parts)
    module = '.'.join(relative.with_suffix('').parts)
    for candidate in compat.moved(module):
        path = hermes.joinpath(*candidate.split('.')).with_suffix('.py')
        if path.is_file():
            return path.read_text(encoding='utf-8-sig')
    return _text(hermes, *parts)


def test_hermes_still_takes_the_one_install_the_app_sends_for_install_update_and_repair(hermes):
    # app: pluginInstallBody = {identifier, enable:true, force:true, ref:<40-hex release commit>}; the app's policy lets exactly that through.
    models = _text(hermes, 'hermes_cli', 'web_models.py')
    body = re.search(r'class _AgentPluginInstallBody\(BaseModel\):(.*?)\n\S', models, re.S).group(1)
    for field in ('identifier', 'force', 'enable', 'ref'):
        assert re.search(rf'^\s+{field}\s*:', body, re.M), field
    assert re.search(r'@router\.post\("/api/dashboard/agent-plugins/install"\)', _text(hermes, 'hermes_cli', 'web_routers', 'dashboard_ui.py'))
    # ref is a full commit; a forced reinstall of the same source replaces the code and carries the owner's own files; the answer says if a restart is needed
    assert '_EXACT_COMMIT_RE = re.compile(r"^[0-9a-fA-F]{40}$")' in _text(hermes, 'hermes_cli', 'plugins_cmd_git.py')
    install = _text(hermes, 'hermes_cli', 'plugins_cmd_install.py')
    assert '`install --force --ref` is the documented way to move a pin' in install and '_carry_user_files' in install
    assert '"restart_required": not reloaded or bool(missing)' in _text(hermes, 'hermes_cli', 'plugins_activation.py')


def test_hermes_still_refuses_git_pull_updates_of_a_pinned_plugin(hermes):
    # Why the app updates through the pinned install and never through `.../beacon/update` (a pinned plugin cannot be pulled).
    update = _text(hermes, 'hermes_cli', 'plugins_cmd_update.py')
    assert 'install_record.get("pinned") is True' in update and "is pinned to {rec.get('revision')}" in update


def test_hermes_still_never_lets_a_forced_install_pass_a_dangerous_scan(hermes):
    # The app sends force:true on every install, update and repair. That is safe only because of Hermes' own rule that --force accepts a
    # "caution" verdict and never a "dangerous" one, and because a block comes back as an HTTP 400 the app reads as a refusal.
    scanner = hermes / 'hermes_cli' / 'plugins_install_scan.py'
    if not scanner.is_file():
        scanner = hermes / 'tools' / 'plugin_guard.py'
    assert '--force does not override a dangerous verdict.' in scanner.read_text(encoding='utf-8-sig')
    ui = _text(hermes, 'hermes_cli', 'web_routers', 'dashboard_ui.py')
    assert re.search(r'if not result\.get\("ok"\):\s+raise HTTPException\(status_code=400, detail=result\.get\("error"\) or fallback_error\)', ui)
    # The install route lets no flag through as "the client decides": a scan block there is the 400, never a 200 with scan_blocked.
    install_route = re.search(r'async def post_agent_plugin_install\(.*?return result', ui, re.S).group(0)
    assert 'client_decides' not in install_route
    # The 400 says "Security scan blocked ...": the app shows that as its own line instead of "Hermes couldn't do that".
    assert 'f"Security scan blocked plugin install: {reason}' in _text(hermes, 'hermes_cli', 'plugins_cmd.py')
    assert '"error": str(exc), "scan_blocked": True' in _text(hermes, 'hermes_cli', 'plugins_cmd_install.py')


def test_hermes_still_lists_beacon_the_way_the_repair_reads_it(hermes):
    # app: hubPluginOf reads the `beacon` row of GET /api/dashboard/plugins/hub: name, version, runtime_status ("enabled" is on).
    assert re.search(r'@router\.get\("/api/dashboard/plugins/hub"\)', _text(hermes, 'hermes_cli', 'web_routers', 'dashboard_ui.py'))
    dashboard = _text(hermes, 'hermes_cli', 'web_server_dashboard.py')
    row = re.search(r'rows\.append\(\{(.*?)\n        \}\)', dashboard, re.S).group(1)
    for key in ('"name"', '"version"', '"runtime_status"'):
        assert key in row, key
    assert 'payload = {\n        "plugins": rows,' in dashboard
    assert 'runtime_status = "inactive"' in dashboard
    assert re.search(r'def _plugin_status\(.*?return "enabled".*?return "not enabled"', _text(hermes, 'hermes_cli', 'plugins_cmd.py'), re.S)


def test_hermes_still_mounts_a_plugin_that_was_not_mounted_on_its_first_request(hermes):
    # The repair's "missing / off / never loaded" ends without a restart only because of this fallback, and a mounted plugin is never re-mounted.
    dashboard = _text(hermes, 'hermes_cli', 'web_server_dashboard.py')
    assert 'class _PluginApiHotMount' in dashboard and 'def _try_hot_mount_plugin_api(name: str) -> bool:' in dashboard
    assert "if _plugin_api_mounted(app, name):  # a mounted plugin's unknown subpath: no disk rescan" in dashboard


def test_hermes_still_launches_its_gateway_as_gateway_run(hermes):
    # __init__._is_gateway_process records the gateway's plugin version only for a process launched as `gateway run`.
    main = hermes.joinpath('hermes_cli', 'main.py').read_text(encoding='utf-8-sig')
    assert re.search(r'def _argv_is_gateway_run\(.*\n.*"gateway".*"run"', main)


def test_the_check_names_a_renamed_hermes_function(hermes):
    compat = _compat()
    present = (('tui_gateway.server', None, '_sessions', 'native.py', False),)
    renamed = (('tui_gateway.server', None, '_sessions_renamed_in_a_later_hermes', 'native.py', False),)
    alternative = renamed + present
    assert compat.missing([present, alternative], hermes) == []
    assert compat.missing([renamed], hermes) == ['tui_gateway.server._sessions_renamed_in_a_later_hermes (native.py)']


# The Watch, the check-in task and scheduled callbacks reach Hermes' cron by these private spellings: no public Hermes API creates a
# script job (no_agent), changes a job's own fields or lists the paused ones (cron.manage cannot; Lane NR, row 5).
WATCH_CRON_NAMES = {'_cron_profile_home', '_call_cron_for_profile', '_create_cron_job_sync', '_mutate_cron_for_profile'}


def test_the_private_cron_names_the_watch_uses_are_watched_and_exist(hermes):
    compat = _compat()
    groups = [group for group in compat.needs() if any(entry[0] == 'hermes_cli.web_server_cron' for entry in group)]
    watched = {entry[1] for group in groups for entry in group if entry[0] == 'hermes_cli.web_server_cron'}
    assert WATCH_CRON_NAMES <= watched, sorted(WATCH_CRON_NAMES - watched)
    assert compat.missing(groups, hermes) == []


def test_a_renamed_cron_helper_says_which_features_need_a_beacon_update(hermes):
    compat = _compat()
    renamed = (('hermes_cli.web_server_cron', '_mutate_cron_for_profile_renamed_in_a_later_hermes', None, 'proactive.py', False),)
    gone = compat.missing([renamed], hermes)
    assert gone == ['hermes_cli.web_server_cron._mutate_cron_for_profile_renamed_in_a_later_hermes (proactive.py)']
    assert compat.stopped(gone) == ['The Watch, check-in calls and scheduled callbacks need a Beacon update for this Hermes']
    assert compat.stopped(['tui_gateway.server._sessions_renamed (native.py)']) == []


def test_every_native_method_the_app_calls_exists(hermes, app_source):
    methods = set(re.findall(r'\b(?:nativeRpc|rpc)\(\s*"([a-z_]+(?:\.[a-z_]+)+)"', app_source))
    assert len(methods) > 20, 'the app call pattern changed; update this test'
    # Each name must be the first argument of some call (as @method("...") and its helpers register them); any callee counts.
    registered = set()
    for path in hermes.joinpath('tui_gateway').rglob('*.py'):
        registered |= set(re.findall(r'\b\w+\(\s*["\']([a-z_]+(?:\.[a-z_]+)+)["\']', path.read_text(encoding='utf-8-sig', errors='replace')))
    assert sorted(methods - registered) == []


def _optional_routes(app_source):
    """The routes the app calls only when Hermes' own answer says it can (app: NativeOperationPolicy.optionalHermesRoutes).
    Such a route must exist on the Hermes that has the feature and may be absent on an older one, so it is not a gap there — the
    same way a guarded private import is not (see test_a_private_name_the_plugin_reads_only_when_hermes_has_it_is_not_a_gap)."""
    match = re.search(r'internal val optionalHermesRoutes = setOf\((.*?)\n\)', app_source, re.S)
    return set(re.findall(r'"(/api/[^"]+)"', match.group(1))) if match else set()


def test_every_http_address_the_app_calls_exists(hermes, app_source):
    called = set(re.findall(r'\b(?:nativeGet|nativeRequest|get|post|request)\(\s*"(/api/[^"(]+)"', app_source))
    # Addresses dispatched by the app's native adapter never reach Hermes over HTTP.
    virtual = set(re.findall(r'"(/api/[^"]+)"(?=(?:\s*,\s*"[^"]+")*\s*->)', app_source))
    native = APP.joinpath('dev/hermes/android/data/NativeOperations.kt').read_text(encoding='utf-8')
    handlers = set(re.findall(r'\bprivate\s+suspend\s+fun\s+(\w+)\s*\(', native))
    # A guarded prefix must return an adapter-local handler; HTTP forwards remain checked.
    prefixes = re.findall(r'\bif\s*\(path\.startsWith\("(/api/[^"]+)"\)\)\s*\{\s*'
                          r'require\(method\s*==\s*"GET"\)\s*\{[^}]*\}\s*return\s+(\w+)\(', native)
    virtual |= {path for path in called for prefix, handler in prefixes if handler in handlers and path.startswith(prefix)}
    # A one-line dispatch to the app's own schedules adapter (NativeSchedules.call) is adapter-local too: it maps
    # the virtual /api/crons addresses to Hermes' cron routes and never forwards them over HTTP. An HTTP verb call
    # through the client (c.get, c.post, ...) does not match and stays checked.
    adapter_prefixes = re.findall(r'\bif\s*\(path\.startsWith\("(/api/[^"]+)"\)\)\s*return\s+'
                                  r'(?:[\w.]+\.)?NativeSchedules\([^)]*\)\.call\(\s*path\b', native)
    virtual |= {path for path in called for prefix in adapter_prefixes if path.startswith(prefix)}
    hermes_routes = _routes(list(hermes.joinpath('hermes_cli').rglob('*.py')))
    beacon_routes = _beacon_routes()
    optional = _optional_routes(app_source)
    gone = []
    for path in sorted(called - virtual - optional):
        bundled = re.match(r'/api/plugins/([a-z_-]+)/', path)
        if path.startswith('/api/plugins/beacon/'):
            routes = beacon_routes
        elif bundled:
            routes = _routes(list(hermes.joinpath('plugins', bundled.group(1)).rglob('*.py')), '/api/plugins/' + bundled.group(1))
        else:
            routes = hermes_routes
        if not _matches(path, routes):
            gone.append(path)
    assert len(called) > 30, 'the app call pattern changed; update this test'
    assert not _matches('/api/cron/jobs-renamed-in-a-later-hermes', hermes_routes)
    assert gone == []


def test_native_prefix_dispatch_does_not_hide_a_missing_http_address(hermes, app_source):
    missing = '/api/mobile/receipts-renamed/$submission'
    with pytest.raises(AssertionError, match=re.escape(missing)):
        test_every_http_address_the_app_calls_exists(hermes, app_source + f'\nc.get("{missing}")')



def test_an_optional_route_is_read_from_the_apps_own_declaration(app_source):
    # Red on the older Hermes first: before this declaration, /api/hermes/update/cancel (idea 241) was reported as a gap there.
    declared = _optional_routes(app_source)
    assert declared == {'/api/hermes/update/cancel'}
    called = set(re.findall(r'\b(?:nativeGet|nativeRequest|get|post|request)\(\s*"(/api/[^"(]+)"', app_source))
    assert declared <= called, 'a declared optional route the app never calls is a dead declaration'
    assert _optional_routes('c.get("/api/hermes/update/cancel")') == set(), 'without the declaration the route is still checked'


def test_settings_read_surfaces_and_plugin_route_exist_in_each_hermes_source(hermes, app_source):
    """The settings read is guarded, not a new optional declaration: both supported Hermes trees expose both
    Hermes routes and the optional plugin route, while a source without either route still fails open."""
    compat = _compat()
    source = compat.Source(hermes)
    assert source.has('hermes_cli.web_routers.models', 'get_auxiliary_models')
    assert source.has('hermes_cli.web_routers.config_env', 'get_config')
    models = _text(hermes, 'hermes_cli', 'web_routers', 'models.py')
    config = _text(hermes, 'hermes_cli', 'web_routers', 'config_env.py')
    assert re.search(r'@\w+\.get\(\s*[\'"]/api/model/auxiliary[\'"]', models)
    assert re.search(r'@\w+\.get\(\s*[\'"]/api/config[\'"]', config)
    assert '/api/plugins/beacon/mobile/hermes-settings' in _beacon_routes()
    assert '"/api/plugins/beacon/mobile/hermes-settings"' in app_source
    assert 'hermes_settings_api' in (PLUGIN / 'dashboard' / 'plugin_api.py').read_text(encoding='utf-8')


def _needs_of(source):
    import ast
    compat = _compat()
    found = []
    compat._scan(ast.parse(source).body, {}, 'fixture.py', found)
    return [tuple(e[:3] + (e[4],) for e in group) for group in found]


def test_the_scanner_reads_imports_attributes_and_fallbacks_as_written():
    needs = _needs_of("""
from tui_gateway import server
import hermes_state as state
from beacon_mobile import settings
def uses(row):
    server._sessions
    getattr(server, '_maybe', None)
    getattr(server, '_needed')
def shadowed(server):
    server.anything
try:
    from tui_gateway.session_history import _history_to_messages
except ImportError:
    from tui_gateway.server import _history_to_messages
try:
    import firebase_admin
except ImportError:
    firebase_admin = None
def read_yaml(path):
    try:
        from hermes_cli.config import read_config_doc
    except ImportError:
        import yaml
        return yaml.safe_load(path)
    return read_config_doc(path)
""")
    assert (('tui_gateway', 'server', None, False),) in needs
    assert (('tui_gateway', 'server', '_sessions', False),) in needs
    assert (('tui_gateway', 'server', '_needed', False),) in needs
    assert not any(e[2] in ('_maybe', 'anything') for g in needs for e in g), 'a default or a parameter is not a need'
    assert not any(e[0].startswith('beacon_') for g in needs for e in g), "the plugin's own siblings are not Hermes'"
    assert (('tui_gateway.session_history', '_history_to_messages', None, False),
            ('tui_gateway.server', '_history_to_messages', None, False)) in needs, 'either import serves'
    assert (('firebase_admin', None, None, True),) in needs, 'an ImportError-only guard marks an optional import'
    assert (('yaml', None, 'safe_load', True),) in needs, 'an attribute of a fallback-only import is optional, as the import is'


def test_the_interrupt_check_reads_the_hermes_module(monkeypatch):
    compat = _compat()
    context = types.ModuleType('tools.context')
    context.is_interrupted = lambda: True
    monkeypatch.setitem(sys.modules, 'tools.context', context)
    assert compat.is_interrupted() is True


def test_the_interrupt_check_fails_open_when_hermes_has_neither_module(monkeypatch):
    compat = _compat()
    monkeypatch.setitem(sys.modules, 'tools.context', None)
    assert compat.is_interrupted() is False


def test_the_interrupt_private_name_reads_the_context_module(tmp_path):
    compat = _compat()
    tools = tmp_path / 'tools'
    tools.mkdir()
    gaps = lambda: [gap for gap in compat.missing_private(compat.Source(tmp_path)) if 'is_interrupted' in gap]
    (tools / 'context.py').write_text('def is_interrupted():\n    return False\n', encoding='utf-8')
    assert gaps() == []
    (tools / 'context.py').unlink()
    assert gaps() == ['tools.context.is_interrupted (Approval, clarification and cancellation)']


def _write_hermes_module(root, module, name=None):
    path = root.joinpath(*module.split('.')).with_suffix('.py')
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(f'def {name}(): pass\n' if name else '# module\n', encoding='utf-8')


def test_every_moved_module_keeps_its_old_documented_spelling():
    compat = _compat()
    for old, new in compat.MOVED_MODULES.items():
        assert compat.moved(old) == (new, old)
        assert compat.documented(new) == old
        assert compat.documented(new + '.name') == old + '.name'
        assert compat.documented(old + '.name') == old + '.name'


@pytest.mark.parametrize('binding', [
    'tools.approval', 'tools.approval.list_gateway_approvals',
    'tools.approval_context', 'tools.approval_context._approval_turn_id',
    'tools.approval_context._get_approval_timeout', 'tools.approval_context._normalize_approval_mode',
    'tools.approval_prompt.request_elicitation_consent', 'tools.approval_smart._smart_verdict',
    'tools.clarify_gateway.get_clarify_timeout', 'tools.bot_mode_probe.strip_legacy_protocol',
    'tools.tool_search.is_connector_name', 'tools.tool_search.normalize_tool_call_entries',
])
def test_a_moved_private_binding_is_accepted_at_either_spelling(tmp_path, binding):
    compat = _compat()
    new, old = compat.moved(binding)
    assert new != old

    def gaps(root):
        return [gap for gap in compat.missing_private(compat.Source(root)) if gap.startswith(binding + ' (')]

    def place(root, spelling):
        module, _, name = spelling.rpartition('.')
        _write_hermes_module(root, module, name if binding.count('.') else None)

    place(tmp_path / 'new', new)
    assert gaps(tmp_path / 'new') == []
    place(tmp_path / 'old', old)
    assert gaps(tmp_path / 'old') == []
    (tmp_path / 'none').mkdir()
    assert len(gaps(tmp_path / 'none')) == 1, 'a name at neither location is reported at the old spelling'


# Turning Beacon on for another profile reaches Hermes' own enable by these private spellings: Hermes has no profile-scoped enable route, its name
# resolver only sees the active profile's own plugins, and the one way it changes plugins.enabled is the PM transaction behind `_activate_key`.
PROFILE_ENABLE_NAMES = {'_resolve_plugin_key', '_activate_key', '_get_enabled_set', '_get_disabled_set'}


def test_the_profile_enable_names_are_watched_and_exist(hermes):
    compat = _compat()
    groups = [group for group in compat.needs() if any(entry[:2] == ('hermes_cli', 'plugins_cmd') or entry[0] == 'hermes_cli.web_server_profiles' for entry in group)]
    watched = {entry[2] for group in groups for entry in group if entry[:2] == ('hermes_cli', 'plugins_cmd') and entry[2]}
    assert PROFILE_ENABLE_NAMES <= watched, sorted(PROFILE_ENABLE_NAMES - watched)
    scope = [entry for group in groups for entry in group if entry[:2] == ('hermes_cli.web_server_profiles', '_config_profile_scope')]
    assert any(entry[3] == 'admin_api.py' for entry in scope), 'the scope helper the enable runs in is watched too'
    activation = [entry for group in compat.needs() for entry in group
                  if entry[:2] in (('hermes_cli.plugins_activation', 'load_and_go_live'),
                                   ('hermes_cli.plugins_activation', 'reload_running_gateway'))]
    assert {entry[1] for entry in activation if entry[3] == 'admin_api.py'} == {'load_and_go_live', 'reload_running_gateway'}, \
        'the live gateway load and reload are watched too'
    assert compat.missing(groups, hermes) == []


def _function(path, name):
    import ast
    tree = ast.parse(path.read_text(encoding='utf-8-sig'))
    return next(node for node in tree.body if isinstance(node, ast.FunctionDef) and node.name == name)


def test_hermes_enable_still_has_the_shape_the_route_relies_on(hermes):
    """Read from source, never imported: the key resolver, the activation that is the PM transaction, the selection read-back and the scope."""
    import ast
    commands = hermes / 'hermes_cli' / 'plugins_cmd.py'
    resolve = _function(commands, '_resolve_plugin_key')
    assert [a.arg for a in resolve.args.args] == ['name']
    activate = _function(commands, '_activate_key')
    assert [a.arg for a in activate.args.args] == ['key'] and [a.arg for a in activate.args.kwonlyargs][:1] == ['enable']
    called = {n.func.id for n in ast.walk(activate) if isinstance(n, ast.Call) and isinstance(n.func, ast.Name)}
    assert '_set_plugin_enabled' in called, 'activation goes through the PM transaction, which Hermes says every enable surface must use'
    admission = _function(commands, '_set_plugin_enabled')
    assert '_admit_and_save_plugin_sets' in {n.func.id for n in ast.walk(admission) if isinstance(n, ast.Call) and isinstance(n.func, ast.Name)}
    assert '_get_enabled_set' in commands.read_text(encoding='utf-8-sig')
    # plugins.disabled is the deny-list Hermes' loader obeys over plugins.enabled; the phone's own turn-on and the background pass leave a profile it names alone.
    assert '_get_disabled_set = functools.partial(_config_name_set, "plugins", "disabled")' in commands.read_text(encoding='utf-8-sig')
    scope = _function(hermes / 'hermes_cli' / 'web_server_profiles.py', '_config_profile_scope')
    assert [a.arg for a in scope.args.args] == ['profile']
    assert any((isinstance(d, ast.Name) and d.id == 'contextmanager') for d in scope.decorator_list)
    # The name resolver scans bundled plus the ACTIVE profile's own plugins directory only, which is why the key is resolved in the dashboard's profile.
    discover = _function(commands, '_discover_all_plugins')
    assert '_plugins_dir' in ast.unparse(discover)


def _assert_profile_scope_is_per_request(root):
    """The profile route runs Hermes' own activation in a worker thread for up to 120 s inside `_config_profile_scope(profile)`. That is only safe
    while the scope is a context variable (`asyncio.to_thread` copies the request's context into the thread); a process-global swap would let a
    concurrent request read or write the wrong profile's config. Source reads only."""
    import ast

    def calls(node):
        return {n.func.id for n in ast.walk(node) if isinstance(n, ast.Call) and isinstance(n.func, ast.Name)}

    profiles = root / 'hermes_cli' / 'web_server_profiles.py'
    assert '_hermes_home_scope' in calls(_function(profiles, '_config_profile_scope')), '_config_profile_scope no longer enters the context-local home scope'
    assert 'set_hermes_home_override' in calls(_function(profiles, '_hermes_home_scope')), '_hermes_home_scope no longer sets the context-local override'
    definition = root / 'hermes_constants.py'
    setter = _function(definition, 'set_hermes_home_override')
    slot = '_HERMES_HOME_OVERRIDE'
    if 'push_state' in calls(setter):
        definition = root / 'hermes_scope.py'
        setter = _function(definition, 'push_state')
        slot = '_STATE'
    constants = ast.parse(definition.read_text(encoding='utf-8-sig'))
    held = [n.value for n in constants.body if isinstance(n, (ast.Assign, ast.AnnAssign)) and n.value is not None
            and slot in {t.id for t in (n.targets if isinstance(n, ast.Assign) else [n.target]) if isinstance(t, ast.Name)}]
    assert len(held) == 1 and isinstance(held[0], ast.Call) and getattr(held[0].func, 'id', None) == 'ContextVar', slot
    assert any(isinstance(n, ast.Attribute) and n.attr == 'set' and getattr(n.value, 'id', None) == slot for n in ast.walk(setter)), \
        'The home override no longer sets the ContextVar'


def test_hermes_profile_scope_is_per_request_not_process_global(hermes):
    _assert_profile_scope_is_per_request(hermes)


@pytest.mark.parametrize('name, file, old, new', [
    ('the override becomes a plain module global', 'hermes_constants.py',
     'ContextVar("_HERMES_HOME_OVERRIDE", default=_UNSET)', '_UNSET'),
    ('the home scope swaps the process environment', 'hermes_cli/web_server_profiles.py',
     'token = set_hermes_home_override(str(path))', 'token = os.environ.__setitem__("HERMES_HOME", str(path))'),
    ('the config scope stops using the home scope', 'hermes_cli/web_server_profiles.py',
     'with (_hermes_home_scope(profile_dir) if profile_dir is not None else nullcontext()):', 'with nullcontext():'),
])
def test_the_scope_check_fails_on_a_hermes_that_scopes_by_global(hermes, tmp_path, name, file, old, new):
    """A mutant in a temporary copy of the two Hermes files (Hermes itself is never touched) must trip the check above."""
    files = ['hermes_constants.py', 'hermes_cli/web_server_profiles.py']
    if (hermes / 'hermes_scope.py').is_file() and 'push_state' in _text(hermes, 'hermes_constants.py'):
        files.append('hermes_scope.py')
        if name == 'the override becomes a plain module global':
            file, old, new = 'hermes_scope.py', 'ContextVar("hermes_scope_state", default=None)', 'None'
    for relative in files:
        (tmp_path / relative).parent.mkdir(parents=True, exist_ok=True)
        (tmp_path / relative).write_bytes((hermes / relative).read_bytes())
    _assert_profile_scope_is_per_request(tmp_path)  # the unmutated copy passes, so a failure below is the mutant's
    text = (tmp_path / file).read_text(encoding='utf-8')
    assert old in text, 'Hermes changed this line; update the mutant'
    (tmp_path / file).write_text(text.replace(old, new, 1), encoding='utf-8')
    with pytest.raises(AssertionError):
        _assert_profile_scope_is_per_request(tmp_path)


def test_a_renamed_enable_helper_says_which_feature_needs_a_beacon_update(hermes):
    compat = _compat()
    renamed = (('hermes_cli.plugins_cmd', '_activate_key_renamed_in_a_later_hermes', None, 'admin_api.py', False),)
    gone = compat.missing([renamed], hermes)
    assert gone == ['hermes_cli.plugins_cmd._activate_key_renamed_in_a_later_hermes (admin_api.py)']
    assert compat.stopped(gone) == ['Turning Beacon on for another profile from the phone needs a Beacon update for this Hermes']
    assert compat.stopped(['tui_gateway.server._sessions_renamed (native.py)']) == []


def test_every_route_the_app_asks_the_plugin_for_to_turn_a_profile_on_exists(app_source):
    routes = _beacon_routes()
    assert '/api/plugins/beacon/admin/profile-plugin/enable' in routes
    assert _matches('/api/plugins/beacon/admin/profile-plugin/enable', routes)



def test_every_pm_selection_race_is_read_as_a_race_and_hermes_wraps_it_as_the_pass_expects(hermes):
    """The background pass (admin_api.turn_on_for_profiles) asks again on the next pass, without parking or a warning, when PM refused only because
    the selection changed while it worked. Hermes has no type for that: the worker re-raises a plain ValueError and admission wraps it in a plain
    AdmissionRefused, so the pass reads PM's own messages. Each of them must still read as a race, and the wrapping must still keep the message."""
    spec = importlib.util.spec_from_file_location('beacon_admin_api_contract', PLUGIN / 'admin_api.py')
    admin = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(admin)
    messages = set()
    for source in sorted((hermes / 'pm').glob('*.py')):
        messages.update(re.findall(r'raise (?:ValueError|SelectionChanged)\(\s*"([^"]*[Cc]hanged[^"]*retry\.?)"\s*\)',
                                   source.read_text(encoding='utf-8-sig')))
    assert 'plugin configuration changed while preparing publication; retry' in messages, sorted(messages)
    assert 'Plugin configuration changed since this selection was read; retry.' in messages, sorted(messages)

    class AdmissionRefused(RuntimeError):
        pass
    for message in sorted(messages):
        error = AdmissionRefused(message)
        error.__cause__ = ValueError(message)
        assert admin._changed_meanwhile(error), message
    admission = _text(hermes, 'hermes_cli', 'plugins_admission.py')
    typed = 'class SelectionRaced(AdmissionRefused)' in admission
    wrapped = ('raise (SelectionRaced if isinstance(exc, SelectionChanged) else AdmissionRefused)(str(exc)) from exc'
               if typed else 'raise AdmissionRefused(str(exc)) from exc')
    assert wrapped in admission
    assert 'raise DependencyConflict(exc.cause, plugin=plugin) from exc' in admission
    client = _text(hermes, 'pm', 'client.py')
    assert ('raise SelectionChanged(error["message"])' if typed else '"ValueError": ValueError') in client

def test_hermes_still_reads_pending_admissions_the_way_the_lost_turn_route_asks(hermes):
    """lost_turns_api reads Hermes' own admission rows on a read-only store (WEDGE-121 follow-up 3). compat names a renamed function;
    this pins what compat cannot see: the keyword, that the read stays a read, that a lost turn is still pending as `unknown`, and
    that SessionDB still opens read-only by keyword."""
    import ast
    runtime = hermes / 'hermes_state_runtime.py'
    repository = not runtime.is_file()
    if repository:
        runtime = hermes / 'persistence/sqlite/authority/_admission_store.py'
    source = runtime.read_text(encoding='utf-8-sig')
    read = _function(runtime, 'list_session_admissions')
    assert [a.arg for a in read.args.args] == ['holder' if repository else 'db']
    assert [a.arg for a in read.args.kwonlyargs] == ['session_id', 'pending_only']
    body = ast.get_source_segment(source, read)
    assert '_read_ctx' in body and '_execute_write' not in body, 'the admission read must stay a read'
    assert "'unknown'" in body and "'queued'" in body, 'a lost turn is pending as unknown, what waits behind it as queued'
    common = _text(hermes, 'persistence/sqlite/_schema_ddl.py' if repository else 'hermes_state_common.py')
    assert "status IN ('queued','started','unknown','terminal')" in common
    if repository:
        path = hermes / 'persistence_assembly.py'
        reader = _function(path, 'open_persistence_reader')
        assert 'read_only=True' in ast.get_source_segment(path.read_text(encoding='utf-8-sig'), reader)
    else:
        state = ast.parse((hermes / 'hermes_state.py').read_text(encoding='utf-8-sig'))
        session_db = next(n for n in state.body if isinstance(n, ast.ClassDef) and n.name == 'SessionDB')
        init = next(n for n in session_db.body if isinstance(n, ast.FunctionDef) and n.name == '__init__')
        assert [a.arg for a in init.args.args][:3] == ['self', 'db_path', 'read_only']


def test_hermes_still_discards_a_lost_turn_and_finds_a_bot_chat_the_way_follow_up_4_relies_on(hermes):
    """WEDGE-121 follow-up 4. The app lets a lone lost reply go on open with prompt.resolve_unknown, taking exactly the session, the
    admission and the generation the route reads; Hermes must still treat it as Discard (the input is never requeued, only the paused
    queue resumes). The route finds a bot's chat by Hermes' own exact-title lookup and reads each lost admission's generation."""
    import ast
    controls = (hermes / 'gateway' / 'session_controls.py').read_text(encoding='utf-8-sig')
    assert "if set(params) != {'session_id', 'admission_id', 'execution_generation'}:" in controls
    authority = (hermes / 'gateway' / 'session_authority.py').read_text(encoding='utf-8-sig')
    discard = authority[authority.index('async def resolve_unknown(self, actor, ref, admission_id, generation):'):]
    discard = discard[:discard.index('async def resolve_unknown_as_owner')]
    assert 'Never requeues the input' in discard and 'paused FIFO behind' in discard
    assert "self.authorize(actor, ref, 'session:control')" in discard
    repository = (hermes / 'persistence_assembly.py').is_file()
    common = _text(hermes, 'persistence/sqlite/_schema_ddl.py' if repository else 'hermes_state_common.py')
    assert 'generation INTEGER' in common[common.index('CREATE TABLE IF NOT EXISTS session_admissions'):]
    titles = ast.parse(_text(hermes, 'persistence/sqlite/conversation/sessions.py' if repository else 'hermes_state_titles.py'))
    lookup_name = 'resolve_by_title' if repository else 'resolve_session_by_title'
    lookup = next(n for n in ast.walk(titles) if isinstance(n, ast.FunctionDef) and n.name == lookup_name)
    assert [a.arg for a in lookup.args.args] == ['self', 'title']
    state = _text(hermes, 'persistence/conversation/sessions.py' if repository else 'hermes_state.py')
    assert 'CANONICAL_BOT_CHAT_TITLE = "Bot Chat"' in state


# The agent phone's vault bridge (agent_phone_vault.py) reaches Hermes' vault by these names; EMU-DESIGN §6.2 lists them.
PHONE_VAULT_NAMES = {('agent.vault_store', 'VaultStore'), ('agent.vault_store', 'get_vault_store'), ('agent.vault_store', 'normalize_origin'),
                     ('agent.vault_backends', 'enabled_backends'), ('agent.vault_backends', 'backend_for_handle'),
                     ('agent.redact', 'register_vault_redaction_value'), ('tools.approval_prompt', 'request_elicitation_consent'),
                     ('agent.vault_backends.unlock', 'get_save_login_prompt_callback'), ('agent.vault_backends.unlock', 'can_prompt_here'),
                     ('agent.vault_backends.unlock', 'get_code_prompt_callback'), ('tools.browser_vault_context', 'saved_origins')}


def test_the_agent_phone_vault_names_are_watched_and_exist(hermes):
    compat = _compat()
    groups = [group for group in compat.needs() if any(entry[3] == compat.PHONE_VAULT_FILE for entry in group)]
    watched = {(compat.documented(entry[0]), entry[1]) for group in groups for entry in group}
    assert PHONE_VAULT_NAMES <= watched, sorted(PHONE_VAULT_NAMES - watched)
    assert compat.missing(groups, hermes) == []


def test_a_renamed_agent_phone_vault_name_says_which_feature_needs_a_beacon_update(hermes):
    compat = _compat()
    renamed = (('agent.vault_store', 'VaultStore_renamed_in_a_later_hermes', None, 'agent_phone_vault.py', False),)
    gone = compat.missing([renamed], hermes)
    assert gone == ['agent.vault_store.VaultStore_renamed_in_a_later_hermes (agent_phone_vault.py)']
    assert compat.stopped(gone) == ["Saved logins on the assistant's phone need a Beacon update for this Hermes"]


def test_hermes_vault_still_has_the_shapes_the_agent_phone_relies_on(hermes):
    # VaultStore(base_dir=...) is how the dashboard binds the owning profile's vault, never the request's (EMU-DESIGN §6.2).
    store = _text(hermes, 'agent', 'vault_store.py')
    assert 'def __init__(self, base_dir: Optional[Path] = None):' in store
    assert re.search(r'def add_item\(\s*self,\s*kind: str,\s*label: str,\s*secret: dict\[str, Any\],\s*origin: Optional\[str\] = None', store)
    assert '"login items require identifier and password"' in store and 'LOGIN_IDENTIFIER_TYPES = ("email", "phone", "username")' in store
    # The card question is Hermes' own consent with the vault-payment surface, answered "accept" for yes.
    consent = _hermes_text(hermes, 'tools', 'approval_prompt.py')
    assert re.search(r'def request_elicitation_consent\(message: str, description: str, \*,.*?surface: str = ', consent, re.S)
    assert 'surface="vault-payment"' in _text(hermes, 'tools', 'browser_vault_tool.py')
    # The save prompt is called as prompt(origin, site) and answers {identifier, password}; the code prompt as prompt(site, hint).
    unlock = _text(hermes, 'agent', 'vault_backends', 'unlock.py')
    assert 'SaveLoginPrompt = Callable[[str, str], Optional[dict[str, str]]]' in unlock and 'CodePrompt = Callable[[str, str], str]' in unlock
    assert 'def saved_origins(meta) -> list[str]:' in _text(hermes, 'tools', 'browser_vault_context.py')


# Phone alerts for a Hermes question or approval come from Hermes' own waits on a person (tools/human_input_hooks.py); Hermes keeps a hook
# name it does not know with only a warning, so a rename would leave the phone silent instead of failing.
ALERT_HOOK_NAMES = {'on_human_input_request', 'on_human_input_resolved', 'on_session_end'}


def test_every_hook_the_plugin_registers_is_one_hermes_fires(hermes):
    compat = _compat()
    found = compat.hooks()
    assert ALERT_HOOK_NAMES <= {name for name, _ in found}
    assert compat.missing_hooks(found, hermes) == []


def test_a_hook_hermes_renamed_says_question_alerts_need_a_beacon_update(hermes, tmp_path):
    compat = _compat()
    plugins = hermes.joinpath('hermes_cli', 'plugins.py').read_text(encoding='utf-8-sig')
    assert '"on_human_input_request"' in plugins
    tmp_path.joinpath('hermes_cli').mkdir()
    tmp_path.joinpath('hermes_cli', 'plugins.py').write_text(plugins.replace('"on_human_input_request"', '"on_human_wait_renamed"'), encoding='utf-8')
    gone = compat.missing_hooks(compat.hooks(), tmp_path)
    assert gone == ['hook on_human_input_request (__init__.py)']
    assert compat.stopped(gone) == ['Question and approval alerts on the phone need a Beacon update for this Hermes']
    assert compat.missing_hooks(compat.hooks(), tmp_path / 'no-hermes') == ['hermes_cli.plugins.VALID_HOOKS (hooks)']


def _route_source(tmp_path, files_body):
    """A Hermes tree for missing_routes: the web server mounts files.router and both actions routers."""
    (tmp_path / 'hermes_cli' / 'web_routers').mkdir(parents=True)
    (tmp_path / 'hermes_cli' / 'web_server.py').write_text(
        'from hermes_cli.web_routers import files as _files_routes, actions as _actions_routes\n'
        'app.include_router(_files_routes.router)\n'
        'app.include_router(_actions_routes.router)\n'
        'app.include_router(_actions_routes.status_router)\n', encoding='utf-8')
    (tmp_path / 'hermes_cli' / 'web_routers' / 'files.py').write_text(textwrap.dedent(files_body), encoding='utf-8')
    (tmp_path / 'hermes_cli' / 'web_routers' / 'actions.py').write_text(
        'router = APIRouter()\nstatus_router = APIRouter()\n'
        '@status_router.get("/api/actions/{name}/status")\ndef status(): ...\n', encoding='utf-8')
    return _compat().Source(tmp_path)


def test_a_route_decorated_before_its_router_is_rebound_reports_missing(tmp_path):
    # Two routers, one name: the route ran on the first, the mount names the second. The name alone proves nothing.
    compat = _compat()
    source = _route_source(tmp_path, '''
        router = APIRouter()
        @router.get("/api/fs/read-text")
        def read_text(): ...
        router = APIRouter()
    ''')
    assert compat.missing_routes(source) == ['GET /api/fs/read-text (files_api.py)']
    # Control: decorated after the last rebind, so the mounted router is the object the decorator used.
    source = _route_source(tmp_path / 'mounted', '''
        router = APIRouter()
        router = APIRouter()
        @router.get("/api/fs/read-text")
        def read_text(): ...
    ''')
    assert compat.missing_routes(source) == []


def test_hermes_still_announces_each_wait_on_the_owner_the_way_alerts_read_it(hermes):
    # observers.human_input reads kind, request_id and session_id; human_input_resolved reads the same request_id.
    hooks = _hermes_text(hermes, 'tools', 'human_input_hooks.py')
    assert '_fire("on_human_input_request", payload)' in hooks and '_fire("on_human_input_resolved", {**payload' in hooks
    assert '"kind": kind, "request_id": uuid.uuid4().hex, **_identity()' in hooks and '"session_id": session_id' in hooks
    # A clarify question and a gateway approval each wait through it.
    assert 'human_input_request("clarify"' in _hermes_text(hermes, 'tools', 'clarify_tool.py')
    assert 'human_input_request("approval"' in _hermes_text(hermes, 'tools', 'approval_gateway_wait.py')


def test_hermes_asks_clarify_questions_one_card_at_a_time_and_keeps_the_batch_panel_one_request(hermes):
    # observers._observe_prompts treats a later card in one open hook as proof the vanished card was answered or skipped.
    runner = _hermes_text(hermes, 'gateway', 'run_turn_runner.py')
    assert 'for index, entry in enumerate(questions):' in runner
    assert 'answers[entry["qid"]] = None if raw == SKIPPED else raw' in runner
    assert 'if raw == CANCELLED:' in runner and 'if not answered:' in runner
    assert 'ask_clarify_batch(self, questions)' in runner
    batch = _hermes_text(hermes, 'gateway', 'session_clarify_batch.py')
    assert 'ask_viewer_result(live.event_stream, session_id, "clarify", {"questions": wire}' in batch
    assert 'qids=[entry["qid"] for entry in questions]' in batch


def test_alerts_read_how_long_hermes_waits_from_its_own_settings(hermes):
    # observers.human_wait_seconds: a renamed setting would quietly fall back to an hour, so the scan must see both names.
    compat = _compat()
    groups = [group for group in compat.needs() if any(entry[3] == 'observers.py' and compat.documented(entry[0]) in ('tools.clarify_gateway', 'tools.approval_context') for entry in group)]
    assert {(compat.documented(entry[0]), entry[1]) for group in groups for entry in group} >= {('tools.clarify_gateway', 'get_clarify_timeout'), ('tools.approval_context', '_get_approval_timeout')}
    assert compat.missing(groups, hermes) == []
    assert 'deadline = time.monotonic() + max(_ctx._get_approval_timeout()' in _hermes_text(hermes, 'tools', 'approval_gateway_wait.py')


def test_a_hermes_without_suggested_schedules_is_not_a_gap(tmp_path):
    # 236: the section fails open (503, the phone draws nothing), so its names are no reason to ask for a Beacon update.
    compat = _compat()
    (tmp_path / 'cron').mkdir()
    (tmp_path / 'cron' / 'scheduler.py').write_text('', encoding='utf-8')
    missing = compat.missing_private(compat.Source(tmp_path), compat.needs())
    for name in ('cron.suggestions', 'cron.scheduler.CronSchedulerRegistrationError', 'hermes_cli.web_server_cron._cron_store_scope'):
        assert not any(gap.startswith(name + ' ') for gap in missing)
    # The Watch needs this one, so it stays reported.
    assert any(gap.startswith('hermes_cli.web_server_cron._cron_profile_home ') for gap in missing)
