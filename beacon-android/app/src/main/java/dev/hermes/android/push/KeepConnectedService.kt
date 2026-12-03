package dev.hermes.android.push

import dev.hermes.android.core.rows
import dev.hermes.android.core.string
import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.net.Uri
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import dev.hermes.android.BuildConfig
import dev.hermes.android.BeaconActivity
import dev.hermes.android.BeaconApplication
import dev.hermes.android.LIVE_TURN
import dev.hermes.android.R
import dev.hermes.android.core.Scope
import dev.hermes.android.core.digest
import dev.hermes.android.data.AuthContext
import dev.hermes.android.data.AuthStore
import dev.hermes.android.data.ApiFailure
import dev.hermes.android.data.BeaconClient
import dev.hermes.android.data.NativeAuthExpiredException
import dev.hermes.android.data.DeviceRemovalAuthority
import dev.hermes.android.data.authorizesPushSource
import dev.hermes.android.data.cachedScopeFor
import dev.hermes.android.data.requestNeverSent
import dev.hermes.android.data.validNativeProfile
import dev.hermes.android.voice.RelayCallback
import dev.hermes.android.voice.RelayCallbackBinding
import dev.hermes.android.voice.RelayCallbackPhase
import dev.hermes.android.voice.RelayCallbackPreferences
import dev.hermes.android.voice.RelayCallbackProtocol
import dev.hermes.android.voice.RelayCallbackWire
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.io.IOException
import java.util.UUID

internal data class KeepConnectedPage(val events: List<JSONObject>, val nextCursor: Long, val reset: Boolean = false)
internal class KeepConnectedPageException : IOException()
private class KeepConnectedProfilesException : IOException()

internal const val KEEP_CONNECTED_LONG_POLL_SECONDS = 25
internal const val KEEP_CONNECTED_POLL_TIMEOUT_MILLIS = 35_000L
internal const val KEEP_CONNECTED_MAX_PROFILE_POLLS = 8
internal const val KEEP_CONNECTED_CPU_LEASE_MILLIS = 120_000L
internal const val KEEP_CONNECTED_CPU_RENEW_MILLIS = 30_000L
internal const val KEEP_CONNECTED_RESPONSE_FRESH_MILLIS = 90_000L
internal const val KEEP_CONNECTED_HELD_RETRY_MILLIS = 30_000L
/** Bounds the no-wait poll that is the first try after a start or a failure, and the profile list read; Hermes answers both at once. */
internal const val KEEP_CONNECTED_PROBE_TIMEOUT_MILLIS = 15_000L
/** A loop that started no try for this long is stuck: a try ends within 35 s, and a wait between tries within a minute. */
internal const val KEEP_CONNECTED_STALL_MILLIS = 90_000L
internal const val KEEP_CONNECTED_PAUSED = "Android paused Beacon"
internal const val KEEP_CONNECTED_NOT_STARTED = "Android stopped Keep connected"

/**
 * Why the poll loop must start over, or null while it is fine; checked on each 30 s tick of the CPU lease. Both times come from the
 * clock that keeps counting while the phone sleeps, which the poll's own timeouts do not use, so a try stuck on a dead connection while
 * Android paused Beacon cannot hide. A tick that came late means Android paused Beacon (froze it, or let the phone sleep).
 */
internal fun keepConnectedRestartReason(loopAlive: Boolean, sinceBeatMillis: Long, sinceTickMillis: Long): String? = when {
    loopAlive && sinceBeatMillis in 0..KEEP_CONNECTED_STALL_MILLIS -> null
    sinceTickMillis > KEEP_CONNECTED_CPU_RENEW_MILLIS + KEEP_CONNECTED_PROBE_TIMEOUT_MILLIS -> KEEP_CONNECTED_PAUSED
    else -> "Lost the connection to Hermes"
}

/** The foreground connection also gives due update checks an opportunity while Android defers jobs. */
internal suspend fun keepConnectedUpdateChecks(check: suspend () -> Unit) {
    while (currentCoroutineContext().isActive) {
        try { check() }
        catch (error: CancellationException) { throw error }
        catch (_: Exception) { /* The next due check retries; alert delivery has its own coroutine. */ }
        delay(60_000)
    }
}

internal fun freshKeepConnectedStatus(stored: String, lastResponse: Long, now: Long): String =
    if (stored == KeepConnectedService.STATUS_CONNECTED &&
        (lastResponse <= 0 || now < lastResponse || now - lastResponse > KEEP_CONNECTED_RESPONSE_FRESH_MILLIS))
        KeepConnectedService.STATUS_RECONNECTING else stored

internal fun parseKeepConnectedPage(response: JSONObject, after: Long): KeepConnectedPage {
    val rows = response.optJSONArray("events") ?: throw KeepConnectedPageException()
    val next = when (val value = response.opt("next_cursor")) {
        is Int -> value.toLong()
        is Long -> value
        else -> throw KeepConnectedPageException()
    }
    val reset = when (val value = response.opt("reset")) {
        null -> false
        is Boolean -> value
        else -> throw KeepConnectedPageException()
    }
    if (after < 0 || next < 0 || (!reset && next < after) || rows.length() > 100) throw KeepConnectedPageException()
    val events = (0 until rows.length()).map { rows.optJSONObject(it) ?: throw KeepConnectedPageException() }
    return KeepConnectedPage(events, next, reset)
}

internal const val KEEP_CONNECTED_EVENTS_ROUTE = "/api/plugins/beacon/mobile/notifications/events"

/** One page of [profile]'s notices after [after]; with none yet, Hermes holds the answer up to [waitSeconds]. */
internal suspend fun keepConnectedEvents(
    client: BeaconClient,
    profile: String,
    profiles: List<String>,
    after: Long,
    waitSeconds: Int,
    timeoutMillis: Long? = null,
): KeepConnectedPage = parseKeepConnectedPage(
    client.nativeGetForProfile(
        KEEP_CONNECTED_EVENTS_ROUTE,
        profile,
        profiles,
        query = mapOf("after" to after.toString(), "wait" to waitSeconds.toString(), "package" to BuildConfig.APPLICATION_ID),
        maxBytes = 1_048_576,
        timeoutMillis = timeoutMillis,
    ),
    after,
)

internal fun keepConnectedPushData(event: JSONObject): Map<String, String> =
    listOf("source_ref", "event_id", "conversation_ref", "kind", "activity_ref", "expires_at")
        .associateWith(event::optString) + eventCreatedAt(event)

/** C-A: the server row's `created` (epoch seconds, a float) becomes `created_at`, whole seconds; an older Hermes sends none and the alert counts as new. */
private fun eventCreatedAt(event: JSONObject): Map<String, String> =
    event.optDouble("created", Double.NaN).takeIf { it.isFinite() && it > 0 }?.let { mapOf("created_at" to it.toLong().toString()) }.orEmpty()

internal fun keepConnectedFailureReason(profile: String, error: Throwable, profileLabel: String = profile): String = when (error) {
    is NativeAuthExpiredException -> "Hermes sign-in expired"
    is KeepConnectedPageException -> "Hermes returned an invalid notification page"
    is KeepConnectedProfilesException -> "Hermes returned no authorized profiles"
    is ApiFailure -> when {
        error.status == 401 -> "Hermes rejected the connection (401)"
        error.status == 403 -> "Hermes refused profile ${profileLabel.takeIf(String::isNotBlank) ?: profile.takeIf(::validNativeProfile)?.take(32) ?: "current"} (403)"
        error.status == 404 -> "Beacon plugin route missing (404)"
        error.status == 409 -> "Hermes refused the notification request (409)"
        error.status in 500..599 -> "Hermes server error (${error.status})"
        else -> "Hermes request failed (${error.status})"
    }
    // The request never left the phone (no route, no name, refused, connect timeout): the phone or Hermes' computer is unreachable.
    is IOException -> if (requestNeverSent(error)) "Could not reach Hermes"
        // A timeout or a dropped connection after the request left: the link or Hermes, so no blame; the next try uses a fresh connection.
        else "Lost the connection to Hermes"
    else -> "Could not process Hermes notifications"
}

/** The path to Hermes failed (a timeout, a dropped or refused connection) rather than Hermes answering with an error. */
internal fun keepConnectedLinkFailure(error: Throwable): Boolean = error is IOException && error !is ApiFailure &&
    error !is KeepConnectedPageException && error !is KeepConnectedProfilesException && error !is NativeAuthExpiredException

/**
 * When a profile tries again after a lost link: the usual backoff (1 s doubling to a minute), counted from when the failed try
 * began, so a try that already waited out its timeout is not followed by another wait. A long outage (Hermes' computer asleep or
 * off) settles at one try a minute.
 */
internal fun keepConnectedLinkRetryAt(startedAtMillis: Long, completedAtMillis: Long, failures: Int): Long =
    maxOf(completedAtMillis, startedAtMillis + keepConnectedBackoffMs(failures))

/**
 * Closes the Keep connected client's idle pooled connections. A timed-out HTTP/2 poll is cancelled with a stream reset only, so OkHttp
 * keeps its silent connection and would send every retry into it; after a lost link the next try must open a fresh one.
 */
internal fun keepConnectedDropConnections(client: BeaconClient) = client.http.connectionPool.evictAll()

/** At most one early try per this long, however often the phone's networks come and go or it is unlocked. */
internal const val KEEP_CONNECTED_NUDGE_DEBOUNCE_MILLIS = 30_000L

/**
 * Whether a sign that the path may be back (a network appeared under the VPN, the owner unlocked the phone) may cut the wait short:
 * only while Keep connected is reconnecting, and at most once per [debounceMillis], so a flapping network adds at most one try per
 * 30 s. While connected it does nothing.
 */
internal class KeepConnectedNudge(private val nowMillis: () -> Long, private val debounceMillis: Long = KEEP_CONNECTED_NUDGE_DEBOUNCE_MILLIS) {
    private var lastAt: Long? = null

    @Synchronized fun allow(status: String): Boolean {
        if (status != KeepConnectedService.STATUS_RECONNECTING) return false
        val now = nowMillis()
        if (lastAt?.let { now - it in 0 until debounceMillis } == true) return false
        lastAt = now
        return true
    }
}

private fun logKeepConnectedFailure(error: Throwable) {
    if (BuildConfig.DEBUG) {
        val status = (error as? ApiFailure)?.status?.toString() ?: "-"
        android.util.Log.d("KeepConnected", "notification poll failed type=${error.javaClass.simpleName} status=$status")
    }
}

internal sealed interface KeepConnectedCycle {
    data object Connected : KeepConnectedCycle
    data class Reconnecting(val delayMillis: Long) : KeepConnectedCycle
    data object SignedOut : KeepConnectedCycle
}

internal class KeepConnectedCursors(
    private val read: (String) -> String?,
    private val write: (String, String) -> Boolean,
    private val nativeProvider: String = "",
) {
    fun readIfPresent(origin: String, owner: String, profile: String): Long? =
        read(key(origin, owner, profile))?.toLongOrNull()?.takeIf { it >= 0 }

    fun read(origin: String, owner: String, profile: String): Long = readIfPresent(origin, owner, profile) ?: 0

    fun advance(origin: String, owner: String, profile: String, cursor: Long) {
        require(cursor >= read(origin, owner, profile)) { "Notification cursor moved backwards" }
        check(write(key(origin, owner, profile), cursor.toString())) { "Could not persist notification cursor" }
    }

    fun reset(origin: String, owner: String, profile: String, cursor: Long) {
        require(cursor >= 0) { "Invalid notification cursor" }
        check(write(key(origin, owner, profile), cursor.toString())) { "Could not persist notification cursor" }
    }

    private fun key(origin: String, owner: String, profile: String) =
        "cursor:${if (nativeProvider.isEmpty()) "$origin\u0000$owner\u0000$profile".digest() else Scope(origin, owner, profile, nativeProvider = nativeProvider).key}"
}

internal fun keepConnectedBackoffMs(failures: Int): Long =
    (1_000L * (1L shl (failures - 1).coerceIn(0, 6))).coerceAtMost(60_000L)

internal const val KEEP_CONNECTED_MIN_CYCLE_MILLIS = 500L
internal fun keepConnectedPollDelay(cycleDurationMillis: Long): Long =
    (KEEP_CONNECTED_MIN_CYCLE_MILLIS - cycleDurationMillis.coerceAtLeast(0)).coerceAtLeast(0)

/** One cursor and one admission callback per authorized Hermes profile. */
internal class KeepConnectedPoller(
    private val origin: String,
    private val owner: String,
    private val cursors: KeepConnectedCursors,
    /** The authorized profiles. The argument is true while the link to Hermes is lost, when a reader can skip a refresh. */
    private val profiles: suspend (linkDown: Boolean) -> List<String>,
    private val signedInProfile: suspend () -> String = { "" },
    private val nowMillis: () -> Long = { System.nanoTime() / 1_000_000L },
    private val poll: suspend (String, Long) -> KeepConnectedPage,
    private val onEvent: suspend (String, JSONObject) -> Unit,
    private val initialize: suspend (String, Long) -> KeepConnectedPage = poll,
    private val profileLabel: (String) -> String = { it },
    /** False while Android would drop what a poll returns; the page is then left unread, so nothing is lost. */
    private val canPresent: () -> Boolean = { true },
    /** How many events wait unread because they cannot be shown now; 0 once a page is delivered. */
    private val onBacklog: (Int) -> Unit = {},
    /** A poll Hermes answers without waiting: the first try after a start or a failure, so one answer shows the connection at once. */
    private val probe: suspend (String, Long) -> KeepConnectedPage = poll,
    /** Runs after a cycle that lost the link, once no poll is in flight, so the next try opens a fresh connection. */
    private val onLinkFailure: () -> Unit = {},
) {
    private data class ProfileFailure(val attempts: Int, val retryAtMillis: Long, val reason: String)
    private data class ProfilePollResult(val profile: String, val failure: Exception?, val completedAtMillis: Long, val startedAtMillis: Long)

    private val profileFailures = linkedMapOf<String, ProfileFailure>()
    // A new poller (a start, or a restart after a network change) has not heard from Hermes yet either.
    private var started = false
    // The last cycle lost the link and the signed-in profile got no answer; a Connected cycle clears it, even if another profile timed out.
    private var linkDown = false
    private var primaryProfile = ""
    private var discoveryFailures = 0
    private var discoveryRetryAtMillis = 0L
    private var discoveryFailureReason = ""
    private var stopped = false
    val lastFailureReason: String
        get() = if (discoveryFailureReason.isNotBlank()) discoveryFailureReason
        else profileFailures[primaryProfile]?.reason ?: profileFailures.values.lastOrNull()?.reason.orEmpty()

    suspend fun pollOnce(): KeepConnectedCycle {
        if (stopped) return KeepConnectedCycle.SignedOut
        val now = nowMillis()
        if (discoveryRetryAtMillis > now) return KeepConnectedCycle.Reconnecting(discoveryRetryAtMillis - now)
        val authorized = try {
            profiles(linkDown).filter(::validNativeProfile).distinct().take(256)
        } catch (error: NativeAuthExpiredException) {
            stopped = true
            discoveryFailureReason = keepConnectedFailureReason("", error)
            return KeepConnectedCycle.SignedOut
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            recordDiscoveryFailure(error)
            return KeepConnectedCycle.Reconnecting(discoveryRetryAtMillis - nowMillis())
        }
        if (authorized.isEmpty()) {
            recordDiscoveryFailure(KeepConnectedProfilesException())
            return KeepConnectedCycle.Reconnecting(discoveryRetryAtMillis - nowMillis())
        }
        discoveryFailures = 0
        discoveryRetryAtMillis = 0L
        discoveryFailureReason = ""
        profileFailures.keys.retainAll(authorized.toSet())
        primaryProfile = signedInProfile().takeIf { it in authorized } ?: authorized.first()

        val cycleNow = nowMillis()
        val due = authorized.filter { profile -> profileFailures[profile]?.retryAtMillis?.let { cycleNow >= it } ?: true }
        if (due.isEmpty()) {
            val retryAt = profileFailures[primaryProfile]?.retryAtMillis ?: cycleNow
            return KeepConnectedCycle.Reconnecting((retryAt - cycleNow).coerceAtLeast(1L))
        }
        var anySucceeded = false
        var linkLost = false
        // A profile that failed last time, or any profile on a new poller, asks without waiting first, so the cycle ends as soon as Hermes answers.
        val recovering = due.filterTo(mutableSetOf()) { !started || it in profileFailures }
        started = true
        try {
            coroutineScope {
                // Eight keeps the normal five-profile owner concurrent while bounding larger accounts.
                val permits = Semaphore(KEEP_CONNECTED_MAX_PROFILE_POLLS)
                val channel = Channel<ProfilePollResult>(KEEP_CONNECTED_MAX_PROFILE_POLLS)
                val firstPollAcks = due.associateWith { CompletableDeferred<Unit>() }
                val workers = due.map { profile -> launch {
                    var firstPoll = true
                    // Let each fast profile resume as soon as its first result is recorded, without waiting for peers.
                    while (currentCoroutineContext().isActive) {
                        val result = pollProfile(profile, permits, quick = firstPoll && profile in recovering)
                        channel.send(result)
                        if (result.failure != null) break
                        if (firstPoll) {
                            firstPoll = false
                            firstPollAcks.getValue(profile).await()
                        }
                    }
                } }
                val completedProfiles = mutableSetOf<String>()
                try {
                    while (completedProfiles.size < due.size) {
                        val result = channel.receive()
                        if (result.failure == null) anySucceeded = true
                        if (result.failure?.let(::keepConnectedLinkFailure) == true) linkLost = true
                        recordProfileResult(result)
                        if (completedProfiles.add(result.profile) && result.failure == null && completedProfiles.size < due.size) {
                            firstPollAcks.getValue(result.profile).complete(Unit)
                        }
                    }
                } finally {
                    workers.forEach { it.cancel() }
                    withContext(NonCancellable) { workers.joinAll() }
                    while (true) {
                        val queued = channel.tryReceive().getOrNull() ?: break
                        if (queued.failure == null) anySucceeded = true
                        if (queued.failure?.let(::keepConnectedLinkFailure) == true) linkLost = true
                        recordProfileResult(queued)
                    }
                    channel.close()
                }
            }
        } catch (_: NativeAuthExpiredException) {
            stopped = true
            discoveryFailureReason = keepConnectedFailureReason(primaryProfile, NativeAuthExpiredException())
            return KeepConnectedCycle.SignedOut
        } catch (error: CancellationException) {
            throw error
        }
        // Every worker has joined, so the silent connection is idle now and can be closed.
        if (linkLost) onLinkFailure()
        val primaryFailure = profileFailures[primaryProfile]
        linkDown = linkLost && primaryFailure != null
        return if (primaryFailure == null) KeepConnectedCycle.Connected
        else KeepConnectedCycle.Reconnecting(if (anySucceeded) KEEP_CONNECTED_MIN_CYCLE_MILLIS else (primaryFailure.retryAtMillis - nowMillis()).coerceAtLeast(1L))
    }

    /**
     * Makes every waiting retry due now and keeps each failure count, so exactly one try goes out at once and the backoff after it
     * is what it would have been. For a sign that the path may be back (a network appeared, the owner unlocked the phone).
     */
    fun retryNow() {
        val now = nowMillis()
        for (entry in profileFailures.entries) entry.setValue(entry.value.copy(retryAtMillis = minOf(entry.value.retryAtMillis, now)))
        discoveryRetryAtMillis = minOf(discoveryRetryAtMillis, now)
    }

    private suspend fun pollProfile(profile: String, permits: Semaphore, quick: Boolean): ProfilePollResult {
        val startedAt = nowMillis()
        return try {
            val savedCursor = cursors.readIfPresent(origin, owner, profile)
            if (savedCursor == null) {
                var after = 0L
                var pages = 0
                while (true) {
                    val page = permits.withPermit { initialize(profile, after) }
                    if (page.nextCursor < 0 || (!page.reset && page.nextCursor < after) || page.events.size > 100) throw KeepConnectedPageException()
                    when {
                        page.reset -> { after = page.nextCursor; break }
                        page.events.isEmpty() -> { after = page.nextCursor; break }
                        page.nextCursor <= after -> throw KeepConnectedPageException()
                        else -> after = page.nextCursor
                    }
                    pages++
                    if (pages > 1_000) throw KeepConnectedPageException()
                }
                cursors.reset(origin, owner, profile, after)
                return ProfilePollResult(profile, null, nowMillis(), startedAt)
            }
            val after = savedCursor
            var held = false
            val page = permits.withPermit {
                val result = if (quick) probe(profile, after) else poll(profile, after)
                if (result.nextCursor < 0 || (!result.reset && result.nextCursor < after) || result.events.size > 100) throw KeepConnectedPageException()
                if (result.events.isNotEmpty() && !canPresent()) {
                    // F17: alerts that cannot be shown stay on Hermes; the cursor waits so they arrive, quietly, once they can.
                    held = true
                    onBacklog(result.events.size)
                    return@withPermit result
                }
                result.events.forEach { onEvent(profile, it) }
                if (result.events.isNotEmpty()) onBacklog(0)
                if (result.reset) cursors.reset(origin, owner, profile, result.nextCursor)
                else cursors.advance(origin, owner, profile, result.nextCursor)
                result
            }
            if (held) {
                // The same page would return at once, so wait before asking again.
                delay(KEEP_CONNECTED_HELD_RETRY_MILLIS)
                return ProfilePollResult(profile, null, nowMillis(), startedAt)
            }
            if (!quick && (page.events.isEmpty() || page.nextCursor == after)) {
                // Avoid spinning if an empty or non-advancing long poll returns before the 500 ms minimum cycle.
                keepConnectedPollDelay(nowMillis() - startedAt).takeIf { it > 0 }?.let { delay(it) }
            }
            ProfilePollResult(profile, null, nowMillis(), startedAt)
        } catch (error: NativeAuthExpiredException) {
            throw error
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            logKeepConnectedFailure(error)
            ProfilePollResult(profile, error, nowMillis(), startedAt)
        }
    }

    private fun recordProfileResult(result: ProfilePollResult) {
        val error = result.failure
        if (error == null) profileFailures.remove(result.profile)
        else {
            val attempts = (profileFailures[result.profile]?.attempts ?: 0) + 1
            profileFailures.remove(result.profile)
            profileFailures[result.profile] = ProfileFailure(
                attempts,
                if (keepConnectedLinkFailure(error)) keepConnectedLinkRetryAt(result.startedAtMillis, result.completedAtMillis, attempts)
                else result.completedAtMillis + keepConnectedBackoffMs(attempts),
                keepConnectedFailureReason(result.profile, error, profileLabel(result.profile)),
            )
        }
    }

    private fun recordDiscoveryFailure(error: Exception) {
        discoveryFailures += 1
        discoveryFailureReason = keepConnectedFailureReason("", error)
        discoveryRetryAtMillis = nowMillis() + keepConnectedBackoffMs(discoveryFailures)
        logKeepConnectedFailure(error)
    }
}

internal data class PreparedKeepConnectedCall(
    val call: RelayCallback,
    val binding: RelayCallbackBinding,
    val preferences: RelayCallbackPreferences,
    val protocol: RelayCallbackProtocol,
    val scope: Scope,
)

internal fun keepConnectedCallData(event: JSONObject, now: Long): Map<String, String> = mapOf(
    "source_ref" to event.optString("source_ref"),
    "event_id" to event.optString("event_id"),
    "conversation_ref" to event.optString("conversation_ref"),
    "kind" to "incoming_call",
    // Whole seconds round down so the local card cannot outlive the Relay action receipt.
    "expires_at" to minOf(event.getLong("expires_at"), (now + RelayCallback.ringWindowMs()) / 1_000L).toString(),
)

/**
 * chat-live: a turn that ended while the app was not in front saves its chat over the connection Keep connected already holds, so the
 * return paints the reply at once. Only a chat the app followed (its own turn record) is written. A live frame saved in the last
 * [KEEP_CONNECTED_CHAT_FRAME_FRESH_MILLIS] means the chat's own stream is writing the cache itself; a turn Hermes still runs keeps
 * the record for that stream, and only a released turn deletes the record and its saved frame.
 */
internal suspend fun cacheSettledChat(cache: dev.hermes.android.data.ProjectionCache, client: BeaconClient, scope: Scope, session: String) {
    if (session.isBlank() || !validOpaque(session) || !scope.sameAccount(client.scope) || scope.profile != client.auth.profile) return
    val chat = scope.session(session)
    val record = cache.read(chat, LIVE_TURN) ?: return
    val stream = runCatching { JSONObject(record).string("stream_id") }.getOrDefault("")
    val frameAt = stream.takeIf(::validOpaque)?.let { kind -> runCatching { cache.updatedAt(chat, "live:$kind") }.getOrNull() }
    if (frameAt != null && frameAt > 0 && System.currentTimeMillis() - frameAt < KEEP_CONNECTED_CHAT_FRAME_FRESH_MILLIS) return
    val reader = client.detached()
    try {
        val response = reader.get("/api/session", mapOf("session_id" to session))
        val fresh = response.optJSONObject("session") ?: response
        if (fresh.string("session_id") != session || fresh.string("profile") != chat.profile || fresh.optJSONArray("messages") == null) return
        cache.writeSession(chat, response.toString())
        // Hermes still runs a newer turn: its own stream owns the record, and only that stream may release it.
        if (!(fresh.opt("active_stream_id") as? String).isNullOrBlank()) return
        cache.delete(chat, LIVE_TURN)
        if (stream.isNotBlank() && validOpaque(stream)) cache.delete(chat, "live:$stream")
    } finally { reader.closeNative() }
}
/** How recently the chat's own stream saved a live frame, when the service leaves the cache to it. */
internal const val KEEP_CONNECTED_CHAT_FRAME_FRESH_MILLIS = 15_000L

internal fun keepConnectedLoopNeedsRestart(
    jobActive: Boolean,
    runningOrigin: String?,
    runningOwner: String?,
    requestedOrigin: String,
    requestedOwner: String,
    runningProvider: String? = null,
    requestedProvider: String? = null,
): Boolean = !jobActive || runningOrigin != requestedOrigin || runningOwner != requestedOwner || runningProvider != requestedProvider

internal fun keepConnectedRetirementMatches(expected: String, current: String, expectedStart: Int, currentStart: Int): Boolean =
    expected.isNotBlank() && expected == current && (expectedStart == 0 || expectedStart == currentStart)

/** A 1.1.1 switch whose owner is still signed in but not yet verified by this version; a signed-out phone keeps the plain stop. */
internal fun keepConnectedAwaitsVerification(savedProvider: String?, origin: String, owner: String, verified: Scope?, storedOwner: String): Boolean =
    savedProvider.isNullOrEmpty() && origin.isNotBlank() && owner.isNotBlank() && verified == null && storedOwner == owner

/** 1.1.1 saved the switch without a provider; only the verified sign-in of the same origin and owner may supply it, once. */
internal fun keepConnectedProviderToStamp(savedProvider: String?, savedOrigin: String, savedOwner: String, verified: Scope): String? =
    verified.nativeProvider.takeIf { savedProvider.isNullOrEmpty() && it.isNotBlank() && savedOrigin == verified.origin && savedOwner == verified.owner }

/** Translate only the plugin's event fields into the reviewed local Relay reducer envelope. */
internal fun prepareKeepConnectedCall(
    scope: Scope,
    event: JSONObject,
    enabled: Boolean,
    now: Long,
    elapsed: Long,
): PreparedKeepConnectedCall? {
    val eventId = event.optString("event_id")
    val source = event.optString("source_ref")
    val profile = event.optString("profile")
    val session = event.optString("session_id")
    val owner = event.optString("owner_id")
    val seconds = when (val value = event.opt("expires_at")) {
        is Int -> value.toLong()
        is Long -> value
        else -> return null
    }
    val window = RelayCallback.ringWindowMs()
    if (event.optString("kind") != "incoming_call" || event.optString("state") != "pending" ||
        event.optString("callback_id") != eventId || owner != scope.owner || profile != scope.profile ||
        event.optString("conversation_id") != session || session.isBlank() || session.length > 512 ||
        !validOpaque(source) || !validOpaque(eventId) || !validOpaque(event.optString("conversation_ref")) ||
        seconds <= 0 || now < 0 || now > Long.MAX_VALUE - window
    ) return null
    val serverExpiry = runCatching { Math.multiplyExact(seconds, 1_000L) }.getOrNull() ?: return null
    val expires = minOf(serverExpiry, now + window)
    if (!enabled || expires <= now) return null
    val created = expires - window
    if (created < 0) return null

    val connectionId = if (scope.nativeProvider.isEmpty()) "${scope.origin}\u0000${scope.owner}\u0000${scope.profile}".digest() else scope.copy(session = "").key
    val binding = RelayCallbackBinding(connectionId, source, profile, session, scope.origin, scope.owner)
    val preferences = RelayCallbackPreferences(connectionId, calls = true, keepConnected = enabled)
    val payload = JSONObject()
        .put("call_id", eventId)
        .put("device_id", source)
        .put("profile", profile)
        .put("session_id", session)
        .put("title", "Hermes")
        .put("reason", "")
        .put("created_at", created)
        .put("expires_at", expires)
        .put("status", "ringing")
    val protocol = RelayCallbackProtocol()
    val call = protocol.receive(
        RelayCallbackWire.envelope("phone.call.invite", payload, eventId),
        binding,
        preferences,
        now,
        elapsed,
    ) ?: return null
    return call.takeIf { it.phase == RelayCallbackPhase.Ringing }
        ?.let { PreparedKeepConnectedCall(it, binding, preferences, protocol, scope) }
}

class KeepConnectedService : Service() {
    @Volatile private var activeGeneration = ""
    @Volatile private var activeStartId = 0
    private val serviceScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO)
    private var pollJob: kotlinx.coroutines.Job? = null
    private var pollOrigin: String? = null
    private var pollOwner: String? = null
    private var pollProvider: String? = null
    private var promoted = false
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    // The default network as its callback last reported it. Asking ConnectivityManager right after onLost can still
    // return the network just lost, and no later callback would correct it, so the CPU lease would outlive the network.
    @Volatile private var callbackNetwork: Network? = null
    @Volatile private var callbackHeard = false
    private var awakeJob: kotlinx.coroutines.Job? = null
    // When the poll loop last started a try or ended a wait (elapsedRealtime); the CPU lease's tick restarts a loop that stopped.
    @Volatile private var loopBeat = 0L
    private var updatesJob: kotlinx.coroutines.Job? = null
    // Signs that the path may be back while reconnecting (see KeepConnectedNudge): a network under the VPN, an unlock.
    private val nudge = KeepConnectedNudge({ SystemClock.elapsedRealtime() })
    private val retrySignal = Channel<Unit>(Channel.CONFLATED)
    private var underlyingCallback: ConnectivityManager.NetworkCallback? = null
    private var unlockReceiver: BroadcastReceiver? = null

    /** One early try on a fresh connection, only while reconnecting and at most once per 30 s; nothing while connected. */
    private fun retryIfReconnecting() {
        if (activeInstance === this && nudge.allow(status(this))) retrySignal.trySend(Unit)
    }

    private fun online(): Boolean = if (callbackHeard) callbackNetwork != null else hasNetwork(this)

    private fun protectBackgroundDelivery() {
        if (!promoted) return
        if (!online()) { awakeJob?.cancel(); awakeJob = null; return }
        if (awakeJob?.isActive == true) return
        awakeJob = serviceScope.launch {
            val wake = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "$packageName:notifications")
                .apply { setReferenceCounted(false) }
            try {
                var tickedAt = SystemClock.elapsedRealtime()
                while (currentCoroutineContext().isActive) {
                    wake.acquire(KEEP_CONNECTED_CPU_LEASE_MILLIS)
                    val now = SystemClock.elapsedRealtime()
                    val sinceTick = now - tickedAt
                    tickedAt = now
                    android.os.Handler(mainLooper).post { superviseLoop(sinceTick) }
                    delay(KEEP_CONNECTED_CPU_RENEW_MILLIS)
                }
            } catch (error: CancellationException) { throw error }
            catch (error: Exception) {
                setStatus(this@KeepConnectedService, STATUS_RECONNECTING, keepConnectedFailureReason("", error))
                stopSelf()
            } finally { if (wake.isHeld) wake.release() }
        }
    }

    /** Main thread: a loop that is gone or stopped trying starts over on a fresh connection, and the notice says why. */
    private fun superviseLoop(sinceTick: Long) {
        if (activeInstance !== this || !isEnabled(this)) return
        val origin = pollOrigin ?: return
        val owner = pollOwner ?: return
        val provider = pollProvider ?: return
        if (preferences(this).getString(KEY_STATUS, STATUS_OFF) in setOf(STATUS_OFF, STATUS_SIGNED_OUT)) return
        val reason = keepConnectedRestartReason(pollJob?.isActive == true, SystemClock.elapsedRealtime() - loopBeat, sinceTick) ?: return
        setStatus(this, STATUS_RECONNECTING, reason)
        restartPoll(origin, owner, provider)
    }

    private fun restartPoll(origin: String, owner: String, nativeProvider: String) {
        val previous = pollJob
        previous?.cancel()
        pollOrigin = origin
        pollOwner = owner
        pollProvider = nativeProvider
        loopBeat = SystemClock.elapsedRealtime()
        pollJob = serviceScope.launch {
            // A try stuck where cancelling cannot reach it (a blocked call) must not hold the new loop back.
            withTimeoutOrNull(KEEP_CONNECTED_PROBE_TIMEOUT_MILLIS) { previous?.join() }
            runLoop(origin, owner, nativeProvider)
        }
    }

    override fun onCreate() {
        super.onCreate()
        activeInstance = this
        val unlock = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) { if (intent.action == Intent.ACTION_USER_PRESENT) retryIfReconnecting() }
        }
        if (runCatching { ContextCompat.registerReceiver(this, unlock, IntentFilter(Intent.ACTION_USER_PRESENT), ContextCompat.RECEIVER_NOT_EXPORTED) }.isSuccess) {
            unlockReceiver = unlock
        }
        val connectivity = getSystemService(ConnectivityManager::class.java) ?: return
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) { callbackNetwork = network; callbackHeard = true; networkChanged() }
            override fun onLost(network: Network) { if (callbackNetwork == network) callbackNetwork = null; callbackHeard = true; networkChanged() }
            private fun networkChanged() {
                android.os.Handler(mainLooper).post {
                    if (activeInstance === this@KeepConnectedService && isEnabled(this@KeepConnectedService)) {
                        protectBackgroundDelivery()
                        // The reconnecting line says "back online" only while there is no network, so it follows the network too.
                        updateNotification()
                        val origin = pollOrigin
                        val owner = pollOwner
                        val provider = pollProvider
                        if (origin != null && owner != null && provider != null) {
                            setStatus(this@KeepConnectedService, STATUS_RECONNECTING, "Network changed")
                            restartPoll(origin, owner, provider)
                        }
                    }
                }
            }
        }
        try { connectivity.registerDefaultNetworkCallback(callback); networkCallback = callback }
        catch (_: Exception) { /* Poll timeout still bounds recovery if Android refuses the callback. */ }
        // With a VPN on (the owner's Tailscale) the default network is the VPN, so a 5G or Wi-Fi change under it fires nothing
        // above. A real network appearing may mean the path is back.
        val underlying = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = retryIfReconnecting()
        }
        try {
            val request = NetworkRequest.Builder().addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN).build()
            connectivity.registerNetworkCallback(request, underlying)
            underlyingCallback = underlying
        } catch (_: Exception) { /* The next try still comes within a minute. */ }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_RETIRE) {
            val request = stopRequested.get()?.takeIf { it.id == intent.getStringExtra(EXTRA_RETIREMENT) }
            if (request != null) {
                val accepted = acceptsRetirement(request)
                stopRequested.compareAndSet(request, null)
                if (accepted) {
                    cancelSignInNotification(this)
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelfResult(startId)
                    return START_NOT_STICKY
                }
            }
            // A rejected command may have created this instance; initialize only a never-started service.
            if (activeStartId != 0 || promoted) return START_STICKY
        }
        if (intent?.action == ACTION_STOP) {
            if (stopFromNotification(this, intent.getStringExtra(EXTRA_STOP_TOKEN))) {
                (lifecycleContext(this) as BeaconApplication).push.invalidateKeepConnectedInvitations()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelfResult(startId)
                return START_NOT_STICKY
            }
            return START_STICKY
        }
        startPending.set(false)
        val requestedStop = stopRequested.get()
        val retire = requestedStop != null && acceptsRetirement(requestedStop)
        if (requestedStop != null && (!requestedStop.queued || retire)) stopRequested.compareAndSet(requestedStop, null)
        if (retire || !isEnabled(this)) {
            // A startForegroundService() start must promote before it stops, or Android crashes the app.
            if (promote()) stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelfResult(startId)
            return START_NOT_STICKY
        }
        activeGeneration = ensureStopToken(this)
        activeStartId = startId
        if (!promote()) {
            setStatus(this, STATUS_RECONNECTING, KEEP_CONNECTED_NOT_STARTED)
            stopSelfResult(startId)
            return START_NOT_STICKY
        }
        protectBackgroundDelivery()
        if (updatesJob?.isActive != true && !(BuildConfig.DEBUG && applicationForTest != null)) {
            val app = lifecycleContext(this) as BeaconApplication
            updatesJob = serviceScope.launch { keepConnectedUpdateChecks { app.updates.backgroundCheck() } }
        }
        val prefs = preferences(this)
        val origin = prefs.getString(KEY_ORIGIN, "").orEmpty()
        val owner = prefs.getString(KEY_OWNER, "").orEmpty()
        val provider = prefs.getString(KEY_NATIVE_PROVIDER, "").orEmpty()
        if (keepConnectedLoopNeedsRestart(pollJob?.isActive == true, pollOrigin, pollOwner, origin, owner, pollProvider, provider)) {
            setStatus(this, STATUS_STARTING)
            restartPoll(origin, owner, provider)
        }
        return START_STICKY
    }

    private fun acceptsRetirement(request: StopRequest): Boolean {
        val prefs = preferences(this)
        return synchronized(deliveryLock) {
            keepConnectedRetirementMatches(request.generation, prefs.getString(KEY_STOP_TOKEN, "").orEmpty(), request.startId, activeStartId) &&
                (request.instance == null || request.instance === this) &&
                (activeGeneration.isEmpty() || activeGeneration == request.generation) &&
                (request.authority?.ifCurrent {} != false)
        }
    }

    override fun onDestroy() {
        awakeJob?.cancel()
        updatesJob?.cancel()
        pollJob?.cancel()
        networkCallback?.let { runCatching { getSystemService(ConnectivityManager::class.java)?.unregisterNetworkCallback(it) } }
        networkCallback = null
        underlyingCallback?.let { runCatching { getSystemService(ConnectivityManager::class.java)?.unregisterNetworkCallback(it) } }
        underlyingCallback = null
        unlockReceiver?.let { runCatching { unregisterReceiver(it) } }
        unlockReceiver = null
        pollOrigin = null
        pollOwner = null
        pollProvider = null
        serviceScope.cancel()
        if (activeInstance === this) activeInstance = null
        super.onDestroy()
    }

    @SuppressLint("ForegroundServiceType")
    private fun promote(): Boolean = try {
        ensureChannel()
        val notification = connectionNotification(this)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
        promoted = true
        true
    } catch (_: Exception) {
        false
    }

    private suspend fun runLoop(origin: String, owner: String, nativeProvider: String) {
        val app = lifecycleContext(this) as BeaconApplication
        val prefs = preferences(this)
        if (origin.isBlank() || owner.isBlank() || nativeProvider.isBlank()) {
            setStatus(this, STATUS_SIGNED_OUT)
            stopSelf()
            return
        }
        val cursors = KeepConnectedCursors(
            read = { key -> prefs.getString(key, null) },
            write = { key, value -> prefs.edit().putString(key, value).commit() },
            nativeProvider = nativeProvider,
        )
        var client: BeaconClient? = null
        var authorizedProfiles = emptyList<String>()
        var profileDisplayNames = emptyMap<String, String>()
        var profilesReadAt = 0L
        val poller = KeepConnectedPoller(
            origin = origin,
            owner = owner,
            cursors = cursors,
            profiles = profiles@ { linkDown ->
                val auth = app.auth.read(origin)
                val cached = auth.cachedScopeFor(origin, replacingAccount = false)
                if (cached == null || cached.owner != owner || cached.nativeProvider != nativeProvider) throw NativeAuthExpiredException()
                val current = client
                if (current == null || current.auth.profile != auth.profile || current.auth.bearer != auth.bearer) {
                    current?.closeNative()
                    client = createClient(app, auth)
                    profilesReadAt = 0L
                }
                val profileClient = requireNotNull(client)
                // While the link is lost a refresh would be one more connection attempt per try; the cached list will do.
                if (linkDown && authorizedProfiles.isNotEmpty()) return@profiles authorizedProfiles
                if (profilesReadAt > 0 && SystemClock.elapsedRealtime() - profilesReadAt < 300_000L) return@profiles authorizedProfiles
                // Bounded like the probe: on a silent connection the read would otherwise wait out the client's minute, and then
                // the polls should not go into that connection either.
                val profiles = try {
                    withTimeoutOrNull(KEEP_CONNECTED_PROBE_TIMEOUT_MILLIS) { profileClient.nativeGet("/api/profiles").rows("profiles") }
                        .also { if (it == null) keepConnectedDropConnections(profileClient) }
                }
                catch (error: NativeAuthExpiredException) { throw error }
                catch (error: CancellationException) { throw error }
                catch (error: ApiFailure) { if (error.status == 401) throw NativeAuthExpiredException() else null }
                catch (_: IOException) { null }
                catch (_: Exception) { null }
                authorizedProfiles = profiles?.map { it.string("name").trim() }?.filter(::validNativeProfile)?.distinct()?.take(256)
                    ?: listOf(profileClient.auth.profile).filter(::validNativeProfile)
                profileDisplayNames = profiles.orEmpty().associate { row ->
                    val id = row.string("name").trim()
                    id to (row.string("display_name").trim().takeIf(String::isNotBlank) ?: id)
                }
                if (profiles != null && authorizedProfiles.isNotEmpty()) profilesReadAt = SystemClock.elapsedRealtime()
                authorizedProfiles
            },
                poll = { profile, after ->
                    keepConnectedEvents(requireNotNull(client), profile, authorizedProfiles, after, KEEP_CONNECTED_LONG_POLL_SECONDS, KEEP_CONNECTED_POLL_TIMEOUT_MILLIS)
                        .also { prefs.edit().putLong(KEY_LAST_RESPONSE, SystemClock.elapsedRealtime()).putLong(KEY_HEARD_AT, System.currentTimeMillis()).apply() }
                },
                initialize = { profile, after ->
                    keepConnectedEvents(requireNotNull(client), profile, authorizedProfiles, after, 0)
                        .also { prefs.edit().putLong(KEY_LAST_RESPONSE, SystemClock.elapsedRealtime()).putLong(KEY_HEARD_AT, System.currentTimeMillis()).apply() }
                },
                probe = { profile, after ->
                    keepConnectedEvents(requireNotNull(client), profile, authorizedProfiles, after, 0, KEEP_CONNECTED_PROBE_TIMEOUT_MILLIS)
                        .also { prefs.edit().putLong(KEY_LAST_RESPONSE, SystemClock.elapsedRealtime()).putLong(KEY_HEARD_AT, System.currentTimeMillis()).apply() }
                },
                onLinkFailure = { client?.let(::keepConnectedDropConnections) },
                signedInProfile = { client?.auth?.profile.orEmpty() },
                onEvent = { profile, event ->
                    if (event.optString("kind") == "incoming_call") deliverIncomingCall(app, origin, owner, profile, nativeProvider, event)
                    // Hermes saw a new Beacon release: this phone checks the release Hermes read and posts the update notice at once.
                    else if (event.optString("kind") == "app_update") serviceScope.launch {
                        val document = runCatching { requireNotNull(client).nativeGetForProfile(RELEASE_ROUTE, profile, authorizedProfiles, maxBytes = 262_144) }.getOrNull()
                        runCatching { app.updates.releaseAnnounced(document) }
                    }
                    else if (app.push.bindKeepConnectedSource(Scope(origin, owner, profile, nativeProvider = nativeProvider), event.optString("source_ref"))) {
                        val data = keepConnectedPushData(event)
                        receivePush(this, data)
                        // This service already holds a live connection, so the real text replaces the placeholder now; the
                        // deferred preview job, which strict phones may hold back for a long time, is only the fallback.
                        serviceScope.launch { runCatching { refreshNotificationPreview(this@KeepConnectedService, data.getValue("source_ref"), data.getValue("event_id"), data.getValue("conversation_ref"), data.getValue("kind")) } }
                    }
                    // chat-live: the reply of a turn that ended while the app was away is saved on the chat's own cache now.
                    if (event.optString("kind") in setOf("completion", "failure")) serviceScope.launch {
                        val session = event.string("session_id").ifBlank { event.string("conversation_id") }
                        runCatching { cacheSettledChat(app.cache, requireNotNull(client), Scope(origin, owner, profile, nativeProvider = nativeProvider), session) }
                    }
                },
                profileLabel = { profile -> profileDisplayNames[profile] ?: profile },
                canPresent = { androidx.core.app.NotificationManagerCompat.from(this).areNotificationsEnabled() },
                onBacklog = { held -> DeliveryLog.setHeld(this, held) },
            )
        retrySignal.tryReceive()
        try {
            while (currentCoroutineContext().isActive && isEnabledFor(this, Scope(origin, owner, "default", nativeProvider = nativeProvider))) {
                loopBeat = SystemClock.elapsedRealtime()
                val current = app.auth.read(origin)
                val cached = current.cachedScopeFor(origin, replacingAccount = false)
                if (cached == null || cached.owner != owner || cached.nativeProvider != nativeProvider) {
                    setStatus(this, STATUS_SIGNED_OUT)
                    stopSelf()
                    return
                }
                val cycleStarted = SystemClock.elapsedRealtime()
                when (val result = poller.pollOnce()) {
                    KeepConnectedCycle.Connected -> {
                        // Clear the stale sign-in prompt before anything can observe "Connected".
                        getSystemService(NotificationManager::class.java).cancel(SIGN_IN_NOTIFICATION_ID)
                        setStatus(this, STATUS_CONNECTED, poller.lastFailureReason)
                        retrySignal.tryReceive()
                        delay(keepConnectedPollDelay(SystemClock.elapsedRealtime() - cycleStarted))
                    }
                    is KeepConnectedCycle.Reconnecting -> {
                        setStatus(this, STATUS_RECONNECTING, poller.lastFailureReason)
                        // A network appearing under the VPN or an unlock cuts the wait short: one try on a fresh connection. The failure
                        // counts stay, so the wait after that try is what it would have been.
                        if (withTimeoutOrNull(result.delayMillis) { retrySignal.receive() } != null) {
                            client?.let(::keepConnectedDropConnections)
                            poller.retryNow()
                        }
                        loopBeat = SystemClock.elapsedRealtime()
                    }
                    KeepConnectedCycle.SignedOut -> {
                        setStatus(this, STATUS_SIGNED_OUT, poller.lastFailureReason)
                        app.push.invalidateKeepConnectedInvitations()
                        postSignInNotification()
                        stopSelf()
                        return
                    }
                }
            }
        } finally {
            client?.closeNative()
            if (!isEnabled(this)) setStatus(this, STATUS_OFF)
        }
    }

    private fun deliverIncomingCall(app: BeaconApplication, origin: String, owner: String, profile: String, nativeProvider: String, event: JSONObject) {
        val scope = Scope(origin, owner, profile, nativeProvider = nativeProvider)
        if (!app.auth.read(origin).authorizesPushSource(scope)) return
        val source = event.optString("source_ref")
        val eventId = event.optString("event_id")
        val now = System.currentTimeMillis()
        val token = app.push.prepareKeepConnectedCall(scope, event, now, SystemClock.elapsedRealtime()) ?: return
        receiveKeepConnectedCall(this, keepConnectedCallData(event, now), token)
        if (!app.push.hasKeepConnectedInvitation(source, eventId, token)) {
            app.push.removeKeepConnectedCallback(source, eventId, token)
        }
    }

    private fun postSignInNotification() = postSignInNotification(this, "Sign in again", "Your Hermes sign-in expired. Sign in to keep getting calls.", "Sign in again")

    private fun ensureChannel() = ensureChannel(this)

    private fun connectionNotification(context: Context): android.app.Notification {
        val status = status(context)
        // The English line is translated with a {name} slot, then the assistant's name goes in.
        val (englishTitle, englishBody) = keepConnectedNotificationText(status, "{name}", failureReason(context), hasNetwork(context))
        val title = serviceText(context, englishTitle).replace("{name}", dev.hermes.android.data.currentAssistantName)
        val body = serviceText(context, englishBody).replace("{name}", dev.hermes.android.data.currentAssistantName)
        val stop = Intent(context, KeepConnectedService::class.java)
            .setAction(ACTION_STOP)
            .setData(Uri.parse("beacon://keep-connected/stop/${stopToken(context)}"))
            .putExtra(EXTRA_STOP_TOKEN, stopToken(context))
        val stopPending = PendingIntent.getService(context, 1, stop, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        return NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_beacon_notification)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setContentIntent(openAppPendingIntent(context, 1))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .addAction(0, "Stop", stopPending)
            .build()
    }

    /** True unless Android reports no usable network; an unreadable answer counts as online so the line never blames a missing network. */
    private fun hasNetwork(context: Context): Boolean = runCatching {
        val connectivity = context.getSystemService(ConnectivityManager::class.java)
        connectivity.getNetworkCapabilities(connectivity.activeNetwork)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
    }.getOrDefault(true)

    private fun updateNotification() {
        if (!promoted) return
        runCatching { getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, connectionNotification(this)) }
    }

    companion object {
        const val PREFS = "keep-connected"
        const val KEY_ENABLED = "enabled"
        const val KEY_LAST_RESPONSE = "last_response_elapsed"
        /** Wall-clock time of the last answer from Hermes, for "Heard from Hermes"; the elapsed key above decides freshness. */
        const val KEY_HEARD_AT = "heard_at"
        const val KEY_ORIGIN = "origin"
        const val KEY_OWNER = "owner"
        const val KEY_NATIVE_PROVIDER = "native_provider"
        const val KEY_STATUS = "status"
        // The release document Hermes read from GitHub, for an app_update event.
        const val RELEASE_ROUTE = "/api/plugins/beacon/mobile/release"
        const val KEY_REASON = "reason"
        private const val KEY_STOP_TOKEN = "stop_token"
        private const val KEY_ADMISSION = "delivery_admission"
        const val STATUS_OFF = "off"
        const val STATUS_STARTING = "starting"
        const val STATUS_CONNECTED = "connected"
        const val STATUS_RECONNECTING = "reconnecting"
        const val STATUS_SIGNED_OUT = "signed_out"
        private const val CHANNEL_ID = "beacon_keep_connected"
        private const val NOTIFICATION_ID = 4082
        private const val SIGN_IN_NOTIFICATION_ID = 4083
        private const val ACTION_START = "dev.hermes.android.push.KEEP_CONNECTED_START"
        private const val ACTION_STOP = "dev.hermes.android.push.KEEP_CONNECTED_STOP"
        private const val ACTION_RETIRE = "dev.hermes.android.push.KEEP_CONNECTED_RETIRE"
        private const val EXTRA_STOP_TOKEN = "stop_token"
        private const val EXTRA_RETIREMENT = "retirement"
        private val deliveryLock = Any()
        private class StopRequest(val generation: String, val authority: DeviceRemovalAuthority?, val instance: KeepConnectedService?, val startId: Int) {
            val id = UUID.randomUUID().toString()
            @Volatile var queued = false
        }

        @Volatile internal var clientFactoryForTest: ((AuthContext, AuthStore) -> BeaconClient)? = null
        @Volatile internal var applicationForTest: BeaconApplication? = null
        @Volatile private var activeInstance: KeepConnectedService? = null

        internal fun lifecycleContext(context: Context): Context = if (BuildConfig.DEBUG) applicationForTest ?: context.applicationContext else context.applicationContext
        private fun preferences(context: Context) = lifecycleContext(context).getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        fun isEnabled(context: Context): Boolean = preferences(context).getBoolean(KEY_ENABLED, false)
        fun status(context: Context): String {
            val prefs = preferences(context)
            return freshKeepConnectedStatus(prefs.getString(KEY_STATUS, STATUS_OFF) ?: STATUS_OFF, prefs.getLong(KEY_LAST_RESPONSE, 0), SystemClock.elapsedRealtime())
        }
        fun failureReason(context: Context): String = preferences(context).getString(KEY_REASON, "").orEmpty()
        fun isEnabledFor(context: Context, scope: Scope): Boolean {
            val prefs = preferences(context)
            return prefs.getBoolean(KEY_ENABLED, false) && prefs.getString(KEY_ORIGIN, null) == scope.origin &&
                prefs.getString(KEY_OWNER, null) == scope.owner && scope.nativeProvider.isNotBlank() &&
                prefs.getString(KEY_NATIVE_PROVIDER, null) == scope.nativeProvider
        }

        internal fun isHoldingProcessFor(context: Context, scope: Scope): Boolean =
            activeInstance?.promoted == true && isEnabledFor(context, scope)

        fun setEnabled(context: Context, auth: AuthContext?, enabled: Boolean) {
            if (!enabled) {
                val request = synchronized(deliveryLock) { stopRequest(preferences(context)).also { disablePreference(context) } }
                (lifecycleContext(context) as? BeaconApplication)?.push?.invalidateKeepConnectedInvitations()
                requestStop(context, request)
                return
            }
            val current = requireNotNull(auth) { "Sign in with Hermes before enabling Keep connected" }
            val authorized = current.cachedScopeFor(current.origin, replacingAccount = false)
            require(authorized != null && authorized.owner == current.owner) { "Sign in with Hermes before enabling Keep connected" }
            val prefs = preferences(context)
            val app = lifecycleContext(context) as BeaconApplication
            val captured = synchronized(app.auth) { app.auth.incidentAdmission(authorized)?.let { it to app.auth.deviceRemovalAuthority(authorized) } }
            check(captured?.second != null) { "Sign-in changed while enabling Keep connected" }
            val retained = synchronized(deliveryLock) { captured.second!!.ifCurrent {
                check(prefs.edit().putBoolean(KEY_ENABLED, true).putString(KEY_ORIGIN, current.origin)
                    .putString(KEY_OWNER, current.owner).putString(KEY_NATIVE_PROVIDER, current.nativeProvider).putString(KEY_STATUS, STATUS_STARTING).putString(KEY_REASON, "")
                    .putString(KEY_ADMISSION, captured.first).putString(KEY_STOP_TOKEN, UUID.randomUUID().toString()).commit()) { "Could not enable Keep connected" }
            } }
            check(retained) { "Sign-in changed while enabling Keep connected" }
            start(context)
        }

        /** A push woke this process: if Keep connected is on but Android stopped it, start it again (it needs no app open). */
        fun rearmFromPush(context: Context) {
            if (isEnabled(context) && activeInstance == null) startIfEnabled(context)
        }

        fun startIfEnabled(context: Context) {
            val prefs = preferences(context)
            if (!prefs.getBoolean(KEY_ENABLED, false)) return
            val invalidRequest = synchronized(deliveryLock) { stopRequest(prefs) }
            val origin = prefs.getString(KEY_ORIGIN, null).orEmpty()
            val owner = prefs.getString(KEY_OWNER, null).orEmpty()
            val app = lifecycleContext(context) as? BeaconApplication ?: return
            val auth = app.auth.read(origin)
            val scope = auth.cachedScopeFor(origin, replacingAccount = false)
            val savedProvider = prefs.getString(KEY_NATIVE_PROVIDER, null)
            scope?.let { keepConnectedProviderToStamp(savedProvider, origin, owner, it) }
                ?.let { prefs.edit().putString(KEY_NATIVE_PROVIDER, it).apply() }
            if (origin.isBlank() || owner.isBlank() || scope == null || !isEnabledFor(context, scope)) {
                setStatus(context, STATUS_SIGNED_OUT)
                app.push.invalidateKeepConnectedInvitations()
                // A 1.1.1 switch waits for Beacon to verify the saved owner's sign-in once; say so instead of going quiet.
                if (keepConnectedAwaitsVerification(savedProvider, origin, owner, scope, auth.owner)) {
                    postSignInNotification(context, "Open Beacon", "Open Beacon once to keep receiving calls.", "Open Beacon")
                } else cancelSignInNotification(context)
                requestStop(context, invalidRequest)
                return
            }
            val captured = synchronized(app.auth) { app.auth.incidentAdmission(scope)?.let { it to app.auth.deviceRemovalAuthority(scope) } } ?: return
            val retained = synchronized(deliveryLock) { captured.second?.ifCurrent {
                if (prefs.getString(KEY_ADMISSION, null) != captured.first) {
                    check(prefs.edit().putString(KEY_ADMISSION, captured.first).putString(KEY_STOP_TOKEN, UUID.randomUUID().toString()).commit())
                }
            } == true }
            if (!retained) return
            ensureStopToken(context)
            if (status(context) == STATUS_OFF || status(context) == STATUS_SIGNED_OUT) setStatus(context, STATUS_STARTING)
            start(context)
        }

        internal fun onUserSignedOut(context: Context, authority: DeviceRemovalAuthority) {
            // Resolve storage before the guard; no lifecycle, protocol or notification callback holds AuthStore.
            val delivery = DeliveryLog.accountPreferences(context)
            val prefs = preferences(context)
            var request: StopRequest? = null
            val accepted = synchronized(deliveryLock) { authority.ifCurrent {
                DeliveryLog.clearAccountTimes(delivery, prefs)
                if (prefs.getString(KEY_ORIGIN, null) == authority.scope.origin &&
                    prefs.getString(KEY_OWNER, null) == authority.scope.owner && prefs.getString(KEY_NATIVE_PROVIDER, null) == authority.scope.nativeProvider) {
                    check(prefs.edit().putString(KEY_STATUS, STATUS_SIGNED_OUT).putString(KEY_REASON, "").commit())
                    request = stopRequest(prefs, authority)
                }
            } }
            if (!accepted) return
            (lifecycleContext(context) as? BeaconApplication)?.push?.invalidateKeepConnectedInvitations(authority)
            request?.let { requestStop(context, it) }
        }

        internal fun createClient(app: BeaconApplication, auth: AuthContext): BeaconClient =
            clientFactoryForTest?.invoke(auth, app.auth) ?: BeaconClient(auth, app.auth, persistContext = false)

        private fun start(context: Context) {
            startPending.set(true)
            try {
                ContextCompat.startForegroundService(context.applicationContext, Intent(context.applicationContext, KeepConnectedService::class.java).setAction(ACTION_START))
            } catch (_: Exception) {
                startPending.set(false)
                // A running service keeps its own status; this one never started, and only opening Beacon can start it.
                if (activeInstance == null) setStatus(context, STATUS_RECONNECTING, KEEP_CONNECTED_NOT_STARTED)
            }
        }

        /** A start Android has not delivered yet; stopping the service then crashes the app, because it never promoted. */
        private val startPending = java.util.concurrent.atomic.AtomicBoolean(false)
        private val stopRequested = java.util.concurrent.atomic.AtomicReference<StopRequest?>(null)

        /**
         * Stops the service. While a start is still on its way, the stop is left to [onStartCommand], which promotes first
         * and then stops; stopping it from outside before that would make Android kill Beacon.
         */
        private fun stopRequest(prefs: android.content.SharedPreferences, authority: DeviceRemovalAuthority? = null): StopRequest {
            val token = prefs.getString(KEY_STOP_TOKEN, null)?.takeIf(String::isNotBlank) ?: UUID.randomUUID().toString().also {
                check(prefs.edit().putString(KEY_STOP_TOKEN, it).commit())
            }
            val service = activeInstance
            return StopRequest(token, authority, service, service?.activeStartId ?: 0)
        }
        private fun requestStop(context: Context, request: StopRequest = synchronized(deliveryLock) { stopRequest(preferences(context)) }) {
            stopRequested.set(request)
            if (activeInstance == null && !startPending.get()) {
                stopRequested.compareAndSet(request, null)
                if (request.authority?.ifCurrent {} != false) cancelSignInNotification(context)
            } else if (!startPending.get()) {
                val target = lifecycleContext(context)
                request.queued = true
                target.startService(Intent(target, KeepConnectedService::class.java).setAction(ACTION_RETIRE).putExtra(EXTRA_RETIREMENT, request.id))
            }
        }

        private fun setStatus(context: Context, status: String, reason: String = "") {
            val prefs = preferences(context)
            if (prefs.getString(KEY_STATUS, null) == status && prefs.getString(KEY_REASON, "") == reason) return
            prefs.edit().putString(KEY_STATUS, status).putString(KEY_REASON, reason).apply()
            activeInstance?.updateNotification()
        }

        private fun disablePreference(context: Context) {
            val prefs = preferences(context)
            check(prefs.edit().putBoolean(KEY_ENABLED, false).putString(KEY_STATUS, STATUS_OFF).putString(KEY_REASON, "").commit()) { "Could not stop Keep connected" }
            cancelSignInNotification(context)
        }

        private fun cancelSignInNotification(context: Context) {
            context.applicationContext.getSystemService(NotificationManager::class.java).cancel(SIGN_IN_NOTIFICATION_ID)
        }

        private fun stopToken(context: Context): String = ensureStopToken(context)
        private fun ensureStopToken(context: Context): String {
            val prefs = preferences(context)
            prefs.getString(KEY_STOP_TOKEN, null)?.takeIf(String::isNotBlank)?.let { return it }
            val value = UUID.randomUUID().toString()
            check(prefs.edit().putString(KEY_STOP_TOKEN, value).commit()) { "Could not create Keep connected stop action" }
            return value
        }

        private fun stopFromNotification(context: Context, token: String?): Boolean {
            val prefs = preferences(context)
            return synchronized(deliveryLock) {
                if (token.isNullOrBlank() || prefs.getString(KEY_STOP_TOKEN, null) != token || !prefs.getBoolean(KEY_ENABLED, false)) false
                else { disablePreference(context); true }
            }
        }

        private fun postSignInNotification(context: Context, title: String, text: String, action: String) {
            try {
                ensureChannel(context)
                val pending = openAppPendingIntent(context, 2)
                val notification = NotificationCompat.Builder(context, CHANNEL_ID)
                    .setSmallIcon(R.drawable.ic_beacon_notification)
                    .setContentTitle(title)
                    .setContentText(text)
                    .setContentIntent(pending)
                    .setAutoCancel(true)
                    .setPriority(NotificationCompat.PRIORITY_LOW)
                    .addAction(0, action, pending)
                    .build()
                context.applicationContext.getSystemService(NotificationManager::class.java).notify(SIGN_IN_NOTIFICATION_ID, notification)
            } catch (_: SecurityException) { }
        }

        private fun ensureChannel(context: Context) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
            val manager = context.applicationContext.getSystemService(NotificationManager::class.java)
            if (manager.getNotificationChannel(CHANNEL_ID) == null) {
                manager.createNotificationChannel(NotificationChannel(CHANNEL_ID, "Keep connected", NotificationManager.IMPORTANCE_LOW).apply {
                    description = "Keeps you reachable for incoming calls."
                    setShowBadge(false)
                })
            }
        }

        private fun openAppPendingIntent(context: Context, requestCode: Int): PendingIntent {
            val open = Intent(context, BeaconActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            return PendingIntent.getActivity(context, requestCode, open, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        }
    }
}

/** The Keep connected notification. Android already shows the app's name above it; the body names the assistant (its rename, or the default). */
internal fun keepConnectedText(status: String, assistant: String): Pair<String, String> = when (status) {
    KeepConnectedService.STATUS_RECONNECTING -> "Reconnecting…" to "$assistant can call you again once you're back online."
    KeepConnectedService.STATUS_STARTING -> "Connecting…" to "Getting ready so $assistant can call you."
    KeepConnectedService.STATUS_SIGNED_OUT -> "Signed out" to "Sign in again so $assistant can call you."
    KeepConnectedService.STATUS_OFF -> "Keep connected is off" to "Turn it on in Settings › Notifications so $assistant can call you."
    else -> "Connected" to "$assistant can call you."
}

/** What the notification shows now: with a network, a reconnecting line says why in short words; with none, it keeps the generic line. */
internal fun keepConnectedNotificationText(status: String, assistant: String, reason: String, online: Boolean): Pair<String, String> =
    if (status == KeepConnectedService.STATUS_RECONNECTING && online) "Reconnecting…" to keepConnectedReasonText(reason)
    else keepConnectedText(status, assistant)

/** The stored [keepConnectedFailureReason] in user words. The tests run every reason through it, so a reworded reason shows up there. */
internal fun keepConnectedReasonText(reason: String): String {
    // A status ends the reason ("… (403)"); a profile name in the middle can't pass for one.
    val status = reason.substringAfterLast('(', "").removeSuffix(")").toIntOrNull()
    return when {
        reason == "Hermes sign-in expired" || status == 401 -> "Sign in again"
        // 1.2.0 stored "did not answer in time" for every timeout; the first cycle after an update replaces it. No reason: a
        // "Connected" that heard nothing for 90 s, which the CPU lease's next tick restarts.
        reason.isBlank() || reason == "Lost the connection to Hermes" || reason == "Hermes did not answer in time" -> "Lost the connection to Hermes. Retrying…"
        reason == "Network changed" -> "Network changed. Retrying…"
        reason == KEEP_CONNECTED_PAUSED -> "Android paused Beacon. Retrying…"
        reason == KEEP_CONNECTED_NOT_STARTED -> "Open Beacon to reconnect."
        // Also what a phone sees while Hermes' computer is asleep or off, so it does not blame the phone's connection.
        reason == "Could not reach Hermes" -> "Can't reach Hermes. Retrying…"
        status == 403 || status == 409 -> "Hermes refused the connection. Retrying…"
        status == 404 -> "Check Beacon on Hermes."
        else -> "Hermes had a problem. Retrying…"
    }
}

/** Why the last Beacon process ended, in user words, only when it explains a stopped Keep connected; a crash or a normal exit explains nothing. */
internal fun processStopLabel(reason: Int): String? = when (reason) {
    android.app.ApplicationExitInfo.REASON_SIGNALED, android.app.ApplicationExitInfo.REASON_LOW_MEMORY,
    android.app.ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE, android.app.ApplicationExitInfo.REASON_DEPENDENCY_DIED,
    android.app.ApplicationExitInfo.REASON_OTHER, android.app.ApplicationExitInfo.REASON_FREEZER -> "Stopped by Android"
    android.app.ApplicationExitInfo.REASON_USER_REQUESTED, android.app.ApplicationExitInfo.REASON_USER_STOPPED -> "Force-stopped"
    else -> null
}

/** A stop is worth showing only while Keep connected is on and not connected, and only while it is recent. */
internal fun explainingStop(stop: Pair<String, Long>?, keepConnectedEnabled: Boolean, keepConnectedStatus: String, now: Long): String? =
    stop?.takeIf { keepConnectedEnabled && keepConnectedStatus != KeepConnectedService.STATUS_CONNECTED && now - it.second in 0..STOP_REMEMBERED_MILLIS }?.first

internal const val STOP_REMEMBERED_MILLIS = 3 * 24 * 3_600_000L

/**
 * What this phone itself saw, kept locally with no server help: the last alert, the last answer from Hermes, a test's arrival, how many
 * alerts wait because they could not be shown, when Firebase dropped some, and why the last process ended. Times are wall-clock milliseconds.
 */
internal object DeliveryLog {
    private const val PREFS = "notification-delivery"
    private const val KEY_LAST_ALERT = "last_alert_at"
    private const val KEY_HEARD = "heard_at"
    private const val KEY_TEST_EVENT = "test_event"
    private const val KEY_TEST_AT = "test_at"
    private const val KEY_HELD = "held"
    private const val KEY_DROPPED = "dropped_at"
    private const val KEY_STOP_LABEL = "stop_label"
    private const val KEY_STOP_AT = "stop_at"
    private fun prefs(context: Context) = KeepConnectedService.lifecycleContext(context).getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    internal fun accountPreferences(context: Context) = prefs(context)

    /** An alert reached this phone on either path; a test also remembers its event id, which is what the Send a test button waits for. */
    fun recordArrival(context: Context, kind: String, event: String, now: Long = System.currentTimeMillis()) {
        val edit = prefs(context).edit().putLong(KEY_LAST_ALERT, now)
        if (kind == "test") edit.putString(KEY_TEST_EVENT, event).putLong(KEY_TEST_AT, now)
        edit.apply()
    }
    fun lastAlertAt(context: Context): Long = prefs(context).getLong(KEY_LAST_ALERT, 0)
    fun testArrivedAt(context: Context, event: String): Long? {
        val prefs = prefs(context)
        return prefs.getLong(KEY_TEST_AT, 0).takeIf { event.isNotBlank() && prefs.getString(KEY_TEST_EVENT, null) == event && it > 0 }
    }
    fun markHeard(context: Context, now: Long = System.currentTimeMillis()) { prefs(context).edit().putLong(KEY_HEARD, now).apply() }
    /** The newest sign of life from Hermes: a poll answer, a status read or an alert. */
    fun heardAt(context: Context): Long = maxOf(
        prefs(context).getLong(KEY_HEARD, 0), KeepConnectedService.lifecycleContext(context).getSharedPreferences(KeepConnectedService.PREFS, Context.MODE_PRIVATE).getLong(KeepConnectedService.KEY_HEARD_AT, 0), lastAlertAt(context))
    fun setHeld(context: Context, count: Int) { prefs(context).edit().putInt(KEY_HELD, count.coerceAtLeast(0)).apply() }
    fun held(context: Context): Int = prefs(context).getInt(KEY_HELD, 0)
    fun recordDropped(context: Context, now: Long = System.currentTimeMillis()) { prefs(context).edit().putLong(KEY_DROPPED, now).apply() }
    fun droppedAt(context: Context): Long = prefs(context).getLong(KEY_DROPPED, 0)

    /**
     * Forgets what the previous account's alerts left behind (last alert, test event, held and dropped alerts, and the Keep connected poll's heard time),
     * so the next owner does not read another account's times. Why the previous process stopped belongs to the phone and stays.
     */
    fun clearAccountTimes(context: Context) {
        clearAccountTimes(prefs(context), KeepConnectedService.lifecycleContext(context).getSharedPreferences(KeepConnectedService.PREFS, Context.MODE_PRIVATE))
    }
    internal fun clearAccountTimes(delivery: android.content.SharedPreferences, keep: android.content.SharedPreferences) {
        delivery.edit().remove(KEY_LAST_ALERT).remove(KEY_HEARD).remove(KEY_TEST_EVENT).remove(KEY_TEST_AT).remove(KEY_HELD).remove(KEY_DROPPED).apply()
        keep.edit().remove(KeepConnectedService.KEY_HEARD_AT).apply()
    }

    /** Remembers why the previous process ended; Android keeps only a few, so this runs at every start. */
    fun recordProcessExit(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        val newest = runCatching {
            context.getSystemService(android.app.ActivityManager::class.java)?.getHistoricalProcessExitReasons(context.packageName, 0, 1)?.firstOrNull()
        }.getOrNull() ?: return
        val label = processStopLabel(newest.reason)
        val edit = prefs(context).edit()
        if (label == null) edit.remove(KEY_STOP_LABEL).remove(KEY_STOP_AT) else edit.putString(KEY_STOP_LABEL, label).putLong(KEY_STOP_AT, newest.timestamp)
        edit.apply()
    }
    fun lastStop(context: Context): Pair<String, Long>? {
        val prefs = prefs(context)
        val label = prefs.getString(KEY_STOP_LABEL, null) ?: return null
        return label to prefs.getLong(KEY_STOP_AT, 0)
    }
}

/** How long the Send a test button waits for its own event to arrive on either path. */
internal const val TEST_ARRIVAL_WAIT_MILLIS = 15_000L

/** Waits for [arrivedAt] to report the test event, checking every [stepMillis]; null when [waitMillis] passes first. [delayFor] is replaceable so tests need no real time. */
internal suspend fun awaitTestArrival(
    waitMillis: Long = TEST_ARRIVAL_WAIT_MILLIS,
    stepMillis: Long = 250,
    delayFor: suspend (Long) -> Unit = { delay(it) },
    arrivedAt: () -> Long?,
): Long? {
    var waited = 0L
    while (true) {
        arrivedAt()?.let { return it }
        if (waited >= waitMillis) return null
        delayFor(stepMillis)
        waited += stepMillis
    }
}
