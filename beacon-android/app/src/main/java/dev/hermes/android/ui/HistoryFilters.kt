package dev.hermes.android.ui

import dev.hermes.android.Message
import dev.hermes.android.headline
import dev.hermes.android.core.Scope
import dev.hermes.android.core.automaticTurnText
import dev.hermes.android.core.copy
import dev.hermes.android.core.hermesPromptLine
import dev.hermes.android.core.rows
import dev.hermes.android.core.string
import dev.hermes.android.core.sessionRowId
import dev.hermes.android.core.sessionRowKey
import dev.hermes.android.core.shallowCopy
import dev.hermes.android.data.BEACON_THREAD_SOURCE
import dev.hermes.android.data.THREAD_SOURCES
import dev.hermes.android.data.boundedHistorySnippet
import dev.hermes.android.data.foldSearchText
import dev.hermes.android.data.historyMarkedWords
import dev.hermes.android.data.historySearchTerms
import dev.hermes.android.data.SearchText
import dev.hermes.android.data.HistoryWhitespace
import dev.hermes.android.data.ProjectionCache
import dev.hermes.android.data.displayedNativeHistoryStamp
import dev.hermes.android.data.failureWords
import dev.hermes.android.data.looksLikeScheduleNotice
import dev.hermes.android.data.nativeSessionFlag
import dev.hermes.android.data.scheduleFailure
import dev.hermes.android.data.validNativeProfile
import kotlinx.coroutines.CancellationException
import org.json.JSONArray
import org.json.JSONObject
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone
import java.time.ZoneId

// Threads and drawer filters follow Hermes Relay's SessionDrawer (All/Threads/Pinned/Archive lanes,
// source visibility, ordering) and ThreadGlyph (MIT; see licenses/Hermes-Relay-MIT.txt). Relay marks
// its threads with its own `phone` platform; Beacon threads are native chats created with
// BEACON_THREAD_SOURCE, and the owner's Relay threads show in the same lane.

internal enum class HistoryView { All, Threads, Pinned }

/** Drawer ordering; Hermes orders `recent`/`created` natively, titles are sorted on the phone. */
internal enum class HistoryOrder(val key: String, val label: String) {
    Recent("recent", "Recent activity"), Created("created", "Newest first"), Title("title", "A–Z");
    companion object { fun of(key: String) = entries.firstOrNull { it.key == key } ?: Recent }
}

internal fun isThreadSource(source: String?): Boolean = source?.trim()?.lowercase(Locale.ROOT) in THREAD_SOURCES
internal fun historyRowKey(row: JSONObject, currentProfile: String = ""): String = sessionRowKey(row, currentProfile)

/** Loaded titles answer each keystroke; only results for that exact query may supplement them. */
internal fun historySearchRows(loaded: List<JSONObject>, query: String, serverMatches: List<JSONObject>? = null, currentProfile: String = ""): List<JSONObject> {
    val term = query.trim()
    if (term.isEmpty()) return loaded
    val local = loaded.filter { it.string("title").contains(term, ignoreCase = true) }
    if (serverMatches.isNullOrEmpty()) return local
    val merged = LinkedHashMap<String, JSONObject>()
    local.forEach { merged[historyRowKey(it, currentProfile)] = it }
    serverMatches.forEach { match ->
        val key = historyRowKey(match, currentProfile)
        val existing = merged[key]
        if (existing == null) merged[key] = match
        else match.string("snippet").takeIf(String::isNotBlank)?.let { snippet ->
            merged[key] = existing.shallowCopy().put("snippet", snippet).put("schedule_failure_line", match.opt("schedule_failure_line"))
                .put("schedule_failure_name", match.opt("schedule_failure_name"))
        }
    }
    return merged.values.toList()
}

/** A message match under the query shows Hermes' sanitized snippet; title matches keep their ordinary preview. */
internal fun historySearchPreview(row: JSONObject, query: String, fallback: String, translate: (String) -> String = { it }): String {
    if (query.isBlank()) return fallback
    row.string("schedule_failure_line").takeIf(String::isNotBlank)?.let {
        val name = row.string("schedule_failure_name")
        val line = translate(it)
        return if (name.isEmpty()) line else "$name: $line"
    }
    val cron = row.string("kind") == "cron_delivery" || row.string("display_kind") == "cron_delivery"
    return historySnippetText(row.string("snippet"), cron, translate).ifBlank { fallback }
}

internal fun historySnippetText(snippet: String, cronDelivery: Boolean = false, translate: (String) -> String): String {
    // A failed schedule's notice is read whole: cut around the match it would no longer be told for what it is.
    val notice = cronDelivery && looksLikeScheduleNotice(previewCronBody(snippet))
    return plainChatPreview((if (notice) snippet else boundedHistorySnippet(snippet)).replace(">>>", "").replace("<<<", ""), translate, cronDelivery)
}

internal fun historySnippetWords(snippet: String, query: String): List<String> =
    historyMarkedWords(boundedHistorySnippet(snippet)).ifEmpty { historySearchTerms(query) }.distinct()

/** Readable names for Hermes session sources; an unknown platform keeps its own name. */
internal fun historySourceLabel(source: String): String = when (source.trim().lowercase(Locale.ROOT)) {
    "android" -> "Beacon"
    // Thread sources are never offered as a filter (historySources drops them); this label only sorts and is listed.
    BEACON_THREAD_SOURCE -> "Beacon threads"
    "phone" -> "Older phone threads"
    "webui" -> "Web"
    "desktop" -> "Desktop"
    "tui" -> "Terminal"
    "cli" -> "Command line"
    "api_server" -> "API"
    "sms" -> "SMS"
    "whatsapp" -> "WhatsApp"
    "whatsapp_cloud" -> "WhatsApp Cloud"
    "google_chat" -> "Google Chat"
    "irc" -> "IRC"
    "line" -> "LINE"
    "simplex" -> "SimpleX"
    "ntfy" -> "ntfy"
    "a2a" -> "A2A"
    "bot_room" -> "Shared spaces"
    "subagent" -> "Helper chats"
    "oneshot" -> "One-off runs"
    else -> source.trim().replace('_', ' ').replaceFirstChar { it.titlecase(Locale.ROOT) }
}

/**
 * The sources whose answers Hermes also sends out: Desktop's messaging list (apps/desktop/src/lib/session-source.ts) and the gateway's other
 * messaging platforms (gateway/config.py, plugins/platforms). Not the API, which gets nothing back (gateway/session_route_recovery.py).
 */
internal val MESSENGER_SOURCES = setOf(
    "telegram", "discord", "slack", "mattermost", "matrix", "signal", "whatsapp", "bluebubbles", "photon",
    "homeassistant", "email", "sms", "webhook", "weixin", "wecom", "qqbot", "yuanbao", "dingtalk", "feishu",
    "whatsapp_cloud", "teams", "google_chat", "line", "irc", "simplex", "ntfy", "buzz", "raft", "a2a",
)

internal fun isMessengerSource(source: String): Boolean = source.trim().lowercase(Locale.ROOT) in MESSENGER_SOURCES

/** The fixed texts History shows through variables: its view tabs, orders and source names. */
internal val HistoryStrings = listOf("All", "Unread", "Pinned", "Threads", "Jobs", "Archived", "All profiles", "Today", "Yesterday", "This week", "Earlier",
    "Pin a recent chat.") + HistoryOrder.entries.map(HistoryOrder::label) +
    listOf("android", BEACON_THREAD_SOURCE, "phone", "webui", "desktop", "tui", "cli", "api_server", "bot_room", "subagent", "oneshot").map(::historySourceLabel)

/** Sources offered in the filter: those listed now plus any the user has hidden (they are no longer listed). */
internal fun historySources(rows: List<JSONObject>, hidden: Set<String>): List<String> =
    (rows.map { it.string("source").trim().lowercase(Locale.ROOT) }.filter(String::isNotBlank) + hidden)
        .filterNot { it == "cron" || isThreadSource(it) }.distinct().sortedBy { historySourceLabel(it).lowercase(Locale.ROOT) }

/** A profile id as the list compares it: Hermes ids are matched without case or stray spaces. */
internal fun historyProfileKey(profile: String): String = profile.trim().lowercase(Locale.ROOT)

/**
 * Whether a listed row is the chat saved as [chatId]. Hermes lists a chat it compressed under the id of its newest session and names the first one
 * in `_lineage_root_id` and every one in `_lineage_ids`, so the Beacon chat is found by any of them and never shows up as a second chat.
 */
internal fun rowIsChat(row: JSONObject, chatId: String): Boolean {
    if (chatId.isNotBlank()) eachChatId(row) { if (it == chatId) return true }
    return false
}

private inline fun eachChatId(row: JSONObject, visit: (String) -> Unit) {
    visit(sessionRowId(row))
    visit(row.string("_lineage_root_id"))
    val ids = row.optJSONArray("_lineage_ids") ?: return
    for (index in 0 until ids.length()) visit(ids.optString(index))
}

/** As with firstOrNull { rowIsChat(...) }, a newer listed row wins over a later exact id. */
internal fun listedChatsById(rows: List<JSONObject>): Map<String, JSONObject> = buildMap {
    for (row in rows) eachChatId(row) { id -> if (id.isNotBlank()) putIfAbsent(id, row) }
}

/** The one listed row for [chatId] inside [profile], including its compression lineage. */
internal fun openRowForChat(rows: List<JSONObject>, chatId: String, profile: String): JSONObject? =
    rows.firstOrNull { rowIsChat(it, chatId) && historyProfileKey(it.string("profile", profile)) == historyProfileKey(profile) }

/** Whether a call saved under [conversationId] belongs to [chatId]'s chat; [openRow] adds the earlier compression ids. */
internal fun callIsInChat(conversationId: String, chatId: String, openRow: JSONObject?): Boolean =
    conversationId.isNotBlank() && chatId.isNotBlank() &&
        (conversationId == chatId || openRow != null && rowIsChat(openRow, conversationId))

/**
 * The assistant's own session: the row whose session id is [assistantSessionId] inside the assistant's profile. A row with no
 * profile belongs to the profile the list is loaded for ([currentProfile]), and ids differing only in case or spacing are one
 * profile, so the session never shows as an ordinary chat next to Beacon's card.
 */
internal fun isAssistantSessionRow(row: JSONObject, currentProfile: String, assistantProfile: String, assistantSessionId: String): Boolean {
    if (assistantSessionId.isBlank() || !rowIsChat(row, assistantSessionId)) return false
    val rowProfile = historyProfileKey(row.string("profile").ifBlank { currentProfile })
    return rowProfile == historyProfileKey(assistantProfile.ifBlank { currentProfile })
}

/**
 * Item 434 (owner, 15 Dec 2026; Images #8/#9): whether opening [id] opens the assistant's own chat, so it lands on the Beacon tab
 * from anywhere — History, a search hit, a push or a link, or the end of a call — and never heads itself with Hermes' auto title.
 * [assistantSessionId] is the handle this profile keeps for that chat; Hermes lists a compressed chat under the id of its newest
 * session and names the first one in `_lineage_root_id`, so the listed [rows] say when [id] and the handle are the same chat.
 */
internal fun opensAssistantChat(id: String, assistantSessionId: String, rows: List<JSONObject>, assistantProfile: String = "", currentProfile: String = ""): Boolean {
    if (id.isBlank() || assistantSessionId.isBlank()) return false
    if (id == assistantSessionId) return true
    val wanted = historyProfileKey(assistantProfile.ifBlank { currentProfile })
    return rows.any { rowIsChat(it, assistantSessionId) && rowIsChat(it, id) &&
        (wanted.isBlank() || historyProfileKey(it.string("profile").ifBlank { currentProfile }) == wanted) }
}

/** The rows a view shows, in the chosen order (pinned first, as Relay does). */
internal fun historyRows(rows: List<JSONObject>, view: HistoryView, order: HistoryOrder, currentProfile: String = "", assistantProfile: String = "", assistantSessionId: String = ""): List<JSONObject> {
    val visible = rows.filterNot { isAssistantSessionRow(it, currentProfile, assistantProfile, assistantSessionId) }
    val shown = when (view) {
        HistoryView.All -> visible
        HistoryView.Threads -> visible.filter { isThreadSource(it.string("source")) }
        HistoryView.Pinned -> visible.filter { nativeSessionFlag(it, "pinned") }
    }
    // Pinned chats stay on top in every order (as in Telegram); the sort is stable, so the rest keep Hermes' order.
    return if (order == HistoryOrder.Title) shown.sortedWith(compareByDescending<JSONObject> { nativeSessionFlag(it, "pinned") }.thenBy { it.string("title").lowercase(Locale.ROOT) }) else shown.sortedByDescending { nativeSessionFlag(it, "pinned") }
}

/** Up to [limit] unpinned chats for an empty Pinned tab, newest activity first. */
internal fun pinnedChatSuggestions(rows: List<JSONObject>, limit: Int = 3): List<JSONObject> =
    rows.filterNot { nativeSessionFlag(it, "pinned") || it.optBoolean("_local_deleted") }
        .sortedByDescending(::rowActivityMillis).take(limit.coerceAtLeast(0))

private val historyWordMarks = setOf(CharCategory.NON_SPACING_MARK, CharCategory.COMBINING_SPACING_MARK, CharCategory.ENCLOSING_MARK)

/** With [whole], one- or two-letter words in scripts that use spaces must stand alone. */
internal fun historyMatchRanges(text: String, query: String, whole: Boolean = false): List<IntRange> =
    historyMatchRanges(SearchText(text), foldSearchText(query.trim()), whole)

internal fun historyMatchRanges(text: SearchText, needle: String, whole: Boolean): List<IntRange> {
    val alone = whole && needle.length < 3 && needle.all { it < '\u2E80' }
    fun isWordAt(index: Int): Boolean = text.original.getOrNull(index)?.let {
        it.isLetterOrDigit() || it.category in historyWordMarks
    } == true
    if (needle.isEmpty()) return emptyList()
    return text.ranges(listOf(needle)).filter { !alone || !isWordAt(it.first - 1) && !isWordAt(it.last + 1) }
}

/** Replace only [profile]'s rows after a per-profile retry, keeping every other profile in place. */
internal fun mergeHistoryProfileRows(
    existing: List<JSONObject>,
    profile: String,
    refreshed: List<JSONObject>,
    currentProfile: String = "",
): List<JSONObject> {
    val target = historyProfileKey(profile)
    fun of(row: JSONObject) = historyProfileKey(row.string("profile", currentProfile))
    val first = existing.indexOfFirst { of(it) == target }
    val before = if (first < 0) existing.size else existing.take(first).count { of(it) != target }
    val others = existing.filterNot { of(it) == target }
    return others.toMutableList().apply { addAll(before.coerceIn(0, size), refreshed) }
}

internal fun historyUnreadableAfterRetry(unreadable: List<String>, profile: String, succeeded: Boolean): List<String> =
    if (succeeded) unreadable.filterNot { it == profile } else (unreadable + profile).distinct()

/** Put one row back at its old place, without duplicating it when a refresh already restored it. */
internal fun historyRowsWithRestored(rows: List<JSONObject>, restored: JSONObject, index: Int, profile: String): List<JSONObject> {
    val key = historyRowKey(restored, profile)
    if (rows.any { historyRowKey(it, profile) == key }) return rows
    return rows.toMutableList().apply { add(index.coerceIn(0, size), restored.copy()) }
}

internal data class HistoryDayLayout(val pinned: List<JSONObject>, val groups: List<HistoryDayGroup>)

/** Recent activity keeps pinned chats above the date groups; the other orders stay flat. */
internal fun historyDayLayout(
    rows: List<JSONObject>,
    order: HistoryOrder,
    nowMillis: Long,
    zone: ZoneId = ZoneId.systemDefault(),
): HistoryDayLayout {
    if (!historyDaySectionsShown(order)) return HistoryDayLayout(emptyList(), emptyList())
    val pinned = rows.filter { nativeSessionFlag(it, "pinned") }
    return HistoryDayLayout(pinned, historyDayGroups(rows.filterNot { nativeSessionFlag(it, "pinned") }, order, nowMillis, zone))
}

/** Hermes rejects a duplicate title (the first-turn title is then dropped), so a repeated thread name gets a number. */
internal fun uniqueThreadTitle(name: String, existing: Collection<String>): String {
    val base = name.trim().replace(HistoryWhitespace, " ").take(100)
    val taken = existing.map { it.trim().lowercase(Locale.ROOT) }.toSet()
    if (base.lowercase(Locale.ROOT) !in taken) return base
    return generateSequence(2) { it + 1 }.map { "$base $it" }.first { it.lowercase(Locale.ROOT) !in taken }
}

/** A thread's Hermes title: the optional emoji, a space, then the name. Nothing else is stored. */
internal fun threadTitle(emoji: String, name: String): String = listOf(emoji.trim(), name.trim()).filter(String::isNotEmpty).joinToString(" ")

private fun emojiOf(vararg codePoints: Int) = String(codePoints, 0, codePoints.size)

/** The icons New thread offers; the owner can also type any emoji at the start of the name. */
internal val threadEmojis: List<String> = listOf(
    emojiOf(0x1F4F0), emojiOf(0x1F512), emojiOf(0x1F4C8), emojiOf(0x1F4A1), emojiOf(0x1F9EA), emojiOf(0x2708, 0xFE0F),
    emojiOf(0x1F3E0), emojiOf(0x1F4DA), emojiOf(0x1F3A7), emojiOf(0x1F4BC), emojiOf(0x1F6E0, 0xFE0F), emojiOf(0x1F30D),
)

private fun emojiStart(codePoint: Int) = codePoint in 0x1F000..0x1FAFF || codePoint in 0x2600..0x27BF || codePoint in 0x2B00..0x2BFF || codePoint in 0x2300..0x23FF || codePoint == 0x00A9 || codePoint == 0x00AE

/** The emoji a title starts with (a whole cluster such as a flag or a variation form), or null. */
internal fun leadingEmoji(title: String): String? {
    val text = title.trimStart()
    if (text.isEmpty() || !emojiStart(text.codePointAt(0))) return null
    val boundaries = java.text.BreakIterator.getCharacterInstance().also { it.setText(text) }
    return text.substring(0, boundaries.next().coerceAtLeast(Character.charCount(text.codePointAt(0))))
}

/** The title without the emoji its avatar already shows; a title that is only an emoji stays whole. */
internal fun plainTitle(title: String): String {
    val emoji = leadingEmoji(title) ?: return title
    return title.trimStart().removePrefix(emoji).trimStart().ifBlank { title }
}

/** What a chat's avatar shows: its emoji, else the title's initial on a colour that depends only on the chat id. */
internal data class ChatAvatarSpec(val emoji: String?, val initial: String, val color: Long)

// Darker than Telegram's name colours so the white initial reads (at least 4.5:1).
internal val avatarPalette = longArrayOf(0xFFB23C45, 0xFFB0611A, 0xFF6A58C2, 0xFF2F7F32, 0xFF1B8289, 0xFF2D6FB5, 0xFFB0407A)

internal fun chatAvatarSpec(title: String, id: String): ChatAvatarSpec {
    var initial = if (title.isBlank()) "" else "#"
    var index = 0
    val text = title.trim()
    while (index < text.length) {
        val codePoint = text.codePointAt(index)
        if (Character.isLetterOrDigit(codePoint)) { initial = String(Character.toChars(codePoint)).uppercase(Locale.ROOT); break }
        index += Character.charCount(codePoint)
    }
    val seed = id.ifBlank { title }
    return ChatAvatarSpec(leadingEmoji(title), initial, avatarPalette[Math.floorMod(seed.hashCode(), avatarPalette.size)])
}

// The unread mark and its "Unread reply" wording follow Hermes Relay's SessionDrawer and ChatUnreadStore (MIT; see licenses/Hermes-Relay-MIT.txt):
// local read receipts only, nothing sent to Hermes. Relay records a receipt per finished turn; Beacon keeps a seen watermark per chat, so a
// scheduled post or a reply that finished while the owner was elsewhere counts as well.

/** What the chat list keeps about a chat on this phone: its latest line, who wrote it (user, assistant, or event for Hermes' own automatic turn), and when the owner last looked (epoch ms). */
internal data class ChatGlance(val seen: Long = 0L, val preview: String = "", val role: String = "", val at: Long = 0L)

/** Glances of the signed-in [account] (its scope key without profile or chat), keyed like History rows ("profile:id"). [base] is, per profile, the newest activity its first full list already showed. */
internal data class ChatGlances(val account: String = "", val base: Map<String, Long> = emptyMap(), val rows: Map<String, ChatGlance> = emptyMap()) {
    /** The chat was looked at up to [seen]; a blank [preview] keeps the line that was known. Returns this when nothing changed. */
    fun viewed(profile: String, id: String, preview: String, role: String, at: Long, seen: Long): ChatGlances {
        val key = "$profile:$id"
        val old = rows[key]
        val line = preview.takeIf { it.isNotBlank() }
        val next = ChatGlance(maxOf(old?.seen ?: 0L, seen), line ?: old?.preview.orEmpty(), if (line != null) role else old?.role.orEmpty(), if (line != null) at else old?.at ?: 0L)
        return if (next == old) this else copy(rows = rows + (key to next))
    }
    fun withBase(profile: String, millis: Long): ChatGlances = if (profile in base) this else copy(base = base + (profile to millis))
    /** Stored values fill in what this run has not set. */
    fun merged(stored: ChatGlances) = copy(base = stored.base + base, rows = stored.rows + rows)
    /** Row 467: a renamed profile's rows under its new name; a [late] one keeps what the new name has since. */
    fun renamed(old: String, new: String, late: Boolean = false) = copy(
        base = base.filterKeys { it != new }.mapKeys { (name, _) -> if (name == old) new else name } + base.filterKeys { late && it == new },
        rows = rows.filterKeys { !it.startsWith("$new:") }.mapKeys { (key, _) -> if (key.startsWith("$old:")) new + key.removePrefix(old) else key } + rows.filterKeys { late && it.startsWith("$new:") })
}

/** Concurrent notice and screen writes preserve the furthest read watermark. */
internal fun ChatGlances.withStoredReadMarks(profile: String, stored: ChatGlances?): ChatGlances {
    var result = this
    stored?.rows?.forEach { (key, glance) ->
        if (key.startsWith("$profile:") && glance.seen > (result.rows[key]?.seen ?: 0L))
            result = result.viewed(profile, key.removePrefix("$profile:"), "", "", 0L, glance.seen)
    }
    return result
}

/** [glances] with the newest line read for a chat; a blank line, or one older than the line already stored, changes nothing. Read marks stay as they are. */
internal fun withPrefetchedPreview(glances: ChatGlances, profile: String, id: String, line: String, role: String, at: Long): ChatGlances {
    val old = glances.rows["$profile:$id"]
    if (line.isBlank() || old != null && old.preview.isNotBlank() && old.at > at) return glances
    return glances.viewed(profile, id, line, role, at, seen = 0L)
}

/** One guarded write for notification previews and read marks: it rechecks the account inside the edit and never regresses a newer answer. */
internal suspend fun ProjectionCache.Edit.writeNotificationGlance(
    scope: Scope, session: String, preview: String, role: String, at: Long, seen: Long = 0L, current: suspend () -> Boolean,
) {
    if (!current()) throw CancellationException("Sign-in changed")
    val profileScope = scope.copy(session = "")
    val stored = read(profileScope, "chat-glances")?.let { decodeGlances(scope.profile, it) } ?: ChatGlances()
    val updated = withPrefetchedPreview(stored, scope.profile, session, preview.take(GLANCE_PREVIEW_MAX), role, at)
        .viewed(scope.profile, session, "", "", 0L, seen)
    val account = scope.copy(profile = "", session = "")
    val profiles = decodeGlanceProfiles(read(account, GLANCE_PROFILES_KIND))
    if (scope.profile !in profiles) write(account, GLANCE_PROFILES_KIND, glanceProfilesJson(profiles + scope.profile), protected = true)
    write(profileScope, "chat-glances", updated.encodeFor(scope.profile), protected = true)
    if (!current()) throw CancellationException("Sign-in changed")
}

internal const val GLANCE_ROWS_MAX = 300
internal const val GLANCE_PREVIEW_MAX = 140

/** One profile's part of the glances, as its encrypted row stores it. */
internal fun ChatGlances.encodeFor(profile: String): String {
    val prefix = "$profile:"
    val stored = JSONObject()
    rows.entries.filter { it.key.startsWith(prefix) }.sortedByDescending { maxOf(it.value.seen, it.value.at) }.take(GLANCE_ROWS_MAX).forEach { (key, glance) ->
        stored.put(key.removePrefix(prefix), JSONObject().put("s", glance.seen).put("p", glance.preview).put("r", glance.role).put("a", glance.at))
    }
    return JSONObject().put("has_base", profile in base).put("base", base[profile] ?: 0L).put("rows", stored).toString()
}

/** Null for anything unreadable: a bad row is the same as no row. */
internal fun decodeGlances(profile: String, text: String): ChatGlances? = try {
    val root = JSONObject(text)
    val stored = root.optJSONObject("rows") ?: JSONObject()
    val parsed = LinkedHashMap<String, ChatGlance>()
    stored.keys().forEach { id ->
        val row = stored.optJSONObject(id)
        if (row != null && id.isNotBlank() && parsed.size < GLANCE_ROWS_MAX)
            parsed["$profile:$id"] = ChatGlance(row.optLong("s").coerceAtLeast(0L), row.optString("p").take(GLANCE_PREVIEW_MAX), row.optString("r").takeIf { it == "user" || it == "assistant" || it == "event" }.orEmpty(), row.optLong("a").coerceAtLeast(0L))
    }
    ChatGlances(base = if (root.optBoolean("has_base")) mapOf(profile to root.optLong("base").coerceAtLeast(0L)) else emptyMap(), rows = parsed)
} catch (_: Exception) { null }

/** The account's own row names every profile whose previews are on this phone, so a sign-out never depends on what is in memory. */
internal const val GLANCE_PROFILES_KIND = "chat-glance-profiles"

internal fun glanceProfilesJson(profiles: Collection<String>): String = JSONArray(profiles.filter(String::isNotBlank).distinct()).toString()

/** No row or an unreadable one names no profile. */
internal fun decodeGlanceProfiles(text: String?): List<String> = try {
    JSONArray(text.orEmpty()).let { names -> (0 until names.length()).map { names.optString(it) }.filter(String::isNotBlank) }
} catch (_: Exception) { emptyList() }

/** Every profile of [scope]'s account whose previews a sign-out deletes: those opened in this run, those the profile list or the account row names, and the active one. */
internal fun glanceProfilesToForget(scope: Scope, opened: Collection<Scope>, listed: Collection<String>, recorded: Collection<String>): List<Scope> {
    val account = scope.copy(profile = "", session = "").key
    return (opened.filter { it.copy(profile = "", session = "").key == account } + (listed + recorded).filter(String::isNotBlank).map { scope.copy(profile = it, session = "") } + scope.copy(session = ""))
        .distinctBy { it.key }
}

private const val PLAUSIBLE_AFTER_MS = 946_684_800_000L // 2000-01-01; earlier values are not real times
private const val GLANCE_SKEW_MS = 2_000L

/** A History row's latest activity in epoch ms (Hermes `last_active`, else `started_at`); 0 when it has none. */
internal fun rowActivityMillis(row: JSONObject): Long {
    val started = row.optDouble("started_at", 0.0)
    val last = row.optDouble("last_active", 0.0)
    // A thread row exists as soon as the thread does; its start is not a message. An empty thread has no unread news and no time.
    if (row.has("message_count") && row.optInt("message_count") <= 0 && last <= started) return 0L
    return plausibleMillis(maxOf(last, started))
}

/**
 * How far a look at the open chat reaches: its [row]'s time, null while [drawn] does not hold what the row counts: the list can know of a reply before the chat does.
 * Hermes moves a chat's time also without a message; the same count is no news. Only Hermes' own figures compare, so a chat without them counts as read.
 */
internal fun rowTimeDrawn(row: JSONObject, drawn: JSONObject): Long? = rowActivityMillis(row).takeUnless { time ->
    val (count, active) = displayedNativeHistoryStamp(drawn) ?: return@takeUnless false
    row.has("message_count") && row.string("message_count") != count && time > plausibleMillis(active.toDoubleOrNull() ?: 0.0)
}

/** A row's time for the Recent day sections: its latest activity, or a thread's start when it has no messages yet; 0 only when both are missing. */
internal fun rowGroupingMillis(row: JSONObject): Long = plausibleMillis(maxOf(row.optDouble("last_active", 0.0), row.optDouble("started_at", 0.0)))
internal fun plausibleMillis(seconds: Double): Long = if (!seconds.isFinite()) 0L else epochMillis(seconds.toLong()).takeIf { it >= PLAUSIBLE_AFTER_MS } ?: 0L

/**
 * New since the owner last looked: activity after what this phone saw (a chat it never opened counts against [baselineMs], so a
 * first install is not all unread), unless the newest message it knows of is the owner's own. The open chat is never unread.
 */
internal fun chatUnread(activityMs: Long, glance: ChatGlance?, baselineMs: Long, open: Boolean, lastReadAtSeconds: Double? = null): Boolean {
    if (open || activityMs <= 0L) return false
    // Hermes' server watermark: 0 is explicit unread, and a timestamp at or after the activity is read.
    // NULL/missing means never tracked; keep the local glance truth for those older rows.
    if (lastReadAtSeconds != null) {
        if (lastReadAtSeconds == 0.0) return true
        if (lastReadAtSeconds.isFinite() && lastReadAtSeconds * 1_000.0 >= activityMs) return false
    }
    val seen = glance?.seen?.takeIf { it > 0L } ?: baselineMs
    if (activityMs <= seen) return false
    return glance == null || glance.role != "user" || activityMs > glance.at + GLANCE_SKEW_MS
}

/** [newest] is the message that was on screen as [shown]. A summary gives a saved row another id but keeps its uid; a reply that is only now saved had none, so its words count, unless [shown] itself still stands among [messages]. */
internal fun alreadyShown(newest: Message?, shown: Message?, messages: List<Message>): Boolean = newest != null && shown != null &&
    (newest.id == shown.id || if (newest.messageUid.isNotBlank() && shown.messageUid.isNotBlank()) newest.messageUid == shown.messageUid
        else newest.text.isNotBlank() && newest.role == shown.role && newest.text == shown.text && messages.none { it.id == shown.id })

/** The server's numeric read-state watermark on a History row, or null when never tracked. */
internal fun sessionLastReadAtSeconds(row: JSONObject?): Double? =
    row?.opt("last_read_at")?.takeIf { it is Number }?.let { (it as Number).toDouble() }

/** The one History read-state decision shared by rows, menus, counts, the Beacon card and the new-message divider. */
internal fun sessionUnread(row: JSONObject, glances: ChatGlances, currentProfile: String = "", open: Boolean = false): Boolean {
    val profile = row.string("profile", currentProfile).ifBlank { currentProfile }
    return chatUnread(
        rowActivityMillis(row),
        glances.rows[historyRowKey(row, currentProfile)],
        glances.base[profile] ?: Long.MAX_VALUE,
        open = open,
        lastReadAtSeconds = sessionLastReadAtSeconds(row),
    )
}

/** Archived while it is being read: [part] adds rows to those [shown] or renews them, and takes none away. */
internal fun withListedPart(shown: List<JSONObject>, part: List<JSONObject>, order: HistoryOrder, currentProfile: String): List<JSONObject> =
    (part + shown).distinctBy { historyRowKey(it, currentProfile) }.sortedByDescending { if (order == HistoryOrder.Created) it.optDouble("started_at", 0.0) else rowGroupingMillis(it).toDouble() }

/** Hermes' lists do not say when a chat was read, so a row that shows a dot is read again to see whether it still does. */
internal fun rowsWithoutDot(rows: List<JSONObject>, glances: ChatGlances, currentProfile: String): List<JSONObject> =
    rows.filterNot { sessionUnread(it, glances, currentProfile) }

/** Where an open unread chat starts its New messages divider, honoring an explicit or newer server watermark. */
internal fun chatSeenThrough(glance: ChatGlance?, baselineMs: Long, lastReadAtSeconds: Double?): Long {
    if (lastReadAtSeconds != null && lastReadAtSeconds == 0.0) return 0L
    val local = glance?.seen?.takeIf { it > 0L } ?: baselineMs
    val server = lastReadAtSeconds?.takeIf { it.isFinite() && it > 0.0 }?.let { (it * 1_000.0).toLong() } ?: 0L
    return maxOf(local, server)
}

private val markdownLink = Regex("\\[([^\\[\\]]*)]\\([^)\\n]*\\)")
// Also a table's rule row or a --- line, a code fence with its language (one word, so Hermes' one-line preview keeps its words), and a row's outer bars.
private val markdownBlockMarker = Regex("(?m)^(?:(?=[|: \\t-]*(?:---|\\|[ \\t]*:?-))[|: \\t-]+$|[ \\t]*(?:```[\\w+#.-]*[ \\t]*$|\\|))|\\|[ \\t]*$|^\\s{0,3}(?:#{1,6}|>|[-*+])\\s+")
private val markdownInlineMarker = Regex("[*`~]")
private val contextFooterGap = Regex(" ---")


/** A schedule's failure in one line of a list, where no card names the schedule. */
private fun listedFailure(failure: dev.hermes.android.data.ScheduleFailure, translate: (String) -> String): String {
    val name = if (failure.name.length > 40) failure.name.takeWholeChars(39).trimEnd() + "\u2026" else failure.name
    return (if (name.isBlank()) "" else "$name: ") + failureWords(failure, translate)
}

/** What the chat list keeps for a chat's newest message: the line its bubble shows and who it is from. A scheduled post is
 *  the thread's message (not "You"), another person's words carry their name, and an interrupted turn reads "Stopped" rather than Hermes' error text. */
internal fun chatListLine(latest: dev.hermes.android.Message?, translate: (String) -> String = { it }): Pair<String, String> {
    if (latest == null || latest.role !in setOf("user", "assistant")) return "" to latest?.role.orEmpty()
    if (latest.automatic) return latest.text to "event"
    val post = channelPost(latest.displayKind, latest.role, latest.text)
    val completion = latest.completion
    val failure = if (completion?.kind == "cron") completion.failure else post?.let { scheduleFailure(it.body, it.job) }
    val text = when {
        failure != null -> listedFailure(failure, translate)
        completion?.kind == "note" -> completion.headline(translate)
        else -> latest.text
    }
    val line = stoppedMessageMarker(latest.role, latest.text, latest.interrupted)
        ?: chatPreviewText(if (failure != null) text else post?.body ?: text, translate).ifEmpty { wordlessMark(latest.media) }
    // Neither the owner's nor the assistant's: no "You:", and the widget's last answer stays the assistant's.
    if (latest.sender.isNotBlank()) return "${latest.sender}: $line" to ""
    return line to if (post != null || failure != null) "assistant" else latest.role
}

// A list preview is one line: Hermes has already folded the label's line break into a space, so the post can follow the label
// directly or after a bullet. A delivered post keeps its label on its own line.
private val previewCronLabel = Regex("^\\[Cron delivery: ([^\\]\\n]{1,200})]\\s*(?:[-–—:•]\\s*)?")
private const val PREVIEW_CRON_PREFIX = "[Cron delivery:"

internal fun previewCronName(source: String): String =
    source.trimStart().takeIf { it.startsWith(PREVIEW_CRON_PREFIX) }?.let { trimmed ->
        previewCronLabel.find(trimmed)?.groupValues?.get(1)?.trim()
            ?: trimmed.removePrefix(PREVIEW_CRON_PREFIX).trim().removeSuffix("...").removeSuffix("\u2026").trimEnd().take(200)
    }.orEmpty()

internal fun previewCronBody(source: String): String {
    val trimmed = source.trimStart()
    if (!trimmed.startsWith(PREVIEW_CRON_PREFIX)) return trimmed
    previewCronLabel.find(trimmed)?.let { return trimmed.substring(it.range.last + 1) }
    // The one-line session preview can cut the label before its bracket; a label that spans lines is not one.
    return if ('\n' in trimmed || '\r' in trimmed) trimmed else ""
}

/**
 * Hermes' list preview is the first message on one line, cut at 60 characters (hermes_state_common._shape_preview), so the footer Hermes stores
 * below a sent file's words (agent/context_references.py: "--- Attached Context ---", "--- Context Warnings ---") arrives flattened, " --- Attached
 * Context --- …", or cut short, " --- Attached Co...". The line keeps only what comes before it.
 */
internal fun withoutFlattenedContextFooter(line: String): String {
    for (match in contextFooterGap.findAll(line)) {
        val rest = line.substring(match.range.last + 1).trimStart().removeSuffix("...")
        if (listOf("Attached Context ---", "Context Warnings ---").any { header -> rest.startsWith(header) || header.startsWith(rest) }) return line.substring(0, match.range.first)
    }
    return line
}

/**
 * Row 155: a list line never shows Ask Beacon's state: after an empty line (Hermes' preview flattens it to two spaces), whole or cut
 * off inside its heading.
 */
private fun withoutAskStatusLine(line: String): String {
    val head = dev.hermes.android.core.ASK_BEACON_STATUS_HEAD.trim()
    for (gap in askStatusGap.findAll(line)) {
        val rest = line.substring(gap.range.last + 1)
        val cut = rest.removeSuffix("...")
        if (rest.startsWith(head) || cut.length >= "Beacon s".length && head.startsWith(cut)) return line.substring(0, gap.range.first)
    }
    return line
}
private val askStatusGap = Regex("""(?:\r?\n| ){2}""")

/** One line of a message for a list: Markdown marks and line breaks gone, bounded. */
internal fun chatPreviewText(source: String, translate: (String) -> String = { it }, cronDelivery: Boolean = false): String {
    val cut = plainChatPreview(source, translate, cronDelivery).take(GLANCE_PREVIEW_MAX)
    return if (cut.lastOrNull()?.isHighSurrogate() == true) cut.dropLast(1) else cut
}

private fun plainChatPreview(source: String, translate: (String) -> String, cronDelivery: Boolean): String {
    // A stored first message carries Hermes' note and the file's path in front of the owner's words: a preview shows the words only, wherever it is built.
    val raw = hermesPromptLine(withoutFlattenedContextFooter(withoutAskStatusLine(previewWords(source))), translate)
    // Hermes labels a scheduled post "[Cron delivery: <job>]"; the list shows the post itself.
    val body = previewCronBody(raw)
    val cronName = previewCronName(raw)
    val labelled = raw.trimStart().startsWith(PREVIEW_CRON_PREFIX)
    val failure = if ((labelled || cronDelivery) && looksLikeScheduleNotice(body)) scheduleFailure(body, cronName) else null
    val unlabelled = when {
        failure != null -> if (labelled) listedFailure(failure, translate) else failureWords(failure, translate)
        labelled && (body.isBlank() || looksLikeScheduleNotice(body)) -> cronName
        else -> body
    }
    // Like the bubble: an attached or generated file shows as its safe name, never its path on the computer.
    // Hermes' own MEDIA: grammar (spaces, quotes, a sentence's full stop); a message that only delivers files reads "📎 report.pdf".
    val named = dev.hermes.android.core.withFileNames(withSessionNames(unlabelled, inCode = true), dev.hermes.android.core.FILES_MARK)
    val text = historyAttachmentPresentation(named).let { shown -> shown.text.ifBlank { shown.attachments.firstOrNull()?.name.orEmpty() } }
    return HistoryWhitespace.replace(markdownInlineMarker.replace(markdownBlockMarker.replace(markdownLink.replace(text) { it.groupValues[1] }, ""), ""), " ").trim()
}

/** The newest message this phone has seen in a chat, null when it has seen none. An automatic turn is kept by its own label and read in the language of now. */
internal fun glanceLine(glance: ChatGlance?, you: String, translate: (String) -> String): String? = glance?.preview?.takeIf(String::isNotBlank)?.let {
    when {
        it.trimStart().startsWith(PREVIEW_CRON_PREFIX) -> chatPreviewText(it, translate)
        glance.role == "user" -> "$you: $it"
        glance.role == "event" -> automaticTurnText(it, translate)
        else -> hermesPromptLine(it, translate)
    }
}

/**
 * The line under a chat's title: the newest message this phone has seen, else Hermes' own preview (the chat's first message).
 * A preview that only repeats the title gives way to the message count.
 */
internal fun chatPreviewLine(row: JSONObject, glance: ChatGlance?, you: String = "You", oneMessage: String = "1 message", manyMessages: String = "{0} messages", translate: (String) -> String = { it }): String {
    if ((row.opt("message_count") as? Number)?.toDouble() == 0.0) return ""
    glanceLine(glance, you, translate)?.let { return it }
    val title = row.string("title").trim().trimEnd('.', '…')
    val source = row.string("preview")
    val cron = row.string("kind") == "cron_delivery" || row.string("display_kind") == "cron_delivery"
    val first = chatPreviewText(source, translate, cronDelivery = cron)
    val cut = first.trimEnd('.', '…')
    if (cut.isNotBlank() && !title.equals(cut, ignoreCase = true) && !title.startsWith(cut, ignoreCase = true)) return first
    val count = row.optInt("message_count")
    return if (count > 0) (if (count == 1) oneMessage else manyMessages).replace("{0}", "$count") else ""
}

/** Time of the newest activity for a list row: the clock today, the weekday this week, else the date. Under the Yesterday heading ([listedAt] is what put the row under its heading) yesterday is a clock too. */
internal fun chatListTime(epochMs: Long, now: Long = System.currentTimeMillis(), zone: TimeZone = TimeZone.getDefault(), locale: Locale, is24Hour: Boolean = false, listedAt: Long = 0L): String {
    if (epochMs <= 0L) return ""
    fun midnight(daysBack: Int) = Calendar.getInstance(zone).apply {
        timeInMillis = now; set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0); add(Calendar.DAY_OF_YEAR, -daysBack)
    }.timeInMillis
    fun year(millis: Long) = Calendar.getInstance(zone).apply { timeInMillis = millis }.get(Calendar.YEAR)
    // Hermes can know a newer message than this phone has read, so the heading may name another day than this time's.
    val dayNamed = listedAt > 0L && historyDaySection(listedAt, now, zone.toZoneId()) == historyDaySection(epochMs, now, zone.toZoneId())
    val pattern = when {
        epochMs >= midnight(if (dayNamed) 1 else 0) -> nativeClockPattern(locale, is24Hour)
        epochMs >= midnight(6) -> "EEE"
        else -> nativeDayPattern(locale, withYear = year(epochMs) != year(now), withWeekday = false)
    }
    return java.text.SimpleDateFormat(pattern, locale).also { it.timeZone = zone }.format(java.util.Date(epochMs))
}

// Row 50: the chat header's long-press quick switcher.

internal data class QuickSwitchEntry(val id: String, val profile: String, val title: String, val isBeacon: Boolean)

/**
 * Beacon first, then the most-recent other chats, deduplicated by profile and id, capped at [cap]. The open chat is
 * skipped; Beacon stays present even when its conversation is the open one.
 */
internal fun quickSwitcherEntries(
    rows: List<JSONObject>,
    currentProfile: String,
    openSessionId: String,
    assistantSessionId: String,
    beaconTitle: String,
    cap: Int = 6,
    translate: (String) -> String = { it },
): List<QuickSwitchEntry> {
    if (cap <= 0) return emptyList()
    val currentKey = historyProfileKey(currentProfile)
    val entries = mutableListOf(QuickSwitchEntry(assistantSessionId, currentProfile, beaconTitle, isBeacon = true))
    val seen = mutableSetOf("$currentKey:$assistantSessionId")
    val recent = rows.map { it to rowActivityMillis(it) }.sortedByDescending { it.second }
    for ((row, _) in recent) {
        if (entries.size >= cap) break
        val id = sessionRowId(row)
        if (id.isBlank()) continue
        val profile = row.string("profile", currentProfile).ifBlank { currentProfile }
        val profileKey = historyProfileKey(profile)
        if (profileKey == currentKey && id == openSessionId) continue
        if (!seen.add("$profileKey:$id")) continue
        entries += QuickSwitchEntry(id, profile, hermesPromptLine(row.string("title"), translate).ifBlank { translate("Untitled chat") }, isBeacon = false)
    }
    return entries
}

/** Most-recent-first distinct nonblank queries, capped at [cap]. A repeated query moves to the front. */
internal fun recentSearchesUpdated(existing: List<String>, newQuery: String, cap: Int = 5): List<String> {
    val query = newQuery.trim()
    if (query.isEmpty()) return existing.take(cap)
    return (listOf(query) + existing.filterNot { it.equals(query, ignoreCase = true) }).take(cap)
}

/** Row 107: a pending find handoff, consumed once after the target chat is ready. */
internal data class PendingFind(val sessionId: String, val profile: String, val query: String)

/** Whether the pending find names the chat that just opened; the Find bar prefill is consumed once. */
internal fun pendingFindMatches(pending: PendingFind?, sessionId: String, profile: String): Boolean =
    pending != null && pending.sessionId == sessionId && historyProfileKey(pending.profile) == historyProfileKey(profile)

// Row 237: Clean up History — the empty-chat ids a bulk-delete may send, and the 500-id partition.

/** Hermes' bulk-delete takes at most this many ids per call. */
internal const val BULK_DELETE_MAX_IDS = 500

/** Profile ids from Hermes' real /api/profiles rows (`name`), keeping the `id` fallback for older test fixtures. */
internal fun profileCatalogIds(catalog: JSONObject?): List<String> =
    catalog?.rows("profiles").orEmpty()
        .map { it.string("name").ifBlank { it.string("id") }.trim() }
        .filter(::validNativeProfile)
        .distinctBy(::historyProfileKey)

/**
 * The session ids History knows are empty (no messages, not a thread channel) in the relevant profile scope.
 * Only these ids may go to POST /api/sessions/bulk-delete; arbitrary history rows never do.
 */
internal fun emptyChatIds(
    rows: List<JSONObject>,
    currentProfile: String,
    allProfiles: Boolean,
    archived: Boolean = false,
    assistantProfile: String = "",
    assistantSessionId: String = "",
    hiddenSources: Set<String> = emptySet(),
): List<Pair<String, String>> =
    rows.filter { row ->
        val profile = row.string("profile", currentProfile).ifBlank { currentProfile }
        (allProfiles || historyProfileKey(profile) == historyProfileKey(currentProfile)) &&
            // Review MUST 7b: optInt returns 0 for a missing or malformed count, which would authorize deleting a chat
            // whose emptiness was never proven. Require an explicit numeric zero.
            (row.opt("message_count") as? Number)?.toDouble() == 0.0 && !isThreadSource(row.string("source")) &&
            row.string("source").trim().lowercase(java.util.Locale.ROOT).let { it != "cron" && it !in hiddenSources } &&
            // After a reset the row is a new empty segment, and deleting it deletes every earlier segment too.
            (row.optJSONArray("_lineage_ids")?.length() ?: 0) <= 1 &&
            !nativeSessionFlag(row, "pinned") &&
            // An undone chat also counts 0 messages, and its removed rows are the only copy: Hermes still previews them and counts the undo.
            row.string("preview").isBlank() && row.optInt("rewind_count") == 0 &&
            // A call made by voice alone holds no messages either.
            !row.optBoolean("_voice_chat") &&
            !row.optBoolean("_local_deleted") && row.optBoolean("archived") == archived &&
            !isAssistantSessionRow(row, currentProfile, assistantProfile, assistantSessionId)
    }.map { row -> row.string("profile", currentProfile).ifBlank { currentProfile } to sessionRowId(row) }
        .filter { it.second.isNotBlank() }
        .distinct()

/** Split ids into chunks of at most [BULK_DELETE_MAX_IDS] for the bulk-delete calls. */
internal fun partitionBulkDelete(ids: List<String>, max: Int = BULK_DELETE_MAX_IDS): List<List<String>> =
    ids.chunked(max.coerceAtLeast(1))
