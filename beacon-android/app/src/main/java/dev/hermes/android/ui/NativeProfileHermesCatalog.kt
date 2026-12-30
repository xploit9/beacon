package dev.hermes.android.ui

import org.json.JSONObject

internal enum class ProfileHermesEditor {
    Bool, Choice, Number, Text, TextArea, Model, Reasoning, TimeZone, Reset, FallbackModels,
    CompositeNumbers, CompositeText, CompositeBoolNumber, Moa, Tts, VoiceNotes, Website,
    KanbanModels, HelperEffort, ReadOnly,
}

internal data class ProfileHermesSettingSpec(
    val id: String,
    val row: Int,
    val label: String,
    val group: String,
    val keywords: String,
    val keys: List<String>,
    val editor: ProfileHermesEditor,
    val choices: List<String> = emptyList(),
    val choiceLabels: Map<String, String> = emptyMap(),
    val modelTask: String = "",
    val detail: String = "",
)

internal data class ProfileHermesModelBinding(
    val task: String,
    val providerKey: String,
    val modelKey: String,
    val blockKey: String? = null,
    val effortKey: String? = null,
    val aux: Boolean = false,
)

internal data class ProfileHermesSearchRow(
    val id: String,
    val row: Int,
    val label: String,
    val detail: String,
    val keywords: String,
    val route: String,
)

internal const val PROFILE_SETTING_ROUTE_PREFIX = "profile-setting:"
internal fun profileSettingRoute(id: String): String = PROFILE_SETTING_ROUTE_PREFIX + id
internal fun profileSettingId(route: String): String? = route.removePrefix(PROFILE_SETTING_ROUTE_PREFIX).takeIf { route.startsWith(PROFILE_SETTING_ROUTE_PREFIX) && it.isNotBlank() }
/** A deep-linked profile setting opens the active profile, while More opened from a profile keeps the profile being viewed. */
internal fun profileRouteSelectsActiveProfile(settingRoute: String, selectedProfile: String?, activeProfile: String, selecting: Boolean): Boolean =
    settingRoute.isNotBlank() && settingRoute != PROFILE_HERMES_MORE_ROUTE && !selecting && selectedProfile != activeProfile

internal val ProfileHermesBuiltInPersonalities = listOf("", "helpful", "concise", "technical", "creative", "teacher", "kawaii", "catgirl", "pirate", "shakespeare", "surfer", "noir", "uwu", "philosopher", "hype")
internal val ProfileHermesBuiltInPersonalityLabels = ProfileHermesBuiltInPersonalities.associateWith { if (it.isBlank()) "None" else it.replaceFirstChar(Char::uppercase) }
internal val ProfileHermesHumanDelayChoices = listOf("off", "natural", "custom")

internal val ProfileHermesFieldChoices = mapOf(
    "approvals.cron_mode" to listOf("deny", "approve"),
    "approvals.unattended_mode" to listOf("deny", "approve"),
    "approvals.single_query_mode" to listOf("deny", "approve"),
    "moa.privacy_filter" to listOf("", "display", "full"),
)
internal val ProfileHermesFieldChoiceLabels = mapOf(
    "deny" to "Not allowed", "approve" to "Allow", "" to "Off", "display" to "Display only", "full" to "Full details",
    "off" to "Off", "on" to "On", "verbose" to "Detailed", "normal" to "Normal", "fast" to "Fast",
    "auto" to "Auto", "cold" to "Save", "low" to "Short", "medium" to "Medium", "high" to "Detailed",
    "native" to "Image", "text" to "As text", "natural" to "Natural", "custom" to "Custom",
    "typing" to "Typing", "fixed" to "Fixed", "5m" to "5 minutes", "1h" to "1 hour",
    "true" to "On", "false" to "Off", "interrupt" to "Interrupt", "queue" to "Queue", "steer" to "Steer",
    "concise" to "Brief", "all" to "All", "result" to "Result", "error" to "Errors",
)
internal val ProfileHermesTtsProviders = listOf("edge", "elevenlabs", "openai", "xai", "minimax", "mistral", "gemini", "neutts", "kittentts", "piper", "deepinfra")
internal val ProfileHermesSubfieldLabels = mapOf(
    "memory.memory_char_limit" to "Notes size", "memory.user_char_limit" to "Profile size",
    "web.search_backend" to "Search with", "web.extract_backend" to "Read pages with",
    "image_gen.model" to "Image model", "video_gen.model" to "Video model",
    "compression.target_ratio" to "Recent chat kept", "compression.protect_last_n" to "Recent messages kept", "compression.tail_mode" to "Keep recent messages",
    "curator.interval_hours" to "Hours between runs", "curator.stale_after_days" to "Stale after days", "curator.archive_after_days" to "Archive after days",
    "approvals.unattended_mode" to "Schedules running alone", "approvals.single_query_mode" to "Single questions",
    "delegation.max_concurrent_children" to "Helpers at once", "delegation.max_spawn_depth" to "Helper depth",
    "security.allow_private_urls" to "Allow private addresses", "security.website_blocklist" to "Blocked sites",
    "sessions.auto_archive" to "Tuck away idle chats", "sessions.auto_prune" to "Delete old chats",
    "sessions.auto_archive_days" to "After days", "sessions.retention_days" to "Keep days",
    "tts.provider" to "Voice service", "tts.voice" to "Voice", "tts.voice_id" to "Voice ID", "tts.model" to "Voice model", "tts.model_id" to "Voice model ID",
    "stt.enabled" to "Voice notes", "stt.provider" to "Transcription service", "stt.local.model" to "Model", "stt.language" to "Language",
)
internal fun profileChoiceWireValue(key: String, selected: String): Any? = if (key == "tools.tool_search.enabled" && selected != "auto") selected.toBoolean() else selected

private fun bool(id: String, row: Int, label: String, group: String, key: String, keywords: String = "", detail: String = "") =
    ProfileHermesSettingSpec(id, row, label, group, keywords.ifBlank { label }, listOf(key), ProfileHermesEditor.Bool, detail = detail)
private fun model(id: String, row: Int, label: String, group: String, task: String, keywords: String = "") =
    ProfileHermesSettingSpec(id, row, label, group, keywords.ifBlank { "$label model helper" }, emptyList(), ProfileHermesEditor.Model, modelTask = task)
private fun text(id: String, row: Int, label: String, group: String, key: String, keywords: String = "", area: Boolean = false) =
    ProfileHermesSettingSpec(id, row, label, group, keywords.ifBlank { label }, listOf(key), if (area) ProfileHermesEditor.TextArea else ProfileHermesEditor.Text)
private fun number(id: String, row: Int, label: String, group: String, key: String, keywords: String = "") =
    ProfileHermesSettingSpec(id, row, label, group, keywords.ifBlank { label }, listOf(key), ProfileHermesEditor.Number)
private fun choice(id: String, row: Int, label: String, group: String, key: String, choices: List<String>, labels: Map<String, String> = emptyMap(), keywords: String = "", detail: String = "") =
    ProfileHermesSettingSpec(id, row, label, group, keywords.ifBlank { label }, listOf(key), ProfileHermesEditor.Choice, choices, labels, detail = detail)
private fun composite(id: String, row: Int, label: String, group: String, keys: List<String>, editor: ProfileHermesEditor, keywords: String = "") =
    ProfileHermesSettingSpec(id, row, label, group, keywords.ifBlank { label }, keys, editor)

internal val ProfileHermesVitalSpecs = listOf(
    model("title-model", 2, "Chat titles", "Chat titles", "title_generation", "title name chat conversation"),
    bool("title-enabled", 3, "Name chats automatically", "Chat titles", "auxiliary.title_generation.enabled", "title name chat automatic"),
    model("condense-model", 4, "Condensing", "Helper models", "compression", "compress long chat context"),
    model("vision-model", 5, "Images", "Helper models", "vision", "image picture see read"),
    bool("learning-enabled", 6, "Learn after each reply", "Learning", "auxiliary.background_review.enabled", "learning review remember note skill"),
    model("helpers-model", 8, "Helpers", "Helper models", "delegation", "subagent delegation helper model"),
    ProfileHermesSettingSpec("reasoning-effort", 32, "Default effort", "Model", "reasoning effort think model default", listOf("agent.reasoning_effort"), ProfileHermesEditor.Reasoning),
    ProfileHermesSettingSpec("personality", 33, "Personality", "Model", "personality style reply", listOf("display.personality"), ProfileHermesEditor.Choice, ProfileHermesBuiltInPersonalities, ProfileHermesBuiltInPersonalityLabels),
    ProfileHermesSettingSpec("time-zone", 35, "Time zone", "Behavior", "time zone clock schedule date", listOf("timezone"), ProfileHermesEditor.TimeZone),
    bool("remember-notes", 43, "Remember notes", "Memory", "memory.memory_enabled", "memory notes remember"),
    bool("remember-about-you", 44, "Remember about you", "Memory", "memory.user_profile_enabled", "memory profile about you"),
)

internal val ProfileHermesLearningModelSpec = model("learning-model", 7, "Learning model", "Learning", "background_review", "learning review helper model")
internal val ProfileHermesHelperEffortSpec = ProfileHermesSettingSpec("helper-effort", 14, "Reasoning by task", "Helper models", "helper task delegation reasoning effort think", emptyList(), ProfileHermesEditor.HelperEffort)

internal val ProfileHermesMoreGroups: Map<String, List<ProfileHermesSettingSpec>> = linkedMapOf(
    "Replies" to listOf(
        choice("service-tier", 18, "Fast replies", "Replies", "agent.service_tier", listOf("", "normal", "fast", "auto", "cold"),
            mapOf("" to "Default", "normal" to "Normal", "fast" to "Fast", "auto" to "Auto", "cold" to "Save"), "fast priority service tier replies"),
        ProfileHermesSettingSpec("fallback-providers", 9, "Backup models", "Replies", "fallback backup models provider", listOf("fallback_providers"), ProfileHermesEditor.FallbackModels),
        number("goal-turn-budget", 36, "Goal turn budget", "Replies", "goals.max_turns", "goal turn budget steps"),
    ),
    "Helper models" to listOf(
        model("approval-model", 10, "Auto-approvals", "Helper models", "approval", "approval command helper model"),
        model("curator-model", 11, "Tidy-up", "Helper models", "curator", "skills tidy cleanup helper model"),
        model("goal-judge-model", 12, "Goal check", "Helper models", "goal_judge", "goal judge check helper model"),
        model("cron-model", 13, "Schedules", "Helper models", "cron", "schedule cron helper model"),
        ProfileHermesSettingSpec("reset-auxiliary", 15, "Use main model for all", "Helper models", "reset use main model helpers", emptyList(), ProfileHermesEditor.Reset),
    ),
    "Chat titles" to listOf(
        bool("better-title", 16, "Better title after the first reply", "Chat titles", "auxiliary.title_generation.model_upgrade_enabled", "title upgrade improve first reply"),
        text("title-language", 17, "Title language", "Chat titles", "auxiliary.title_generation.language", "title language chat name"),
    ),
    "Memory" to listOf(
        bool("notes-approval", 45, "Ask before saving notes", "Memory", "memory.write_approval", "memory notes approve save ask"),
        composite("memory-size", 46, "Memory size", "Memory", listOf("memory.memory_char_limit", "memory.user_char_limit"), ProfileHermesEditor.CompositeNumbers, "memory size notes profile length"),
        text("memory-service", 47, "Memory service", "Memory", "memory.provider", "memory provider service"),
        choice("memory-notifications", 48, "Show saved notes", "Memory", "display.memory_notifications", listOf("off", "on", "verbose"),
            mapOf("off" to "Off", "on" to "On", "verbose" to "Detailed"), "memory notes saved notice"),
    ),
    "Long chats" to listOf(
        bool("condense-long-chats", 50, "Condense long chats", "Long chats", "compression.enabled", "compress condense long chat context"),
        number("condense-at", 51, "Condense at", "Long chats", "compression.threshold", "compress condense threshold full context"),
    ),
    "Approvals" to listOf(
        number("approval-wait", 64, "Wait for my answer", "Approvals", "approvals.timeout", "approval wait timeout answer"),
        choice("schedule-approval", 65, "Schedules running alone", "Approvals", "approvals.cron_mode", listOf("deny", "approve"),
            mapOf("deny" to "Not allowed", "approve" to "Allow"), "approval schedules alone cron"),
        text("auto-approval-rules", 66, "Extra rules for Auto", "Approvals", "approvals.smart_policy", "approval auto smart policy rules", area = true),
        ProfileHermesSettingSpec("always-allowed", 67, "Always allowed", "Approvals", "approval allowed commands list", listOf("command_allowlist"), ProfileHermesEditor.TextArea),
    ),
    "Tools and files" to listOf(
        composite("web-tools", 57, "Web search and reading", "Tools and files", listOf("web.search_backend", "web.extract_backend"), ProfileHermesEditor.CompositeText, "web search read extract backend"),
        composite("media-models", 19, "Image and video models", "Tools and files", listOf("image_gen.model", "video_gen.model"), ProfileHermesEditor.CompositeText, "image video generation model tool"),
        bool("skills-approval", 58, "Ask before changing skills", "Tools and files", "skills.write_approval", "skills approve change ask"),
        bool("save-file-versions", 59, "Save file versions", "Tools and files", "checkpoints.enabled", "checkpoint file versions restore backups"),
    ),
    "Voice" to listOf(
        composite("hermes-voice", 77, "Hermes voice", "Voice", listOf("tts.provider", "tts.voice", "tts.voice_id", "tts.model", "tts.model_id"), ProfileHermesEditor.Tts, "speech voice read aloud tts provider"),
        composite("voice-notes", 78, "Voice notes", "Voice", listOf("stt.enabled", "stt.provider", "stt.local.model", "stt.language"), ProfileHermesEditor.VoiceNotes, "voice note transcription speech language"),
    ),
    "Schedules" to listOf(
        bool("run-missed-schedules", 80, "Run missed schedules", "Schedules", "cron.catch_up_missed", "schedule missed catch up cron"),
    ),
    "Privacy" to listOf(
        bool("hide-personal-details", 83, "Hide personal details", "Privacy", "privacy.redact_pii", "privacy personal details redact pii"),
        bool("hide-secrets", 84, "Hide secrets", "Privacy", "security.redact_secrets", "security redact secrets"),
        bool("hide-phone-numbers", 85, "Hide phone numbers", "Privacy", "security.redact_phone_numbers", "security redact phone numbers"),
    ),
    "Chats" to listOf(
        composite("auto-archive", 88, "Tuck away idle chats", "Chats", listOf("sessions.auto_archive", "sessions.auto_archive_days"), ProfileHermesEditor.CompositeBoolNumber, "archive idle chat auto days"),
        composite("auto-prune", 89, "Delete old chats", "Chats", listOf("sessions.auto_prune", "sessions.retention_days"), ProfileHermesEditor.CompositeBoolNumber, "prune delete old chats days retention"),
    ),
)

internal val ProfileHermesUsefulSpecs: List<ProfileHermesSettingSpec> = ProfileHermesMoreGroups.values.flatten()

internal val ProfileHermesRareSpecs = listOf(
    bool("title-fast-model", 20, "Choose a fast title model", "Advanced", "auxiliary.title_generation.prefer_fast_model", "title fast cheap model"),
    model("mcp-model", 21, "MCP helper", "Advanced", "mcp", "mcp tools helper model"),
    model("review-model", 22, "Review helper", "Advanced", "review", "review helper model"),
    model("voice-chat-model", 23, "Voice chat helper", "Advanced", "voice_chat", "voice chat helper model"),
    model("memory-rewrite-model", 24, "Memory search helper", "Advanced", "memory_query_rewrite", "memory search rewrite helper model"),
    model("audio-tags-model", 25, "Speech tags helper", "Advanced", "tts_audio_tags", "speech tags audio helper model"),
    model("profile-describer-model", 26, "Description writer", "Advanced", "profile_describer", "profile description writer helper model"),
    ProfileHermesSettingSpec("kanban-helper-models", 27, "Board helpers", "Advanced", "triage kanban helpers models", emptyList(), ProfileHermesEditor.KanbanModels, modelTask = "triage_specifier"),
    model("group-router-model", 28, "Group chat router", "Advanced", "group_router", "group chat router helper model"),
    model("monitor-model", 29, "Message monitor", "Advanced", "monitor", "mail message monitor helper model"),
    ProfileHermesSettingSpec("moa-settings", 30, "Mixture of agents", "Advanced", "mixture agents moa preset traces privacy", listOf("moa.default_preset", "moa.save_traces", "moa.privacy_filter", "moa.presets"), ProfileHermesEditor.Moa),
    number("context-length", 31, "Context size", "Advanced", "model.context_length", "context length window model"),
    ProfileHermesSettingSpec("custom-personalities", 37, "Custom personalities", "Advanced", "personalities custom", listOf("personalities"), ProfileHermesEditor.ReadOnly),
    number("max-turns", 38, "Tool steps per reply", "Advanced", "agent.max_turns", "agent max turns tool steps reply"),
    choice("text-verbosity", 39, "Reply length", "Advanced", "agent.text_verbosity", listOf("", "low", "medium", "high"),
        mapOf("" to "Default", "low" to "Short", "medium" to "Medium", "high" to "Detailed"), "reply length verbosity"),
    choice("image-input-mode", 40, "How images are sent", "Advanced", "agent.image_input_mode", listOf("auto", "native", "text"),
        mapOf("auto" to "Auto", "native" to "Image", "text" to "As text"), "image input mode vision picture"),
    number("clarify-timeout", 41, "Question wait time", "Advanced", "agent.clarify_timeout", "clarify question wait timeout"),
    choice("human-delay-mode", 42, "Typing pause", "Advanced", "human_delay.mode", ProfileHermesHumanDelayChoices,
        mapOf("off" to "Off", "natural" to "Natural", "custom" to "Custom", "typing" to "Typing", "fixed" to "Fixed"), "typing delay pause human"),
    number("memory-review-interval", 49, "Memory review interval", "Advanced", "memory.nudge_interval", "memory review nudge interval"),
    composite("compression-trim", 52, "Recent chat kept", "Advanced", listOf("compression.target_ratio", "compression.protect_last_n", "compression.tail_mode"), ProfileHermesEditor.CompositeText, "compress keep recent target tail"),
    number("idle-compression", 53, "Condense while idle", "Advanced", "compression.idle_compact_after_seconds", "idle compress condense seconds"),
    choice("prompt-cache-ttl", 54, "Prompt cache", "Advanced", "prompt_caching.cache_ttl", listOf("auto", "5m", "1h"),
        mapOf("auto" to "Auto", "5m" to "5 minutes", "1h" to "1 hour"), "prompt cache ttl"),
    choice("tool-search", 60, "Load tools on demand", "Advanced", "tools.tool_search.enabled", listOf("auto", "true", "false"),
        mapOf("auto" to "Auto", "true" to "On", "false" to "Off"), "tool search load demand"),
    text("terminal-backend", 61, "Run commands", "Advanced", "terminal.backend", "terminal backend commands shell"),
    composite("curator-schedule", 62, "Tidy-up schedule", "Advanced", listOf("curator.interval_hours", "curator.stale_after_days", "curator.archive_after_days"), ProfileHermesEditor.CompositeNumbers, "curator tidy schedule interval stale archive"),
    ProfileHermesSettingSpec("never-allow", 68, "Never allow", "Advanced", "approval denied commands patterns", listOf("approvals.deny"), ProfileHermesEditor.TextArea),
    composite("unattended-approvals", 69, "Risky unattended commands", "Advanced", listOf("approvals.unattended_mode", "approvals.single_query_mode"), ProfileHermesEditor.CompositeText, "approval unattended alone schedule"),
    bool("subagent-auto-approve", 70, "Helpers approve their own commands", "Advanced", "delegation.subagent_auto_approve", "delegation subagent approval commands"),
    bool("show-reasoning", 71, "Show reasoning", "Advanced", "display.show_reasoning", "thinking reasoning show chat apps", "In the terminal and messaging apps"),
    choice("busy-input-mode", 72, "Message while busy", "Advanced", "display.busy_input_mode", listOf("interrupt", "queue", "steer"),
        mapOf("interrupt" to "Interrupt", "queue" to "Queue", "steer" to "Steer"), "busy message queue steer interrupt"),
    bool("prompt-suggestions", 91, "Suggest my next message", "Advanced", "display.prompt_suggestions", "suggest prediction predict autocomplete next message", "After a reply"),
    bool("interim-messages", 73, "Send in-between messages", "Advanced", "display.interim_assistant_messages", "interim in between messages"),
    choice("background-job-notices", 74, "Background job notices", "Advanced", "display.background_process_notifications", listOf("concise", "all", "result", "error", "off"),
        mapOf("concise" to "Brief", "all" to "All", "result" to "Result", "error" to "Errors", "off" to "Off"), "background process job notifications"),
    bool("show-cost", 75, "Show cost", "Advanced", "display.show_cost", "cost price spending computer status", "On your computer"),
    bool("streaming", 76, "Stream replies", "Advanced", "streaming.enabled", "stream replies live"),
    bool("auto-speech", 79, "Always answer aloud", "Advanced", "voice.auto_tts", "voice answer aloud speech reconnect", "After a reconnect"),
    bool("allow-scheduled-schedules", 81, "Schedules may create schedules", "Advanced", "cron.allow_agent_scheduling", "cron schedule agent create"),
    composite("delegation-limits", 82, "Helper limits", "Advanced", listOf("delegation.max_concurrent_children", "delegation.max_spawn_depth"), ProfileHermesEditor.CompositeNumbers, "helpers children depth spawn delegation"),
    composite("private-web", 86, "Private addresses and blocked sites", "Advanced", listOf("security.allow_private_urls", "security.website_blocklist"), ProfileHermesEditor.Website, "private url blocked sites security website"),
    bool("shared-metrics", 87, "Share usage stats", "Advanced", "telemetry.shared_metrics.enabled", "telemetry usage metrics share"),
    bool("show-subagents", 90, "Show helper chats", "Advanced", "sessions.show_subagents", "subagent helpers chats list"),
)

internal val ProfileHermesAllSpecs: List<ProfileHermesSettingSpec> =
    ProfileHermesVitalSpecs + ProfileHermesUsefulSpecs + listOf(ProfileHermesLearningModelSpec, ProfileHermesHelperEffortSpec) + ProfileHermesRareSpecs
internal fun profileHermesSpec(id: String): ProfileHermesSettingSpec? = ProfileHermesAllSpecs.firstOrNull { it.id == id }
/** A row that only newer Hermes exposes stands only when its own config answer names the key. */
internal fun profileHermesSettingPresent(spec: ProfileHermesSettingSpec, settings: JSONObject): Boolean =
    spec.id != "prompt-suggestions" || settings.has("display.prompt_suggestions")
internal fun profileHermesIsMoreSetting(id: String): Boolean =
    ProfileHermesUsefulSpecs.any { it.id == id } || ProfileHermesRareSpecs.any { it.id == id }
internal fun profileHermesMoreGroup(id: String): String? = ProfileHermesMoreGroups.entries.firstOrNull { (_, rows) -> rows.any { it.id == id } }?.key

internal val ProfileHermesNewChatKeys: Set<String> = setOf(
    "agent.service_tier", "model.context_length", "agent.reasoning_effort", "display.personality", "personalities",
    "agent.max_turns", "agent.text_verbosity", "memory.memory_enabled", "memory.user_profile_enabled",
    "memory.memory_char_limit", "memory.user_char_limit", "memory.nudge_interval",
)
internal fun profileHermesAppliesToNewChats(spec: ProfileHermesSettingSpec): Boolean = spec.keys.any { it in ProfileHermesNewChatKeys }

internal val ProfileHermesAuxTasks = listOf(
    "vision", "compression", "approval", "mcp", "title_generation", "review", "voice_chat",
    "triage_specifier", "kanban_decomposer", "profile_describer", "curator",
)
private val ProfileHermesCfgHelperTasks = listOf(
    "goal_judge", "memory_query_rewrite", "tts_audio_tags", "group_router", "monitor", "moa_reference", "moa_aggregator",
)

internal fun profileHermesModelBinding(task: String): ProfileHermesModelBinding? = when (task) {
    in ProfileHermesAuxTasks -> ProfileHermesModelBinding(task, "auxiliary.$task.provider", "auxiliary.$task.model", effortKey = "auxiliary.$task.reasoning_effort", aux = true)
    "delegation" -> ProfileHermesModelBinding(task, "delegation.provider", "delegation.model", effortKey = "delegation.reasoning_effort")
    "cron" -> ProfileHermesModelBinding(task, "cron.model_provider", "cron.model")
    "background_review" -> ProfileHermesModelBinding(task, "auxiliary.background_review.provider", "auxiliary.background_review.model")
    in ProfileHermesCfgHelperTasks -> ProfileHermesModelBinding(task, "auxiliary.$task.provider", "auxiliary.$task.model", blockKey = "auxiliary.$task")
    else -> null
}

internal val ProfileHermesMoaModelTasks: Set<String> = setOf("moa_reference", "moa_aggregator")
internal val ProfileHermesModelErrorKeys: Set<String> =
    (ProfileHermesAuxTasks + listOf("delegation", "cron", "background_review") + ProfileHermesCfgHelperTasks)
        .mapNotNull { profileHermesModelBinding(it)?.let { binding -> binding.blockKey ?: binding.providerKey } }.toSet() +
        ProfileHermesAuxTasks.map { "auxiliary.$it.reasoning_effort" } + "__reset__" + dev.hermes.android.data.HERMES_RESET_UNDO
internal fun profileHermesIsManagedConfig(status: Int?, errorKey: String): Boolean = status == 409 && errorKey !in ProfileHermesModelErrorKeys

internal fun profileSameAsMainModel(binding: ProfileHermesModelBinding): Pair<String, String> =
    if (binding.aux || binding.task in ProfileHermesCfgHelperTasks || binding.task == "background_review") "auto" to "" else "" to ""

internal fun profileModelPair(settings: org.json.JSONObject, binding: ProfileHermesModelBinding): Pair<String, String> {
    val same = profileSameAsMainModel(binding)
    binding.blockKey?.let { key ->
        val block = settings.optJSONObject(key) ?: return same
        return block.optString("provider", same.first) to block.optString("model", same.second)
    }
    return settings.optString(binding.providerKey, same.first) to settings.optString(binding.modelKey, same.second)
}

internal fun profileModelEffort(settings: org.json.JSONObject, binding: ProfileHermesModelBinding): String {
    binding.blockKey?.let { key ->
        val raw = settings.optJSONObject(key)?.opt("reasoning_effort")
        return if (raw is String) raw else ""
    }
    val key = binding.effortKey ?: return ""
    val raw = settings.opt(key)
    return if (raw is String) raw else ""
}

internal fun profileModelIsSameAsMain(pair: Pair<String, String>, binding: ProfileHermesModelBinding): Boolean =
    pair == profileSameAsMainModel(binding)

private fun profileModelArrayHas(array: org.json.JSONArray?, model: String): Boolean =
    array != null && (0 until array.length()).any { array.optJSONObject(it)?.optString("id") == model }
internal fun profileListedModelProvider(groups: List<org.json.JSONObject>, provider: String, model: String): String =
    currentPickerProvider(groups, provider, model).takeIf { current ->
        current.isNotBlank() && groups.any { group -> group.optString("provider_id") == current &&
            (profileModelArrayHas(group.optJSONArray("models"), model) || profileModelArrayHas(group.optJSONArray("extra_models"), model)) }
    }.orEmpty()

internal fun profileModelCatalogFromOptions(models: List<Pair<String, String>>): List<org.json.JSONObject> =
    models.filter { it.first.isNotBlank() && it.second.isNotBlank() }.distinct().groupBy { it.first }.map { (provider, choices) ->
        org.json.JSONObject().put("provider_id", provider).put("provider", provider).put("models",
            org.json.JSONArray().apply { choices.forEach { choice -> put(org.json.JSONObject().put("id", choice.second).put("label", choice.second)) } })
    }

internal fun profileHermesSupportsEffort(binding: ProfileHermesModelBinding): Boolean =
    binding.task !in ProfileHermesMoaModelTasks && (binding.effortKey != null || binding.blockKey != null)
internal fun profileHelperTasks(): List<ProfileHermesModelBinding> = (listOf("delegation") + ProfileHermesAuxTasks + ProfileHermesCfgHelperTasks + listOf("cron", "background_review"))
    .mapNotNull { profileHermesModelBinding(it) }.filter(::profileHermesSupportsEffort)

internal val ProfileHermesSearchRows: List<ProfileHermesSearchRow> = listOf(
    ProfileHermesSearchRow("profile-settings", 457, "Profile settings", "Models, memory and behavior", "profile settings hermes core vital useful rare", profileSettingRoute("profile-settings")),
    ProfileHermesSearchRow("default-model", 458, "Default model", "Model for this profile", "default model provider chat picker", profileSettingRoute("default-model")),
    ProfileHermesSearchRow("chat-personality", 459, "Personality", "Change in chat settings", "personality chat command profile", profileSettingRoute("personality")),
    ProfileHermesSearchRow("chat-tools", 459, "Tools", "Change tool switches", "tools chat command profile", profileSettingRoute("open-tools")),
    // Hermes' /voice turns answering aloud on and off; what it keeps is voice.auto_tts, the "Always answer aloud" row (one result with it).
    ProfileHermesSearchRow("chat-voice", 459, "Always answer aloud", "Voice command setting", "voice chat command aloud", profileSettingRoute("auto-speech")),
    ProfileHermesSearchRow("chat-busy", 459, "Message while busy", "Busy chat command setting", "busy queue steer interrupt chat command", profileSettingRoute("busy-input-mode")),
    ProfileHermesSearchRow("profile-tools", 460, "Tools", "Tools for this profile", "profile tools switches", profileSettingRoute("open-tools")),
    ProfileHermesSearchRow("profile-mcp", 460, "MCP servers", "MCP for this profile", "profile mcp servers tools", profileSettingRoute("open-mcp")),
    ProfileHermesSearchRow("memory-notes", 461, "Remember notes", "Memory page switch", "memory page remember notes", profileSettingRoute("remember-notes")),
    ProfileHermesSearchRow("memory-write-approval", 461, "Ask before saving notes", "Memory page switch", "memory page save notes approve", profileSettingRoute("notes-approval")),
    ProfileHermesSearchRow("skills-write-approval", 461, "Ask before changing skills", "Memory page switch", "memory page skills approve change", profileSettingRoute("skills-approval")),
    ProfileHermesSearchRow("add-provider", 462, "Add a provider", "Providers and models", "add provider models fresh profile", profileSettingRoute("add-provider")),
    ProfileHermesSearchRow("provider-default-model", 463, "Default model", "Providers and models", "provider default model profile", profileSettingRoute("provider-default-model")),
    ProfileHermesSearchRow("show-thinking", 464, "Show thinking", "Chat settings", "chat thinking display phone", "Settings"),
    ProfileHermesSearchRow("save-file-versions", 465, "Save file versions", "File backups", "save versions backups checkpoints files", profileSettingRoute("save-file-versions")),
    ProfileHermesSearchRow("write-description", 466, "Write it for me", "Profile description", "profile description write auto", profileSettingRoute("write-description")),
    ProfileHermesSearchRow("rename-profile", 467, "Rename profile", "Profile settings", "profile rename restart", profileSettingRoute("rename-profile")),
    ProfileHermesSearchRow("phone-time-zone", 468, "Use this phone's time zone", "Schedules", "schedule time zone phone clock", profileSettingRoute("phone-time-zone")),
    ProfileHermesSearchRow("pairing", 469, "Someone new wants to talk", "Approve or deny", "pairing approve deny new user", "Pairing"),
)

/** [settings]: the profile's Hermes config answer when loaded; a row that needs a key absent there is offered only when null (static catalogue). */
internal fun profileSettingSearchEntries(settings: JSONObject? = null): List<SettingsSearchEntry> {
    fun entry(label: String, detail: String, route: String, row: Int, keywords: String): SettingsSearchEntry {
        val home = canonicalNativeHermesHome(route)
        return SettingsSearchEntry(label, home?.second ?: detail, home?.first ?: route, row, keywords, localized = true)
    }
    val settingEntries = (ProfileHermesVitalSpecs + ProfileHermesUsefulSpecs + listOf(ProfileHermesLearningModelSpec, ProfileHermesHelperEffortSpec) + ProfileHermesRareSpecs)
        .filter { settings == null || profileHermesSettingPresent(it, settings) }
        .map { spec -> entry(spec.label, spec.group, profileSettingRoute(spec.id), spec.row, spec.keywords) }
    return settingEntries + ProfileHermesSearchRows.map { row ->
        entry(row.label, row.detail, row.route, row.row, row.keywords)
    }
}

internal val ProfileHermesStrings: List<String> = buildList {
    addAll(ProfileHermesMoreGroups.keys)
    addAll(ProfileHermesFieldChoiceLabels.values)
    addAll(ProfileHermesSubfieldLabels.values)
    addAll(ProfileHermesBuiltInPersonalities.filter(String::isNotBlank).map { it.replaceFirstChar(Char::uppercase) })
    (ProfileHermesVitalSpecs + ProfileHermesUsefulSpecs + listOf(ProfileHermesLearningModelSpec, ProfileHermesHelperEffortSpec) + ProfileHermesRareSpecs).forEach { spec ->
        add(spec.label)
        addAll(spec.choiceLabels.values)
        if (spec.detail.isNotBlank()) add(spec.detail)
    }
    addAll(ProfileHermesSearchRows.map { it.label })
    addAll(ProfileHermesSearchRows.map { it.detail })
    addAll(listOf(
            "Reference model", "Aggregator",
        "Profile settings", "Profile setting", "More", "Advanced", "Model", "Helper models", "Chat titles", "Learning", "Memory", "Behavior", "For this profile",
        "Same as main model", "Not set up", "Model's default", "Set by your admin", "Default model", "Default", "Off", "On", "Auto", "Allow",
        "On your computer", "After a reconnect", "New chats", "Next reply", "Next call", "Next turn", "Restart", "Not allowed",
        "Couldn't load models", "Couldn't save this setting. Try again.", "Retry", "Undo", "Use main model for all", "Undone",
        "Primary model", "Backup models", "Add backup model", "Remove", "Memory notes", "Profile notes", "Search models or providers",
        "More models ({0})", "No matching models", "Clear search", "Provider", "Model", "Auto", "No model", "Local time", "Computer's clock",
        "This phone's time zone", "Search time zones", "No matching time zones", "Search models or providers", "Write it for me", "Rename profile", "Save file versions",
        "Remember notes", "Ask before saving notes", "Ask before changing skills", "Add a provider", "Use this phone's time zone", "Show thinking",
        "Someone new wants to talk", "Approve", "Deny", "Pairing", "Restarts this profile", "End the call first",
        "None", "1 model", "{0} models", "Mixed", "Hide", "Preset", "Presets", "Save", "Save run details", "Shared details",
        "Display only", "Full details", "Allow private addresses", "Blocked sites", "Voice service", "Search time zones", "Back",
        "Board sorting", "Board tasks", "Model not set", "Use this phone's time zone", "Private addresses and blocked sites",
    ))
}.distinct()
