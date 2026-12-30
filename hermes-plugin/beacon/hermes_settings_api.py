"""Owner-only, profile-scoped projection of the closed Hermes settings registry."""
import asyncio
import re

from fastapi import APIRouter, HTTPException, Request


AUX_TASKS = (
    'vision', 'compression', 'approval', 'mcp', 'title_generation', 'review', 'voice_chat',
    'triage_specifier', 'kanban_decomposer', 'profile_describer', 'curator',
)
HELPER_PATHS = (
    'auxiliary.goal_judge', 'auxiliary.memory_query_rewrite', 'auxiliary.tts_audio_tags',
    'auxiliary.group_router', 'auxiliary.monitor', 'auxiliary.moa_reference', 'auxiliary.moa_aggregator',
)
TTS_PROVIDERS = {
    'edge': ('voice',),
    'elevenlabs': ('voice_id', 'model_id'),
    'openai': ('voice', 'model'),
    'gemini': ('voice', 'model'),
    'xai': ('voice_id',),
    'mistral': ('voice_id', 'model'),
    'minimax': ('voice_id', 'model'),
    'kittentts': ('voice', 'model'),
    'neutts': ('model',),
    'piper': ('voice',),
    'deepinfra': ('voice', 'model'),
}
TTS_FIELDS = ('voice', 'voice_id', 'model', 'model_id')
BASE_KEYS = frozenset({
    'model.default', 'model.provider', 'model.context_length',
    'auxiliary.background_review.enabled', 'auxiliary.background_review.provider', 'auxiliary.background_review.model',
    'delegation.model', 'delegation.provider', 'delegation.reasoning_effort',
    'delegation.max_concurrent_children', 'delegation.max_spawn_depth', 'delegation.subagent_auto_approve',
    'fallback_providers',
    'cron.model', 'cron.model_provider', 'cron.catch_up_missed', 'cron.allow_agent_scheduling',
    'agent.service_tier', 'agent.reasoning_effort', 'agent.max_turns', 'agent.text_verbosity',
    'agent.image_input_mode', 'agent.clarify_timeout', 'image_gen.model', 'video_gen.model',
    'moa.default_preset', 'moa.save_traces', 'moa.privacy_filter', 'moa.presets',
    'display.personality', 'display.memory_notifications', 'display.show_reasoning', 'display.busy_input_mode',
    'display.prompt_suggestions',
    'display.interim_assistant_messages', 'display.background_process_notifications', 'display.show_cost',
    'timezone', 'goals.max_turns', 'personalities', 'human_delay.mode',
    'memory.memory_enabled', 'memory.user_profile_enabled', 'memory.write_approval',
    'memory.memory_char_limit', 'memory.user_char_limit', 'memory.provider', 'memory.nudge_interval',
    'compression.enabled', 'compression.threshold', 'compression.target_ratio', 'compression.protect_last_n',
    'compression.tail_mode', 'compression.idle_compact_after_seconds', 'prompt_caching.cache_ttl',
    'web.search_backend', 'web.extract_backend', 'skills.write_approval', 'checkpoints.enabled',
    'tools.tool_search.enabled', 'terminal.backend', 'curator.interval_hours', 'curator.stale_after_days',
    'curator.archive_after_days', 'approvals.timeout', 'approvals.cron_mode', 'approvals.smart_policy',
    'command_allowlist', 'approvals.deny', 'approvals.unattended_mode', 'approvals.single_query_mode',
    'streaming.enabled', 'tts.provider', 'tts.voice', 'tts.voice_id', 'tts.model', 'tts.model_id',
    'stt.enabled', 'stt.provider', 'stt.local.model', 'stt.language', 'voice.auto_tts',
    'privacy.redact_pii', 'security.redact_secrets', 'security.redact_phone_numbers',
    'security.allow_private_urls', 'security.website_blocklist', 'telemetry.shared_metrics.enabled',
    'sessions.auto_archive', 'sessions.auto_archive_days', 'sessions.auto_prune', 'sessions.retention_days',
    'sessions.show_subagents',
    'auxiliary.title_generation.enabled', 'auxiliary.title_generation.model_upgrade_enabled',
    'auxiliary.title_generation.language', 'auxiliary.title_generation.prefer_fast_model',
})
SETTING_KEYS = frozenset(
    BASE_KEYS
    | set(HELPER_PATHS)
    | {f'auxiliary.{task}.{field}' for task in AUX_TASKS for field in ('provider', 'model', 'reasoning_effort')}
)
_SECRET_KEY = re.compile(
    r'(?i)(?:^|[_-])(?:api[_-]?key|base[_-]?url|credentials?|secrets?|tokens?|passwords?|passwd|cookies?|'
    r'authorization|bearer|csrf|pairing|trace[_-]?dir|private[_-]?key|key[_-]?env)(?:[_-]|$)'
)
_CAMEL_BOUNDARY = re.compile(r'(?<=[a-z0-9])(?=[A-Z])')
_SAFE_NAME = re.compile(r'^[A-Za-z0-9_.-]{1,64}$')
_TTS_PROVIDER_NAME = re.compile(r'^[a-z0-9][a-z0-9_-]{0,31}$')
_MISSING = object()


class HermesSettingsUnavailable(RuntimeError):
    pass


def _is_secret_key(key):
    return bool(_SECRET_KEY.search(_CAMEL_BOUNDARY.sub('_', key)))


def _route_registered(module, path, method):
    for value in vars(module).values():
        routes = getattr(value, 'routes', None)
        if not isinstance(routes, (list, tuple)):
            continue
        for route in routes:
            methods = getattr(route, 'methods', None) or ()
            if getattr(route, 'path', None) == path and method in methods:
                return True
    return False


def _load_surfaces():
    try:
        from hermes_cli.web_routers import config_env, models
    except ImportError as exc:
        raise HermesSettingsUnavailable from exc
    read_config = getattr(config_env, 'get_config', None)
    read_auxiliary = getattr(models, 'get_auxiliary_models', None)
    if (not callable(read_config) or not callable(read_auxiliary)
            or not _route_registered(config_env, '/api/config', 'GET')
            or not _route_registered(models, '/api/model/auxiliary', 'GET')):
        raise HermesSettingsUnavailable
    return read_config, read_auxiliary


async def _read_hermes(profile):
    read_config, read_auxiliary = _load_surfaces()
    config = await read_config(profile=profile, include_defaults=True)
    auxiliary = await asyncio.to_thread(read_auxiliary, profile=profile)
    if not isinstance(config, dict) or not isinstance(auxiliary, dict):
        raise HermesSettingsUnavailable
    return config, auxiliary


def _nested(root, path):
    node = root
    for part in path.split('.'):
        if not isinstance(node, dict) or part not in node:
            return _MISSING
        node = node[part]
    return node


def _scalar(value):
    if isinstance(value, dict):
        return _MISSING
    if isinstance(value, list):
        return [item for item in value if not isinstance(item, (dict, list))]
    return value


def _safe_model(ref):
    if not isinstance(ref, dict):
        return None
    out = {}
    for field in ('provider', 'model'):
        if isinstance(ref.get(field), str):
            out[field] = ref[field]
    effort = ref.get('reasoning_effort')
    if isinstance(effort, str) and effort:
        out['reasoning_effort'] = effort
    return out


def _safe_fallback(ref):
    if not isinstance(ref, dict):
        return None
    out = {}
    for field in ('provider', 'model'):
        if isinstance(ref.get(field), str):
            out[field] = ref[field]
    # Hermes fallback entries may also carry base_url, a key or api_mode. A whole-list write would delete them, so
    # such an entry says custom and the phone shows the list read-only instead of offering Remove or the picker.
    if set(ref) - {'provider', 'model'}:
        out['custom'] = True
    return out


def _safe_blocklist(value):
    if not isinstance(value, dict):
        return None
    out = {}
    if isinstance(value.get('enabled'), bool):
        out['enabled'] = value['enabled']
    domains = value.get('domains')
    if isinstance(domains, list):
        out['domains'] = [item for item in domains if isinstance(item, str)]
    return out


def _safe_helper(block):
    out = _safe_model(block)
    if out is not None and isinstance(block.get('enabled'), bool):
        out['enabled'] = block['enabled']
    return out


def _safe_moa_presets(raw):
    presets = raw.get('presets') if isinstance(raw, dict) else None
    if not isinstance(presets, dict):
        return {}
    out = {}
    for raw_name, preset in presets.items():
        name = str(raw_name or '').strip()
        if not name or not isinstance(preset, dict):
            continue
        clean = {}
        if isinstance(preset.get('enabled'), bool):
            clean['enabled'] = preset['enabled']
        refs = preset.get('reference_models')
        if isinstance(refs, list):
            clean['reference_models'] = [item for item in (_safe_model(ref) for ref in refs) if item is not None]
        aggregator = _safe_model(preset.get('aggregator'))
        if aggregator is not None:
            clean['aggregator'] = aggregator
        out[name] = clean
    return out


def _safe_personality(value, depth=0):
    if depth > 3:
        return _MISSING
    if value is None or isinstance(value, (str, bool, int, float)):
        return value
    if isinstance(value, list):
        return [item for item in (value and [_safe_personality(item, depth + 1) for item in value] or [])
                if item is not _MISSING and not isinstance(item, (dict, list))]
    if isinstance(value, dict):
        out = {}
        for key, item in value.items():
            if not isinstance(key, str) or not _SAFE_NAME.match(key) or _is_secret_key(key):
                continue
            clean = _safe_personality(item, depth + 1)
            if clean is not _MISSING:
                out[key] = clean
        return out
    return _MISSING


def _project_settings(config, auxiliary):
    settings = {}
    main = auxiliary.get('main')
    if isinstance(main, dict):
        for response_key, setting_key in (('provider', 'model.provider'), ('model', 'model.default')):
            if isinstance(main.get(response_key), str):
                settings[setting_key] = main[response_key]
    tasks = auxiliary.get('tasks')
    by_task = {row.get('task'): row for row in tasks if isinstance(row, dict) and row.get('task') in AUX_TASKS} if isinstance(tasks, list) else {}
    for task, row in by_task.items():
        provider = row.get('provider')
        model = row.get('model')
        if isinstance(provider, str):
            settings[f'auxiliary.{task}.provider'] = provider
        if isinstance(model, str):
            settings[f'auxiliary.{task}.model'] = model
        if 'reasoning_effort' in row:
            effort = row.get('reasoning_effort')
            settings[f'auxiliary.{task}.reasoning_effort'] = effort if isinstance(effort, str) and effort else None

    context = config.get('model_context_length', _MISSING)
    if context is _MISSING:
        model_config = config.get('model')
        context = model_config.get('context_length', _MISSING) if isinstance(model_config, dict) else _MISSING
    if isinstance(context, int) and not isinstance(context, bool):
        settings['model.context_length'] = context

    moa = config.get('moa', _MISSING)
    if isinstance(moa, dict):
        presets = _safe_moa_presets(moa)
        default = moa.get('default_preset')
        if not isinstance(default, str) or not default.strip():
            default = next(iter(presets), '')
        if default:
            settings['moa.default_preset'] = default
        settings['moa.save_traces'] = moa.get('save_traces') if isinstance(moa.get('save_traces'), bool) else False
        settings['moa.privacy_filter'] = moa.get('privacy_filter') if isinstance(moa.get('privacy_filter'), str) else ''
        settings['moa.presets'] = presets

    tts = config.get('tts', _MISSING)
    if isinstance(tts, dict):
        provider = tts.get('provider')
        if isinstance(provider, str) and _TTS_PROVIDER_NAME.match(provider):
            settings['tts.provider'] = provider
            block = tts.get(provider)
            if isinstance(block, dict):
                for field in TTS_PROVIDERS.get(provider, ()):
                    if field in TTS_FIELDS and isinstance(block.get(field), str):
                        settings[f'tts.{field}'] = block[field]

    for key in HELPER_PATHS:
        block = _nested(config, key)
        if block is not _MISSING:
            safe = _safe_helper(block)
            if safe is not None:
                settings[key] = safe

    for key in SETTING_KEYS:
        if key in {'model.provider', 'model.default', 'model.context_length', 'moa.default_preset',
                   'moa.save_traces', 'moa.privacy_filter', 'moa.presets', 'tts.provider', 'tts.voice',
                   'tts.voice_id', 'tts.model', 'tts.model_id', *HELPER_PATHS}:
            continue
        if key.startswith('auxiliary.') and key.split('.')[1] in AUX_TASKS and key.split('.')[2] in {'provider', 'model', 'reasoning_effort'}:
            continue
        value = _nested(config, key)
        if value is _MISSING:
            continue
        if key == 'fallback_providers':
            if isinstance(value, list):
                settings[key] = [clean for clean in (_safe_fallback(item) for item in value) if clean is not None]
            continue
        if key == 'security.website_blocklist':
            clean = _safe_blocklist(value)
            if clean is not None:
                settings[key] = clean
            continue
        if key == 'personalities':
            clean = _safe_personality(value)
            if clean is not _MISSING and isinstance(clean, dict):
                settings[key] = clean
            continue
        clean = _scalar(value)
        if clean is not _MISSING:
            settings[key] = clean
    return settings


def _requested_profile(request):
    values = []
    for key in ('profile', 'beacon_profile'):
        values.extend(request.query_params.getlist(key))
    if not values or any(not isinstance(value, str) or not value or value.strip() != value for value in values) or len(set(values)) != 1:
        return None
    return values[0]


def build_router(identity):
    router = APIRouter()

    @router.get('/mobile/hermes-settings')
    async def read_settings(request: Request):
        profile = _requested_profile(request)
        # Let identity authenticate first. A non-string sentinel keeps it from choosing the
        # first profile when the request omitted or supplied a blank/conflicting profile.
        _, _, profile, _ = await asyncio.to_thread(identity, request, profile if profile is not None else 0)
        try:
            config, auxiliary = await _read_hermes(profile)
        except (HermesSettingsUnavailable, ImportError, AttributeError):
            raise HTTPException(404, 'Hermes settings are unavailable') from None
        except HTTPException:
            raise
        except Exception:
            raise HTTPException(503, 'Hermes settings are unavailable') from None
        return {'profile': profile, 'settings': _project_settings(config, auxiliary)}

    return router
