package dev.hermes.android

import dev.hermes.android.data.*
import dev.hermes.android.ui.NativeSkillsState
import dev.hermes.android.ui.MediaCache
import dev.hermes.android.ui.parseNativeMarkdown
import dev.hermes.android.ui.skillInstructionBody
import dev.hermes.android.ui.skillCanRemove
import dev.hermes.android.ui.withSkillEnabled
import dev.hermes.android.ui.serverCheckpointPage
import dev.hermes.android.ui.LogStripHours
import dev.hermes.android.ui.logHourIndex
import dev.hermes.android.core.*
import androidx.lifecycle.SavedStateHandle
import org.json.JSONObject
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

private const val SERVER_HEALTH_KEY = "settings:health"
private const val SERVER_UPDATE_KEY = "settings:update-check"
private const val SERVER_BACKUPS_KEY = "settings:backups"
/** Idea 375: the skills whose "just learned" dot this phone has spent, so a restart does not call them new again. */
private const val SKILLS_SEEN_KEY = "settings:skills-seen"
/** Idea 378: the note digests this phone has shown, so a note added since the last visit is the only one that says "New". */
private const val MEMORY_SEEN_KEY = "settings:memory-seen"
/** A Learning star's opened document: its page, account/profile scope and node identity, saved with the route. */
private const val LEARNING_OPEN_KEY = "learning-open"
/** Set once the owner touches the opened Memory page: its asked note is never scrolled to behind them again. */
private const val LEARNING_OPEN_TOUCHED_KEY = "learning-open-touched"

/** Remember the document a Learning star opened, by node identity only, so a rebuilt window or cold start opens it again. */
internal fun rememberLearningOpen(saved: SavedStateHandle, page: String, node: String, scope: Scope) {
    saved[LEARNING_OPEN_KEY] = json("scope" to scope.key, "page" to page, "node" to node).toString()
    saved.remove<String>(LEARNING_OPEN_TOUCHED_KEY)
}

/** The node id a Learning star opened on [page] for [scope], while that page is still the saved route. */
internal fun savedLearningOpen(saved: SavedStateHandle, page: String, scope: Scope?): String? {
    if (scope == null || saved.get<String>("tab") != "More" || saved.get<String>("more") != page) return null
    val record = saved.get<String>(LEARNING_OPEN_KEY)?.let { runCatching { JSONObject(it) }.getOrNull() } ?: return null
    return record.string("node").takeIf { record.string("scope") == scope.key && record.string("page") == page && it.isNotBlank() }
}

/** Forget a star's open document when its page leaves the screen. */
internal fun clearLearningOpen(saved: SavedStateHandle) {
    saved.remove<String>(LEARNING_OPEN_KEY)
    saved.remove<String>(LEARNING_OPEN_TOUCHED_KEY)
}

/** Whether the owner already touched the open Memory page that asks for [asked]. */
internal fun learningOpenTouched(saved: SavedStateHandle, asked: String): Boolean =
    asked.isNotBlank() && saved.get<String>(LEARNING_OPEN_TOUCHED_KEY) == asked

/** Keep the first touch with the saved route, so a rebuilt window leaves the Memory page where it is. */
internal fun rememberLearningOpenTouched(saved: SavedStateHandle, asked: String) {
    if (asked.isNotBlank()) saved[LEARNING_OPEN_TOUCHED_KEY] = asked
}
/** One profile's last-read detail, so its page can open from that copy while the refresh runs. */
internal fun profileBotCacheKey(profile: String) = "settings:bot:$profile"
private fun botCacheValue(bot: NativeBot) = json("profile" to bot.profile, "title" to bot.title, "description" to bot.description,
    "soul" to bot.soul, "provider" to bot.provider, "model" to bot.model)

/** How many log lines the Logs page shows. */
internal const val LogPageLines = 100

/** Hermes filters the level itself; no picked level keeps the all-levels request unchanged. */
internal fun serverLogQuery(file: String, search: String, level: String): Map<String, String> =
    mapOf("file" to file, "search" to search, "lines" to "$LogPageLines") + if (level.isBlank()) emptyMap() else mapOf("level" to level)

/** Hermes answers one log request with at most this many lines (web_routers/status.py get_logs). */
internal const val LogHistoryLines = 500
/** The running hour is asked again at most this often, also after a failed read; an hour that is over is kept. */
private const val LogHistoryFreshMillis = 30_000L

/** The warnings and errors behind the 24-hour strip, with the file and level they were read for. No lines: the first read failed. */
data class LogHistory(val file: String, val level: String, val lines: List<String>?)

/** The strip draws warnings and errors, so only a picked Errors level asks Hermes for less. */
internal fun logHistoryLevel(level: String): String = if (level == "ERROR") level else "WARNING"

/**
 * The marked lines of the last 24 hours: Hermes' newest [LogHistoryLines], then the hours that answer does not surely reach, one
 * request at a time. Hermes takes a level from the last 10,000 lines of the file only, so a short answer does not prove the day:
 * each earlier date is asked for by its stamp (a search reads further), a full date by the hour. Past hours never change, so with
 * [held] (read at [heldAt]) only the hours since then are asked for.
 */
internal suspend fun readLogHistory(file: String, level: String, now: () -> Long = System::currentTimeMillis,
    zone: java.time.ZoneId = java.time.ZoneId.systemDefault(), held: List<String> = emptyList(), heldAt: Long = 0L,
    read: suspend (Map<String, String>) -> List<String>): List<String> {
    val query = serverLogQuery(file, "", logHistoryLevel(level)) + ("lines" to "$LogHistoryLines")
    val tail = read(query)
    val at = now()
    fun hour(line: String) = parseServerLogLine(line)?.let { logHourIndex(it, at, zone) }
    fun place(line: String) = hour(line) ?: -1
    // The newest hour that answer may hold only in part: every hour when it holds nothing.
    val boundary = tail.firstNotNullOfOrNull(::hour) ?: (LogStripHours - 1)
    if (boundary < 0) return tail
    val hourUnit = java.time.temporal.ChronoUnit.HOURS
    fun hourOf(millis: Long) = java.time.Instant.ofEpochMilli(millis).atZone(zone).truncatedTo(hourUnit)
    val thisHour = hourOf(at)
    // Ask again only from the hour that ran at the last read (five minutes of slack between the two clocks).
    val from = if (heldAt <= 0L) 0 else (LogStripHours - 1 - hourUnit.between(hourOf(heldAt - 300_000L), thisHour)).coerceIn(0L, LogStripHours - 1L).toInt()
    val stampFormat = java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:", java.util.Locale.ROOT)
    val hours = (from..boundary).map { thisHour.minusHours((LogStripHours - 1 - it).toLong()).format(stampFormat) }.distinct()
    suspend fun ask(stamp: String) = read(query + ("search" to stamp))
    fun List<String>.under(stamps: List<String>) = filter { line -> stamps.any(line::startsWith) }
    // shortcut: Hermes searches at most the last 40,000 lines of a file and 2,000 marked ones, so a busier day still starts late.
    // One after the other: Hermes answers six at once more slowly than six in a row.
    val asked = hours.groupBy { it.take(11) }.flatMap { (date, ofDate) ->
        val day = if (ofDate.size == 1) null else ask(date)
        if (day != null && day.size < LogHistoryLines) day.under(ofDate) else ofDate.flatMap { ask(it).under(listOf(it)) }
    }
    val newer = tail.indexOfFirst { place(it) > maxOf(boundary, from - 1) }
    return held.dropWhile { place(it) < 0 }.takeWhile { place(it) < from } + asked + if (newer < 0) emptyList() else tail.drop(newer)
}

/**
 * A failed update can be run again even when Hermes no longer offers a newer version: `hermes update` finishes what it still owes.
 * Hermes ends a run whose dependencies, build or restart failed as "success", so those are judged by the steps.
 */
internal val NativeServerState.canRetryUpdate: Boolean get() = !hostBusy && error.isBlank() && !loading && !applying &&
    update?.optBoolean("can_apply") == true && (outcome in setOf("failed", "partial", "interrupted") || outcome == "success" &&
        correlatedUpdateReceipt(action, receipt, requestedActionId, requestedAt)?.rows("stages").orEmpty()
            .any { it.string("name") in setOf("deps", "build", "restart") && it.string("outcome") == "failed" })

/** Shown when the model Hermes has is no longer the one a model draft was made from: the draft is kept, the new base is shown, nothing is saved. */
internal const val MODEL_CHANGED_ELSEWHERE = "The model changed elsewhere. Review it and save again."
/** Shown when the model was written but reading it back failed: the typed pair is shown as saved, not as an error. */
internal const val MODEL_SAVED_UNCONFIRMED = "Default model saved for new chats. Not confirmed yet."
/**
 * The model a Save compares Hermes' current one with. Normally the pair the bot was opened with. After a save that could not be read back, Hermes may hold the pair in another form,
 * so for that same bot and pair what Hermes holds now is the base (the owner's own change, not another's). Any other bot or pair keeps its own base.
 */
internal fun modelSaveBase(unconfirmed: Triple<String, String, String>?, bot: NativeBot, now: Pair<String, String>): Pair<String, String> =
    if (unconfirmed == Triple(bot.profile, bot.provider, bot.model)) now else bot.provider to bot.model

/** The profile list as the plugin sends it, and as the saved copy of it holds it. */
internal fun parseBotSummaries(response: JSONObject) = response.rows("bots").map { NativeBotSummary(it.getString("profile"), it.string("title", it.getString("profile")), it.string("purpose")) }

/** Profile editors outlive their page; late responses never replace another account's draft. */
class NativePhoneSettings(private val jobs: CoroutineScope, private val saved: SavedStateHandle, private val draftChanged: () -> Unit = {}, private val screens: ScreenCache? = null,
    private val globalClient: (() -> BeaconClient?)? = null, private val authorizeProfile: suspend (BeaconClient, String) -> Unit = { _, _ -> },
    private val profileFailure: (Throwable) -> Unit = {}, private val cachedScope: () -> Scope? = { null }, private val now: () -> Long = System::currentTimeMillis,
    private val loadModelCatalog: ((String) -> Job)? = null, private val removal: SkillRemoval = SkillRemoval(), private val client: () -> BeaconClient?) {
    private val _skills = MutableStateFlow(NativeSkillsState())
    val skills = _skills.asStateFlow()
    private val _memory = MutableStateFlow(NativeMemoryState(""))
    val memory = _memory.asStateFlow()
    private val _server = MutableStateFlow(NativeServerState())
    val server = _server.asStateFlow()
    private val _logHistory = MutableStateFlow<LogHistory?>(null)
    val logHistory = _logHistory.asStateFlow()
    private var historyJob: Job? = null
    private var historyKey = ""
    private var historyTriedAt = 0L
    /** 384: per file and level, when the history was read and what it was. */
    private val histories = mutableMapOf<String, Pair<Long, LogHistory>>()
    private var beatJob: Job? = null
    private val _beatLost = MutableStateFlow(false)
    /** 380: true while the last read of Hermes' status for the health page failed. */
    val beatLost = _beatLost.asStateFlow()
    private val _bots = MutableStateFlow(NativeBotsState())
    val bots = _bots.asStateFlow()
    private val _botModels = MutableStateFlow<List<Pair<String, String>>>(emptyList())
    val botModels = _botModels.asStateFlow()
    var scopeKey: String = ""; private set
    private var scopeAccount = ""
    private var boundLists = ""
    private var boundHost = ""
    private var updateCheckedAt = 0L
    private var boundClient: BeaconClient? = null
    private var bindingRevision = 0L
    private var skillJob: Job? = null
    private var removeJob: Job? = null
    private var removeToken: Any? = null
    private var memoryJob: Job? = null
    private var serverJob: Job? = null
    private var updateJob: Job? = null
    private var updateObservationRevision = 0L
    private var botJob: Job? = null
    private var skillsAt = 0L
    private var memoryAt = 0L
    private val skillDrafts = mutableMapOf<String, NativeSkillsState>()
    private val memoryDrafts = mutableMapOf<String, NativeMemoryState>()
    private val botDrafts = mutableMapOf<String, NativeBotsState>()
    private class PreparedSavedLists(val key: String, val skillsAt: JSONObject?, val seenAt: JSONObject?, val memoryAt: JSONObject?,
        val skills: List<NativeSkill>, val seen: Set<String>, val memory: NativeMemoryState?)
    private var preparedLists: PreparedSavedLists? = null
    private suspend fun <T> cacheAttempt(block: suspend () -> T): T? = try { block() }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) { null }
    private fun updateKey(c: BeaconClient) = c.scope.copy(profile = "", session = "").key
    private fun global() = if (globalClient == null) client() else globalClient.invoke()
    private fun current(active: BeaconClient, revision: Long) = client() === active && boundClient === active && bindingRevision == revision && scopeKey == active.scope.key
    private suspend fun keepSkills(scope: Scope, api: NativeSkills) { api.snapshot?.let { cacheAttempt { screens?.set(scope, "settings:skills", it) } } }

    /** Original bases survive recovery; a restored draft never adopts a newer host revision. */
    fun snapshotDraft(): JSONObject {
        val result = json("version" to 1, "scope" to scopeKey)
        if (scopeKey.isBlank() || client()?.scope?.key != scopeKey) return result
        val skill = _skills.value
        skill.content?.takeIf { skill.editing && skill.draft != it.content }?.let { base ->
            result.put("skill", json("name" to base.name, "draft" to skill.draft, "base" to base.content, "revision" to base.revision,
                "description" to skill.selected?.description.orEmpty(), "category" to skill.selected?.category.orEmpty(), "enabled" to (skill.selected?.enabled == true), "essential" to (skill.selected?.essential == true),
                "provenance" to skill.selected?.provenance.orEmpty(), "requirements" to org.json.JSONArray(skill.selected?.requirements.orEmpty()), "alone" to skill.alone))
        }
        val memory = _memory.value
        memory.documents.firstOrNull { it.target == memory.editing && memory.draft != it.content }?.let { base ->
            result.put("memory", json("target" to base.target, "draft" to memory.draft, "base" to base.content, "revision" to base.revision,
                "enabled" to base.enabled, "limit" to base.limit, "provider" to memory.provider, "providerReady" to memory.providerReady))
        }
        val bot = _bots.value
        bot.selected?.takeIf { bot.editing && (bot.draftProvider != it.provider || bot.draftModel != it.model) }?.let { base ->
            result.put("bot", json("profile" to base.profile, "title" to base.title, "description" to base.description, "soul" to base.soul, "draftProvider" to bot.draftProvider, "draftModel" to bot.draftModel,
                "baseProvider" to base.provider, "baseModel" to base.model))
        }
        require(result.toString().toByteArray(Charsets.UTF_8).size <= 1_048_576) { "Settings draft is too large to recover" }
        return result
    }

    private fun parseRestoredDraft(value: JSONObject, key: String, profile: String): Triple<NativeSkillsState?, NativeMemoryState?, NativeBotsState?>? = runCatching {
        require(value.toString().toByteArray(Charsets.UTF_8).size <= 1_048_576 && value.get("version") == 1 && value.get("scope") == key)
        fun text(row: JSONObject, key: String, limit: Int = 1_048_576): String = row.get(key).let { raw ->
            require(raw is String && raw.length <= limit); raw
        }
        fun revision(row: JSONObject): String = text(row, "revision", 64).also { require(it.matches(Regex("[a-f0-9]{64}"))) }
        fun flag(row: JSONObject, key: String): Boolean = row.get(key).let { require(it is Boolean); it }
        val skill = if (value.has("skill")) value.getJSONObject("skill").let { row ->
            val name = text(row, "name", 160).also { require(it.isNotBlank() && it.none(Char::isISOControl)) }
            val base = NativeSkillContent(name, text(row, "base"), revision(row))
            val requirements = row.getJSONArray("requirements").also { require(it.length() <= 100) }.let { items -> (0 until items.length()).map { index -> (items.get(index) as? String)?.also { require(it.length <= 16_000) } ?: error("Invalid requirement") } }
            val selected = NativeSkill(name, text(row, "description", 16_000), text(row, "category", 160), flag(row, "enabled"), text(row, "provenance", 1000), requirements, flag(row, "essential"))
            val draft = text(row, "draft").also { require(it != base.content) }
            NativeSkillsState(profile = profile, skills = listOf(selected), selected = selected, content = base, draft = draft, editing = true, alone = row.optBoolean("alone"))
        } else null
        val memory = if (value.has("memory")) value.getJSONObject("memory").let { row ->
            val target = text(row, "target", 16).also { require(it in setOf("memory", "user")) }
            val limit = (row.get("limit") as? Int)?.also { require(it in 1..256_000) } ?: error("Invalid note limit")
            val base = NativeMemoryDocument(target, text(row, "base"), revision(row), flag(row, "enabled"), limit)
            val draft = text(row, "draft").also { require(it != base.content) }
            NativeMemoryState(key, text(row, "provider", 160), flag(row, "providerReady"), listOf(base), editing = target, draft = draft, message = "Unsaved changes restored.")
        } else null
        val bot = if (value.has("bot")) value.getJSONObject("bot").let { row ->
            val profile = text(row, "profile", 160).also { require(it.isNotBlank() && it.none(Char::isISOControl)) }
            val base = NativeBot(profile, text(row, "title", 1000), text(row, "description", 16_000), text(row, "soul"), text(row, "baseProvider", 1000), text(row, "baseModel", 1000))
            val provider = text(row, "draftProvider"); val model = text(row, "draftModel")
            require(provider != base.provider || model != base.model)
            NativeBotsState(profiles = listOf(NativeBotSummary(profile, base.title, base.description)), selected = base, editing = true, draftProvider = provider, draftModel = model)
        } else null
        Triple(skill, memory, bot)
    }.getOrNull()

    private fun applyRestoredDraft(restored: Triple<NativeSkillsState?, NativeMemoryState?, NativeBotsState?>) {
        restored.first?.let { if (!_skills.value.editing && !_skills.value.saving) { skillJob?.cancel(); _skills.value = it } }
        restored.second?.let { if (_memory.value.editing.isBlank() && !_memory.value.saving) { memoryJob?.cancel(); _memory.value = it } }
        restored.third?.let { if (!_bots.value.editing && !_bots.value.saving) { botJob?.cancel(); _bots.value = it; it.selected?.let(::reviewRestoredModel) } }
        draftChanged()
    }

    /** Parses and validates a saved draft off the main thread; the caller's auth and admission check commits its state. */
    internal suspend fun restoreDraft(encoded: String, current: () -> Boolean, commit: (() -> Unit) -> Boolean) {
        val key = scopeKey
        val active = client()
        val revision = bindingRevision
        if (key.isBlank() || active?.scope?.key != key) return
        val restored = withContext(Dispatchers.Default) { parseRestoredDraft(JSONObject(encoded), key, active.auth.profile) } ?: return
        if (!current() || scopeKey != key || bindingRevision != revision || client()?.scope?.key != key) return
        commit { applyRestoredDraft(restored) }
    }
    /** The profile's model now, from its row in Hermes' profile list (GET /api/profiles has no probe; GET /api/model/info can take 5 s). */
    private suspend fun storedModel(c: BeaconClient, profile: String): Pair<String, String> {
        val row = c.nativeGet("/api/profiles").rows("profiles").firstOrNull { it.string("name") == profile } ?: throw ApiFailure(404, "Bot not found")
        return row.string("provider") to row.string("model")
    }
    /** The open editor of [bot] when Hermes has another model than the one the draft was made from: Hermes' model is the base now, the draft stays, and it says so. */
    private fun withModelChangedElsewhere(state: NativeBotsState, bot: NativeBot, now: Pair<String, String>): NativeBotsState =
        state.takeIf { it.selected == bot }?.copy(selected = bot.copy(provider = now.first, model = now.second), saving = false, error = MODEL_CHANGED_ELSEWHERE) ?: state
    /** A model draft that came back after a restart rests on the model of that day: if Hermes has another one now, show it before the owner saves. A failed read says nothing; Save reads again. */
    private fun reviewRestoredModel(bot: NativeBot) {
        val active = client() ?: return
        val revision = bindingRevision
        botJob = jobs.launch {
            val c = active.detached()
            try {
                authorizeProfile(active, bot.profile)
                if (!current(active, revision)) return@launch
                c.bindProfile(bot.profile)
                val now = storedModel(c, bot.profile)
                if (now != bot.provider to bot.model && current(active, revision)) { _bots.update { withModelChangedElsewhere(it, bot, now) }; draftChanged() }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { }
            finally { c.closeNative() }
        }
    }

    /** The profile whose lists these are: the account plus the profile, so a reconnect or a trip through Settings keeps them and any other account or profile starts clean. */
    private fun listsOf(scope: Scope?): String = scope?.let { "${it.copy(profile = "", session = "").key}|${it.profile}" }.orEmpty()
    /** Parses the saved Skills and Memory pages off the frame so [bind] and [seedSaved] can use them unchanged. */
    internal suspend fun prepareSavedLists(scope: Scope, current: () -> Boolean) {
        val skillsAt = screens?.exact(scope, "settings:skills")?.value
        val seenAt = screens?.exact(scope, SKILLS_SEEN_KEY)?.value
        val memoryAt = screens?.exact(scope, "settings:memory")?.value
        val parsed = withContext(Dispatchers.Default) {
            val names = seenAt?.optJSONArray("names")
            PreparedSavedLists(scope.key, skillsAt, seenAt, memoryAt,
                skillsAt?.let { runCatching { parseNativeSkills(it.copy()) }.getOrNull() }.orEmpty(),
                if (names == null) emptySet() else (0 until names.length()).mapNotNull { names.optString(it).takeIf(String::isNotBlank) }.toSet(),
                memoryAt?.let { runCatching { val cached = it.copy(); NativeMemoryState.parse(scope.key, cached.getJSONObject("status"), cached.getJSONObject("notes")) }.getOrNull() })
        }
        if (current()) preparedLists = parsed
    }
    /** 375: the skills whose unseen dot this profile has already spent, from the same screens cache the notes' digests use. */
    private fun savedSkillSeen(scope: Scope?): Set<String> {
        if (scope == null) return emptySet()
        val source = screens?.exact(scope, SKILLS_SEEN_KEY)?.value
        preparedLists?.takeIf { it.key == scope.key && it.seenAt === source }?.let { return it.seen }
        val names = source?.optJSONArray("names") ?: return emptySet()
        return (0 until names.length()).mapNotNull { names.optString(it).takeIf(String::isNotBlank) }.toSet()
    }
    private fun savedSkills(scope: Scope?): List<NativeSkill> {
        if (scope == null) return emptyList()
        val source = screens?.exact(scope, "settings:skills")?.value
        preparedLists?.takeIf { it.key == scope.key && it.skillsAt === source }?.let { return it.skills }
        return source?.let { runCatching { parseNativeSkills(it.copy()) }.getOrNull() }.orEmpty()
    }
    private fun savedMemory(scope: Scope?): NativeMemoryState? {
        if (scope == null) return null
        val source = screens?.exact(scope, "settings:memory")?.value
        preparedLists?.takeIf { it.key == scope.key && it.memoryAt === source }?.let { return it.memory }
        return source?.let { runCatching { val cached = it.copy(); NativeMemoryState.parse(scope.key, cached.getJSONObject("status"), cached.getJSONObject("notes")) }.getOrNull() }
    }

    private suspend fun prepareMarkdown(texts: List<String>, current: () -> Boolean) {
        val missing = texts.distinct().filter { MediaCache.markdown.get(it) == null }
        if (missing.isEmpty()) return
        val parsed = withContext(Dispatchers.Default) {
            missing.mapNotNull { text ->
                try { text to parseNativeMarkdown(text) } catch (e: CancellationException) { throw e } catch (_: Exception) { null }
            }
        }
        if (current()) parsed.forEach { (text, node) -> MediaCache.markdown.put(text, node) }
    }

    internal suspend fun prepareSavedMemory(scope: Scope, current: () -> Boolean) {
        if (screens?.exact(scope, "settings:memory") == null) return
        val entries = withContext(Dispatchers.Default) { savedMemory(scope)?.documents.orEmpty().flatMap { memoryEntries(it.content) } }
        if (current()) prepareMarkdown(entries, current)
    }

    /**
     * Points the editors at the client's profile (or, before any client exists, at the account the phone restored). [keepLists] and a plain rebind to the same
     * profile keep what the pages already show, the saved copy is the first thing a new profile shows, and only drafts and selections are dropped.
     */
    fun bind(force: Boolean = false, keepLists: Boolean = false) {
        val next = client()
        val scope = next?.scope ?: cachedScope()
        val key = scope?.key.orEmpty()
        if (!force && scopeKey == key && boundClient === next) return
        if (preparedLists?.key != key) preparedLists = null
        ++bindingRevision
        val account = scope?.let { it.copy(profile = "", session = "").key }.orEmpty()
        val lists = listsOf(scope)
        val same = lists.isNotBlank() && lists == boundLists && (!force || keepLists)
        val priorBots = _bots.value
        val priorModels = _botModels.value
        val priorSkills = _skills.value.skills
        val priorMemory = _memory.value
        val sameAccount = account.isNotBlank() && account == scopeAccount
        val carryBot = priorBots.takeIf { sameAccount && it.selected?.profile == scope?.profile }
        if (_skills.value.editing) skillDrafts[scopeKey] = _skills.value.copy(loading = false, saving = false, removing = null, removeError = null)
        if (_memory.value.editing.isNotBlank()) memoryDrafts[scopeKey] = _memory.value.copy(loading = false, saving = false)
        if (_bots.value.editing && carryBot == null) botDrafts[scopeKey] = _bots.value.copy(loading = false, saving = false)
        skillJob?.cancel(); removeJob?.cancel(); removeJob = null
        removeToken?.let { removal.done(it); removeToken = null }
        memoryJob?.cancel(); serverJob?.cancel(); botJob?.cancel(); updateJob?.cancel(); ++updateObservationRevision
        beatJob?.cancel(); historyJob?.cancel(); historyTriedAt = 0L
        scopeKey = key; scopeAccount = account; boundClient = next; boundLists = lists
        if (!same) { skillsAt = 0L; memoryAt = 0L }
        // A job cancelled above never clears its own "loading", so a kept list starts quiet and the next load marks it again.
        _skills.value = skillDrafts.remove(key) ?: NativeSkillsState(profile = next?.auth?.profile ?: scope?.profile.orEmpty(), skills = if (same) priorSkills else if (force) emptyList() else savedSkills(scope), seen = savedSkillSeen(scope))
        _memory.value = memoryDrafts.remove(key) ?: if (same) priorMemory.copy(scope = key, loading = false, saving = false, error = "", message = "", editing = "", draft = "") else (if (force) null else savedMemory(scope)) ?: NativeMemoryState(key)
        // A star-opened skill is kept by node identity with the route; open its document again after a rebuild or restart.
        if (_skills.value.selected == null && !_skills.value.editing) savedLearningOpen(saved, "Skills", scope)?.let { name ->
            openSkill(_skills.value.skills.firstOrNull { it.name == name } ?: NativeSkill(name = name, description = "", category = "", enabled = true, provenance = ""), alone = true)
        }
        _bots.value = botDrafts.remove(key) ?: carryBot?.copy(loading = false, saving = false) ?: NativeBotsState(profiles = if (sameAccount) priorBots.profiles else emptyList())
        _botModels.value = if (carryBot != null && _bots.value.selected?.profile == carryBot.selected?.profile) priorModels else emptyList()
        val host = global()?.let(::updateKey).orEmpty()
        val hostScope = global()?.scope ?: cachedScope()
        val hostLists = listsOf(hostScope)
        val sameHost = hostLists.isNotBlank() && hostLists == boundHost && (!force || keepLists)
        val prior = _server.value
        boundHost = hostLists
        if (!sameHost) { histories.clear(); historyKey = ""; _logHistory.value = null; _beatLost.value = false }
        // What the pages last showed (not an update in flight, which the cancelled jobs above no longer track) stays until the new answer lands.
        val base = NativeServerState(requestedActionId = saved["server-update:$host:id"] ?: "", requestedAt = saved["server-update:$host:at"] ?: "")
        _server.value = when {
            // Every field this page shows is carried: a rebind that dropped one left "No beat yet" and no chips on a healthy server.
            // The beat is carried with the flag it was read under: a rebind to the same host keeps a live beat, and a stamp out of the
            // phone's cache is still not one this visit ages, because the visit that opens is not the one that read it.
            sameHost -> base.copy(version = prior.version, overall = prior.overall, gatewayState = prior.gatewayState, activeAgents = prior.activeAgents, components = prior.components,
                recentError = prior.recentError, update = prior.update, checkpoints = prior.checkpoints, checkpointBytes = prior.checkpointBytes, logs = prior.logs, logFile = prior.logFile, logSearch = prior.logSearch, logLevel = prior.logLevel, asked = prior.asked, answered = prior.answered, savedLogCount = prior.savedLogCount,
                releaseAt = prior.releaseAt, beatAt = prior.beatAt, beatStale = prior.beatStale, beatLive = prior.beatLive, platforms = prior.platforms,
                memoryPressure = prior.memoryPressure, diskPressure = prior.diskPressure, diskFreeMb = prior.diskFreeMb, memoryFreeMb = prior.memoryFreeMb, searchRebuild = prior.searchRebuild)
            force -> base
            else -> savedServer(hostScope, base).also { updateCheckedAt = 0L }
        }
        if (!sameHost) updateCheckedAt = 0L
    }

    /**
     * The saved copy for what is bound now, for when the account's saved screens finished loading after the pages bound (a page opened in the first moments of a start).
     * It only fills what is empty; anything already shown, edited or asked of Hermes stays.
     */
    fun seedSaved() {
        val scope = client()?.scope ?: cachedScope() ?: return
        if (scope.key != scopeKey) return
        if (_skills.value.skills.isEmpty() && !_skills.value.editing) savedSkills(scope).takeIf { it.isNotEmpty() }?.let { cached -> _skills.update { if (it.skills.isEmpty()) it.copy(skills = cached) else it } }
        if (_memory.value.documents.isEmpty() && _memory.value.editing.isBlank()) savedMemory(scope)?.let { cached -> if (cached.documents.isNotEmpty()) _memory.update { if (it.documents.isEmpty() && it.editing.isBlank()) cached else it } }
        if (!_server.value.asked) (global()?.scope ?: cachedScope())?.let { host -> _server.update { if (it.asked) it else savedServer(host, it) } }
    }

    /** The saved copy of [page] under [scope] as the pages last showed it, or null when the phone holds none: the page's first frame, before any read starts. */
    fun savedServerPage(page: String, scope: Scope): NativeServerState? =
        savedServer(scope, NativeServerState()).takeIf { if (page == "System") it.answered.any { answer -> answer == "Health" || answer == "Server updates" } else (if (serverCheckpointPage(page)) "Session checkpoints" else page) in it.answered }

    /** The last health, update check and backups of this account's profile, as the pages last showed them. Log lines are never saved. */
    private fun savedServer(scope: Scope?, base: NativeServerState): NativeServerState {
        if (scope == null) return base
        var state = base
        // A cached stamp is read, not measured: the phone's own clock may not age it (live = false).
        runCatching { screens?.exact(scope, SERVER_HEALTH_KEY)?.value?.copy()?.let { state = parseServerStatus(it.getJSONObject("status"), state, live = false).copy(asked = true, answered = state.answered + "Health") } }
        runCatching { screens?.exact(scope, SERVER_UPDATE_KEY)?.value?.copy()?.let { state = state.copy(update = it, asked = true, answered = state.answered + "Server updates") } }
        runCatching { screens?.exact(scope, SERVER_BACKUPS_KEY)?.value?.copy()?.let { state = parseCheckpoints(it, state).copy(asked = true, answered = state.answered + "Session checkpoints") } }
        screens?.exact(scope, "settings:logs:${state.logFile}")?.value?.let {
            state = state.copy(savedLogCount = it.optInt("count"), answered = state.answered + "Logs")
        }
        return state
    }
    private fun keepServer(scope: Scope, key: String, value: JSONObject) { jobs.launch(Dispatchers.Default) { cacheAttempt { screens?.open(scope); screens?.set(scope, key, value) } } }

    /** [optimistic] shows the expected result at once; [undo] puts the old state back if the request fails (the error text is shown either way). */
    private fun skillsRequest(write: Boolean = false, optimistic: ((NativeSkillsState) -> NativeSkillsState)? = null, undo: ((NativeSkillsState) -> NativeSkillsState)? = null, toggling: String? = null, seed: (suspend () -> Unit)? = null, block: suspend (NativeSkills) -> NativeSkillsState) {
        val active = client() ?: return
        bind()
        val revision = bindingRevision
        if (_skills.value.saving || _skills.value.toggling != null) return
        skillJob?.cancel()
        // A switch saves without the screen-wide "Saving" state, so the list neither locks nor shifts.
        _skills.update { it.copy(loading = !write, saving = write && toggling == null, toggling = toggling, error = null, notice = null).let { started -> optimistic?.invoke(started) ?: started } }
        skillJob = jobs.launch {
            val c = active.detached()
            try {
                // The saved list comes first: authorizing asks Hermes for the profile list, and that waits for the network.
                seed?.invoke()
                authorizeProfile(active, c.scope.profile)
                if (!current(active, revision)) return@launch
                val result = block(NativeSkills(c))
                if (current(active, revision)) {
                    result.content?.takeIf { it.name == result.selected?.name && !result.editing }?.let {
                        screens?.set(active.scope, "skill-content:${it.name}", json("name" to it.name, "content" to it.content, "revision" to it.revision))
                    }
                    _skills.value = result.copy(loading = false, saving = false, toggling = null); draftChanged()
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { if (current(active, revision)) { _skills.update { (undo?.invoke(it) ?: it).copy(loading = false, saving = false, toggling = null, error = if (write || e is ApiFailure && e.status == 409) refusalReason(e) else appErrorText(e)) }; profileFailure(e) } }
            finally { c.closeNative() }
        }
    }
    fun loadSkills(force: Boolean = true) {
        val active = client() ?: return
        bind()
        val revision = bindingRevision
        if (_skills.value.editing || !force && (skillJob?.isActive == true || startupReadFresh(skillsAt, System.currentTimeMillis()))) return
        skillsRequest(seed = {
            if (!force && _skills.value.skills.isEmpty()) cacheAttempt {
                screens?.open(active.scope)
                val cached = savedSkills(active.scope)
                if (cached.isNotEmpty() && current(active, revision)) _skills.update { it.copy(skills = cached) }
            }
        }) { api ->
            val c = active
            val list = api.list()
            if (current(active, revision)) keepSkills(c.scope, api)
            if (current(active, revision)) skillsAt = System.currentTimeMillis()
            val old = _skills.value
            // The fresh list keeps the marks this phone already spent, so a refresh never re-dots a skill it has shown.
            old.copy(skills = list, selected = list.firstOrNull { it.name == old.selected?.name }, notice = api.warnings.takeIf { it.isNotEmpty() }?.joinToString("\n"),
                seen = savedSkillSeen(active.scope) + old.seen)
        }
    }
    private fun cachedSkill(name: String): JSONObject? {
        val scope = client()?.scope ?: cachedScope()
        return scope?.takeIf { it.key == scopeKey }?.let { screens?.exact(it, "skill-content:$name")?.value }
            ?.takeIf { it.string("name") == name && it.has("content") && it.has("revision") }
    }
    internal fun hasSavedSkill(skill: NativeSkill) = cachedSkill(skill.name) != null
    /** [alone]: another page opened this one skill, so Back goes there and not to the list. Reading it again keeps that. */
    fun openSkill(skill: NativeSkill, alone: Boolean = _skills.value.let { it.alone && it.selected?.name == skill.name }) {
        if (_skills.value.saving || _skills.value.toggling != null) return
        val scope = client()?.scope ?: cachedScope()
        val cached = cachedSkill(skill.name)?.let { NativeSkillContent(skill.name, it.getString("content"), it.getString("revision")) }
        fun show() {
            _skills.update { it.copy(selected = skill, content = cached, editing = false, draft = "", alone = alone, removeError = null) }
            if (alone) scope?.let { rememberLearningOpen(saved, "Skills", skill.name, it) }
            // Asked first, then the page as it is now: an answer never closes an editor opened while Hermes was still being asked.
            skillsRequest { api -> val fresh = api.read(skill.name); _skills.value.let { if (it.editing) it else it.copy(content = fresh) } }
        }
        val body = cached?.let { skillInstructionBody(it.content) }
        if (body == null || MediaCache.markdown.get(body) != null) { show(); return }
        val revision = bindingRevision
        skillJob?.cancel()
        val prepare = jobs.launch(start = CoroutineStart.LAZY) {
            // Prepare the existing renderer's cache off the main thread before exposing this document.
            fun current() = revision == bindingRevision && (client()?.scope ?: cachedScope()) == scope
            prepareMarkdown(listOf(body), ::current)
            if (!current()) return@launch
            skillJob = null
            show()
        }
        skillJob = prepare
        prepare.start()
    }
    fun skillSearch(value: String) { _skills.update { it.copy(search = value) } }
    fun skillDraft(value: String) { _skills.update { it.copy(draft = value) }; draftChanged() }
    fun skillEdit(editing: Boolean) { if (!_skills.value.saving && (!editing || _skills.value.content != null)) { _skills.update { it.copy(editing = editing, draft = if (editing) it.content?.content.orEmpty() else "", error = null) }; draftChanged() } }
    fun closeSkill() { if (!_skills.value.saving) { skillJob?.cancel(); _skills.update { it.copy(selected = null, content = null, editing = false, draft = "", loading = false, error = null, removeError = it.removeError?.takeIf { (name) -> name != it.selected?.name }) }; draftChanged() } }

    /** Row 549: A's refusal belongs to A: it stands under A's own row, or by A's name in the list, never on another skill's page. */
    private fun removalFailed(skillName: String, message: String) { _skills.update { it.copy(removing = null, removeError = skillName to message) } }

    /** Row 549: removes a hub-installed skill from its list name, waits for Hermes, closes its page and reads the list again; a refusal stays under its row. */
    fun removeSkill(skill: NativeSkill) {
        val active = client() ?: return
        bind()
        val revision = bindingRevision
        if (!skillCanRemove(skill) || _skills.value.removing != null || _skills.value.saving || _skills.value.toggling != null) return
        val token = Any()
        if (!removal.start(token)) { removalFailed(skill.name, SKILL_REMOVE_FAILED); return }   // another profile's removal still runs
        removeToken = token
        _skills.update { it.copy(removing = skill.name, removeError = null) }
        removeJob?.cancel()
        removeJob = jobs.launch {
            val c = active.detached()
            try {
                authorizeProfile(active, c.scope.profile)
                if (!current(active, revision)) return@launch
                val removed = NativeSkillsHubClient(c).uninstallAndWait(skill.name)
                if (!current(active, revision)) return@launch
                if (!removed) {
                    removalFailed(skill.name, SKILL_REMOVE_FAILED)
                    return@launch
                }
                val api = NativeSkills(c)
                val list = api.list()
                if (!current(active, revision)) return@launch
                keepSkills(active.scope, api)
                skillsAt = System.currentTimeMillis()
                val old = _skills.value
                val closing = old.selected?.name == skill.name
                val toggled = old.toggling?.let { name -> old.skills.firstOrNull { it.name == name } }
                // B3: only the removed skill and the list read are ours; a switch's optimistic entry stays until its own answer.
                val skills = if (toggled == null) list else list.map { if (it.name == toggled.name) toggled else it }
                _skills.value = old.copy(
                    skills = skills,
                    selected = if (closing) null else old.selected,
                    content = if (closing) null else old.content,
                    editing = if (closing) false else old.editing,
                    draft = if (closing) "" else old.draft,
                    removing = null, removeError = null,
                )
                draftChanged()
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                if (current(active, revision)) removalFailed(skill.name, skillRemoveFailure(e))
            } finally {
                c.closeNative()
                removal.done(token)
                if (removeToken === token) removeToken = null
                if (current(active, revision) && removeJob === coroutineContext[Job] && _skills.value.removing == skill.name) {
                    _skills.update { it.copy(removing = null) }
                }
            }
        }
    }
    /** The switch moves at once. Hermes confirms in the background (toggle reads the list back to check it, and that list is the refresh); a failure puts the switch back. */
    fun toggleSkill(skill: NativeSkill, enabled: Boolean) {
      val active = client() ?: return
      bind()
      val revision = bindingRevision
      val was = _skills.value.skills.firstOrNull { it.name == skill.name }?.enabled ?: skill.enabled
      skillsRequest(true, optimistic = { it.withSkillEnabled(skill.name, enabled) }, undo = { it.withSkillEnabled(skill.name, was) }, toggling = skill.name) { api ->
        api.toggle(skill.name, enabled)
        val list = api.snapshot?.let(::parseNativeSkills) ?: api.list()
        if (current(active, revision)) keepSkills(active.scope, api)
        // The switch already shows the change; no notice pushes the list down.
        _skills.value.copy(skills = list, selected = list.firstOrNull { it.name == _skills.value.selected?.name })
      }
    }
    fun saveSkill() {
        val original = _skills.value.content ?: return
        val draft = _skills.value.draft
        // The draft is the instructions the page draws while Hermes answers; a refusal puts the editor and the base back.
        skillsRequest(true,
            optimistic = { it.copy(content = original.copy(content = draft), draft = "", editing = false, notice = null) },
            undo = { it.copy(content = original, draft = draft, editing = true, notice = null) },
        ) { api ->
            val saved = api.save(original.name, draft, original.revision)
            _skills.value.copy(content = saved, draft = "", editing = false, notice = "")
        }
    }

    fun loadMemory(force: Boolean = true) {
        val active = client() ?: return
        bind()
        val revision = bindingRevision
        if (_memory.value.saving || _memory.value.editing.isNotBlank() || !force && (memoryJob?.isActive == true || startupReadFresh(memoryAt, System.currentTimeMillis()))) return
        memoryJob?.cancel()
        _memory.update { it.copy(loading = it.documents.isEmpty(), error = "", message = "") }
        memoryJob = jobs.launch {
            val c = active.detached()
            try {
                // The saved notes come first: authorizing asks Hermes for the profile list, and that waits for the network.
                if (!force && _memory.value.documents.isEmpty()) cacheAttempt {
                    screens?.open(c.scope)
                    savedMemory(c.scope)?.let { value -> if (current(active, revision) && _memory.value.editing.isBlank()) _memory.value = value }
                }
                authorizeProfile(active, c.scope.profile)
                if (!current(active, revision)) return@launch
                val profile = mapOf("profile" to c.auth.profile)
                val status = c.nativeGet("/api/memory", profile)
                val notes = c.nativeGet("/api/plugins/beacon/memory/documents", profile)
                // Notes can be long: parse them off the frame, then publish the ready state.
                val parsed = withContext(Dispatchers.Default) { NativeMemoryState.parse(c.scope.key, status, notes) }
                // The digests this phone has already shown come from its own cache, not from Hermes. A document with no stored
                // array has no entry at all, which the page reads as its baseline: the cache only holds the tabs it has shown.
                val seen = cacheAttempt { screens?.open(c.scope); screens?.exact(c.scope, MEMORY_SEEN_KEY)?.value }?.let { stored ->
                    memorySeenFrom(parsed.documents, stored)
                }.orEmpty()
                val result = parsed.copy(seen = seen)
                prepareMarkdown(result.documents.flatMap { memoryEntries(it.content) }) { current(active, revision) }
                if (current(active, revision)) {
                    if (_memory.value.editing.isBlank()) { _memory.value = result; memoryAt = System.currentTimeMillis() }
                    else memoryAt = 0L
                }
                if (current(active, revision)) cacheAttempt { screens?.set(c.scope, "settings:memory", json("status" to status, "notes" to notes)) }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { if (current(active, revision)) { _memory.update { it.copy(loading = false, error = appErrorText(e)) }; profileFailure(e) } }
            finally { c.closeNative() }
        }
    }
    /** Idea 378: remember the notes just shown, so the next visit only marks the ones Hermes added since. */
    fun memorySeen(target: String, digests: Set<String>) {
        val active = client() ?: return
        val scope = active.scope
        val stored = _memory.value.seen[target]
        val known = stored.orEmpty() + digests
        if (known == stored) return
        _memory.update { it.copy(seen = it.seen + (target to known)) }
        jobs.launch(Dispatchers.Default) {
            cacheAttempt {
                screens?.open(scope)
                val stored = screens?.exact(scope, MEMORY_SEEN_KEY)?.value?.copy() ?: JSONObject()
                stored.put(target, org.json.JSONArray(known.sorted()))
                screens?.set(scope, MEMORY_SEEN_KEY, stored)
            }
        }
    }
    /** Idea 375: spend the unseen dot for these skills, in this profile's own cache, so it is not shown again after a restart. */
    fun skillsSeen(names: List<String>) {
        if (names.isEmpty()) return
        val active = client() ?: return
        val scope = active.scope
        val known = _skills.value.seen + names
        if (known == _skills.value.seen) return
        _skills.update { it.copy(seen = known) }
        jobs.launch(Dispatchers.Default) {
            cacheAttempt {
                screens?.open(scope)
                screens?.set(scope, SKILLS_SEEN_KEY, json("names" to org.json.JSONArray(known.sorted())))
            }
        }
    }
    /** Idea 376: Pin and lock are Hermes' own records; the switch turns at once and turns back if Hermes refuses. */
    private fun toggleSkillUsage(skill: NativeSkill, value: Boolean, set: (NativeSkillUsage, Boolean) -> NativeSkillUsage, send: suspend (NativeSkills, String, Boolean) -> Unit) {
        val active = client() ?: return
        val revision = bindingRevision
        _skills.update { state -> state.copy(skills = state.skills.map { if (it.name == skill.name) it.copy(usage = set(it.usage, value)) else it },
            selected = state.selected?.let { if (it.name == skill.name) it.copy(usage = set(it.usage, value)) else it }) }
        jobs.launch {
            val c = active.detached()
            try {
                send(NativeSkills(c), skill.name, value)
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                if (current(active, revision)) {
                    _skills.update { state -> state.copy(skills = state.skills.map { if (it.name == skill.name) it.copy(usage = set(it.usage, !value)) else it },
                        selected = state.selected?.let { if (it.name == skill.name) it.copy(usage = set(it.usage, !value)) else it }, error = appErrorText(e)) }
                    profileFailure(e)
                }
            } finally { c.closeNative() }
        }
    }
    fun pinSkill(skill: NativeSkill, pinned: Boolean) = toggleSkillUsage(skill, pinned, { usage, on -> usage.copy(pinned = on) }, { skills, name, on -> skills.pin(name, on) })
    fun lockSkill(skill: NativeSkill, locked: Boolean) = toggleSkillUsage(skill, locked, { usage, on -> usage.copy(locked = on) }, { skills, name, on -> skills.lock(name, on) })
    fun editMemory(target: String) {
        if (_memory.value.saving || target.isNotBlank() && client() == null) return
        val state = _memory.value
        val document = state.documents.firstOrNull { it.target == target }
        if (document != null) { memoryJob?.cancel(); memoryAt = 0L }
        // The quiet read is what this edit supersedes; its cancelled job must not leave its spinner over the draft.
        _memory.value = state.copy(loading = false, editing = document?.target.orEmpty(), draft = document?.content.orEmpty(), error = "", message = "")
        draftChanged()
        if (target.isBlank() && memoryAt == 0L) loadMemory(force = false)
    }
    fun memoryDraft(value: String) { _memory.update { it.copy(draft = value) }; draftChanged() }
    fun saveMemory() {
        val active = client() ?: return
        val revision = bindingRevision
        val state = _memory.value
        if (state.saving || state.scope != active.scope.key) return
        val document = state.documents.firstOrNull { it.target == state.editing } ?: return
        // The draft is the note the page draws while Hermes answers; a refusal puts the old note and the editor back.
        _memory.update { before -> before.copy(
            documents = before.documents.map { old -> if (old.target == document.target) old.copy(content = state.draft) else old },
            saving = true, error = "", message = "", editing = "", draft = "",
        ) }
        memoryJob = jobs.launch {
            val c = active.detached()
            try {
                authorizeProfile(active, c.scope.profile)
                if (!current(active, revision)) return@launch
                val result = c.nativeGet("/api/plugins/beacon/memory/documents", mapOf("profile" to c.auth.profile), method = "PUT", data = document.saveBody(state.draft))
                require(result.optBoolean("ok")) { "Memory save wasn't confirmed. Your draft is kept." }
                val saved = result.getJSONObject("document")
                val confirmed = NativeMemoryDocument(saved.getString("target"), saved.getString("content"), saved.getString("revision"), saved.getBoolean("enabled"), saved.getInt("limit"))
                require(confirmed.target == document.target) { "Saved memory does not match this document" }
                if (current(active, revision)) cacheAttempt { screens?.remove(c.scope, "settings:memory") }
                if (current(active, revision)) { memoryAt = System.currentTimeMillis(); _memory.update { it.copy(documents = it.documents.map { old -> if (old.target == confirmed.target) confirmed else old }, saving = false, editing = "", draft = "", message = "") }; draftChanged() }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { if (current(active, revision)) {
                _memory.update { now -> now.copy(
                    documents = now.documents.map { old -> if (old.target == document.target) old.copy(content = document.content) else old },
                    saving = false, error = refusalReason(e), message = "", editing = document.target, draft = state.draft,
                ) }
                profileFailure(e)
            } }
            finally { c.closeNative() }
        }
    }

    /** Warm non-mutating server summaries without replacing or cancelling the page the owner is reading. */
    internal suspend fun warmServer(active: BeaconClient, page: String) {
        val cache = screens ?: return
        if (global() !== active) return
        val key = when (page) {
            "Health" -> SERVER_HEALTH_KEY
            "Server updates" -> SERVER_UPDATE_KEY
            "Session checkpoints" -> SERVER_BACKUPS_KEY
            "Logs" -> "settings:logs:errors"
            else -> return
        }
        if (cache.exact(active.scope, key)?.let { startupReadFresh(it.at, System.currentTimeMillis()) } == true) return
        val c = active.detached()
        try {
            val q = mapOf("profile" to c.scope.profile)
            val data = when (page) {
                "Health" -> {
                    val status = c.nativeGet("/api/status", q)
                    val verdict = parseServerStatus(status, NativeServerState(), recentHermesError(c, q)).overall
                    json("status" to status.copy().put("overall", verdict))
                }
                "Server updates" -> c.nativeGet("/api/hermes/update/check", q + ("force" to "false"))
                "Session checkpoints" -> c.nativeGet("/api/ops/checkpoints", q)
                else -> json("count" to c.nativeGet("/api/logs", q + mapOf("file" to "errors", "lines" to "100")).getJSONArray("lines").length())
            }
            if (global() === active) {
                cache.set(active.scope, key, data)
                if (!_server.value.loading && page !in _server.value.answered) _server.update { savedServer(active.scope, it) }
            }
        } finally { c.closeNative() }
    }

    fun loadServer(page: String, force: Boolean = false) {
        // No client yet (the sign-in is still reconnecting): the page is waiting for its answer, not reporting an empty one.
        val active = global() ?: run { _server.update { it.copy(loading = true, error = "") }; return }
        bind(); serverJob?.cancel()
        _server.update { it.copy(loading = true, error = "", asked = true) }
        if (page == "Server updates" || page == "System") observeServerUpdate(active)
        serverJob = jobs.launch {
            val c = active.detached()
            try {
                val q = mapOf("profile" to c.auth.profile)
                if (page == "Server updates") {
                    val reuse = !force && _server.value.update != null && startupReadFresh(updateCheckedAt, System.currentTimeMillis())
                    val check = if (reuse) _server.value.update else c.nativeGet("/api/hermes/update/check", q + ("force" to force.toString()))
                    if (global() === active) {
                        _server.update { it.copy(update = check, loading = false, answered = it.answered + page) }
                        if (!reuse && check != null) { updateCheckedAt = System.currentTimeMillis(); keepServer(c.scope, SERVER_UPDATE_KEY, check) }
                    }
                    return@launch
                }
                val result = when (page) {
                    "Health", "System" -> {
                        val status = c.nativeGet("/api/status", q)
                        _beatLost.value = false
                        val recent = recentHermesError(c, q)
                        val health = parseServerStatus(status, _server.value, recent)
                        if (global() === active) keepServer(c.scope, SERVER_HEALTH_KEY, json("status" to status.copy().put("overall", health.overall)))
                        if (page == "System") {
                            if (global() === active) _server.update { current -> parseServerStatus(status, current, recent).copy(loading = true, answered = current.answered + "Health") }
                            val check = c.nativeGet("/api/hermes/update/check", q + ("force" to force.toString()))
                            if (global() === active) { updateCheckedAt = System.currentTimeMillis(); keepServer(c.scope, SERVER_UPDATE_KEY, check) }
                            _server.value.copy(update = check)
                        } else health
                    }
                    "Logs" -> {
                        val source = _server.value
                        val lines = c.nativeGet("/api/logs", q + serverLogQuery(source.logFile, source.logSearch, source.logLevel)).getJSONArray("lines").strings()
                        if (global() === active && source.logSearch.isBlank() && source.logLevel.isBlank()) keepServer(c.scope, "settings:logs:${source.logFile}", json("count" to lines.size))
                        source.copy(logs = lines, savedLogCount = null)
                    }
                    "Session checkpoints" -> {
                        val backups = c.nativeGet("/api/ops/checkpoints", q)
                        parseCheckpoints(backups, _server.value).also { if (global() === active) keepServer(c.scope, SERVER_BACKUPS_KEY, backups) }
                    }
                    else -> error("Unknown server page")
                }
                if (global() === active) {
                    if (page == "System") _server.update { it.copy(update = result.update, loading = false, answered = it.answered + page) }
                    else _server.value = result.copy(loading = false, answered = result.answered + page)
                    if (page == "Logs") readStrip(active, result.logFile, result.logLevel)
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { if (global() === active) _server.update { it.copy(loading = false, error = appErrorText(e)) } }
            finally { c.closeNative() }
        }
    }
    /** 384: the strip's history, read beside the page: a reload of the page neither waits for it nor cancels it. */
    private fun readStrip(active: BeaconClient, file: String, level: String) {
        val queried = logHistoryLevel(level)
        val key = "$file|$queried"
        if (key != historyKey) {
            historyJob?.cancel(); historyJob = null; historyKey = key
            historyTriedAt = histories[key]?.first ?: 0L
            histories[key]?.let { _logHistory.value = it.second }
        }
        val started = now()
        if (historyJob?.isActive == true || started - historyTriedAt < LogHistoryFreshMillis) return
        historyTriedAt = started
        val held = histories[key]
        historyJob = jobs.launch {
            val c = active.detached()
            try {
                val q = mapOf("profile" to c.auth.profile)
                val lines = withContext(Dispatchers.Default) {
                    readLogHistory(file, queried, { started }, held = held?.second?.lines.orEmpty(), heldAt = held?.first ?: 0L) { query ->
                        c.nativeGet("/api/logs", q + query).getJSONArray("lines").strings()
                    }
                }
                if (global() === active) LogHistory(file, queried, lines).let { histories[key] = started to it; _logHistory.value = it }
            } catch (e: CancellationException) { throw e }
            // The page's own read says what is wrong. A strip already shown stays; with none yet there is no row, never an empty
            // strip. Asked again in 30 s.
            catch (_: Exception) { if (global() === active && held == null) _logHistory.value = LogHistory(file, queried, null) }
            finally { c.closeNative() }
        }
    }
    /** 380: Hermes' status again for the open health page, quietly: no loading bar, and a failed try keeps what is shown. */
    fun refreshHealth() {
        val active = global() ?: return
        if (beatJob?.isActive == true || _server.value.loading) return
        beatJob = jobs.launch {
            val c = active.detached()
            try {
                val status = c.nativeGet("/api/status", mapOf("profile" to c.auth.profile))
                if (global() === active) { _beatLost.value = false; _server.update { if (it.loading) it else parseServerStatus(status, it, it.recentError) } }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { if (global() === active) _beatLost.value = true }
            finally { c.closeNative() }
        }
    }
    /** What Hermes' error log says just now (see [recentServerError]). Hermes' own health verdict is kept when the logs cannot be read: this only adds a warning. */
    private suspend fun recentHermesError(c: BeaconClient, q: Map<String, String>): String = try {
        readRecentServerError { query -> c.nativeGet("/api/logs", q + query).optJSONArray("lines")?.strings().orEmpty() }
    } catch (e: CancellationException) { throw e } catch (e: Exception) { "" }
    fun logFile(value: String) {
        val scope = global()?.scope ?: cachedScope()
        val count = scope?.let { screens?.exact(it, "settings:logs:$value")?.value?.optInt("count") }
        _server.update { it.copy(logFile = value, logs = emptyList(), savedLogCount = count, answered = if (count == null) it.answered - "Logs" else it.answered + "Logs") }
        loadServer("Logs")
    }
    fun logSearch(value: String) { _server.update { it.copy(logSearch = value) } }
    fun logLevel(value: String) {
        if (_server.value.logLevel == value) return
        _server.update { it.copy(logLevel = value, logs = emptyList(), savedLogCount = null, answered = it.answered - "Logs") }
        loadServer("Logs")
    }
    fun clearReviewedUpdate() {
        val c = global() ?: return
        if (!_server.value.canReviewUnknown) return
        updateJob?.cancel(); ++updateObservationRevision
        val host = updateKey(c)
        saved["server-update:$host:at"] = ""; saved["server-update:$host:id"] = ""
        _server.update { it.copy(requestedAt = "", requestedActionId = "", applying = false, updateStatusFresh = false, update = null, notice = "Checking the Hermes version…") }
        loadServer("Server updates", force = true)
    }
    fun applyServerUpdate() {
        val active = global() ?: return
        bind()
        // A confirmed tap counts even while the page is checking again: the apply path asks Hermes for its status before it posts.
        val ready = _server.value.copy(updateStatusFresh = true)
        if (!ready.canApply && !ready.canRetryUpdate) return
        updateJob?.cancel()
        observeServerUpdate(active, apply = true)
    }

    /** Idea 241: Update now stops waiting for the work Hermes named, through Hermes' own escalate on the same update. */
    fun updateNow() = settleWaitingUpdate(escalate = true)

    /** Idea 241: Cancel stops the update Hermes is waiting on, before it writes anything. */
    fun cancelWaitingUpdate() = settleWaitingUpdate(escalate = false)

    private fun settleWaitingUpdate(escalate: Boolean) {
        val active = global() ?: return
        val actionId = _server.value.action?.string("action_id").orEmpty()
        updateJob = jobs.launch {
            val c = active.detached()
            // Idea 241: the two buttons wait for Hermes' answer, so neither sends a second POST.
            _server.update { it.copy(settling = true) }
            try {
                if (escalate) c.nativeGet("/api/hermes/update", method = "POST", data = json("escalate" to true).apply { if (actionId.isNotBlank()) put("action_id", actionId) })
                else c.nativeGet("/api/hermes/update/cancel", method = "POST", data = json("action_id" to actionId))
                _server.update { it.withUpdateStatus(c.nativeUpdateStatus()) }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { if (global() === active) _server.update { it.copy(notice = appErrorText(e)) } }
            finally { c.closeNative(); if (global() === active) _server.update { it.copy(settling = false) } }
        }
    }

    /** The page/reconnect may resume observation, but never repeats the update POST. */
    fun resumeServerUpdate() {
        val active = global() ?: return
        bind()
        if (_server.value.requestedAt.isNotBlank() || _server.value.hostBusy || !_server.value.updateStatusFresh) observeServerUpdate(active)
    }

    private fun observeServerUpdate(active: BeaconClient, apply: Boolean = false) {
        if (updateJob?.isActive == true) return
        val revision = ++updateObservationRevision
        val host = updateKey(active)
        fun observing() = global() === active && updateObservationRevision == revision
        fun lost() { if (observing()) _server.update { it.copy(applying = false, updateStatusFresh = false, notice = "Waiting for Hermes to restart. Refresh to see if it finished.") } }
        _server.update { if (apply) it.copy(applying = true, updateStatusFresh = false, action = null, receipt = null, error = "")
            else it.copy(applying = false, updateStatusFresh = false) }
        updateJob = jobs.launch {
            val c = active.detached()
            try {
                val settled = withTimeoutOrNull(900_000L) {
                    if (apply) {
                        val before = c.nativeUpdateStatus()
                        if (!observing()) return@withTimeoutOrNull true
                        if (before.optBoolean("host_busy")) {
                            _server.update { it.withUpdateStatus(before) }
                        } else {
                            // This phone's own marker that it asked: the update is told apart by the action id Hermes answers with, not by a clock.
                            val baseline = java.time.Instant.now().toString()
                            saved["server-update:$host:at"] = baseline
                            saved["server-update:$host:id"] = ""
                            _server.update { it.copy(requestedAt = baseline, requestedActionId = "") }
                            if (!observing()) return@withTimeoutOrNull true
                            val response = c.nativeGet("/api/hermes/update", method = "POST", data = JSONObject())
                            if (!response.optBoolean("ok") || response.optBoolean("already_running")) {
                                saved["server-update:$host:at"] = ""; saved["server-update:$host:id"] = ""
                                if (!observing()) return@withTimeoutOrNull true
                                _server.update { it.copy(applying = false, updateStatusFresh = false, requestedAt = "", requestedActionId = "",
                                    error = if (response.optBoolean("already_running")) "" else response.string("message", response.string("error", "Hermes refused this update."))) }
                                if (!response.optBoolean("already_running")) return@withTimeoutOrNull true
                            } else {
                                val id = response.string("action_id")
                                require(id.isNotBlank()) { "Update action identity is missing" }
                                saved["server-update:$host:id"] = id
                                if (!observing()) return@withTimeoutOrNull true
                                _server.update { it.copy(requestedActionId = id) }
                            }
                        }
                    }
                    var failures = 0
                    repeat(450) {
                        if (!observing()) return@withTimeoutOrNull true
                        try {
                            val state = _server.value
                            val result = c.nativeUpdateStatus()
                            if (!observing()) return@withTimeoutOrNull true
                            _server.update { it.withUpdateStatus(result) }
                            failures = 0
                            if (!_server.value.applying && !_server.value.hostBusy) return@withTimeoutOrNull true
                        } catch (e: CancellationException) { throw e }
                        catch (_: Exception) { lost(); if (++failures >= 3) return@withTimeoutOrNull true }
                        delay(2000)
                    }
                    false
                }
                if (settled != true) lost()
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { lost() }
            finally { c.closeNative() }
        }
    }

    private fun botSummaries(response: JSONObject) = parseBotSummaries(response)
    fun loadBots(): Job? {
        val editor = client() ?: return null
        val active = global() ?: return null
        bind(); if (_bots.value.saving || _bots.value.editing) return null
        val revision = bindingRevision
        botJob?.cancel(); _bots.update { it.copy(loading = true, error = "") }
        botJob = jobs.launch {
            val c = active.detached()
            try {
                if (_bots.value.profiles.isEmpty()) cacheAttempt {
                    screens?.get(c.scope, "settings:bots")?.let { stored ->
                        val cached = botSummaries(stored.copy())
                        if (current(editor, revision) && global() === active && _bots.value.profiles.isEmpty()) _bots.update { it.copy(profiles = cached) }
                    }
                }
                val response = c.nativeGet("/api/plugins/beacon/admin/bots")
                val profiles = botSummaries(response)
                if (current(editor, revision) && global() === active) cacheAttempt { screens?.set(c.scope, "settings:bots", response) }
                if (current(editor, revision) && global() === active) _bots.update { it.copy(profiles = profiles, loading = false) }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { if (current(editor, revision) && global() === active) _bots.update { it.copy(loading = false, error = appErrorText(e)) } }
            finally { c.closeNative() }
        }
        return botJob
    }
    /** A bot from Hermes' own routes: its row in the profile list and its instructions. */
    private suspend fun nativeBot(c: BeaconClient, profile: String): NativeBot {
        val row = c.nativeGet("/api/profiles").rows("profiles").firstOrNull { it.string("name") == profile } ?: throw ApiFailure(404, "Bot not found")
        return NativeBot.fromNative(row, c.nativeGet("/api/profiles/$profile/soul").string("content"))
    }
    fun openBot(profile: String, preview: NativeBot? = null): Job? {
        val active = client() ?: return null
        val revision = bindingRevision
        if (_bots.value.saving || _bots.value.profiles.none { it.profile == profile }) return null
        botJob?.cancel()
        val keeping = _bots.value.selected?.takeIf { it.profile == profile }
        _bots.update { it.copy(loading = true, selected = keeping ?: preview, editing = false, error = "", notice = "", unconfirmedModel = null) }
        if (keeping == null) _botModels.value = emptyList()
        botJob = jobs.launch {
            val c = active.detached()
            try {
                authorizeProfile(active, profile)
                if (!current(active, revision)) return@launch
                c.bindProfile(profile)
                val bot = nativeBot(c, profile)
                if (current(active, revision)) {
                    _bots.update { it.copy(selected = bot) }
                    cacheAttempt { screens?.set(c.scope, profileBotCacheKey(profile), botCacheValue(bot)) }
                }
                val path = dev.hermes.android.data.MODEL_CATALOG_PATH
                val options = if (loadModelCatalog != null) {
                    loadModelCatalog.invoke(profile).join()
                    screens?.sameRequest(c.scope, path)?.value
                } else c.get(path)
                val choices = options?.rows("groups").orEmpty().flatMap { group -> group.rows("models").map { group.string("provider_id") to it.string("id") } }.distinct()
                if (current(active, revision) && _bots.value.selected?.profile == profile) { _botModels.value = choices; _bots.update { it.copy(loading = false) } }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { if (current(active, revision)) { _bots.update { it.copy(loading = false, error = appErrorText(e)) }; profileFailure(e) } }
            finally { c.closeNative() }
        }
        return botJob
    }
    /** Hermes confirmed a new [description] or instructions ([soul]) for [profile]: the open profile shows it without a reload. */
    fun botEdited(profile: String, description: String? = null, soul: String? = null) {
        _bots.update { state -> state.selected?.takeIf { it.profile == profile }?.let { bot ->
            state.copy(selected = bot.copy(description = description ?: bot.description, soul = soul ?: bot.soul)) } ?: state }
    }
    fun closeBot() { if (!_bots.value.saving) { botJob?.cancel(); _bots.update { it.copy(selected = null, editing = false, loading = false, unconfirmedModel = null) }; draftChanged() } }
    fun editBot(editing: Boolean) { if (!_bots.value.saving && (!editing || _bots.value.selected != null)) { _bots.update { it.copy(editing = editing, draftProvider = it.selected?.provider.orEmpty(), draftModel = it.selected?.model.orEmpty(), error = "") }; draftChanged() } }
    fun botDraft(provider: String, model: String) { _bots.update { it.copy(draftProvider = provider, draftModel = model) }; draftChanged() }
    /** E1: a model pick in the profile sheet is the save; the existing PUT /api/profiles/{name}/model still owns the write. */
    fun pickBotModel(provider: String, model: String) {
        val state = _bots.value
        val bot = state.selected ?: return
        if (state.saving || (provider == bot.provider && model == bot.model)) return
        botDraft(provider, model)
        saveBot()
    }
    fun saveBot() {
        val active = client() ?: return
        val revision = bindingRevision
        val state = _bots.value; val bot = state.selected ?: return
        if (state.saving) return
        botJob?.cancel()
        _bots.update { it.copy(saving = true, loading = false, error = "") }
        botJob = jobs.launch {
            val c = active.detached()
            try {
                authorizeProfile(active, bot.profile)
                if (!current(active, revision)) return@launch
                c.bindProfile(bot.profile)
                // Hermes' PUT is last writer wins, so the phone looks first: a draft made from a model that changed since (on the computer, or before a restart) is not saved over it.
                val now = storedModel(c, bot.profile)
                // The base is a pair this phone wrote and could not read back: Hermes may have stored it normalised, so what it holds now is the base (the owner's own change, not another's).
                val base = modelSaveBase(state.unconfirmedModel, bot, now)
                if (now != base) {
                    if (current(active, revision)) { _bots.update { withModelChangedElsewhere(it, bot, now) }; draftChanged() }
                    return@launch
                }
                // Hermes' own PUT /api/profiles/{name}/model. Its answer echoes the strings it was sent, but what it stores went through its own normalisation (alias, vendor
                // prefix, dot or dash form), so the stored pair is read back the way the check before the write reads it and that is what is shown: the next Save then
                // compares against what Hermes holds and meets no false "changed elsewhere". A blank stored model is not a confirmed save.
                val response = c.nativeGet("/api/profiles/${bot.profile}/model", method = "PUT", data = bot.saveModel(state.draftProvider, state.draftModel))
                require(response.optBoolean("ok") && response.string("model").isNotBlank()) { "Bot save was not confirmed" }
                // The write worked. If only the read-back fails (a network blip) that is no error: the typed pair is shown as saved, said honestly as not confirmed yet.
                val stored = try { storedModel(c, bot.profile) } catch (e: CancellationException) { throw e } catch (_: Exception) { null }
                require(stored == null || stored.second.isNotBlank()) { "Bot save was not confirmed" }
                val confirmed = if (stored != null) bot.copy(provider = stored.first, model = stored.second) else bot.copy(provider = state.draftProvider, model = state.draftModel)
                if (current(active, revision)) {
                    _bots.update { it.copy(selected = confirmed, saving = false, editing = false, unconfirmedModel = if (stored == null) Triple(confirmed.profile, confirmed.provider, confirmed.model) else null,
                        notice = if (stored == null) MODEL_SAVED_UNCONFIRMED else "") }
                    cacheAttempt { screens?.set(c.scope, profileBotCacheKey(bot.profile), botCacheValue(confirmed)) }
                    draftChanged()
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { if (current(active, revision)) { _bots.update { it.copy(saving = false, error = appErrorText(e)) }; profileFailure(e) } }
            finally { c.closeNative() }
        }
    }
}
