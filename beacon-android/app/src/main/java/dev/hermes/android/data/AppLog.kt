package dev.hermes.android.data

import dev.hermes.android.core.Scope
import dev.hermes.android.core.digest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The phone's own log for live testing: short rows about what the app tried and how it ended, kept in memory and a small file
 * so a crash survives a restart, then sent to the owner's Hermes in batches on requests the app already makes.
 *
 * Only redacted text is kept: paths without ids or query, status or error class, elapsed ms. Message and draft text, titles,
 * tokens, cookies, URLs, file names and addresses have no way in; a row that would carry one has it replaced by a marker.
 */
object AppLog {
    internal const val MAX_ROWS = 300
    internal const val MAX_FILE_BYTES = 64 * 1024
    internal const val SEND_GAP_MILLIS = 30_000L
    internal const val ERROR_GAP_MILLIS = 10_000L
    internal const val MAX_BATCH = 40
    internal const val DETAIL_MAX = 160
    internal const val CRASH_KEEP_MILLIS = 7L * 24 * 3_600_000
    internal const val FORBIDDEN_BACKOFF_MILLIS = 5L * 60_000
    internal const val UNAVAILABLE_BACKOFF_MILLIS = 10L * 60_000
    internal const val RATE_LIMIT_BACKOFF_MILLIS = 60_000L

    /** What a real send answered; only Accepted removes the batch, a refusal drops it, the rest keep it and back off. */
    internal enum class SendResult { Accepted, Refused, Forbidden, Unavailable, RateLimited, ServerError, Network }

    /** One row as the buffer keeps it and as the plugin receives it. */
    internal data class Row(val id: String, val event: String, val at: Long, val error: Boolean, val detail: String)

    /** Where rows live; set by [open] on a background thread. */
    @Volatile private var store: File? = null
    @Volatile private var errorFile: File? = null
    /** Off until the saved setting is read; nothing is recorded or sent before that. */
    @Volatile var enabled: Boolean = false
    internal var clock: () -> Long = System::currentTimeMillis
    @Volatile internal var sender: (suspend (List<Row>) -> SendResult)? = null
    private val sending = AtomicBoolean(false)
    private val lock = Any()
    @Volatile private var generation = 0L
    private var rows = mutableListOf<Row>()
    private var lastSendAt = 0L
    private var backoffUntil = 0L
    private var serverFailures = 0
    /** The sign-in the rows belong to: one account on one server, as an opaque tag; null while this run has no sign-in yet. */
    private var signIn: String? = null
    private val saveQueued = AtomicBoolean(false)
    // One writer: rows are mutated in memory, and every read/write of the files happens on this thread.
    private val writer by lazy {
        Executors.newSingleThreadExecutor { runnable -> Thread(runnable, "beacon-app-log").apply { isDaemon = true } }
    }
    private val sendScope = CoroutineScope(Dispatchers.IO)

    /**
     * Reads the saved rows and sets the files. Call on the application's background scope, before enabling the log: a file read
     * here would be a disk read on the main thread otherwise.
     */
    fun open(file: File, crashes: File) {
        synchronized(lock) {
            generation++
            store = file
            errorFile = crashes
            lastSendAt = 0
            backoffUntil = 0
            serverFailures = 0
            val saved = readSaved(file)
            signIn = saved.first
            rows = saved.second
        }
    }

    /**
     * Binds the rows to the sign-in that will send them. A different account or server means the rows collected under the old one
     * are gone, so no unsent failure of one sign-in can be uploaded by the next. Nothing is dropped while no sign-in is known yet
     * (a fresh install's start row, kept for the account that signs in), and a profile or chat change is the same sign-in.
     */
    internal fun bind(scope: Scope) {
        val tag = signInOf(scope)
        val known = synchronized(lock) { signIn }
        if (known == tag) return
        if (known != null) clear()
        synchronized(lock) { signIn = tag }
        scheduleSave()
    }

    internal fun sendWithResult(send: suspend (List<Row>) -> SendResult) { sender = send }
    internal fun detachSender() { sender = null }

    /** Send now: the marker is a real row, then the newest waiting rows go at once, without the routine gap. */
    fun sendNow(onResult: (Boolean) -> Unit = {}) {
        if (!enabled) { onResult(false); return }
        record("send_now", "sent at " + timeOfDay(clock()))
        val send = sender ?: run { onResult(false); return }
        launchSend(send, pick = { rows.takeLast(MAX_BATCH) }, onResult = onResult)
    }

    /** Called on ordinary traffic: sends whatever is due, never more often than the gap, and never on the request path. */
    fun deliverDue() {
        if (!enabled) return
        val send = sender ?: return
        launchSend(send, pick = { dueLocked() })
    }

    /**
     * One sender at a time. The flag is taken before the batch is chosen, and the send time is stamped when it starts, so a
     * request completing while a send is in flight cannot fire another one.
     */
    private fun launchSend(send: suspend (List<Row>) -> SendResult, pick: () -> List<Row>, onResult: ((Boolean) -> Unit)? = null) {
        if (!sending.compareAndSet(false, true)) { onResult?.invoke(false); return }
        sendScope.launch {
            try {
                val bound = synchronized(lock) { signIn }
                val batch = synchronized(lock) { pick() }
                // Asked again here: a sign-in that replaced this one after the batch was picked gets none of its rows.
                if (batch.isEmpty() || synchronized(lock) { signIn } != bound) return@launch
                synchronized(lock) { lastSendAt = clock() }
                val result = try {
                    send(batch)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (_: Exception) {
                    SendResult.Network
                }
                when (result) {
                    SendResult.Accepted -> {
                        synchronized(lock) { serverFailures = 0 }
                        accepted(batch, clock())
                    }
                    SendResult.Refused -> {
                        synchronized(lock) { serverFailures = 0 }
                        drop(batch)
                    }
                    SendResult.Forbidden -> backoff(FORBIDDEN_BACKOFF_MILLIS)
                    SendResult.Unavailable -> backoff(UNAVAILABLE_BACKOFF_MILLIS)
                    SendResult.RateLimited -> backoff(RATE_LIMIT_BACKOFF_MILLIS)
                    SendResult.ServerError -> {
                        val failures = synchronized(lock) { ++serverFailures }
                        backoff(minOf(10L * 60_000, 30_000L shl (failures - 1).coerceAtMost(5)))
                    }
                    SendResult.Network -> Unit
                }
                onResult?.invoke(result == SendResult.Accepted)
            } finally {
                sending.set(false)
            }
        }
    }

    private fun backoff(millis: Long) = synchronized(lock) {
        backoffUntil = maxOf(backoffUntil, clock() + millis)
    }

    /**
     * Writes one row. [detail] is the app's own words: a URL, query, address or long id in it is replaced by a marker here,
     * so a caller's mistake cannot ship what the log must never hold.
     */
    fun record(event: String, detail: String, error: Boolean = false) {
        if (!enabled || event !in EVENTS) return
        val now = clock()
        val clean = redacted(detail)
        if (clean.isBlank()) return
        synchronized(lock) {
            rows += Row(rowId(now, rows.size), event, now, error, clean.take(DETAIL_MAX))
            trim()
        }
        scheduleSave()
    }

    /** Uncaught crashes: the exception class and its first app frame, written at the crash and sent at the next start. */
    fun crash(error: Throwable) {
        if (!enabled) return
        val file = errorFile ?: return
        val line = clock().toString() + "|" + crashDetail(error)
        runCatching {
            file.parentFile?.mkdirs()
            val existing = file.takeIf { it.isFile }?.readText(Charsets.UTF_8).orEmpty().trimEnd('\n')
            val kept = if (existing.isBlank()) line else existing + "\n" + line
            file.writeText(kept.takeLast(MAX_FILE_BYTES), Charsets.UTF_8)
        }
    }

    /** At the next start, after the saved setting is read: a crash file becomes crash rows and is claimed once. */
    fun recover() {
        if (!enabled) return
        val file = errorFile ?: return
        val text = try { file.takeIf { it.isFile }?.readText(Charsets.UTF_8).orEmpty() } catch (_: IOException) { "" }.trim()
        if (text.isBlank()) return
        runCatching { file.delete() }
        val now = clock()
        text.lineSequence().filter(String::isNotBlank).forEach { line ->
            val at = line.substringBefore('|').toLongOrNull() ?: now
            if (now - at > CRASH_KEEP_MILLIS) return@forEach
            val detail = line.substringAfter('|', "")
            if (detail.isBlank()) return@forEach
            synchronized(lock) {
                rows += Row(rowId(at, rows.size), "crash", at, true, redacted("crash " + detail.removePrefix("crash ")).take(DETAIL_MAX))
                trim()
            }
        }
        scheduleSave()
    }

    /** The switch went off or the account signed out: the rows and both files go, and no queued save may bring them back. */
    fun clear() {
        synchronized(lock) {
            generation++
            rows.clear()
            signIn = null
            lastSendAt = 0
            backoffUntil = 0
            serverFailures = 0
        }
        saveQueued.set(false)
        val gen = generation
        writer.execute {
            if (gen == generation) {
                runCatching { store?.delete() }
                runCatching { errorFile?.delete() }
            }
        }
    }

    /** One row for a request that failed: method, path without ids or query, status, an error class and elapsed ms. */
    internal fun requestFailed(method: String, path: String, error: Throwable, elapsedMs: Long) {
        val failure = error as? ApiFailure
        val status = failure?.status ?: 0
        val timedOut = error is java.net.SocketTimeoutException || error is java.util.concurrent.TimeoutException ||
            error is java.io.InterruptedIOException || error is kotlinx.coroutines.TimeoutCancellationException
        record(if (timedOut) "timeout" else "request_failed",
            failure(method, path, status, errorClass(error), elapsedMs), error = timedOut || status >= 500)
    }

    /** The error's own class name only: no message, which could carry chat text or a token. */
    internal fun errorClass(error: Throwable): String = when (error) {
        is java.net.SocketTimeoutException, is java.io.InterruptedIOException,
        is kotlinx.coroutines.TimeoutCancellationException -> "timeout"
        is java.net.UnknownHostException -> "dns"
        is javax.net.ssl.SSLException -> "tls"
        is java.net.ConnectException -> "connect"
        is java.net.SocketException -> "socket"
        is IOException -> "io"
        else -> error.javaClass.simpleName.take(40).ifBlank { "error" }
    }

    /** Rows due now, oldest first; an error row comes sooner than a routine one, and nothing is sent more often than the gap. */
    internal fun due(): List<Row> = synchronized(lock) { dueLocked() }

    private fun dueLocked(): List<Row> {
        if (!enabled || rows.isEmpty()) return emptyList()
        val now = clock()
        if (now < backoffUntil) return emptyList()
        val gap = if (rows.any { it.error }) ERROR_GAP_MILLIS else SEND_GAP_MILLIS
        if (now - lastSendAt < gap) return emptyList()
        return rows.take(MAX_BATCH).toList()
    }

    internal fun accepted(sent: List<Row>, at: Long) = synchronized(lock) {
        val ids = sent.mapTo(HashSet()) { it.id }
        rows.removeAll { it.id in ids }
        lastSendAt = at
    }.also { scheduleSave() }

    /** A refused batch is dropped whole; the plugin refused every row in it, so keeping the same 40 would retry forever. */
    private fun drop(sent: List<Row>) = synchronized(lock) {
        val ids = sent.mapTo(HashSet()) { it.id }
        rows.removeAll { it.id in ids }
    }.also { scheduleSave() }

    internal fun waiting(): Int = synchronized(lock) { rows.size }

    /** What the buffer holds right now, oldest first. */
    internal fun snapshot(): List<Row> = synchronized(lock) { rows.toList() }

    /** Wait for the single writer to finish everything queued before this call. */
    internal fun flushForTest() {
        runCatching { writer.submit(java.lang.Runnable { }).get(5, TimeUnit.SECONDS) }
    }

    internal fun resetForTest() = synchronized(lock) {
        generation++
        rows.clear()
        signIn = null
        store = null
        errorFile = null
        enabled = false
        lastSendAt = 0
        backoffUntil = 0
        serverFailures = 0
        clock = System::currentTimeMillis
        sender = null
        sending.set(false)
        saveQueued.set(false)
    }

    private fun readSaved(file: File): Pair<String?, MutableList<Row>> {
        val text = try { file.takeIf { it.isFile }?.readText(Charsets.UTF_8).orEmpty() } catch (_: IOException) { "" }
        // A file from before the sign-in binding carries no owner: its rows are dropped rather than risk the next account.
        val saved = try { JSONObject(text) } catch (_: JSONException) { return null to mutableListOf<Row>() }
        val signIn = saved.optString("signIn").takeIf { it.isNotBlank() }
        val rows = saved.optJSONArray("rows") ?: JSONArray()
        return signIn to (0 until rows.length()).mapNotNull { index ->
            val row = rows.optJSONObject(index) ?: return@mapNotNull null
            val event = row.optString("event")
            val detail = row.optString("detail")
            if (event !in EVENTS || detail.isBlank()) null
            else Row(row.optString("id"), event, row.optLong("at"), row.optBoolean("error"), redacted(detail).take(DETAIL_MAX))
        }.takeLast(MAX_ROWS).toMutableList()
    }

    private fun scheduleSave() {
        if (!saveQueued.compareAndSet(false, true)) return
        val gen = generation
        writer.execute {
            saveQueued.set(false)
            if (gen == generation) save()
        }
    }

    private fun save() {
        val file = store ?: return
        val snapshot = synchronized(lock) { rows.toList() }
        if (snapshot.isEmpty()) { runCatching { file.delete() }; return }
        val text = synchronized(lock) {
            fun encode(list: List<Row>) = JSONObject().put("signIn", signIn ?: "").put("rows", JSONArray(list.map {
                JSONObject().put("id", it.id).put("event", it.event).put("at", it.at).put("error", it.error).put("detail", it.detail)
            })).toString()
            var encoded = encode(snapshot)
            if (encoded.toByteArray(Charsets.UTF_8).size > MAX_FILE_BYTES) encoded = encode(snapshot.takeLast(MAX_ROWS / 2))
            encoded
        }
        try {
            file.parentFile?.mkdirs()
            val scratch = File(file.path + ".tmp")
            FileOutputStream(scratch).use { out -> out.write(text.toByteArray(Charsets.UTF_8)) }
            Files.move(scratch.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } catch (_: IOException) { /* a full disk must never break the app it is logging */ }
    }

    /** Oldest rows go first when the buffer is full; an error keeps its place until it ages out. */
    private fun trim() {
        while (rows.size > MAX_ROWS) {
            val routine = rows.indexOfFirst { !it.error }
            rows.removeAt(if (routine >= 0) routine else 0)
        }
    }

    private fun rowId(at: Long, salt: Int): String =
        (at.toString() + ":" + salt + ":" + java.util.UUID.randomUUID()).digest().take(32)

    internal val EVENTS = setOf("app_start", "app_resume", "request_failed", "timeout", "link", "profile_switch",
        "chat_open", "send", "queue", "steer", "call_start_failed", "crash", "send_now", "fold")

    /** Detail without a URL, query, token, address, id, email or file name: each is replaced by one word saying it was there. */
    internal fun redacted(raw: String): String {
        var text = raw.trim()
        text = URL.replace(text, " url: ")
        text = EMAIL.replace(text, " email: ")
        text = TOKEN.replace(text, " token: ")
        text = QUERY.replace(text, " query: ")
        text = FILE_NAME.replace(text, " file: ")
        text = LONG_ID.replace(text, " id: ")
        // The plugin takes only these characters: anything else (a quote, a bracket, an address's @) becomes a space here, so a row
        // the buffer keeps is always a row the plugin accepts.
        text = text.map { if (it in ALLOWED) it else ' ' }.joinToString("")
        return text.replace(WHITESPACE, " ").trim().take(DETAIL_MAX)
    }

    /**
     * A request's route template: the set words of the route, with the value the app put in the path replaced by its name. A
     * failed edit of the profile "work" says /api/profiles/:profile/description, so no name, chat, call or file is ever logged.
     */
    internal fun path(path: String): String {
        val withoutQuery = path.substringBefore('?').substringBefore('#')
        PATH_VALUES.firstOrNull { withoutQuery.startsWith(it.first) }?.let { (prefix, value) ->
            val tail = withoutQuery.removePrefix(prefix).substringAfter('/', "")
            val rest = if (prefix == "/api/providers/oauth/" && tail.startsWith("poll/")) "poll/:flow" else tail
            return (prefix + value + if (rest.isEmpty()) "" else "/" + segments(rest)).take(80)
        }
        return segments(withoutQuery).take(80)
    }

    /** Ids a route carries in its tail go the same way; anything outside [PATH_VALUES] keeps its own shape. */
    private fun segments(path: String): String =
        PATH_SEGMENTS.replace(path) { match -> if (ID_SEGMENT.matches(match.value.removePrefix("/"))) "/id" else match.value }

    /** "POST /api/chat/- 503 io 41ms": every request failure in the shape Hermes' log carries. */
    internal fun failure(method: String, path: String, status: Int, error: String, elapsedMs: Long): String =
        method.uppercase().take(8) + " " + path(path) + " " + (if (status > 0) status.toString() else "-") + " " +
            error.take(40) + " " + elapsedMs.coerceAtLeast(0) + "ms"

    /** The crash's exception class and its first app frame, without its message; the plugin refuses nothing here. */
    internal fun crashDetail(error: Throwable): String {
        val frame = error.stackTrace.firstOrNull { it.className.startsWith("dev.hermes.") }
        val where = frame?.let { " at " + it.className + "." + it.methodName + " " + (it.fileName ?: "?") + ":" + it.lineNumber }.orEmpty()
        return redacted("crash " + error.javaClass.name + where).take(DETAIL_MAX)
    }

    /** One account on one server: a profile or chat change is the same sign-in, another origin or owner is not. */
    private fun signInOf(scope: Scope): String = listOf(scope.origin, scope.nativeProvider, scope.owner).joinToString("\u0000").digest()

    /**
     * Every route the app calls with a value in its path, and the name that value is logged as. R7bLogsSourceTest keeps this list
     * complete: a path built with a value that starts with none of these is a test failure, not a row that names a profile.
     */
    private val PATH_VALUES = listOf(
        "/api/profiles/" to ":profile",
        "/api/sessions/" to ":session",
        "/api/mobile/receipts/" to ":receipt",
        "/api/plugins/beacon/mobile/sessions/" to ":session",
        "/api/plugins/beacon/mobile/calls/" to ":call",
        "/api/plugins/beacon/mobile/notifications/events/" to ":event",
        "/api/plugins/beacon/mobile/notifications/targets/" to ":target",
        "/api/plugins/beacon/mobile/callbacks/" to ":callback",
        "/api/plugins/beacon/mobile/phone/requests/" to ":request",
        "/api/plugins/beacon/devices/" to ":device",
        "/api/cron/jobs/" to ":job",
        "/api/mcp/servers/" to ":server",
        "/api/mcp/oauth/flows/" to ":flow",
        "/api/providers/oauth/" to ":provider",
        "/api/providers/custom-endpoints/" to ":endpoint",
        "/api/actions/" to ":action",
        "/api/plugins/kanban/" to ":board",
    )

    /** The plugin's detail alphabet (mobile.APP_LOG_DETAIL): what a row may carry, so a batch is never refused over one character. */
    private const val ALLOWED = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789 _.,:/=+-"

    internal fun timeOfDay(at: Long): String {
        val time = java.time.Instant.ofEpochMilli(at).atZone(java.time.ZoneId.systemDefault())
        return "%02d:%02d".format(java.util.Locale.ROOT, time.hour, time.minute)
    }

    private val URL = Regex("""(?i)([a-z][a-z0-9+.-]*://|www\.)\S*""")
    private val EMAIL = Regex("""[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,}""")
    private val TOKEN = Regex("""(?i)\b(?:bearer|token|key|cookie|password|secret)[=:]\s*\S+""")
    private val QUERY = Regex("""\?\S*""")
    private val FILE_NAME = Regex("""(?i)\b[\w -]+\.(?:pdf|docx?|xlsx?|pptx?|png|jpe?g|gif|webp|heic|mp4|mov|zip|txt|csv|json|md)\b""")
    private val LONG_ID = Regex("""\b[A-Za-z0-9_-]{24,}\b""")
    private val ID_SEGMENT = Regex("""[A-Za-z0-9_-]{16,}""")
    private val PATH_SEGMENTS = Regex("""/[^/]+""")
    private val WHITESPACE = Regex("""\s+""")
}

/**
 * What a release warning may say about a failure: the exception classes down the cause chain and nothing else. An exception's
 * message can carry Hermes' own text, an address or a host name (OkHttp names the host), and logcat outlives the app in bug
 * reports. Debug, verbose and info calls are stripped from release builds by proguard-rules.pro.
 */
internal fun releaseLogCause(error: Throwable): String =
    generateSequence(error) { it.cause }.take(4).joinToString(" <- ") { it.javaClass.simpleName }

/** A message that is nothing but a provider's own error code, as Firebase spells them (`SERVICE_NOT_AVAILABLE`). */
private val PROVIDER_CODE = Regex("[A-Z][A-Z0-9_]{2,}")

/**
 * [releaseLogCause] plus the one honest detail a message may carry: a provider's error code. A code is fixed text from the
 * library, not something a server or a person wrote, so it cannot bring an address, a host name or Hermes' own words into a bug
 * report. Anything longer or shaped differently than a bare code is still dropped.
 */
internal fun releaseLogCauseAndCode(error: Throwable): String {
    val code = generateSequence(error) { it.cause }.take(8).mapNotNull { it.message?.trim() }.firstOrNull { it.matches(PROVIDER_CODE) }
    return releaseLogCause(error) + if (code == null) "" else " ($code)"
}
