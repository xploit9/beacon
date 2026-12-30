package dev.hermes.android.ui

import dev.hermes.android.core.Scope
import dev.hermes.android.core.json
import dev.hermes.android.core.rows
import dev.hermes.android.core.shallowCopy
import dev.hermes.android.core.string
import dev.hermes.android.data.ProjectionCache
import dev.hermes.android.push.backgroundWorkNotice
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

internal const val BACKGROUND_ACTIVITY_GRACE_MS = 20_000L
internal const val BACKGROUND_ACTIVITY_RETRY_MS = 1_500L
internal const val BACKGROUND_ACTIVITY_KIND = "background-activity"
private const val MAX_ACTIVITY_CHATS = 24
private const val MAX_ACTIVITY_ITEMS = 32
/** Row 23: how long an ended job stays in the jobs list, how many of an account's chats' jobs are kept, and how much of what each said. */
internal const val JOB_KEPT_SECONDS = 7 * 24 * 60 * 60L
internal const val MAX_KEPT_JOBS = 100
internal const val JOB_OUTPUT_CHARS = 2_000

class BackgroundActivitySnapshot internal constructor(
    internal val scopeKey: String,
    internal val confirmedAt: Long,
    internal val activity: BackgroundActivitySummary,
) {
    internal fun fresh(now: Long) = now - confirmedAt in 0L until BACKGROUND_ACTIVITY_GRACE_MS

    internal fun visible(now: Long = System.currentTimeMillis()): BackgroundActivitySummary =
        if (fresh(now)) activity else activity.copy(available = false, checking = true)

    internal fun encode(): JSONObject = json(
        "confirmed_at" to confirmedAt,
        "agents" to activity.agents,
        "processes" to activity.processes,
        "runtime" to activity.runtimeSessionId,
        "items" to JSONArray(activity.items.sortedByDescending { it.running }.take(MAX_ACTIVITY_ITEMS).map { row ->
            json("id" to row.id, "kind" to row.kind, "title" to row.title.take(512), "status" to row.status, "elapsed" to row.elapsedSeconds,
                "parent" to row.parentId, "last_tool" to row.lastTool, "steps" to row.steps, "started_at" to row.startedAtSeconds,
                "files_written" to JSONArray(row.filesWritten), "turn_admission_id" to row.turnAdmissionId)
        }),
    )

    /** Row 23: these jobs as the jobs list keeps them, after Hermes has dropped them. A job Hermes only stopped listing has no known end. */
    internal fun jobs(): List<JSONObject> = activity.items.map { item ->
        val end = item.startedAtSeconds?.let { start -> item.elapsedSeconds?.let { start + it } }?.takeUnless { item.running || item.status in JOB_END_UNKNOWN }
        json("id" to item.id, "kind" to item.kind, "title" to item.title.take(512), "status" to item.status, "started_at" to item.startedAtSeconds, "ended_at" to end,
            "seen_at" to confirmedAt / 1000, "output" to item.outputTail.takeLast(JOB_OUTPUT_CHARS), "turn_admission_id" to item.turnAdmissionId)
    }

    internal companion object {
        fun decode(scope: Scope, entry: JSONObject?): BackgroundActivitySnapshot? {
            if (entry == null) return null
            val timestamp = entry.optLong("confirmed_at")
            if (timestamp <= 0) return null
            val items = entry.rows("items").take(MAX_ACTIVITY_ITEMS).map { row ->
                val elapsed = (row.opt("elapsed") as? Number)?.toLong()?.takeIf { it >= 0 }
                val started = (row.opt("started_at") as? Number)?.toLong()
                    ?: elapsed?.takeIf { row.string("status") in setOf("Running", "Queued") && it <= timestamp / 1000 }?.let { timestamp / 1000 - it }
                val kind = row.string("kind").let { if (it in setOf("Background agent", "Handed-off task")) "Helper task" else it }
                BackgroundActivityItem(row.string("id"), kind, row.string("title"), row.string("status"),
                    elapsed, row.string("parent"), row.string("last_tool"), row.optInt("steps"), started,
                    filesWritten = row.optJSONArray("files_written")?.let { files -> (0 until files.length()).mapNotNull { i -> (files.opt(i) as? String)?.takeIf { it.isNotBlank() && it.length <= 1024 } }.take(32) }.orEmpty(),
                    turnAdmissionId = row.string("turn_admission_id"))
            }
            return BackgroundActivitySnapshot(scope.key, timestamp, BackgroundActivitySummary(
                agents = entry.optInt("agents"), processes = entry.optInt("processes"), items = items, runtimeSessionId = entry.string("runtime"),
            ))
        }
    }
}

internal val JOB_END_UNKNOWN = setOf("No longer listed", "Status unknown")
/** The fields of a chat's entry that are its running work, not its kept jobs. */
private val ACTIVITY_FIELDS = listOf("confirmed_at", "agents", "processes", "runtime", "items")
/** How far the plugin's clock for a job may be from the one this phone saw. */
private const val JOB_START_SLACK = 10L
private const val JOB_END_SLACK = 15L

/** When a kept job last was something: its end, else its last sighting. */
internal fun jobTime(job: JSONObject): Long = job.optLong("ended_at").takeIf { it > 0 } ?: maxOf(job.optLong("seen_at"), job.optLong("started_at"))

/** Row 20's end notice as a kept job: it names neither the job nor its output, only the chat, the times and how it ended. */
internal fun noticedJob(activity: String, outcome: String, startedAt: Long, endedAt: Long): JSONObject = json("id" to activity,
    "status" to when (outcome) { "done" -> "Completed"; "failed" -> "Failed"; "stopped" -> "Stopped"; else -> "Ended" },
    "started_at" to startedAt / 1000, "ended_at" to endedAt / 1000)

/** [kept] with [seen] over it, one row a job: the newest word wins, but an end or an output once known is not lost to a sighting without one. */
internal fun mergedJobs(kept: List<JSONObject>, seen: List<JSONObject>): List<JSONObject> {
    val before = kept.associateBy { it.string("id") }
    val seenIds = HashSet<String>()
    return withoutDoubles(seen.map { job ->
        val id = job.string("id")
        seenIds.add(id)
        val old = before[id] ?: return@map job
        when {
            job.optLong("ended_at") <= 0 && old.optLong("ended_at") > 0 -> old
            job.string("output").isBlank() && old.string("output").isNotBlank() -> job.shallowCopy().put("output", old.string("output"))
            else -> job
        }
    } + kept.filterNot { it.string("id") in seenIds })
}

/**
 * A job this phone saw and was also told the end of is one row: the seen one, which has a name and output, with the notice's end where it had none.
 * The notice's own key cannot be rebuilt here (the plugin hashes a helper's start as its own clock read it), so the times decide, whichever came first.
 * Where they fit more than one job, as helpers started together, the notice stays a row of its own until they fit one.
 */
private fun withoutDoubles(jobs: List<JSONObject>): List<JSONObject> {
    val (told, seen) = jobs.partition { backgroundWorkNotice(it.string("id")) }
    if (told.isEmpty()) return jobs
    val rows = seen.toMutableList()
    val free = rows.indices.toMutableSet()
    fun apart(row: JSONObject, notice: JSONObject, field: String) = kotlin.math.abs(row.optLong(field) - notice.optLong(field))
    return told.filter { notice ->
        val at = free.singleOrNull { index ->
            val row = rows[index]
            row.optLong("started_at") > 0 && apart(row, notice, "started_at") <= JOB_START_SLACK &&
                (row.optLong("ended_at") <= 0 || apart(row, notice, "ended_at") <= JOB_END_SLACK)
        } ?: return@filter true
        free -= at
        if (rows[at].optLong("ended_at") <= 0) rows[at] = rows[at].shallowCopy().put("status", notice.string("status")).put("ended_at", notice.optLong("ended_at"))
        false
    }.let { rows + it }
}

/** Same encrypted projection database as the transcript, with one bounded row that sign-out can purge by account. */
internal class BackgroundActivityStore(private val cache: ProjectionCache, private val now: () -> Long = { System.currentTimeMillis() / 1000 }) {
    suspend fun read(scope: Scope): BackgroundActivitySnapshot? = withContext(Dispatchers.IO) {
        try {
            val raw = cache.read(scope.copy(profile = "", session = ""), BACKGROUND_ACTIVITY_KIND)
            BackgroundActivitySnapshot.decode(scope, raw?.let(::JSONObject)?.optJSONObject(scope.key))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }
    }

    suspend fun write(scope: Scope, snapshot: BackgroundActivitySnapshot, title: String = "", current: () -> Boolean) {
        if (scope.key != snapshot.scopeKey || !snapshot.activity.available) return
        change(scope, current) { previous ->
            val keep = if (previous == null) snapshot.activity.items.isNotEmpty() || snapshot.activity.active
                else previous.optLong("confirmed_at") <= snapshot.confirmedAt
            if (keep) snapshot.encode().of(scope, title, previous, snapshot.jobs()) else null
        }
    }

    /** Row 23: [job] as a notice told its end; the chat need never have been open on this phone. */
    suspend fun addJob(scope: Scope, title: String, job: JSONObject, current: () -> Boolean) =
        change(scope, current) { previous -> (previous?.shallowCopy() ?: JSONObject()).of(scope, title, previous, listOf(job)) }

    /** Row 23: nothing of a deleted chat's jobs stays. */
    suspend fun forget(scope: Scope) = change(scope, { true }) { if (it == null) null else JSONObject() }

    /** Row 23: the kept jobs of every chat of [scope]'s account, each `{session, profile, title, confirmed_at, jobs}`. */
    suspend fun chats(scope: Scope): List<JSONObject> = withContext(Dispatchers.IO) {
        val entries = cache.read(scope.copy(profile = "", session = ""), BACKGROUND_ACTIVITY_KIND)?.let { runCatching { JSONObject(it) }.getOrNull() } ?: return@withContext emptyList()
        entries.keys().asSequence().toList().mapNotNull { entries.optJSONObject(it) }.filter { chat ->
            chat.put("jobs", JSONArray(chat.rows("jobs").filter { jobTime(it) >= now() - JOB_KEPT_SECONDS }))
            chat.string("session").isNotBlank() && chat.rows("jobs").isNotEmpty()
        }
    }

    /** The entry's key is a digest, so the chat it belongs to is written in it. */
    private fun JSONObject.of(scope: Scope, title: String, previous: JSONObject?, seen: List<JSONObject>): JSONObject =
        put("session", scope.session).put("profile", scope.profile).put("title", title.ifBlank { previous?.string("title").orEmpty() })
            .put("jobs", JSONArray(mergedJobs(previous?.rows("jobs").orEmpty(), seen)))

    /** [update] gives the chat's new entry, an empty one to drop it, or null to leave it. */
    private suspend fun change(scope: Scope, current: () -> Boolean, update: (JSONObject?) -> JSONObject?) {
        if (scope.session.isBlank()) return
        val account = scope.copy(profile = "", session = "")
        cache.edit {
            if (!current()) return@edit
            val entries = read(account, BACKGROUND_ACTIVITY_KIND)?.let { runCatching { JSONObject(it) }.getOrNull() } ?: JSONObject()
            // The row is the account's, so the cache cannot see whose jobs it holds: a private chat's are never kept, and those saved before go here.
            val cleaned = privateKeys(scope).count { entries.remove(it) != null } > 0
            val next = if (isPrivate(scope)) null else update(entries.optJSONObject(scope.key))
            if (next == null && !cleaned) return@edit
            if (next != null) { if (next.length() == 0) entries.remove(scope.key) else entries.put(scope.key, next) }
            val chats = entries.keys().asSequence().toList()
            // Only the running work is kept for so many chats, and no longer than a job; a chat past them keeps its ended jobs.
            chats.sortedByDescending { entries.optJSONObject(it)?.optLong("confirmed_at") ?: 0L }
                .filterIndexed { at, chat -> at >= MAX_ACTIVITY_CHATS || (entries.optJSONObject(chat)?.optLong("confirmed_at") ?: 0L) / 1000 < now() - JOB_KEPT_SECONDS }
                .forEach { chat -> entries.optJSONObject(chat)?.let { entry -> ACTIVITY_FIELDS.forEach { entry.remove(it) } } }
            val oldest = maxOf(now() - JOB_KEPT_SECONDS, chats.flatMap { entries.optJSONObject(it)?.rows("jobs").orEmpty() }.map(::jobTime).sortedDescending().getOrElse(MAX_KEPT_JOBS - 1) { 0L })
            chats.forEach { chat -> entries.optJSONObject(chat)?.let { entry ->
                val left = entry.rows("jobs").filter { jobTime(it) >= oldest }
                if (left.isEmpty() && !entry.has("confirmed_at")) entries.remove(chat) else entry.put("jobs", JSONArray(left))
            } }
            // Protected: an unprotected row goes two days after its last save, and the jobs stay seven.
            if (current()) write(account, BACKGROUND_ACTIVITY_KIND, entries.toString(), protected = true)
        }
    }
}
