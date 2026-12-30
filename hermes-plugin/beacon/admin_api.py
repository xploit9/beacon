"""Authorized bot list and model capabilities, plus the restart routes Hermes has no route for."""
import asyncio
import functools
import importlib.util
import inspect
import json
import logging
import os
from pathlib import Path
import re
import sys
import threading
import time
from fastapi import APIRouter, HTTPException, Request
from fastapi.responses import JSONResponse
from starlette.background import BackgroundTask


def reasoning_options(row):
    capabilities = row.get('capabilities')
    capabilities = capabilities if isinstance(capabilities, dict) else {}
    levels = row.get('reasoning_efforts', capabilities.get('reasoning_effort'))
    if row.get('supports_reasoning_effort') is False or capabilities.get('supports_reasoning') is False:
        return []
    if not isinstance(levels, (list, tuple)):
        return None
    vocabulary = ('none', 'minimal', 'low', 'medium', 'high', 'xhigh', 'max', 'ultra')
    values = [item.get('value') if isinstance(item, dict) else item for item in levels]
    return [level for level in vocabulary if level in values]


def _capability_bool(row, key):
    capabilities = row.get('capabilities')
    capabilities = capabilities if isinstance(capabilities, dict) else {}
    for source in (row, capabilities):
        value = source.get(key)
        if isinstance(value, bool):
            return value
    return None


def _declared_reasoning_efforts(row):
    capabilities = row.get('capabilities')
    capabilities = capabilities if isinstance(capabilities, dict) else {}
    if row.get('supports_reasoning_effort') is False or capabilities.get('supports_reasoning') is False:
        return False
    levels = row.get('reasoning_efforts', capabilities.get('reasoning_effort'))
    return isinstance(levels, (list, tuple))


def model_capabilities(profile, provider, model):
    from hermes_cli.web_server_profiles import _config_profile_scope
    from hermes_cli.runtime_provider import resolve_runtime_provider
    from providers import get_provider_profile
    import httpx
    with _config_profile_scope(profile):
        runtime = resolve_runtime_provider(requested=provider or None, target_model=model)
        provider = provider or str(runtime.get('provider') or '')
        options = None
        declared = False
        can_disable = None
        base = str(runtime.get('base_url') or '').rstrip('/')
        if base:
            try:
                headers = {'Authorization': 'Bearer ' + str(runtime.get('api_key') or 'local')}
                with httpx.Client(timeout=6, follow_redirects=False) as client:
                    with client.stream('GET', base + '/models', headers=headers) as response:
                        response.raise_for_status()
                        raw = bytearray()
                        for chunk in response.iter_bytes():
                            raw.extend(chunk)
                            if len(raw) > 2 * 1024 * 1024:
                                raise ValueError('Model catalogue too large')
                        rows = json.loads(raw).get('data', [])
                row = next((item for item in rows if item.get('id') == model), None)
                if row is not None:
                    options = reasoning_options(row)
                    declared = options is not None and _declared_reasoning_efforts(row)
                    can_disable = _capability_bool(row, 'can_disable_reasoning')
            except (httpx.HTTPError, ValueError, TypeError, AttributeError):
                pass
        if options != []:
            try:
                from agent.reasoning_effort import OPENAI_COMPAT_WIRE_EFFORTS, offered_effort_levels, route_supported_efforts
                route, mode = runtime.get('provider') or provider, runtime.get('api_mode')
                accepted = set(route_supported_efforts(route, model, mode, base))
                if accepted and accepted != set(OPENAI_COMPAT_WIRE_EFFORTS):
                    # App-server Ultra uses Max's reasoning effort.
                    if mode == 'codex_app_server' and 'max' in accepted:
                        accepted.discard('ultra')
                    mode_arg = {'api_mode': mode} if 'api_mode' in inspect.signature(offered_effort_levels).parameters else {}
                    options = [level for level in offered_effort_levels(route, model, base, **mode_arg)
                               if (level == 'none' or level in accepted) and (options is None or level in options)]
                    declared = True
            except Exception:
                pass
        if options is None:
            try:
                definition = get_provider_profile(provider)
                supported = getattr(definition, 'supported_reasoning_efforts', None)
                efforts = supported(model) if callable(supported) else None
            except Exception:
                efforts = None
            if efforts is not None:
                options = reasoning_options({'reasoning_efforts': efforts})
                declared = True
        return {'model': model, 'provider': provider, 'reasoning_options': options or [], 'reasoning_known': options is not None,
                'reasoning_efforts_declared': bool(declared), 'can_disable_reasoning': can_disable}


def summaries(allowed):
    wanted = set(allowed)
    return {'bots': [
        {'profile': info.name,
         'title': getattr(info, 'bot_title', '') or getattr(info, 'display_name', '') or info.name,
         'purpose': getattr(info, 'description', '') or ''}
        for info in sys.modules['beacon_mobile'].profile_rows() if info.name in wanted
    ]}


try:  # loaded now: mid-update the checkout under this process is being replaced
    from hermes_cli.update_lock import update_in_progress as _native_update_in_progress
except Exception:
    _native_update_in_progress = None
UPDATING = 'Hermes is updating'


def update_in_progress():
    """A live update, even one a restarted dashboard no longer remembers, holds Hermes' update marker or checkout lock."""
    if _native_update_in_progress is None:
        return False
    try:
        return bool(_native_update_in_progress())  # Hermes defaults to the checkout this process runs from
    except Exception:
        return False


def restart_error_code(result):
    """Why Hermes did not restart: `live_sessions` is its refusal while chats are running, anything else is `failed`."""
    return 'live_sessions' if 'live session' in str(result.get('restart_error') or '').casefold() else 'failed'


def native_plugin_restart(profile):
    """The owner asked for this restart from the phone, so it is Hermes' own forced one (`gateway restart --interrupt`, as
    POST /api/gateway/restart?interrupt=true): a busy Hermes never holds a plugin update back. A Hermes without it restarts as before."""
    import inspect
    from hermes_cli import web_server
    spawn = getattr(web_server, '_spawn_gateway_restart', None)
    if spawn is None or 'interrupt' not in inspect.signature(spawn).parameters:
        from hermes_cli.web_server_gateway import _restart_gateway_after
        return _restart_gateway_after(profile, what='Beacon plugin update', label='Beacon plugin update')
    try:
        proc, _ = spawn(profile, interrupt=True)
    except Exception as error:  # Hermes says why, the same way its own restart does
        return {'restart_started': False, 'restart_error': str(error)}
    return {'restart_started': True, 'restart_action': 'gateway-restart', 'restart_pid': proc.pid}


def running_cron_job(home):
    """The id of a cron job the gateway is running now that Hermes does not mark safe to restart, else None. On Windows a gateway restart
    cuts a run after ~30 s of drain (hermes_cli/gateway_windows.py:1844-1852, hermes_cli/gateway.py:1912-1926) and Hermes auto-pauses the job.
    Any failure to ask answers None: the restart then goes ahead as before (owner, 3 Nov: an update never waits on Hermes for ever)."""
    try:
        # shortcut: private gateway.control_socket.query_gateway_control, no public active-work API on 0e389af6; upgrade when Hermes exposes one
        from gateway.control_socket import query_gateway_control
        work = query_gateway_control(Path(home), 'active-work') or {}
        for unit in work.get('active_work') or ():
            if isinstance(unit, dict) and unit.get('kind') == 'cron' and not unit.get('restart_safe'):
                return str(unit.get('job_id') or 'unknown')
    except Exception as error:
        log.warning('Beacon could not read Hermes active work before a restart: %s', type(error).__name__)
    return None


def gateway_instance(request):
    """The id of the ready gateway serving this request in its own process (a Hermes whose dashboard moved onto the gateway:
    gateway/run_api.py GatewayDashboardMount sets app.state.gateway_runner), else None (a separate dashboard)."""
    descriptor = getattr(getattr(request.app.state, 'gateway_runner', None), 'session_runtime_descriptor', None)
    instance = descriptor.get('instance_id') if isinstance(descriptor, dict) and descriptor.get('state') == 'ready' else None
    return instance if isinstance(instance, str) and instance else None


def plugin_restart_path(home):
    return Path(home) / 'plugin-data' / 'beacon' / 'plugin-restart.json'


# How long a gateway-hosted restart may take before the gateway that asked for it, still answering, calls it failed (30 s drain cap on
# Windows, the cut work unwinding, then a cold start).
GATEWAY_RESTART_WINDOW = 180


def _restart_record(home):
    try:
        record = json.loads(plugin_restart_path(home).read_text(encoding='utf-8'))
    except (OSError, ValueError):
        return None
    return record if isinstance(record, dict) and type(record.get('pid')) is int and isinstance(record.get('instance'), str) else None


def _past_window(record, now=None):
    asked = record.get('requested')
    return type(asked) in (int, float) and (time.time() if now is None else now) - asked > GATEWAY_RESTART_WINDOW


def gateway_restart_outcome(home, pid, instance, now=None):
    """'completed' once gateway [instance] replaced the one that started restart [pid], 'failed' when that same gateway still answers
    past [GATEWAY_RESTART_WINDOW], else None. In a gateway-hosted dashboard the restart's own process is the one it replaces, so Hermes'
    record of the action (kept in that process's memory) is gone with it and only a new gateway proves the restart."""
    record = _restart_record(home)
    if record is None or record['pid'] != pid:
        return None
    if instance and record['instance'] != instance:  # '' was noted where no gateway ran: any ready one is new
        return 'completed'
    return 'failed' if _past_window(record, now) else None


def restart_in_flight(home, instance):
    """The pid of a restart already asked of gateway [instance] inside its window. Hermes' own spawn reuses an in-flight restart because
    concurrent ones race on the kill-and-start path (hermes_cli/web_server.py:703-735); the one Beacon starts outside the gateway must too."""
    record = _restart_record(home)
    return record['pid'] if record and record['instance'] == instance and not _past_window(record) else None


# The restart a gateway-hosted dashboard starts: a fixed argv, nothing from the request. It restarts the gateway serving this process's
# own HERMES_HOME (inherited), forced as the phone's update always is (owner, 3 Nov).
WINDOWS_BREAKAWAY = 0x01000000  # CREATE_BREAKAWAY_FROM_JOB
# A launcher that starts the restart outside its own tree and exits at once: the restart is then an orphan that no tree or group kill
# of the gateway reaches.
LAUNCHER = """import json, subprocess, sys
argv, log, flags = json.loads(sys.argv[1])
out = open(log, 'ab', buffering=0)
kwargs = {'creationflags': flags} if sys.platform == 'win32' else {'start_new_session': True}
try:
    proc = subprocess.Popen(argv, stdin=subprocess.DEVNULL, stdout=out, stderr=subprocess.STDOUT, close_fds=True, **kwargs)
except OSError:
    if sys.platform != 'win32':
        raise
    proc = subprocess.Popen(argv, stdin=subprocess.DEVNULL, stdout=out, stderr=subprocess.STDOUT, close_fds=True,
                            creationflags=flags & ~0x01000000)
print(proc.pid, flush=True)
"""


def detach_flags(breakaway=True):
    """Windows: DETACHED_PROCESS | CREATE_NEW_PROCESS_GROUP, plus CREATE_BREAKAWAY_FROM_JOB when the job allows it."""
    return 0x00000008 | 0x00000200 | (WINDOWS_BREAKAWAY if breakaway else 0)


def restart_command(interrupt=True):
    """The restart's arguments and environment, made as Hermes' own dashboard makes them: without a selector the child follows the
    sticky active_profile and restarts another profile's gateway (web_server_gateway.py:622-644)."""
    env, verb = dict(os.environ), ['gateway', 'restart']
    try:
        from hermes_cli.web_server_gateway import _gateway_subcommand, _profile_action_environment
    except ImportError:  # an older Hermes: the command as before
        pass
    else:
        verb = _gateway_subcommand(None, 'restart')
        env = _profile_action_environment(verb)  # no dashboard profile's credentials for another gateway
    env.pop('_HERMES_GATEWAY', None)  # not the gateway itself, as Hermes' own action env says
    return ['-m', 'hermes_cli.main', *verb, *(['--interrupt'] if interrupt else [])], env


def restart_outside_gateway(profile=None, popen=None, windows=None, interrupt=True):
    """Start ``hermes gateway restart --interrupt`` (without the flag when not [interrupt]) outside the gateway's process tree and job (Root, 29 Nov).

    From inside the gateway, Hermes' own spawn (hermes_cli/web_server.py:703 -> hermes_cli/web_server_gateway.py:505) makes the restart
    the gateway's descendant. On Windows a stop that overruns its drain ends in ``taskkill /T /F`` on the gateway (gateway/status.py:408),
    which kills that restart before it starts the next gateway: Hermes stays down. A launcher that exits at once orphans the restart.
    [profile] is unused: the restart targets this process's own home, never a request's."""
    import subprocess
    from hermes_constants import get_hermes_home
    popen = popen or subprocess.Popen
    windows = sys.platform == 'win32' if windows is None else windows
    log_path = Path(get_hermes_home()) / 'logs' / 'gateway-restart.log'
    log_path.parent.mkdir(parents=True, exist_ok=True)
    with open(log_path, 'ab') as out:
        out.write(('\n=== gateway-restart started ' + time.strftime('%Y-%m-%d %H:%M:%S') + ' (Beacon, outside the gateway) ===\n').encode())
    restart, env = restart_command(interrupt)
    argv = [sys.executable, '-c', LAUNCHER, json.dumps([[sys.executable, *restart], str(log_path), detach_flags()])]
    common = {'stdin': subprocess.DEVNULL, 'stdout': subprocess.PIPE, 'stderr': subprocess.DEVNULL, 'env': env,
              'cwd': str(Path(sys.modules['hermes_cli'].__file__).resolve().parents[1])}
    if not windows:
        launcher = popen(argv, start_new_session=True, **common)
    else:
        try:
            launcher = popen(argv, creationflags=detach_flags(), **common)
        except OSError:  # a job that forbids breakaway refuses the flag; detached still leaves the gateway's tree
            launcher = popen(argv, creationflags=detach_flags(breakaway=False), **common)
    out, _ = launcher.communicate(timeout=30)
    restart_pid = int(out.decode().split()[0])
    log.info('Beacon started the gateway restart outside the gateway: launcher pid %s, restart pid %s', launcher.pid, restart_pid)
    return {'restart_started': True, 'restart_action': 'gateway-restart', 'restart_pid': restart_pid}


async def native_plugin_restart_status(request):
    async def in_plugin_host():
        try:
            from hermes_cli.web_routers.actions import get_action_status
        except ImportError:
            raise HTTPException(503, 'Hermes restart status is unavailable') from None
        return await get_action_status('gateway-restart', lines=1)

    return await sys.modules['beacon_native'].dashboard_get(
        request, '/api/actions/gateway-restart/status', {'lines': 1}, fallback=in_plugin_host)


def dashboard_restarter():
    """The dashboard-restart module, loaded like the dashboard loads its siblings (this file's own directory, under a stable name)."""
    module = sys.modules.get('beacon_dashboard_restart')
    if module is None:
        spec = importlib.util.spec_from_file_location('beacon_dashboard_restart', Path(__file__).resolve().parent / 'dashboard_restart.py')
        module = importlib.util.module_from_spec(spec)
        sys.modules['beacon_dashboard_restart'] = module
        spec.loader.exec_module(module)
    return module


# Turning Beacon on for another profile. Hermes gates a plugin per profile (its own plugins.enabled) and has no profile-scoped enable route; its name
# resolver only sees the active profile's plugins, so the key is resolved here, where Beacon is installed (the dashboard's profile), and Hermes' own
# activation (the config part of `hermes plugins enable`, the PM transaction every enable surface goes through) runs inside that one profile's scope.
# The plugin writes no Hermes file and uses no other Hermes call for it (the background pass also takes PM's file lock, below); compat.py and
# the contract test watch these private names.
PROFILE_PLUGIN_KEY = 'beacon'
PROFILE_PLUGIN_LOCK = threading.Lock()
PROFILE_PLUGIN_SECONDS = 120
# How long the route waits for a turn-on already running (the background pass below) before it answers 409.
PROFILE_PLUGIN_WAIT = 20
# How often the dashboard's watcher looks for an authorised profile without Beacon (a profile created since the last pass).
PROFILES_ON_SECONDS = 60
# Profiles whose background turn-on Hermes refused (a dependency conflict, a selection it did not record, Beacon not found here, a worker or lock
# timeout), each with the monotonic time it was parked: a race with another turn-on is not parked (_changed_meanwhile). Each try is a PM admission under PM's install lock, so the pass
# tries a parked profile again at most once every PROFILE_RETRY_SECONDS. A dashboard restart (every install and update) clears them. The phone still asks.
PROFILE_RETRY_SECONDS = 3600
PROFILES_REFUSED = {}
# Consecutive races per profile (_changed_meanwhile): a race is asked again on the next pass, but one that keeps recurring (another writer touching
# that profile's config every minute) is parked like a refusal after PROFILE_RACES_BEFORE_PARK in a row, since each try holds PM's install lock ~18 s.
PROFILE_RACES_BEFORE_PARK = 3
PROFILES_RACED = {}
# A folder whose first gateway reload was not taken: one gateway-only retry per pass, five at most, until the
# forwarding folder changes, a new version is installed, or the dashboard restarts. profile -> (folder marker, tries).
PROFILE_RELOAD_TRIES = 5
PROFILES_RELOADS = {}
# Profiles already asked to reload for the current root version in this dashboard start, so a failing or skipped
# pass neither resets the five tries nor asks a profile that already loaded again.
_PROFILES_VERSION = [None, '', set()]  # (the PROFILES_RELOADS dict seen, installed version, profiles asked)
# Two processes can serve Beacon on one Hermes home: the dashboard and the desktop GUI backend each mount its API and start its watcher, each with its
# own PROFILE_PLUGIN_LOCK (REVIEW-E3 finding 7: both passes ran, 15 s apart). Only the process that holds this file lock, next to the plugin's
# database, runs the background pass, so the second does not repeat PM's sync either. It is Hermes' own PM byte lock (pm.filesystem.lock_path,
# msvcrt on Windows, fcntl on POSIX), taken without waiting and kept for the life of the process; the OS releases it when that process ends, and
# the other process's next pass takes it over. The phone's route still turns a profile on from either process (PM's compare-and-swap decides).
PROFILE_PASS_LOCK = 'profile-pass.lock'
_profile_pass_fd = None
log = logging.getLogger(__name__)
# PM's compare-and-swap answer when the selection it was asked to publish changed under it (another turn-on, from the phone or another process, or
# any write of that profile's config). Hermes has no type for it: the PM worker re-raises a plain ValueError (pm/client.py:83-97) and
# plugins_admission.admit_plugin_set_change wraps it in a plain AdmissionRefused (plugins_admission.py:78-83). Every such PM message names what
# changed and ends in "retry" (pm/publication.py:96, :117, pm/install.py:833, pm/plugin_eviction.py:231); test_hermes_contract.py pins them.
_CHANGED_MEANWHILE = re.compile(r'\bchanged\b.*;\s*retry\.?\s*$', re.IGNORECASE | re.DOTALL)


def _changed_meanwhile(error):
    """True when Hermes refused only because the selection changed while it worked: the next pass simply asks again. A dependency conflict is a refusal."""
    seen = 0
    while error is not None and seen < 6:
        if type(error).__name__ == 'DependencyConflict':
            return False
        if _CHANGED_MEANWHILE.search(str(error)):
            return True
        error, seen = error.__cause__ or error.__context__, seen + 1
    return False


def _runs_profile_pass():
    """True while this process holds the background pass's file lock (taken once, without waiting, and kept). A Hermes without PM's lock, or a lock
    file that cannot be opened, runs the pass as before: PM's compare-and-swap keeps two passes correct, only slower."""
    global _profile_pass_fd
    if _profile_pass_fd is not None:
        return True
    try:
        from pm.filesystem import lock_path
        root = sys.modules['beacon_mobile']._protected_root()
    except Exception as error:  # no PM lock in this Hermes, or Beacon's data folder is unusable: the pass runs as before, never raises
        log.debug('Beacon runs the profile pass without its file lock: %s', type(error).__name__)
        return True
    try:
        fd = lock_path(Path(root) / PROFILE_PASS_LOCK, timeout=0)
    except OSError as error:
        log.debug('Beacon runs the profile pass without its file lock: %s', type(error).__name__)
        return True
    if fd is None:
        return False
    _profile_pass_fd = fd
    return True


def _beacon_on(profile):
    """Look again after a failed turn-on: another turn-on (the phone's, the other process's pass) may have won the race. Never raises."""
    try:
        from hermes_cli.web_server_profiles import _config_profile_scope
        from hermes_cli import plugins_cmd
        with _config_profile_scope(profile):
            return PROFILE_PLUGIN_KEY in plugins_cmd._get_enabled_set() and PROFILE_PLUGIN_KEY not in plugins_cmd._get_disabled_set()
    except Exception:
        return False


class ProfilePluginBusy(Exception):
    pass


class ProfilePluginUnavailable(Exception):
    pass


class ProfilePluginMissing(Exception):
    """Hermes found no `beacon` plugin in the dashboard's profile. Private on purpose: a KeyError or IndexError from inside Hermes is a failure, not this."""


def _ensure_profile_folder(profile_home):
    """The forwarding folder helper, isolated so a folder failure never stops Hermes' selection write."""
    try:
        return sys.modules['beacon_mobile'].ensure_profile_plugin(profile_home)
    except Exception as error:
        log.debug('Beacon could not prepare a profile folder: %s', type(error).__name__)
        return False


def _profile_folder_marker(profile_home):
    """The manifest's own stamp, written last; a change resets the five gateway retries."""
    if not profile_home:
        return None
    try:
        info = (Path(profile_home) / 'plugins' / 'beacon' / 'plugin.yaml').stat()
        return (info.st_mtime_ns, info.st_size)
    except OSError:
        return None


def _activation_loaded(activation):
    """True only when Hermes' gateway summary says Beacon loaded with no load error and no restart needed."""
    return (isinstance(activation, dict) and not activation.get('load_error')
            and not activation.get('missing_dependencies') and not activation.get('missing_in')
            and not activation.get('restart_required'))


def _gateway_answer_loaded(answer, find=None):
    """True only when Hermes' gateway answer reports reloaded and its own Beacon summary loaded."""
    if not isinstance(answer, dict) or not answer.get('reloaded'):
        return False
    activations = answer.get('activations')
    if not isinstance(activations, list):
        return False
    if callable(find):
        try:
            summary = find(activations, PROFILE_PLUGIN_KEY)
        except Exception:
            summary = None
    else:
        summary = next((entry for entry in activations if isinstance(entry, dict) and (
            entry.get('name') == PROFILE_PLUGIN_KEY or entry.get('key') == PROFILE_PLUGIN_KEY)), None)
    return _activation_loaded(summary)


def _gateway_listening():
    """True when Hermes' checked identify probe reaches this profile's gateway or the root multiplexer serving it."""
    try:
        from gateway.control_socket import query_gateway_control_checked
        from hermes_constants import get_default_hermes_root, get_hermes_home
        home = Path(get_hermes_home())
        root = Path(get_default_hermes_root())
        homes = [home] if root.resolve() == home.resolve() else [home, root]
        return any(query_gateway_control_checked(place, 'identify', timeout=2.0)[1] for place in homes)
    except Exception as error:
        log.debug('Beacon gateway listener probe unavailable: %s', type(error).__name__)
        return False


def _reload_gateway():
    """Ask Hermes' activation module for a gateway-only reload; True loaded, False answered without loading or unconfirmed, None when no gateway runs or no helper exists."""
    try:
        from hermes_cli.plugins_activation import reload_running_gateway
    except (ImportError, AttributeError):
        return None
    try:
        answer = reload_running_gateway()
    except Exception as error:
        log.debug('Beacon gateway reload ask failed: %s', type(error).__name__)
        return False
    if answer is None:
        return False if _gateway_listening() else None
    module = sys.modules.get('hermes_cli.plugins_activation')
    return _gateway_answer_loaded(answer, getattr(module, 'find_activation', None))


def _activate_profile_plugin(profile, key, profile_home):
    """Load the changed folder in this process and the running gateway; remember a gateway reload it did not take."""
    try:
        from hermes_cli.plugins_activation import load_and_go_live
    except (ImportError, AttributeError):
        return
    try:
        load_and_go_live(key)
    except Exception as error:
        log.debug('Beacon could not load its plugin in this process for profile %r: %s', profile, type(error).__name__)
    reloaded = _reload_gateway()
    if reloaded is None or reloaded:
        PROFILES_RELOADS.pop(profile, None)
    else:
        PROFILES_RELOADS[profile] = (_profile_folder_marker(profile_home), 0)


def _retry_profile_gateway(profile, profile_home):
    """One gateway-only retry for a folder whose reload the gateway did not take; five at most per folder."""
    try:
        pending = PROFILES_RELOADS.get(profile)
        if pending is None:
            return
        marker, tries = pending
        current = _profile_folder_marker(profile_home)
        if current != marker:
            marker, tries = current, 0
        if tries >= PROFILE_RELOAD_TRIES:
            PROFILES_RELOADS[profile] = (marker, tries)
            return
        PROFILES_RELOADS[profile] = (marker, tries + 1)
        reloaded = _reload_gateway()
        if reloaded is None or reloaded:
            PROFILES_RELOADS.pop(profile, None)
    except Exception as error:
        log.debug('Beacon could not retry the gateway reload for profile %r: %s', profile, type(error).__name__)


def enable_plugin_for_profile(profile, auto=False, wait=0):
    """Beacon on for `profile` only; True when this call changed the selection, False when it was already on. With `auto` (the phone or the
    background pass, nobody asked) a profile whose own config turned Beacon off (plugins.disabled, which Hermes' loader obeys over plugins.enabled)
    stays off and the answer is None; only the owner's explicit turn-on changes that. Waits up to `wait` seconds for another turn-on. Runs in a
    worker thread."""
    if not (PROFILE_PLUGIN_LOCK.acquire(timeout=wait) if wait > 0 else PROFILE_PLUGIN_LOCK.acquire(blocking=False)):
        raise ProfilePluginBusy()
    try:
        try:
            from hermes_cli.web_server_profiles import _config_profile_scope
            from hermes_cli import plugins_cmd
            resolve, activate, enabled_set = plugins_cmd._resolve_plugin_key, plugins_cmd._activate_key, plugins_cmd._get_enabled_set
            disabled_set = plugins_cmd._get_disabled_set
        except (ImportError, AttributeError):
            raise ProfilePluginUnavailable() from None
        key = resolve(PROFILE_PLUGIN_KEY)
        if key is None:
            raise ProfilePluginMissing()
        with _config_profile_scope(profile) as profile_home:
            if auto and {key, PROFILE_PLUGIN_KEY} & disabled_set():
                return None
            changed_folder = _ensure_profile_folder(profile_home)
            changed = bool(activate(key, enable=True))
            if key not in enabled_set():
                raise RuntimeError('Hermes did not record the selection')
            if changed or changed_folder:
                _activate_profile_plugin(profile, key, profile_home)
        return changed
    finally:
        PROFILE_PLUGIN_LOCK.release()


def turn_on_for_profiles(profiles):
    """Beacon on for each of the owner's `profiles` that lacks it, so every profile works from the phone as every profile works in Hermes' dashboard.

    The dashboard's watcher runs it at start (so after an install or update too) and every PROFILES_ON_SECONDS (a profile created later), in a worker
    thread; register() never does. Each profile's own selection is read first, so a pass where every profile has Beacon resolves and writes nothing.
    A profile whose own config turned Beacon off stays off. Never raises: one profile's failure is logged once and the next one runs, and that profile is
    parked for PROFILE_RETRY_SECONDS (PROFILES_REFUSED), then tried once more; a busy lock or a profile Hermes no longer has is not a refusal. After a
    failure the profile is looked at again: Beacon on there now (another turn-on won the race) is done, and a selection that changed while PM worked
    ([_changed_meanwhile]) is asked again by the next pass, neither logged as a failure nor parked. A changed root Beacon version queues one gateway-only
    retry for each enabled forwarding profile and records that version once none is owed and none was skipped. Returns the profiles this pass turned on."""
    if update_in_progress() or not _runs_profile_pass():  # another process on this Hermes home runs the pass
        return []
    try:
        from hermes_cli.web_server_profiles import _config_profile_scope
        from hermes_cli import plugins_cmd
        enabled_set, disabled_set = plugins_cmd._get_enabled_set, plugins_cmd._get_disabled_set
    except (ImportError, AttributeError):
        return []
    on_now = _beacon_on
    mobile = sys.modules['beacon_mobile']
    installed = mobile.read_plugin_version(Path(__file__).resolve().parent / 'plugin.yaml')
    reload_for_version = bool(installed) and installed != mobile.forwarded_profiles_version()
    if not reload_for_version or _PROFILES_VERSION[0] is not PROFILES_RELOADS or _PROFILES_VERSION[1] != installed:
        _PROFILES_VERSION[:] = [PROFILES_RELOADS, installed if reload_for_version else '', set()]
    version_asked = _PROFILES_VERSION[2]
    version_skipped = False
    turned_on = []
    for profile in profiles:
        parked = PROFILES_REFUSED.get(profile)
        if parked is not None and time.monotonic() - parked < PROFILE_RETRY_SECONDS:
            version_skipped = True
            continue
        try:
            with _config_profile_scope(profile) as profile_home:
                if PROFILE_PLUGIN_KEY in disabled_set():
                    PROFILES_RELOADS.pop(profile, None)
                    version_asked.discard(profile)
                    continue
                if PROFILE_PLUGIN_KEY in enabled_set():
                    if _ensure_profile_folder(profile_home):
                        _activate_profile_plugin(profile, PROFILE_PLUGIN_KEY, profile_home)
                        if reload_for_version:
                            version_asked.add(profile)
                    else:
                        if reload_for_version and profile not in version_asked and mobile.profile_forwards(profile_home):
                            PROFILES_RELOADS[profile] = (_profile_folder_marker(profile_home), 0)
                            version_asked.add(profile)
                        _retry_profile_gateway(profile, profile_home)
                    continue
            if enable_plugin_for_profile(profile, auto=True, wait=PROFILE_PLUGIN_SECONDS):
                turned_on.append(profile)
                if reload_for_version:
                    version_asked.add(profile)
            PROFILES_REFUSED.pop(profile, None)
            PROFILES_RACED.pop(profile, None)
        except HTTPException as error:  # Hermes no longer has a profile the owner's list still names: nothing to do, and no warning every pass
            version_skipped = True
            log.debug('Beacon skipped profile %r: Hermes answered HTTP %s', profile, error.status_code)
        except ProfilePluginBusy:  # another turn-on held the lock past the wait: the next pass tries again
            version_skipped = True
            log.debug('Beacon skipped profile %r: another turn-on is running', profile)
        except Exception as error:
            version_skipped = True
            if on_now(profile):  # Beacon is on there now: nothing failed that matters, so no warning and nothing parked
                PROFILES_REFUSED.pop(profile, None)
                PROFILES_RACED.pop(profile, None)
                log.debug('Beacon is on for profile %r: another turn-on finished first', profile)
            elif _changed_meanwhile(error) and PROFILES_RACED.get(profile, 0) + 1 < PROFILE_RACES_BEFORE_PARK:  # a race: the next pass asks again
                PROFILES_REFUSED.pop(profile, None)
                PROFILES_RACED[profile] = PROFILES_RACED.get(profile, 0) + 1
                log.info('Turning Beacon on for profile %r met a concurrent change; the next pass tries again', profile)
            elif _changed_meanwhile(error):  # the same race every pass: parked like a refusal
                PROFILES_RACED.pop(profile, None)
                PROFILES_REFUSED[profile] = time.monotonic()
                log.warning('Turning Beacon on for profile %r met a concurrent change %d times in a row; tried again in an hour', profile,
                            PROFILE_RACES_BEFORE_PARK)
            else:
                PROFILES_RACED.pop(profile, None)
                PROFILES_REFUSED[profile] = time.monotonic()
                log.warning('Turning Beacon on for profile %r failed: %s; tried again in an hour', profile, type(error).__name__)
    if reload_for_version and not version_skipped and not PROFILES_RELOADS:
        mobile.record_forwarded_profiles_version(installed)
    if turned_on:
        log.info('Beacon turned on for profiles %r', turned_on)
    return turned_on


async def read_object(request, limit):
    """The JSON object a small request carries; refuses more than `limit` bytes, a broken body and anything that is not an object."""
    from starlette.requests import ClientDisconnect
    raw = bytearray()
    try:
        async for part in request.stream():
            raw.extend(part)
            if len(raw) > limit:
                raise HTTPException(413, 'Request too large')
    except ClientDisconnect:
        raise HTTPException(400, 'Request disconnected before body was received') from None
    try:
        value = json.loads(raw or b'{}')
    except Exception:
        raise HTTPException(400, 'Invalid JSON') from None
    if not isinstance(value, dict):
        raise HTTPException(400, 'Expected object')
    return value


def _refuse_during_call(mobile, owner):
    with mobile.LOCK, mobile.connect() as conn:
        if mobile.active_calls(conn, owner):
            raise HTTPException(409, 'End your call before restarting Hermes')


def release_profile_files(home):
    """Closes what this process holds open in one profile's folder, the way Hermes' delete does (hermes_cli/profiles.py). Its rename does not, and
    Windows moves no folder with an open file in it. Answers how many were closed: 0 as well when this Hermes lacks the functions or one failed."""
    try: from persistence_assembly import close_stores_under
    except ImportError: close_stores_under = None
    try: from hermes_logging import release_profile_log_handlers
    except ImportError: release_profile_log_handlers = None
    released = 0
    for release in (close_stores_under, release_profile_log_handlers):
        try: released += release(home) if release else 0
        except Exception as error: log.warning('Files of a profile could not be released: %s', type(error).__name__)
    return released


def idle_restart(request):
    """What "When Hermes is free" asks (idea 303): the gateway serving this dashboard and its loop. None for a dashboard alone, and for a
    Hermes without restart-when-idle (its request_restart drains at once, so the module is the test)."""
    runner = getattr(request.app.state, 'gateway_runner', None)
    loop = getattr(runner, '_gateway_loop', None)
    return (runner, loop) if loop is not None and importlib.util.find_spec('gateway.restart_when_idle') else None


def cancel_idle_restart(request):
    """"Update now" ends a restart Hermes itself still holds for an idle moment (a /restart, or one asked just as work arrived): its detached
    plan would restart once more after the forced one (run_shutdown.py:1852; cancel_update_pause, restart_when_idle.py:378)."""
    if found := idle_restart(request):
        runner, loop = found
        try:
            from gateway.restart_when_idle import cancel_update_pause
        except ImportError:  # a Hermes without it holds no such wait; optional to compat.missing_private
            return
        loop.call_soon_threadsafe(functools.partial(cancel_update_pause, runner))


def restart_when_free(runner, loop):
    """Hermes' own /restart (gateway/slash_commands.py): it serves normally until the first idle moment, then restarts, and a second ask
    while one waits is ignored. Who starts it again is decided as /restart decides it."""
    from gateway.restart import is_container_restart_context, is_gateway_supervisor_process
    via_service = is_gateway_supervisor_process() or is_container_restart_context()
    loop.call_soon_threadsafe(functools.partial(runner.request_restart, detached=not via_service, via_service=via_service))


# Root, 303: a dashboard of its own has no gateway to ask, so it waits itself and then runs Hermes' own restart without --interrupt, which
# refuses live work too. The wait is in memory only: a dashboard restart drops it and the page offers Update again.
IDLE_SECONDS = 5
REFUSED_SECONDS = 30  # every start is a new process and a new log section
_waiting = None


def waiting_spawn(request):
    """Hermes' restart for a dashboard with no gateway of its own; None inside the gateway, and for a Hermes without the forced flag."""
    if getattr(request.app.state, 'gateway_runner', None) is not None:
        return None
    import inspect
    spawn = getattr(sys.modules.get('hermes_cli.web_server'), '_spawn_gateway_restart', None)  # the server this dashboard runs on
    return spawn if spawn and 'interrupt' in inspect.signature(spawn).parameters else None


def gateway_idle(mobile, owner):
    """No update, no call, and the gateway itself answers that nothing runs (turns, scheduled jobs, background work it will answer).
    Read right before the start: Hermes refuses for neither of the first two, and goes ahead when its gateway gives it no answer."""
    from gateway.control_socket import query_gateway_control
    if update_in_progress():
        return False
    with mobile.LOCK, mobile.connect() as conn:
        if mobile.active_calls(conn, owner):
            return False
    work = query_gateway_control(Path(mobile.home()), 'active-work')
    return isinstance(work, dict) and work.get('active_work') == [] and not work.get('active_agents')


def note_restart(home, pid, instance):
    """Record restart [pid] as asked of gateway [instance], for [restart_in_flight] and [gateway_restart_outcome]."""
    path = plugin_restart_path(home)
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps({'pid': pid, 'instance': instance, 'requested': time.time()}), encoding='utf-8')


def gateway_identity(home):
    """The identify answer of the gateway serving [home], {} when none answers."""
    from gateway.control_socket import query_gateway_control
    answer = query_gateway_control(Path(home), 'identify')
    return answer if isinstance(answer, dict) else {}


def answering_gateway(home):
    """[gateway_identity] when that gateway answers as ready, else {}."""
    answer = gateway_identity(home)
    return answer if answer.get('state') == 'ready' else {}


def answering_instance(home, record):
    """The instance id that may prove restart [record]. Where no gateway answered when it was asked (none ran, or one too busy to say),
    only a process started since then counts; the margin is for the child that is the new gateway before the note is written."""
    answer = answering_gateway(home)
    if not record['instance']:
        try:
            import psutil
            if psutil.Process(answer['pid']).create_time() < record['requested'] - 30:
                return None
        except Exception:
            return None
    return answer.get('instance_id')


def restart_target(home):
    """509: the profile whose gateway a restart asked here restarts and can then prove by another instance id: this process's own.
    Else '' (also where the multiplexer serves this profile: its gateway does not answer at this home)."""
    try:
        from hermes_cli.web_server_gateway import _gateway_subcommand
    except ImportError:  # an older Hermes cannot say
        return ''
    try:
        command, own = _gateway_subcommand(None, 'restart'), _gateway_subcommand(None, 'start')  # start is never redirected
        answer = answering_gateway(home)
        provable = own[:-1] == command[:-1] and (not answer or answer.get('instance_id'))
        return command[command.index('-p') + 1] if provable else ''
    except Exception:
        return ''


async def gateway_from_restart(request, home):
    """On Windows without a service the `gateway restart` this dashboard spawned IS the gateway from then on, and Hermes' one-restart guard
    takes it for a restart still under way. The gateway's instance id when that living child is it (or its venv launcher) and it answers as
    ready; else, and on any doubt, None: Hermes' own call, as ever."""
    try:
        action = await native_plugin_restart_status(request)
        if not action.get('running') or not action.get('pid'):
            return None
        answer = await asyncio.to_thread(answering_gateway, home)
        gateway, instance = answer.get('pid'), answer.get('instance_id')
        if not (gateway and isinstance(instance, str) and instance):
            return None
        import psutil
        return instance if action['pid'] in (gateway, psutil.Process(gateway).ppid()) else None
    except Exception:
        return None


async def ask_when_idle(runner, loop, idle, sleep=asyncio.sleep):
    """Inside the gateway: Hermes' own wait counts no Beacon call (restart_when_idle.py:109 reads turns and background work, with no way to
    add one), so Beacon waits for an idle moment without a call and asks Hermes only then."""
    while True:
        await sleep(IDLE_SECONDS)
        try:
            if await asyncio.to_thread(idle):
                return restart_when_free(runner, loop)
        except Exception:  # a failed reading is not idle
            pass


def restarted_elsewhere(mobile):
    """The gateway already runs the installed plugin: something else restarted Hermes, and nothing is left to wait for."""
    installed = mobile.read_plugin_version(Path(__file__).resolve().parent / 'plugin.yaml')
    return bool(installed) and mobile.gateway_plugin_version() == installed


GAVE_UP = 'Beacon gave up waiting: Hermes did not start the gateway restart (%s)'


async def restart_when_idle(spawn, profile, idle, held, sleep=asyncio.sleep, current=lambda: False):
    pause, asked = IDLE_SECONDS, None
    while True:
        await sleep(pause)
        pause = IDLE_SECONDS
        try:
            if await asyncio.to_thread(current):
                return
            if not await asyncio.to_thread(idle):
                continue
        except Exception:  # a failed reading is not idle
            continue
        try:
            if old := await held():  # past Hermes' guard
                if asked and old != asked:  # the restart started below came up after its wait
                    return
                home = sys.modules['beacon_mobile'].home()
                if restart_in_flight(home, old):
                    continue
                result = await asyncio.to_thread(restart_outside_gateway, profile, interrupt=False)
                note_restart(home, result['restart_pid'], old)
                asked = old
                await sleep(REFUSED_SECONDS)
                instance = (await asyncio.to_thread(answering_gateway, home)).get('instance_id')
                if instance and instance != old:  # no answer proves nothing
                    return
                import psutil
                if not await asyncio.to_thread(psutil.pid_exists, result['restart_pid']):
                    plugin_restart_path(home).unlink(missing_ok=True)  # the start is gone, so refused: Update now may start one
                continue
            proc, reused = await asyncio.to_thread(spawn, profile, interrupt=False)
            if reused:  # Hermes handed back a start already there: nothing was asked for this wait
                continue
        except Exception as error:  # Hermes' own refusal to start
            if 'already in progress' in str(error):  # another start under way: wait it out like a refusal for live work
                pause = REFUSED_SECONDS
                continue
            return log.warning(GAVE_UP, type(error).__name__)
        for _second in range(60):  # a refused child exits; the one that restarts stays on as the new gateway
            if proc.poll() is not None:
                break
            await sleep(1)
        if not proc.poll():
            return
        try:
            from hermes_cli.web_server_gateway import gateway_restart_failure
        except ImportError as error:
            return log.warning(GAVE_UP, type(error).__name__)
        reason = (await asyncio.to_thread(gateway_restart_failure, profile) or {}).get('reason', '')
        if restart_error_code({'restart_error': reason}) != 'live_sessions':
            return log.warning('Beacon gave up waiting: Hermes did not restart the gateway')
        pause = REFUSED_SECONDS


def start_waiting(run, *args):
    global _waiting
    if not waiting():
        _waiting = asyncio.get_running_loop().create_task(run(*args))


def waiting():
    return _waiting is not None and not _waiting.done()


def build_router(identity):
    router = APIRouter()

    @router.post('/admin/plugin/restart')
    async def restart_plugin(request: Request):
        mobile = sys.modules['beacon_mobile']
        await asyncio.to_thread(identity, request, owner_only=True)
        owner, _, profile, _ = await asyncio.to_thread(identity, request)
        await asyncio.to_thread(_refuse_during_call, mobile, owner)
        value = await read_object(request, 256)
        # Idea 303: "When Hermes is free" never cuts a live reply, so "force" beside it is refused rather than silently picking one.
        if not set(value) <= {'force', 'when_free'} or type(value.get('force', False)) is not bool \
                or type(value.get('when_free', False)) is not bool or (value.get('force') is True and value.get('when_free') is True):
            raise HTTPException(400, 'Expected {"force": true}, {"when_free": true} or nothing')
        if value.get('when_free') is True:
            # Nothing is recorded on disk, so "Update now" goes through as before.
            idle = functools.partial(gateway_idle, mobile, owner)
            if gateway := idle_restart(request):
                start_waiting(ask_when_idle, *gateway, idle)
            elif spawn := waiting_spawn(request):
                start_waiting(functools.partial(restart_when_idle, current=functools.partial(restarted_elsewhere, mobile)),
                              spawn, profile, idle, functools.partial(gateway_from_restart, request, mobile.home()))
            else:
                return {'restart_started': False, 'restart_error_code': 'unsupported'}
            return {'restart_waiting': True}
        # A new gateway would start from half-replaced files while Hermes updates itself, forced or not; nothing is cancelled or noted.
        if await asyncio.to_thread(update_in_progress):
            return {'restart_started': False, 'restart_error_code': 'updating'}  # an older app reads an unknown code as refused
        # Root, 29 Nov: a running scheduled job holds a phone-started restart until it ends; chats never do, and the owner can force past it.
        if value.get('force') is not True and (job := await asyncio.to_thread(running_cron_job, mobile.home())):
            return {'restart_started': False, 'restart_error_code': 'cron_running', 'job_id': job}
        if waiting():  # "Update now": one forced restart, never a second one after it
            _waiting.cancel()
        cancel_idle_restart(request)
        try:
            before = await native_plugin_restart_status(request)
            instance = gateway_instance(request)
            outside = instance or await gateway_from_restart(request, mobile.home())
            # 509: a restart of this process's own gateway is noted with the gateway it replaces ('' where none answers): only another
            # one proves it, and a second ask joins it. Another profile's gateway stays Hermes' own action to report.
            noted = bool(outside) or profile == await asyncio.to_thread(restart_target, mobile.home())
            old = instance or (noted and (await asyncio.to_thread(gateway_identity, mobile.home())).get('instance_id')) or ''
            if noted and (pending := restart_in_flight(mobile.home(), old)):
                return {'restart_started': False, 'restart_error_code': 'stale', 'restart_pid': pending}
            result = await asyncio.to_thread(restart_outside_gateway if outside else native_plugin_restart, profile)
            # Hermes coalesces recent restarts; an action predating this update cannot certify it.
            if before.get('pid') and result.get('restart_pid') == before['pid']:
                return {**result, 'restart_started': False, 'restart_error_code': 'stale'}
            if result.get('restart_started') is False:
                # Hermes starts none beside one with another command, such as the waiting start (web_server.py:733): follow that one.
                if before.get('running') and before.get('pid'):
                    return {**result, 'restart_error_code': 'stale', 'restart_pid': before['pid']}
                return {**result, 'restart_error_code': restart_error_code(result)}
            if noted and type(result.get('restart_pid')) is int:
                note_restart(mobile.home(), result['restart_pid'], old)
            return result
        except Exception:
            raise HTTPException(503, 'Hermes could not start the gateway restart') from None

    @router.get('/admin/plugin/restart/status')
    async def plugin_restart_status(request: Request, pid: int):
        await asyncio.to_thread(identity, request, owner_only=True)
        if pid <= 0:
            raise HTTPException(400, 'Invalid restart identity')
        action = await native_plugin_restart_status(request)
        matched = action.get('pid') == pid
        home = sys.modules['beacon_mobile'].home()
        record = _restart_record(home)
        if record and record['pid'] == pid:  # 509: a noted restart is done when another gateway answers, whatever its process says
            current = gateway_instance(request) or await asyncio.to_thread(answering_instance, home, record)
            exited = matched and action.get('running') is False and action.get('exit_code') not in (0, None)
            outcome = gateway_restart_outcome(home, pid, current) or ('failed' if exited else None)
            if outcome == 'failed':
                plugin_restart_path(home).unlink(missing_ok=True)  # the next ask starts one
            return {'pid': pid, 'running': outcome is None, 'completed': outcome == 'completed', 'failed': outcome == 'failed'}
        # No restart known and none noted: the gateway restarted this dashboard under a phone whose plugin noted none (1.2.10's update).
        if not record and not action.get('pid'):
            done = await asyncio.to_thread(restarted_elsewhere, sys.modules['beacon_mobile'])
            return {'pid': pid, 'running': False, 'completed': done, 'failed': False}
        ended = matched and action.get('running') is False
        return {'pid': pid, 'running': matched and action.get('running') is True,
                'completed': ended and action.get('exit_code') == 0,
                'failed': ended and isinstance(action.get('exit_code'), int) and action['exit_code'] != 0}

    @router.post('/admin/dashboard/restart')
    async def restart_dashboard(request: Request):
        """Restart the dashboard serving this request, from a helper that outlives it. The answer goes out first; the helper stops nothing before that."""
        mobile = sys.modules['beacon_mobile']
        owner, _, _, cfg = await asyncio.to_thread(identity, request, owner_only=True)
        await asyncio.to_thread(_refuse_during_call, mobile, owner)
        # Hermes' own update replaces its code and restarts what it must; stopping the dashboard under it would only get in the way.
        if await asyncio.to_thread(update_in_progress):
            return {'restart_started': False, 'restart_error_code': 'live_sessions'}
        restarter = dashboard_restarter()
        server = request.scope.get('server')
        wanted = request.query_params.get('beacon_profile') or request.query_params.get('profile')
        profile = wanted if wanted in cfg['profiles'] else None
        payload, start = await asyncio.to_thread(restarter.begin, mobile.home(), server[1] if server else None, profile)
        return JSONResponse(payload, background=BackgroundTask(start) if start else None)

    @router.get('/admin/dashboard/restart/status')
    async def dashboard_restart_status(request: Request, id: str):
        mobile = sys.modules['beacon_mobile']
        await asyncio.to_thread(identity, request, owner_only=True)
        if not re.fullmatch(r'[0-9a-f]{32}', id):
            raise HTTPException(400, 'Invalid restart identity')
        restarter = dashboard_restarter()
        try:
            host = restarter.Host()
        except ImportError:
            host = None
        return restarter.public_status(restarter.read_status(restarter.status_path(mobile.home())), id, host)

    @router.post('/admin/profile-plugin/enable')
    async def enable_profile_plugin(request: Request):
        """Beacon on for one profile. The app asks with `auto: true` by itself when Hermes refused the plugin there (the refused request then runs
        again); that leaves a profile whose own config turned Beacon off as it is and answers `enabled: false`. Without `auto` it is the owner's own
        Turn on, which also undoes such an off. Idempotent; changes only that profile's plugin selection.

        One status, one meaning, because the app acts on the status: 400 no single profile chosen; 403 profile not in the owner's list; 404 is never
        answered here (it can only mean this plugin has no such route); 409 another turn-on is running; 422 Hermes does not know the profile; 500 Hermes
        failed or refused; 501 this plugin or Hermes cannot do it (Beacon is not installed in the dashboard profile, or Hermes lacks the enable names);
        503 Hermes is updating; 504 it took longer than the budget (the worker may still finish).
        """
        _, _, _, cfg = await asyncio.to_thread(identity, request, owner_only=True)
        value = await read_object(request, 512)
        profile, auto = value.get('profile'), value.get('auto', False)
        if (not {'profile'} <= set(value) <= {'profile', 'auto'} or type(auto) is not bool or not isinstance(profile, str)
                or not 0 < len(profile) <= 80):
            raise HTTPException(400, 'Choose one profile')
        if profile not in cfg['profiles']:
            raise HTTPException(403, 'Profile not authorized')
        if await asyncio.to_thread(update_in_progress):
            raise HTTPException(503, 'Update in progress')
        try:
            changed = await asyncio.wait_for(asyncio.to_thread(enable_plugin_for_profile, profile, auto, PROFILE_PLUGIN_WAIT), PROFILE_PLUGIN_SECONDS)
        except asyncio.TimeoutError:
            raise HTTPException(504, 'Turning Beacon on is taking longer than expected. Check again in a minute.') from None
        except ProfilePluginBusy:
            raise HTTPException(409, 'Another change is running. Try again in a moment.') from None
        except ProfilePluginUnavailable:
            raise HTTPException(501, 'Turning Beacon on for a profile needs a Beacon update for this Hermes') from None
        except ProfilePluginMissing:
            raise HTTPException(501, 'Beacon is not installed in the dashboard profile') from None
        except HTTPException as error:
            # Hermes' own profile checks (unknown or invalid name); its text names nothing more than the profile.
            if error.status_code in (400, 404):
                raise HTTPException(422, 'Unknown profile') from None
            log.warning('Turning Beacon on for profile %r failed: Hermes answered HTTP %s', profile, error.status_code)
            raise HTTPException(500, 'Hermes could not turn Beacon on for this profile') from None
        except Exception as error:
            # Another turn-on (the other process's pass, a second tap) may have won PM's compare-and-swap: Beacon is on, so this is done.
            if await asyncio.to_thread(_beacon_on, profile):
                log.info('Beacon is on for profile %r: another turn-on finished first', profile)
                return {'ok': True, 'profile': profile, 'enabled': True, 'changed': False}
            log.warning('Turning Beacon on for profile %r failed: %s', profile, type(error).__name__)
            raise HTTPException(500, 'Hermes could not turn Beacon on for this profile') from None
        if changed is None:
            log.info('Beacon stays off for profile %r: that profile turned it off', profile)
            return {'ok': True, 'profile': profile, 'enabled': False, 'changed': False}
        log.info('Beacon turned on for profile %r (changed=%s)', profile, changed)
        return {'ok': True, 'profile': profile, 'enabled': True, 'changed': changed}

    @router.post('/admin/profile/release')
    async def release_profile(request: Request):
        """The app asks this right before it renames a profile, and once more after Hermes answered that rename with a 500. It renames nothing.

        400 not exactly one profile, or the default one; 403 not in the owner's list; 422 Hermes does not know the profile. As above, a 404 can only mean
        this plugin has no such route."""
        _, _, _, cfg = await asyncio.to_thread(identity, request, owner_only=True)
        value = await read_object(request, 512)
        profile = value.get('profile')
        if set(value) != {'profile'} or not isinstance(profile, str) or not 0 < len(profile) <= 80:
            raise HTTPException(400, 'Choose one profile')
        if profile == 'default':
            raise HTTPException(400, 'The default profile keeps its folder')
        if profile not in cfg['profiles']:
            raise HTTPException(403, 'Profile not authorized')

        def release():
            home = next((info.path for info in sys.modules['beacon_mobile'].profile_rows() if info.name == profile), None)
            return None if home is None else release_profile_files(home)
        released = await asyncio.to_thread(release)
        if released is None:
            raise HTTPException(422, 'Unknown profile')
        return {'ok': True, 'profile': profile, 'released': released}

    @router.get('/admin/model-capabilities')
    async def capabilities(request: Request, model: str, provider: str = ''):
        _, _, profile, _ = await asyncio.to_thread(identity, request)
        if not model or len(model) > 500 or provider and not re.fullmatch(r'[A-Za-z0-9_.:@-]{1,200}', provider):
            raise HTTPException(400, 'Choose a configured provider and model')
        try:
            return await asyncio.to_thread(model_capabilities, profile, provider, model)
        except Exception:
            raise HTTPException(503, 'Model capabilities could not be read. Refresh the model selection.') from None

    @router.get('/admin/bots')
    async def list_bots(request: Request):
        _, _, _, cfg = await asyncio.to_thread(identity, request, owner_only=True)
        return await asyncio.to_thread(summaries, cfg['profiles'])

    return router
