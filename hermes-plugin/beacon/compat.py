"""What Beacon uses from Hermes, read from the plugin's own source, so a Hermes release that renames one is named instead of silently degrading a feature.

shortcut: module-level names only (modules, functions, classes, constants and module attributes); a renamed method,
keyword or return shape on a Hermes object is not seen here. The plugin tests that call those paths are the check for them.
"""
import ast
import importlib.util
import logging
import sys
import threading
from functools import lru_cache
from pathlib import Path

ROOT = Path(__file__).resolve().parent
_IMPORT_ERRORS = {'ImportError', 'ModuleNotFoundError'}
# Third-party packages the plugin works without (they are only imported inside a fallback).
OPTIONAL_PACKAGES = {'firebase_admin', 'jsonschema'}


def _caught(handler):
    kinds = handler.type.elts if isinstance(handler.type, ast.Tuple) else [handler.type] if handler.type else []
    return {k.id if isinstance(k, ast.Name) else getattr(k, 'attr', '') for k in kinds}


def _scan(body, aliases, path, found, optional=False):
    """Adds requirement groups to found: tuples of (module, name, attribute, file, optional); a group holds when any entry does."""
    scope = dict(aliases)
    nested = []
    fallback = [False]  # inside an except handler that imports: the module bound there is the guarded alternative

    def need(entries):
        found.append(tuple(entries))

    def visit(node, group, optional):
        if isinstance(node, (ast.FunctionDef, ast.AsyncFunctionDef, ast.Lambda)):
            nested.append((node, optional))
            return
        if isinstance(node, ast.Try):
            # An import in a handler is an alternative: either one serves. Catching only ImportError marks an optional import.
            alternatives = any(isinstance(n, (ast.Import, ast.ImportFrom)) for h in node.handlers for n in ast.walk(h))
            guarded = bool(node.handlers) and all(_caught(h) and _caught(h) <= _IMPORT_ERRORS for h in node.handlers)
            local = [] if alternatives else group
            for child in node.body:
                visit(child, local, optional or (guarded and not alternatives))
            for child in [c for h in node.handlers for c in h.body]:
                previous = fallback[0]
                fallback[0] = previous or alternatives
                visit(child, local, optional or (guarded and not alternatives))
                fallback[0] = previous
            for child in node.orelse + node.finalbody:
                visit(child, group, optional)
            if alternatives and local:
                group.extend(local) if group is not None else need(local)
            return
        if isinstance(node, (ast.Import, ast.ImportFrom)):
            if isinstance(node, ast.ImportFrom):
                if node.level or not node.module:
                    return  # the plugin's own modules
                bound = [((node.module, a.name), a.asname or a.name) for a in node.names if a.name != '*']
            else:
                bound = [((a.name, None), a.asname) for a in node.names]
                for a in node.names:
                    if not a.asname:
                        scope[a.name.split('.')[0]] = (a.name.split('.')[0], None, optional or fallback[0])
            for (module, name), alias in bound:
                if module.startswith('beacon_'):
                    continue  # siblings loaded under a beacon_ key
                entry = (module, name, None, path, optional)
                group.append(entry) if group is not None else need([entry])
                if alias:
                    scope[alias] = (module, name, optional or fallback[0])
            return
        if isinstance(node, ast.Call) and isinstance(node.func, ast.Name) and node.func.id in ('getattr', 'hasattr') \
                and len(node.args) >= 2 and isinstance(node.args[0], ast.Name) and isinstance(node.args[1], ast.Constant):
            target = scope.get(node.args[0].id)
            # getattr with a default and hasattr are the plugin's own fallbacks; plain getattr is a need.
            if target and node.func.id == 'getattr' and len(node.args) == 2 and not node.keywords:
                need([(target[0], target[1], node.args[1].value, path, target[2])])
            for child in node.args[2:] + [k.value for k in node.keywords]:
                visit(child, group, optional)
            return
        if isinstance(node, ast.Attribute) and isinstance(node.value, ast.Name) and isinstance(node.ctx, ast.Load):
            target = scope.get(node.value.id)
            if target:
                need([(target[0], target[1], node.attr, path, target[2])])
                return
        for child in ast.iter_child_nodes(node):
            visit(child, group, optional)

    for statement in body:
        visit(statement, None, optional)
    for function, guarded in nested:
        inner = dict(scope)
        arguments = function.args
        for argument in arguments.posonlyargs + arguments.args + arguments.kwonlyargs + [arguments.vararg, arguments.kwarg]:
            if argument is not None:
                inner.pop(argument.arg, None)  # a parameter shadows a module alias
        _scan([function.body] if isinstance(function, ast.Lambda) else function.body, inner, path, found, guarded)


def needs(root=ROOT):
    return requirements_and_hooks(root, registrations=False)[0]


class Source:
    """Hermes' modules as source text: which names each defines, without importing or starting Hermes."""

    def __init__(self, hermes_root):
        self.root = Path(hermes_root).resolve()
        self.tops = {p.stem if p.is_file() else p.name for p in self.root.iterdir()
                     if (p.is_file() and p.suffix == '.py') or (p.is_dir() and any(p.glob('*.py')))}
        self.defined = lru_cache(maxsize=None)(self._defined)

    def file(self, module):
        base = self.root.joinpath(*module.split('.'))
        for candidate in (base.with_suffix('.py'), base / '__init__.py'):
            if candidate.is_file():
                return candidate
        return base if base.is_dir() else None

    def _defined(self, module, _seen=frozenset()):
        path = self.file(module)
        if path is None or path.is_dir() or module in _seen:
            return frozenset()
        names = set()
        tree = ast.parse(path.read_text(encoding='utf-8-sig'))
        for node in self._top(tree.body):
            if isinstance(node, (ast.FunctionDef, ast.AsyncFunctionDef, ast.ClassDef)):
                names.add(node.name)
            elif isinstance(node, (ast.Assign, ast.AnnAssign, ast.AugAssign)):
                targets = node.targets if isinstance(node, ast.Assign) else [node.target]
                for target in targets:
                    names.update(n.id for n in ast.walk(target) if isinstance(n, ast.Name))
                if module == 'tools.mcp' and any(isinstance(target, ast.Name) and target.id == '_EXPORTS' for target in targets):
                    if isinstance(node.value, ast.Dict):
                        names.update(key.value for key in node.value.keys if isinstance(key, ast.Constant) and isinstance(key.value, str))
            elif isinstance(node, ast.Import):
                names.update(a.asname or a.name.split('.')[0] for a in node.names)
            elif isinstance(node, ast.ImportFrom):
                for a in node.names:
                    if a.name == '*':
                        source = self._absolute(module, node, path)
                        if source and source.split('.')[0] in self.tops and source != module:
                            names |= self._defined(source, _seen | {module})
                    else:
                        names.add(a.asname or a.name)
        if '__getattr__' in names:
            names.add('*')  # a module-level __getattr__ answers any name
        if module == 'tui_gateway.server':
            # Hermes' split method modules publish their own definitions onto server (method_ctx.bind_module).
            for split in self.root.joinpath('tui_gateway').glob('*.py'):
                text = split.read_text(encoding='utf-8-sig')
                if 'bind_module(globals()' in text:
                    for node in self._top(ast.parse(text).body):
                        if isinstance(node, (ast.FunctionDef, ast.AsyncFunctionDef, ast.ClassDef)):
                            names.add(node.name)
                        elif isinstance(node, (ast.Assign, ast.AnnAssign)):
                            for target in node.targets if isinstance(node, ast.Assign) else [node.target]:
                                names.update(n.id for n in ast.walk(target) if isinstance(n, ast.Name))
        return frozenset(names)

    @staticmethod
    def _top(body):
        for node in body:
            yield node
            for field in ('body', 'orelse', 'finalbody', 'handlers'):
                children = getattr(node, field, None)
                if isinstance(children, list) and not isinstance(node, (ast.FunctionDef, ast.AsyncFunctionDef, ast.ClassDef)):
                    yield from Source._top(c for child in children for c in (child.body if isinstance(child, ast.ExceptHandler) else [child]))

    def _absolute(self, module, node, path):
        if not node.level:
            return node.module
        package = module.split('.') if path.name == '__init__.py' else module.split('.')[:-1]
        package = package[:len(package) - node.level + 1]
        return '.'.join(package + ([node.module] if node.module else []))

    def has(self, module, name):
        return name in self.defined(module) or '*' in self.defined(module) or self.file(module + '.' + name) is not None

    def holds(self, entry):
        module, name, attribute, _, optional = entry
        top = module.split('.')[0]
        if top in sys.stdlib_module_names:
            return True
        if top not in self.tops:
            if top in OPTIONAL_PACKAGES or optional:
                return True
            # Not Hermes' and not installed means a package Hermes renamed or dropped; another installed package is its own contract.
            try:
                return importlib.util.find_spec(top) is not None
            except (ImportError, ValueError):
                return False
        if self.file(module) is None:
            return optional
        if name is not None and not self.has(module, name):
            return optional
        if attribute is None:
            return True
        target = module if name is None else module + '.' + name if self.file(module + '.' + name) else None
        # An attribute of a non-module object (a class, an instance) is that object's own contract.
        return target is None or self.has(target, attribute) or optional


# Private names the upstream validator still reports. Keep exact names so CI flags new dependencies.
PRIVATE_HERMES = {
    # shortcut: the isolated plugin host has no native dashboard routes, remove these imports when Hermes forwards the file preview and action status there.
    'Isolated dashboard routes': (
        'hermes_cli.web_routers.files.fs_read_text', 'hermes_cli.web_routers.actions.get_action_status',
    ),
    # shortcut: keep native profile binding and distribution metadata, upgrade when the profile API exposes effective config scope and file ownership.
    'Profiles and runtime scope': (
        'hermes_cli.profile_distribution.read_manifest', 'hermes_cli.profiles',
        'hermes_cli.profiles._iter_named_profile_dirs', 'hermes_cli.profiles.get_profile_dir', 'hermes_cli.profiles.read_profile_meta',
        'hermes_cli.profiles.profile_matches_home', 'hermes_cli.web_server_profiles._config_profile_scope',
        'hermes_cli.web_server_profiles._profile_scope', 'hermes_cli.web_server_profiles._resolve_profile_dir',
    ),
    # shortcut: keep exact owner and admission bindings, upgrade when the session API exposes scoped receipts and execution identity.
    'Gateway session ownership and admission': (
        'gateway.owner_identity.principal_subject', 'gateway.session.SessionEntry', 'gateway.session.SessionSource',
        'gateway.session_authorities.authority_for_home', 'gateway.session_authority.SessionAuthority',
        'gateway.session_cli_turn.admit_cli_turn', 'gateway.session_contract.SessionRef',
        'gateway.session_display.admit_display', 'gateway.session_finite.admit_finite',
        'gateway.session_identity.authenticated_subject', 'gateway.session_identity.parse_authenticated_subject',
        'gateway.session_ingress.executing_admission', 'gateway.session_ingress.viewer_turn',
        'gateway.session_inbox.CONTINUED', 'gateway.session_inbox.CONTINUE_SOURCES',
        'gateway.session_managed_worker.managed_policy', 'gateway.session_operator.check_local_input',
        'gateway.session_operator.is_viewer_input', 'gateway.session_results.admission_result',
        'gateway.session_prompt_ledger.restorable',
        'gateway.session_surface.admit_surface',
    ),
    # shortcut: keep the installed SessionDB receipt and epoch read context, remove when the public persistence reader is the minimum supported Hermes.
    'Legacy store read transactions': (
        'checked._read_ctx', 'db._read_ctx',
        # A storage-interface handle's own connection, for the direct page/token and the saved-slice question: a second
        # read-only handle beside a live writer waits on it.
        'holder._read_all',
    ),
    # shortcut: keep Hermes' own reading of summarized rows for a call's context, remove when get_messages returns them ready to show.
    'Summarized messages in a call context': (
        'agent.compaction_display.project_compaction_message_for_display', 'session_rules.turns.is_compaction_summary_message',
        'session_rules.turns.is_compression_continuation_marker',
    ),
    # shortcut: keep Hermes' own listing order, preview shaping and lineage predicates, since ``last_activity_at`` lags
    # a newer message and an unknown projection must fail open; upgrade when the store listing exposes these publicly.
    'Store listing order and recency': (
        'persistence.sqlite.conversation._store.sql_common._sql_session_last_active',
        'persistence.sqlite.conversation._store.sql_common._sql_session_last_active_by_id',
        'persistence.sqlite.conversation._store.sql_common._sql_preview_raw',
        'persistence.sqlite.conversation._store.sql_common._LISTABLE_CHILD_SQL',
        'persistence.sqlite._schema_ddl._RESET_CHILD_SQL',
        'persistence.sqlite._schema_ddl._sql_json_extract',
        'persistence.sqlite._state.common._shape_preview',
    ),
    # shortcut: the model list carries no per-route level set; upgrade when /api/model/options declares it for every provider.
    'Reasoning levels of a model route': (
        'agent.reasoning_effort.OPENAI_COMPAT_WIRE_EFFORTS', 'agent.reasoning_effort.offered_effort_levels',
        'agent.reasoning_effort.route_supported_efforts',
    ),
    # shortcut: Hermes exposes no public profile-scoped emergency-stop state; upgrade when a public status route provides it.
    'Emergency-stop status': ('agent.estop.get_state',),
    # shortcut: Hermes has no public stored automation projection; upgrade when the session plan route provides it.
    'Stored automation state': (
        'hermes_cli.goals.load_goal', 'hermes_cli.loops.LoopState', 'hermes_cli.loops.response_signals_complete',
        'hermes_cli.heartbeat.HeartbeatState', 'session_rules.turns.user_originated_turn_view',
        'tui_gateway.methods_session_control._safe_loop_snapshot', 'tui_gateway.methods_session_control._safe_heartbeat_snapshot',
    ),
    # shortcut: keep native background snapshots and replay, upgrade when gateway RPC offers an owner-scoped nonattaching read.
    'Gateway live state, RPC bridge and replay': (
        'tui_gateway.event_replay', 'tui_gateway.server', 'tui_gateway.server_requests',
        'tui_gateway.session_history._history_to_messages',
    ),
    # shortcut: keep the running gateway's own home and pid read for its sessions-only mode, upgrade when a health or status API reports the mode.
    # A Hermes without it says nothing about the mode: Beacon reads the gateway as it always did and reports the mode as unknown.
    'Gateway run mode': (
        'gateway.run_sessions_only.owner_is_sessions_only',
    ),
    # shortcut: Hermes has no public read of one background process's state and exit; upgrade when the terminal tool exposes it.
    'Background job notices': ('terminal_backends.process_registry.process_registry',),
    # shortcut: keep Hermes' own review wording and saved to-do plan in the chat, upgrade when Hermes exposes the review summary and plan publicly.
    'Chat review lines and saved plan': (
        'agent.i18n.t', 'tui_gateway.tool_progress._todo_state_from_history',
        'hermes_cli.goals.GoalState', 'tui_gateway.methods_session_control._safe_goal_snapshot',
    ),
    # shortcut: keep Hermes' own rule for what a stored row shows, upgrade when its message search returns the words as shown.
    'Search in messages': ('session_rules.turns.project_compaction_message_for_display', 'session_rules.turns.steer_marker_text'),
    # shortcut: keep gateway proof, socket policy and transport limits, upgrade when relay discovery exposes bound credentials and peer limits.
    'Relay capabilities and handshake': (
        'hermes_cli.dashboard_auth.ws_tickets.mint_ticket', 'hermes_cli.gateway_client.GatewayClient',
        'hermes_cli.gateway_client.GatewayClientError', 'hermes_cli.gateway_client.GatewayRPCError',
        'hermes_cli.gateway_client.NOT_SENT', 'hermes_cli.gateway_client._session_ticket',
        'hermes_cli.gateway_client.gateway_ws_target', 'hermes_cli.gateway_runtime.discover_gateway_endpoint',
        'hermes_cli.web_server_boundary._DESKTOP_ATTACHMENT_WS_MAX_BYTES',
        'hermes_cli.web_server_boundary.ws_client_reason', 'hermes_cli.web_server_boundary.ws_host_origin_reason',
        'hermes_cli.web_host_terminal.META_PREFIX',
        'tui_gateway.prompt_attachments._ATTACHMENT_MAX_BYTES',
        'tui_gateway.prompt_attachments._ATTACH_BYTES_MAX_BYTES',
    ),
    # shortcut: keep Hermes' effective Web access setting for the 401 hint; an unreadable or missing setting keeps today's answer.
    'Web access refusal': ('gateway.webapp_listener.webapp_settings',),
    # shortcut: keep native consent, origin and local auth, upgrade when dashboard plugins can inspect their listener and admission policy.
    'Dashboard auth and plugin admission': (
        'hermes_cli.dashboard_auth.prefix.resolve_public_url', 'hermes_cli.web_server._get_dashboard_plugins',
        'hermes_cli.web_server._has_valid_session_token', 'hermes_cli.web_server_dashboard._plugin_consent_withheld',
        'hermes_cli.web_server_plugin_profiles.in_process_router_refused',
    ),
    # shortcut: keep native script jobs and notes in requestless hooks, upgrade when cron.plugin_api supports script jobs, mutations and notes.
    'Cron scripts, job control and per-job notes': (
        'cron.notepad.delete_note', 'cron.notepad.get_note', 'cron.notepad.set_note',
        'hermes_cli.web_models.CronJobCreate', 'hermes_cli.web_server_cron._call_cron_for_profile',
        'hermes_cli.web_server_cron._create_cron_job_sync', 'hermes_cli.web_server_cron._cron_profile_home',
        'hermes_cli.web_server_cron._mutate_cron_for_profile',
    ),
    # shortcut: read and decide Hermes' own suggested schedules in the profile's store, upgrade when cron.plugin_api offers suggestions.
    'Suggested schedules': (
        'cron.scheduler.CronSchedulerRegistrationError', 'cron.suggestions', 'hermes_cli.web_server_cron._cron_store_scope',
    ),
    # shortcut: keep the profile-aware wall clock, upgrade when the public time API exposes routed profile timezone and wall time.
    'Cron wall clock and timezone': (
        'hermes_time',
    ),
    # shortcut: keep restart work checks, update locks and plugin activation, upgrade when native management APIs publish those operations.
    'Gateway restart, update and plugin administration': (
        'gateway.control_socket.query_gateway_control', 'gateway.control_socket.query_gateway_control_checked',
        'gateway.restart.is_container_restart_context',
        'gateway.restart.is_gateway_supervisor_process', 'gateway.restart_when_idle.cancel_update_pause', 'hermes_cli.plugins_cmd',
        'hermes_cli.plugins_activation.load_and_go_live', 'hermes_cli.plugins_activation.reload_running_gateway',
        'hermes_cli.update_lock.update_in_progress', 'hermes_cli.web_server',
        'hermes_cli.web_server_gateway._gateway_subcommand', 'hermes_cli.web_server_gateway._profile_action_environment',
        'hermes_cli.web_server_gateway._restart_gateway_after', 'hermes_cli.web_server_gateway.gateway_restart_failure', 'pm.filesystem.lock_path',
    ),
    # shortcut: keep exact profile and auxiliary task routing, upgrade when the plugin LLM API exposes the same configured task and strict no-failover route.
    'Profile model routing and auxiliary inference': (
        'agent.auxiliary_client', 'agent.auxiliary_client.call_llm',
        'agent.auxiliary_client.extract_content_or_reasoning', 'agent.image_routing.decide_image_input_mode',
        'hermes_cli.runtime_provider.resolve_runtime_provider',
    ),
    # shortcut: read the dashboard's own config and auxiliary functions until Hermes publishes a public plugin settings reader.
    'Settings read surfaces': (
        'hermes_cli.web_routers.config_env', 'hermes_cli.web_routers.models',
    ),
    # shortcut: read the profile's voice key the way Hermes' own tools do, upgrade when Hermes exposes a public provider-secret reader.
    'Voice provider key for call tokens': (
        'tools.tool_backend_helpers.resolve_provider_secret',
    ),
    # shortcut: keep managed-path and protected-file checks for revision-safe writes, upgrade when the native file API exposes a nonmutating write preflight.
    'File editor path policy': (
        'hermes_cli.web_routers.files._fs_path', 'hermes_cli.web_routers.files._is_sensitive_path',
        'hermes_cli.web_server_files._resolve_managed_path',
    ),
    # shortcut: keep native unlock, origin fencing and consent, upgrade when the public vault API offers verified origin-bound actions.
    'Vault, browser binding and consent': (
        'agent.redact.register_vault_redaction_value', 'agent.vault_backends.UnlockRequired',
        'agent.vault_backends.backend_for_handle', 'agent.vault_backends.enabled_backends',
        'agent.vault_backends.unlock.can_prompt_here', 'agent.vault_backends.unlock.get_code_prompt_callback',
        'agent.vault_backends.unlock.get_save_login_prompt_callback', 'agent.vault_store.VaultError',
        'agent.vault_store.VaultStore', 'agent.vault_store.get_vault_store', 'agent.vault_store.normalize_origin',
        'agent.vault_store.totp_now', 'tools.approval_prompt.request_elicitation_consent',
        'tools.browser_vault_context.plugin_errors_as_refusal', 'tools.browser_vault_context.saved_origins',
        'tools.browser_vault_tool._check_vault_available', 'tools.browser_vault_tool._confirm_payment_fill',
        'tools.browser_vault_tool._current_page_origin', 'tools.browser_vault_tool._fenced_page_op',
        'tools.browser_vault_tool._fill_bound_page', 'tools.browser_vault_tool._focus_bound_origin',
        'tools.browser_vault_tool.browser_vault_unlock',
    ),
    # shortcut: keep the native stamped fill's page pin and cleanup, upgrade when the vault exports an origin-bound fill for unbound cards.
    'Vault stamped page binding': (
        'tools.browser_vault_tool._current_page_check', 'tools.browser_vault_tool._pinned_page_session',
        'tools.browser_vault_tool._stamps_removed',
    ),
    # shortcut: keep turn-scoped consent queues and cancellation, upgrade when the approval APIs expose the pending dialogue and its execution scope.
    'Approval, clarification and cancellation': (
        # The waiting changes list reads Hermes' staged memory and skill writes through this module (plugin_api._waiting_changes): a
        # Hermes without it answers "Waiting changes unavailable", and the owner approves the same writes in Hermes itself.
        'approval.write_approval',
        'gateway.session_context', 'tools.approval', 'tools.approval.list_gateway_approvals', 'tools.approval_context',
        'tools.approval_context._approval_turn_id', 'tools.approval_context._get_approval_timeout',
        'tools.approval_context._normalize_approval_mode', 'tools.approval_smart._smart_verdict',
        'tools.clarify_gateway.get_clarify_timeout', 'tools.context.is_interrupted',
    ),
    # shortcut: keep scoped MCP live cache and trust checks, upgrade when the connector API exposes the same runtime and repair operations.
    'MCP discovery, trust and live registration': (
        'tools.mcp.client', 'tools.mcp.common.mcp_server_enabled', 'tools.mcp.config._load_mcp_config',
        'tools.mcp.discovery._ensure_lazy_server_connected', 'tools.mcp.discovery._forget_lazy_server',
        'tools.mcp.discovery.discover_mcp_tools', 'tools.mcp.handlers._format_trust_gate_arguments',
        'tools.mcp.handlers._tool_is_read_only', 'tools.mcp.loop._ensure_mcp_loop',
        'tools.mcp.registration._make_tool_filter', 'tools.mcp.registration._normalize_server_trust',
        'tools.mcp.registration._register_from_cache_sync', 'tools.mcp.registration._same_server_route',
        'tools.mcp.schema.mcp_prefixed_tool_name', 'tools.mcp.schema_cache._cache_path',
        'tools.mcp.schema_cache.config_fingerprint', 'tools.mcp.scope._resolve_server_key',
        'tools.tool_search.is_connector_name', 'tools.tool_search.normalize_tool_call_entries',
    ),
    # Hermes' manager owns discovery, the live store and its loop. The public MCP facade is still private to the plugin validator.
    # Scoped cache registration, exact approval text and native loop readiness still need the implementation bindings.
    'MCP manager discovery, trust and live registration': (
        'tools.mcp.discover_mcp_tools', 'tools.mcp.get_runtime_store', 'tools.mcp.mcp_server_enabled',
        'tools.mcp.handlers._make_tool_filter', 'tools.mcp.handlers._normalize_server_trust',
        'tools.mcp.handlers._register_from_cache_sync', 'tools.mcp.handlers._same_server_route',
        'tools.mcp.manager._ensure_lazy_server_connected', 'tools.mcp.manager._forget_lazy_server',
        'tools.mcp.models._DEFAULT_CONNECT_TIMEOUT', 'tools.mcp.models._resolve_server_key',
        'tools.mcp.policy._format_trust_gate_arguments', 'tools.mcp.policy._raw_tool_read_only_hint',
        'tools.mcp.policy._tool_is_read_only',
        'tools.mcp.runtime', 'tools.mcp.runtime._ensure_mcp_loop',
        'tools.mcp.schema._cache_path', 'tools.mcp.schema.config_fingerprint',
    ),
    # shortcut: keep closing a profile's log files before its rename, upgrade when Hermes' own rename closes them.
    'Files a profile in use holds open': ('hermes_logging.release_profile_log_handlers',),
    # shortcut: keep profile toolset selection and native tool dispatch, upgrade when the registry API resolves scope and applies the same gates.
    'Effective toolset catalogue and dispatch': (
        'agent.skill_utils.parse_config_string_list', 'hermes_cli.tools_config._get_platform_tools',
        'model_tools.get_tool_definitions', 'model_tools.handle_function_call', 'tools.web_tools.web_search_tool',
    ),
    # shortcut: keep reading what a new chat gets, upgrade when a session create takes the toolsets to leave out.
    'Toolsets of a private chat': (
        'gateway.session_policy._resolve_toolsets', 'hermes_cli.toolset_validation.saved_toolset_resolver', 'tools.toolsets.resolve_toolset',
    ),
    # shortcut: keep hidden skill readiness and revision locking, upgrade when the skill API supplies both with its edit route.
    # _create_skill is allowed directly because Hermes' own POST /api/skills (hermes_cli/web_routers/skills.py) calls it
    # without a write-approval gate: an authenticated dashboard write IS the user.
    'Skill inventory, readiness and atomic editing': (
        'agent.skill_utils.ESSENTIAL_SKILLS', 'agent.skill_utils.TIER_LOCAL',
        'agent.skill_utils.is_disabled_entry', 'agent.skill_utils.parse_frontmatter', 'agent.skill_utils.skill_matches_environment',
        'agent.skill_utils.skill_matches_platform', 'hermes_cli.skills_config.get_disabled_skills',
        'hermes_cli.web_routers.skills._clear_skills_prompt_cache',
        'hermes_platform.resolver.availability.availability', 'tools.skill_manager_tool._create_skill',
        'tools.skill_manager_tool._edit_skill', 'tools.skill_manager_tool._find_skill',
        'tools.skill_manager_tool._skill_mutation_lock',
        'tools.skill_manager_tool._validate_name', 'tools.skills_tool',
        'tools.skills_tool_setup._get_required_environment_variables', 'tools.skills_tool_setup._is_env_var_persisted',
        # Each skill's use, pin and origin as /api/skills reads them (skills_api.usage_records, set_pinned).
        'tools.skill_usage',
    ),
    # shortcut: keep native memory policy and owned recall, upgrade when public memory APIs support safe revisions and owner-filtered search.
    'Memory settings, guarded text edits and recall': (
        'agent.prompt_builder._scan_context_content', 'plugins.memory.load_memory_provider',
        'tools.bot_mode_probe.strip_legacy_protocol', 'tools.memory_tool.MemoryStore',
        'tools.memory_tool.get_builtin_memory_config', 'tools.memory_tool.get_builtin_memory_store_flags',
        'tools.memory_tool.load_on_disk_store', 'tools.memory_tool.memory_tool', 'tools.memory_tool_store.MemoryStore',
        'tools.memory_tool_store._scan_memory_content', 'tools.session_search_tool.session_search',
        'utils.atomic_write_text',
        # The /memory and /skills approve|reject command a pending-write card runs (plugin_api._decide_change).
        'hermes_cli.write_approval_commands.handle_pending_subcommand',
    ),
}


def _vault_needs_page_binding(source):
    path = source.file('tools.browser_vault_tool')
    if path is None or not path.is_file():
        return False
    return any(isinstance(node, ast.FunctionDef) and node.name == '_fill_bound_page'
               and any(arg.arg == 'nonce' for arg in node.args.posonlyargs + node.args.args + node.args.kwonlyargs)
               for node in ast.parse(path.read_bytes()).body)


# Hermes moved these modules (hermes_agent/compat/moves.py); each name is read at the new spelling first and the old one
# second. The old spelling is what this plugin documents and what the startup check names when neither is here.
MOVED_MODULES = {
    'tools.approval': 'approval.gate',
    'tools.approval_context': 'approval.context',
    'tools.approval_prompt': 'approval.prompt',
    'tools.approval_smart': 'approval.smart',
    'tools.approval_gateway_wait': 'approval.gateway_wait',
    'tools.clarify_gateway': 'approval.clarify_gateway',
    'tools.human_input_hooks': 'approval.human_input_hooks',
    'tools.bot_mode_probe': 'bots.roster_probe',
    'tools.tool_search': 'tools.deferral',
}


def moved(binding):
    """A moved Hermes name at its new spelling first, then the old one that still serves."""
    if binding == 'tools.mcp.config._load_mcp_config':
        return 'tools.mcp.transport._load_mcp_config', binding
    for old, new in MOVED_MODULES.items():
        if binding == old or binding.startswith(old + '.'):
            return new + binding[len(old):], binding
    return (binding,)


def documented(binding):
    """The old spelling a moved Hermes name is documented under (unchanged for a name that did not move)."""
    if binding == 'tools.mcp.transport._load_mcp_config':
        return 'tools.mcp.config._load_mcp_config'
    for old, new in MOVED_MODULES.items():
        if binding == new or binding.startswith(new + '.'):
            return old + binding[len(new):]
    return binding


def _binding_here(source, binding):
    if source.file(binding) is not None:
        return True
    module, _, name = binding.rpartition('.')
    return name in source.defined(module)


def _binding_at(source, binding):
    """The spelling of a moved binding this Hermes has (newest first), or the documented old one when neither is here."""
    names = moved(binding)
    return next((name for name in names if _binding_here(source, name)), names[-1])


def missing_private(source, requirements=()):
    """Check the reviewed private bindings, including names guarded by runtime fallbacks.

    A binding the plugin only reads when this Hermes has it — an import under an ``except ImportError``, which the scan marks
    optional — is no gap: the feature fails open, so naming it would only tell the owner to update Beacon for nothing.
    """
    missing = []
    optional = {'.'.join(part for part in entry[:3] if part) for group in requirements for entry in group if entry[4]}
    manager_mcp = source.file('tools.mcp.manager') is not None
    for feature, bindings in PRIVATE_HERMES.items():
        if feature == 'MCP manager discovery, trust and live registration' and not manager_mcp:
            continue
        if feature == 'Vault stamped page binding' and not _vault_needs_page_binding(source):
            continue
        if feature == 'Legacy store read transactions':
            if not source.has('persistence_assembly', 'open_persistence_reader'):
                path = source.file('hermes_state')
                tree = ast.parse(path.read_bytes()) if path and path.is_file() else None
                if not tree or not any(
                    isinstance(node, ast.ClassDef) and node.name == 'SessionDB' and any(
                        isinstance(member, ast.FunctionDef) and member.name == '_read_ctx' for member in node.body)
                    for node in tree.body
                ):
                    missing.append(f'hermes_state.SessionDB._read_ctx ({feature})')
            continue
        for binding in bindings:
            if manager_mcp and feature == 'MCP discovery, trust and live registration' and binding.startswith('tools.mcp.'):
                if binding == 'tools.mcp.config._load_mcp_config':
                    binding = moved(binding)[0]
                elif binding != 'tools.mcp.schema.mcp_prefixed_tool_name':
                    continue
            if binding in optional:
                continue
            if _binding_at(source, binding) != binding:
                continue
            # A generic __getattr__ is no proof that a particular private name still resolves.
            if not _binding_here(source, binding):
                missing.append(f'{binding} ({feature})')
    return missing


# Hermes has no public route for the job (cron.manage cannot create a
# script job, change a job's own fields or list the paused ones). A gap in it names the features that stop, not only the Hermes name.
PRIVATE_MODULE = 'hermes_cli.web_server_cron'
PRIVATE_STOPS = 'The Watch, check-in calls and scheduled callbacks need a Beacon update for this Hermes'
# The other private spelling: Hermes' own plugin activation, which turns Beacon on for another profile from the phone (admin_api.enable_plugin_for_profile).
ENABLE_MODULE = 'hermes_cli.plugins_cmd'
ENABLE_STOPS = 'Turning Beacon on for another profile from the phone needs a Beacon update for this Hermes'


# The saved-card tool reaches Hermes' vault fill by private names too (browser_vault's page origin, card approval and fill); a gap in what
# any_site_card.py needs stops that one feature, and browser_vault itself keeps working.
CARD_FILE = 'any_site_card.py'
CARD_STOPS = 'Using a saved card on any site needs a Beacon update for this Hermes'
# The agent phone's vault bridge reaches Hermes' vault store, backends, prompts, card consent and redaction by name; a gap there stops
# saved logins, cards and codes on the assistant's phone, and the phone itself keeps working.
PHONE_VAULT_FILE = 'agent_phone_vault.py'
PHONE_VAULT_STOPS = "Saved logins on the assistant's phone need a Beacon update for this Hermes"
# Hermes' waits on a person (tools/human_input_hooks.py) are how the phone hears of a question or approval in the background.
ALERT_HOOKS = 'hook on_human_input_'
ALERT_STOPS = 'Question and approval alerts on the phone need a Beacon update for this Hermes'


def stopped(gone):
    """The sentences for the features that a gap in missing()'s answer stops."""
    sentences = [PRIVATE_STOPS] if any(line.startswith(PRIVATE_MODULE + '.') for line in gone) else []
    if any(line.startswith(ENABLE_MODULE + '.') for line in gone):
        sentences.append(ENABLE_STOPS)
    if any(f'({CARD_FILE})' in line for line in gone):
        sentences.append(CARD_STOPS)
    if any(f'({PHONE_VAULT_FILE})' in line for line in gone):
        sentences.append(PHONE_VAULT_STOPS)
    if any(line.startswith(ALERT_HOOKS) for line in gone):
        sentences.append(ALERT_STOPS)
    return sentences


def hooks(root=ROOT):
    """Each Hermes lifecycle hook the plugin registers by name, as (name, file)."""
    return requirements_and_hooks(root, imports=False)[1]


def requirements_and_hooks(root=ROOT, *, imports=True, registrations=True):
    """Read each included file once, keeping only the current file's syntax tree."""
    requirements, registered = [], set()
    for source in sorted(root.rglob('*.py')):
        relative = source.relative_to(root)
        if 'tests' in relative.parts:
            continue
        tree = ast.parse(source.read_text(encoding='utf-8-sig'))
        path = relative.as_posix()
        if imports:
            _scan(tree.body, {}, path, requirements)
        if registrations:
            for node in ast.walk(tree):
                if (isinstance(node, ast.Call) and getattr(node.func, 'attr', getattr(node.func, 'id', None)) == 'register_hook'
                        and node.args and isinstance(node.args[0], ast.Constant) and isinstance(node.args[0].value, str)):
                    registered.add((node.args[0].value, path))
    return requirements, sorted(registered)


def missing_hooks(found, hermes_root):
    """Each hook this Hermes never fires, as 'hook name (file)'. Hermes keeps a hook it does not know with only a warning, so a
    renamed one would leave its feature silent."""
    path = Path(hermes_root) / 'hermes_cli' / 'plugins.py'
    valid = None
    if path.is_file():
        for node in ast.walk(ast.parse(path.read_text(encoding='utf-8-sig'))):
            target = node.target if isinstance(node, ast.AnnAssign) else node.targets[0] if isinstance(node, ast.Assign) else None
            if isinstance(target, ast.Name) and target.id == 'VALID_HOOKS' and node.value is not None:
                valid = {n.value for n in ast.walk(node.value) if isinstance(n, ast.Constant) and isinstance(n.value, str)}
    if valid is None:
        return ['hermes_cli.plugins.VALID_HOOKS (hooks)']
    return sorted(f'hook {name} ({file})' for name, file in found if name not in valid)


def missing_routes(source):
    """Check the native dashboard GET registrations without starting the app."""
    required = {
        'files': ('/api/fs/read-text', 'files_api.py'),
        'actions': ('/api/actions/{name}/status', 'admin_api.py'),
    }
    path = source.file('hermes_cli.web_server')
    server = ast.parse(path.read_bytes()).body if path and path.is_file() else ()
    modules, mounts = {}, set()
    for statement in server:
        match statement:
            case ast.ImportFrom(module='hermes_cli.web_routers', names=imports):
                modules.update((item.asname or item.name, item.name) for item in imports)
            case ast.Expr(value=ast.Call(func=ast.Attribute(value=ast.Name(id='app'), attr='include_router'),
                                         args=[ast.Attribute(value=ast.Name(id=alias), attr=router), *_],
                                         keywords=keywords)):
                if not any(item.arg == 'prefix' for item in keywords):
                    mounts.add((modules.get(alias), router))

    gaps = []
    for module, (route, consumer) in required.items():
        path = source.file(f'hermes_cli.web_routers.{module}')
        final, routed = _route_objects(ast.parse(path.read_bytes()).body) if path and path.is_file() else ({}, [])
        mounted_objects = {final[attr] for owner, attr in mounts if owner == module and attr in final}
        found = any(pattern == route and router in mounted_objects for router, pattern in routed)
        if not found:
            gaps.append(f'GET {route} ({consumer})')
    return gaps


def _route_objects(body):
    """The object each module-level router name holds in source order, and each route with the object its decorator ran on.
    A name assigned again is a second router: a decorator before the rebind cannot vouch for the router the mount names."""
    values, routed = {}, []
    for node in body:
        if isinstance(node, (ast.FunctionDef, ast.AsyncFunctionDef)):
            for decorator in node.decorator_list:
                match decorator:
                    case ast.Call(func=ast.Attribute(value=ast.Name(id=name), attr='get'),
                                  args=[ast.Constant(value=pattern), *_]):
                        if name in values:
                            routed.append((values[name], pattern))
            continue
        if isinstance(node, ast.ImportFrom):
            for item in node.names:
                if item.name != '*':
                    values[item.asname or item.name] = ('import', node.module, node.level, item.name)
            continue
        if isinstance(node, ast.Import):
            for item in node.names:
                values[item.asname or item.name.split('.')[0]] = ('module', item.name)
            continue
        targets, value = (node.targets, node.value) if isinstance(node, ast.Assign) else \
            ([node.target], node.value) if isinstance(node, ast.AnnAssign) and node.value is not None else ((), None)
        if len(targets) != 1 or not isinstance(targets[0], ast.Name):
            continue
        name = targets[0].id
        if isinstance(value, ast.Call):
            values[name] = object()  # one APIRouter() call (or any factory) is one object
        elif isinstance(value, ast.Name) and value.id in values:
            values[name] = values[value.id]  # an alias holds the same router
        elif isinstance(value, ast.Attribute):
            values[name] = ('attribute', ast.unparse(value))
        else:
            values.pop(name, None)
    return values, routed


def missing(groups, hermes_root):
    """Each requirement this Hermes source cannot satisfy, as 'module.name.attribute (file)'."""
    return _missing(groups, Source(hermes_root))


def _missing(groups, source):
    result = set()
    for group in groups:
        if not any(source.holds(entry) for entry in group):
            result.add(' or '.join('.'.join(p for p in e[:3] if p) + f' ({e[3]})' for e in group))
    return sorted(result)


def hermes_source():
    """Find the Hermes checkout without importing its dashboard or runtime."""
    spec = importlib.util.find_spec('hermes_cli')
    if spec is None or not spec.origin:
        raise FileNotFoundError('Hermes source unavailable')
    parent = Path(spec.origin).resolve().parents[1]
    for candidate in (parent, parent.parent):
        if (candidate / 'hermes_agent' / 'compat').is_dir():
            return candidate
    return parent


_check_lock = threading.Lock()
_checked = None


def check_hermes():
    """Check once per loaded plugin, beside startup in either hosting topology."""
    global _checked
    log = logging.getLogger(__name__)
    with _check_lock:
        if _checked is not None:
            return
        try:
            source = Source(hermes_source())
            requirements, registered = requirements_and_hooks()
            gaps = _missing(requirements, source) + missing_private(source, requirements) + missing_hooks(registered, source.root) + missing_routes(source)
        except Exception as exc:
            log.warning('Beacon could not compare itself with this Hermes: %s', type(exc).__name__)
            return
        _checked = tuple(sorted(set(gaps)))
        if _checked:
            log.warning('Beacon uses features this Hermes lacks; update Beacon: %s', '; '.join(_checked))
            for sentence in stopped(_checked):
                log.warning(sentence)
        else:
            log.info('Beacon matches this Hermes')


def observed_status():
    checked = _checked
    return {'state': 'unknown' if checked is None else 'incompatible' if checked else 'compatible',
            'missing': list(checked or ())}


def is_interrupted():
    """Whether Hermes asked this tool to stop; False when the module is unavailable."""
    try:
        from tools.context import is_interrupted as check
    except ImportError:
        return False
    return check()
