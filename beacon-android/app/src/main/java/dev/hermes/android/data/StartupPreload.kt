package dev.hermes.android.data

import android.content.Context
import android.net.ConnectivityManager
import android.os.PowerManager
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.stringPreferencesKey
import dev.hermes.android.BeaconApplication
import dev.hermes.android.BuildConfig
import dev.hermes.android.REASONING_SECONDS
import dev.hermes.android.UNCONFIRMED_REPLIES
import dev.hermes.android.keepPhoneOnly
import dev.hermes.android.core.Scope
import dev.hermes.android.core.shallowCopy
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext

data class StartupRead(val key: String, val path: String, val query: Map<String, String> = emptyMap())

// Local configuration/catalog handlers only; no provider probes, MCP connect or mail reads.
val startupReads = listOf(
    StartupRead("navigation-profiles", "/api/profiles"),
    StartupRead("profile-defaults", PROFILE_DEFAULTS_PATH),
    StartupRead("native-tools", "/api/tools/toolsets"),
    StartupRead("slash:catalog", "/api/commands/catalog"),
    StartupRead("native-projects", "/api/projects"),
    StartupRead("voice-settings", "/api/plugins/beacon/mobile/voice-settings")
)

// Drawer and settings data warmed after the chat is usable (Files root is added at run time), so those screens open already loaded.
val prefetchReads = listOf(
    StartupRead("crons", "/api/crons"),
    StartupRead("cron-delivery", "/api/crons/delivery-options"),
    StartupRead("task-capabilities", "/api/plugins/beacon/mobile/tasks/capabilities"),
    StartupRead("picker:models", "/api/models"),
    // The drawer's Kanban count (round 3, row 359) reads the boards' own counts, which the board screen reuses.
    StartupRead(KANBAN_BOARDS_KEY, "/api/plugins/kanban/boards"),
    StartupRead("native-mcp", "/api/mcp/servers"),
    StartupRead("profile:approvals", "/api/profile/approval-mode")
)

// The notification pages' two plugin reads: warmed too, so Notifications opens with its push status and history retention already in hand.
const val PUSH_STATUS_READ_KEY = "push-status"
const val PUSH_STATUS_READ_PATH = "/api/plugins/beacon/mobile/notifications/status"
const val HISTORY_RETENTION_READ_KEY = "history-retention"
const val HISTORY_RETENTION_READ_PATH = "/api/plugins/beacon/mobile/history-retention"

const val PREFETCH_PARALLELISM = 2
const val PREFETCH_SCHEDULE_HISTORIES = 3
const val PREFETCH_PROBE_WAIT = 6_000L

/** How many left profiles keep their screens in memory for a hop back (the assistant's profile and out). */
const val KEPT_PROFILE_SCREENS = 4

/** What a read asked for before the client exists puts on its screen. */
enum class EarlyRead { SavedCopy, Waiting, Reconnect }

/** A restored sign-in shows what is saved for the read; with nothing saved it waits while connecting, and says "Reconnect" only when it is not. No restored sign-in has nothing to show. */
fun earlyReadShows(restoredOwner: Boolean, hasSavedCopy: Boolean, connecting: Boolean): EarlyRead = when {
    !restoredOwner -> EarlyRead.Reconnect
    hasSavedCopy -> EarlyRead.SavedCopy
    connecting -> EarlyRead.Waiting
    else -> EarlyRead.Reconnect
}

/** The screens of the profiles this run left, by profile scope key, so a hop out and back (the assistant's profile) shows them at once.
 *  Memory only; a profile gets back only its own answers (never an error or a loading mark), marked stale until read again. */
class KeptProfileData(private val limit: Int = KEPT_PROFILE_SCREENS) {
    private val kept = LinkedHashMap<String, Map<String, org.json.JSONObject>>()
    fun swap(left: String, entered: String, showing: Map<String, org.json.JSONObject>): Map<String, org.json.JSONObject> {
        val leaving = showing.filterValues { !it.has("_error") && !it.optBoolean("_loading") }
        kept.remove(left)
        if (leaving.isNotEmpty()) kept[left] = leaving
        while (kept.size > limit) kept.remove(kept.keys.first())
        return kept.remove(entered).orEmpty().mapValues { it.value.shallowCopy().put("_stale", true) }
    }
    /** Changes what [profile] gets back, if anything of it is kept. */
    fun change(profile: String, edit: (Map<String, org.json.JSONObject>) -> Map<String, org.json.JSONObject>) { kept[profile]?.let { kept[profile] = edit(it) } }
    fun clear() = kept.clear()
    val size get() = kept.size
}

/** The ids of the chats whose saved transcripts leave the phone at sign-out: those the saved chat list names, plus the pointers (the Beacon chat, the open chat, the new-chat shell). */
suspend fun savedChatIds(indexJson: String?, pointers: List<String?>): Set<String> = withContext(Dispatchers.Default) {
    val ids = linkedSetOf<String>()
    runCatching {
        indexJson?.let { org.json.JSONObject(it).optJSONArray("sessions") }?.let { rows ->
            for (i in 0 until rows.length()) rows.optJSONObject(i)?.let { row -> row.optString("session_id", row.optString("id")).takeIf(String::isNotBlank)?.let(ids::add) }
        }
    }
    pointers.forEach { it?.takeIf(String::isNotBlank)?.let(ids::add) }
    ids
}
const val PREFETCH_READY_WAIT = 15_000L
/** Only enough to let the first chat frame land; the small reads start while the chat opens. */
const val PREFETCH_DELAY = 250L
const val PREFETCH_REWARM_AFTER = 5 * 60_000L
const val STARTUP_READ_TTL = 120_000L
const val STARTUP_READ_PARALLELISM = 3
const val STARTUP_READ_BUDGET = 8_000L
fun startupReadFresh(at: Long, now: Long, invalidatedAt: Long = 0): Boolean = at > invalidatedAt && at > 0 && now >= at && now - at < STARTUP_READ_TTL


// What the warm-up may spend. Every foreground or background warm reads the phone when it runs; a phone that cannot say is treated as unrestricted.
/** A legacy setup with no origin key uses the default; an explicitly blank origin stays blank. */
internal fun savedWarmOrigin(prefs: Preferences?): String =
    prefs?.get(stringPreferencesKey("origin")) ?: BuildConfig.DEFAULT_ORIGIN

data class WarmConditions(val metered: Boolean = false, val dataSaver: Boolean = false, val powerSave: Boolean = false)

fun readWarmConditions(context: Context): WarmConditions = try {
    val network = context.getSystemService(ConnectivityManager::class.java)
    WarmConditions(
        metered = network?.isActiveNetworkMetered == true,
        dataSaver = network?.restrictBackgroundStatus == ConnectivityManager.RESTRICT_BACKGROUND_STATUS_ENABLED,
        powerSave = context.getSystemService(PowerManager::class.java)?.isPowerSaveMode == true,
    )
} catch (_: Exception) { WarmConditions() }

const val WARM_CHATS = 10
/** What a night on the charger and Wi-Fi prepares (187). */
const val NIGHT_CHATS = 30
const val WARM_CHAT_PARALLELISM = 4
/** Its own budget: the Beacon chat and the other recent chats no longer share one. */
const val WARM_BEACON_BUDGET = 8_000L
/** What the list of chats may take before the recent ones are read, and then what those reads may take together. */
const val WARM_INDEX_WAIT = 20_000L
const val WARM_CHAT_BUDGET = 30_000L

/** How many recent chats to warm: [most], three on a metered network or with Data Saver, two with both, one under battery saver. */
fun warmChatLimit(conditions: WarmConditions, most: Int = WARM_CHATS): Int = when {
    conditions.powerSave -> 1
    conditions.metered && conditions.dataSaver -> 2
    conditions.metered || conditions.dataSaver -> 3
    else -> most
}

/** A bearer closer than this to its expiry is refreshed beside a request, not inside the next 401 that meets it. */
const val BEARER_REFRESH_LEAD_SECONDS = 90L

/**
 * Whether a bearer is inside [leadSeconds] of its expiry ([expiresAt] is unix seconds, as the token record's own issued-at is). A token
 * with no expiry named, and one already past it, are not refreshed here: the 401 path owns those, and it can retire a dead sign-in
 * instead of asking again on every request.
 */
fun bearerRefreshDue(expiresAt: Long, nowMs: Long, leadSeconds: Long = BEARER_REFRESH_LEAD_SECONDS): Boolean {
    if (expiresAt <= 0 || nowMs <= 0) return false
    val remaining = expiresAt - nowMs / 1000
    return remaining > 0 && remaining <= leadSeconds
}

/** A warm belongs to the plain list, in the foreground, online and off a call: a tap and a live call both come first. */
fun warmAllowed(foreground: Boolean, connected: Boolean, callActive: Boolean): Boolean = foreground && connected && !callActive

/**
 * The chats to read next, less the ones whose warm already failed at this same activity: a read that failed (an error, or a chat over the
 * read's size cap) waits for that chat's activity to change instead of being asked again on every tick. A row with no activity stamp has
 * nothing to compare, so it keeps its one try per tick.
 */
fun warmUnfailed(targets: List<WarmRow>, missed: Map<String, Long>): List<WarmRow> =
    targets.filter { it.activityMs == 0L || missed[it.id] != it.activityMs }

/**
 * Whether a read planned at [plannedMs] may still be saved beside a row that now shows [shownMs]: not once the chat has moved on, as the next tick reads
 * it again. No tick reads [beaconChat], and its early read leaves before the list lands (with the saved list's stamp, or none), so its copy is kept.
 */
internal fun warmPlanHolds(plannedMs: Long, shownMs: Long, beaconChat: Boolean): Boolean = beaconChat || shownMs <= plannedMs

/**
 * One read per chat at a time. A caller that finds its chat's read already on its way leaves with that same read instead of asking Hermes the
 * same chat again, so a press on the chat still waits on one read — but only a read planned at the caller's own activity or newer: an older
 * plan may hold a copy older than the row that caller saw. [start] answers either the read it now owns or the one already on its way, in one
 * step, so a caller cannot lose the entry it just saw.
 */
internal class WarmReads {
    /** What a caller leaves with: the read, the activity it was planned at, and whether this caller started it. */
    class Entry(val read: CompletableDeferred<Deferred<org.json.JSONObject>?>, val activityMs: Long, val owned: Boolean)

    private val onWay = java.util.concurrent.ConcurrentHashMap<String, Entry>()

    /** The read [key] now leaves with: its own, or the one already on its way when that was planned at [activityMs] or newer. */
    fun start(key: String, activityMs: Long): Entry {
        val own = Entry(CompletableDeferred(), activityMs, true)
        val there = onWay.putIfAbsent(key, own) ?: return own
        return if (there.activityMs >= activityMs) Entry(there.read, there.activityMs, false) else own
    }

    /** The key goes with the read that owns it; a caller that joined leaves with nothing rather than waiting for a read that never left. */
    fun end(key: String, entry: Entry) {
        onWay.remove(key, entry)
        entry.read.complete(null)
    }
}

/**
 * The list a return paints before its read: every shown row stays, a saved row the phone no longer shows is added in the saved order, and
 * a row both hold takes the newer [stamp]. A saved index of another profile is ignored row by row.
 */
fun returnedSessionRows(shown: List<org.json.JSONObject>, saved: List<org.json.JSONObject>, profile: String,
    stamp: (org.json.JSONObject) -> Long): List<org.json.JSONObject> {
    if (saved.isEmpty()) return shown
    fun id(row: org.json.JSONObject) = row.optString("session_id", row.optString("id"))
    val kept = shown.associateByTo(LinkedHashMap()) { id(it) }
    val added = LinkedHashMap<String, org.json.JSONObject>()
    for (row in saved) {
        val key = id(row)
        if (key.isBlank() || row.optString("profile", profile).let { it.isNotBlank() && it != profile }) continue
        val existing = kept[key]
        when {
            existing == null -> added[key] = row
            stamp(row) > stamp(existing) -> kept[key] = row
        }
    }
    return added.values + kept.values
}

/** Battery saver warms the few small reads the screens open on, and nothing else. */
fun warmScreensAllowed(conditions: WarmConditions): Boolean = !conditions.powerSave

/** A listed chat: its id and its last activity in epoch ms (0 when the row has none). */
data class WarmRow(val id: String, val activityMs: Long)

/** Projection encoding stays off the frame thread for every writer, including the background warm job. */
internal suspend fun encodeProjection(value: org.json.JSONObject): String = withContext(Dispatchers.Default) { value.toString() }

/** What a warm read saves over the [saved] copy: only a copy that holds something of this phone's own is parsed for it. */
internal fun warmedCopy(saved: String?, answer: org.json.JSONObject): org.json.JSONObject =
    if (saved == null || UNCONFIRMED_REPLIES !in saved && REASONING_SECONDS !in saved) answer else keepPhoneOnly(org.json.JSONObject(saved), answer)

/**
 * The shared warm read: snapshot, detached read, Default encoding, then one compare-and-write cache transaction.
 * [current] is checked before the read and again before the write, so a chat opened or an account changed meanwhile wins.
 * [onRead] gets the read as it leaves, so a tap on this chat can wait for the same answer.
 */
internal suspend fun warmTranscriptData(app: BeaconApplication, active: BeaconClient, owner: Scope, id: String,
    onRead: (Deferred<org.json.JSONObject>) -> Unit = {}, savedAt: () -> Long = { 0L }, current: suspend () -> Boolean): Boolean {
    if (id.isBlank() || !current()) return false
    val scope = owner.session(id)
    val reader = active.detached()
    try {
        // A live update that lands while this read is out is newer than the read, so the read is dropped.
        val before = app.cache.snapshot(scope, "session")
        val response = coroutineScope { async { reader.get("/api/session", mapOf("session_id" to id), maxBytes = 1024 * 1024) }.also(onRead).await() }
        if (!current()) return false
        val value = withContext(Dispatchers.Default) { warmedCopy(before.value, response).toString() }
        // Only a copy nobody touched since that snapshot may be replaced. This is not writeSession: a warm read does not push the chat
        // just left out of RecentTranscripts; this chat's own stale memory copy goes instead, and the size guard is the cache's own.
        if (projectionFits(value) && app.cache.edit { unchanged(before).also { if (it) write(scope, "session", value, updated = savedAt()) } }) {
            app.cache.forgetRecentSession(scope)
        }
        return true
    } finally { reader.closeNative() }
}

/** A late response can paint immediately, but a newer list row must still cause a read. */
internal fun warmReadStamp(readAt: Long, plannedMs: Long, shownMs: Long): Long =
    if (shownMs > plannedMs) minOf(readAt, (shownMs - 1).coerceAtLeast(1L)) else readAt

/** A saved transcript older than this is about to expire, so it counts as absent (ProjectionCache drops it on the next read). */
private const val TRANSCRIPT_EXPIRY_MARGIN = 60 * 60_000L

/**
 * A saved transcript is current when it was saved after the chat's last activity. With no activity to compare (the Beacon chat may not be in the list), it is current for [STARTUP_READ_TTL].
 * [savedAt] is when the phone saved it (0 when nothing is saved).
 */
fun transcriptFresh(savedAt: Long, activityMs: Long, now: Long): Boolean =
    savedAt > 0 && savedAt <= now && now - savedAt < ProjectionCache.MAX_AGE - TRANSCRIPT_EXPIRY_MARGIN &&
        if (activityMs > 0) savedAt >= activityMs else now - savedAt < STARTUP_READ_TTL

/** The top [limit] listed chats (the server lists them recent-first), without the Beacon chat. */
fun startupWarmCandidates(rows: List<WarmRow>, beacon: String, limit: Int): List<WarmRow> =
    rows.asSequence().filter { it.id.isNotBlank() && it.id != beacon }.distinctBy { it.id }.take(limit).toList()

/** The chats to read: the candidates less the ones whose saved copy is already current. */
fun startupWarmTargets(rows: List<WarmRow>, beacon: String, limit: Int, savedAt: (String) -> Long, now: Long): List<WarmRow> =
    startupWarmCandidates(rows, beacon, limit).filterNot { transcriptFresh(savedAt(it.id), it.activityMs, now) }

// Keys that name one chat. They are kept for the open chat only, so a long session does not collect one for every chat it ever opened.
private val CHAT_KEY_PREFIXES = listOf("project-of:", "session-usage:")
fun isChatScreenKey(key: String): Boolean = CHAT_KEY_PREFIXES.any { key.startsWith(it) }
fun <T> withoutOtherChatKeys(data: Map<String, T>, openId: String): Map<String, T> =
    if (data.keys.none(::isChatScreenKey)) data
    else data.filterKeys { key -> !isChatScreenKey(key) || openId.isNotBlank() && CHAT_KEY_PREFIXES.any { key == it + openId } }
