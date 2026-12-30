package dev.hermes.android.push

import android.app.NotificationManager
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.os.Build
import android.os.SystemClock
import dev.hermes.android.BeaconApplication
import dev.hermes.android.core.Scope
import dev.hermes.android.core.string
import dev.hermes.android.core.trustedOrigin
import dev.hermes.android.data.ApiFailure
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

internal const val LIVE_UPDATE_MIN_INTERVAL_MS = 15_000L
internal const val LIVE_UPDATE_MAX_INTERVAL_MS = 60_000L
/** Android draws ten pieces at most, and the last one is the work still open; one more and it draws a single plain bar. */
internal const val LIVE_UPDATE_MAX_SEGMENTS = 9
/** Android draws four points at most. */
internal const val LIVE_UPDATE_MAX_MARKS = 4

/** A turn's tools become the bar's segments, capped at what Android draws. */
internal fun liveUpdateSegmentCount(toolCount: Int): Int = toolCount.coerceIn(0, LIVE_UPDATE_MAX_SEGMENTS)

internal fun liveUpdateSegments(route: JSONObject?): Int {
    val raw = (route?.opt("tool_count") as? Number)?.toDouble() ?: return 0
    if (!raw.isFinite() || raw < 0 || raw > Int.MAX_VALUE) return 0
    val count = raw.toInt()
    return if (count.toDouble() == raw) liveUpdateSegmentCount(count) else 0
}

/** The first live update is allowed at once; after that only one every fifteen seconds. */
internal fun liveUpdateAllowed(lastUpdateAt: Long, now: Long): Boolean =
    lastUpdateAt <= 0L || now - lastUpdateAt >= LIVE_UPDATE_MIN_INTERVAL_MS

/** A progress bar never shrinks when an older or partial detail read has fewer tools. */
internal fun nextLiveUpdateSegments(previous: Int, route: JSONObject?): Int =
    maxOf(previous.coerceIn(0, LIVE_UPDATE_MAX_SEGMENTS), liveUpdateSegments(route))

/** Where the turn asked for approval: after the [place] pieces done by then, never at the very start, which Android leaves out. The newest stay. */
internal fun liveUpdateMarks(previous: List<Int>, place: Int): List<Int> =
    (previous + place.coerceAtLeast(1)).distinct().takeLast(LIVE_UPDATE_MAX_MARKS)

internal fun liveUpdateSupported(sdk: Int): Boolean = sdk >= 36

/** A changed segment resets the next read to fifteen seconds; an unchanged turn backs off up to a minute. */
internal fun nextLiveUpdateDelayMs(previousMs: Long, changed: Boolean): Long =
    if (changed) LIVE_UPDATE_MIN_INTERVAL_MS else
        (previousMs.coerceAtMost(LIVE_UPDATE_MAX_INTERVAL_MS / 2) * 2).coerceIn(LIVE_UPDATE_MIN_INTERVAL_MS, LIVE_UPDATE_MAX_INTERVAL_MS)

internal fun matchesWorkingRoute(route: JSONObject, source: String, event: String, activity: String, scope: Scope): Boolean =
    route.string("source_ref") == source && route.string("event_id") == event && route.string("owner_id") == scope.owner &&
        route.string("profile") == scope.profile && route.string("activity_ref") == activity && route.string("kind") == "working"

/**
 * One-slot refresh chain: a request that arrives while a refresh runs becomes one follow-up after it finishes, so a notice
 * posted during a read is never dropped. A failed schedule is reported rather than thrown.
 */
internal class LiveUpdateChain<T>(
    private val pending: (T) -> Boolean,
    private val schedule: (T, Long) -> Boolean,
    private val onFailure: (T) -> Unit,
) {
    private var running = false
    private var requested = false

    @Synchronized fun ensure(target: T) {
        if (running) { requested = true; return }
        if (!pending(target)) post(target, LIVE_UPDATE_MIN_INTERVAL_MS)
    }

    @Synchronized fun started() { running = true; requested = false }

    @Synchronized fun finished(target: T, again: Boolean, delayMs: Long = LIVE_UPDATE_MIN_INTERVAL_MS) {
        val followUp = again || requested
        requested = false
        running = false
        if (followUp) post(target, delayMs)
    }

    @Synchronized fun stopped() { running = false; requested = false }

    private fun post(target: T, delayMs: Long) {
        if (!schedule(target, delayMs)) onFailure(target)
    }
}

internal data class LiveUpdateRun(val again: Boolean, val changed: Boolean)

/** Refreshes active own-turn working notices on Android 16, at most once per fifteen seconds. */
class LiveUpdateRefreshJob : JobService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var work: Job? = null

    override fun onStartJob(params: JobParameters): Boolean {
        dev.hermes.android.data.PhoneMetrics.jobRan()
        chain.started()
        work?.cancel()
        work = scope.launch {
            var again = false
            var changed = false
            try {
                val run = refreshActiveLiveUpdates(this@LiveUpdateRefreshJob)
                again = run.again
                changed = run.changed
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                again = notificationStorage { hasActiveLiveUpdate(this@LiveUpdateRefreshJob) } == true
                changed = false
            } finally {
                jobFinished(params, false)
                if (isActive) {
                    delayMs = if (again) nextLiveUpdateDelayMs(delayMs, changed) else LIVE_UPDATE_MIN_INTERVAL_MS
                    chain.finished(this@LiveUpdateRefreshJob, again, delayMs)
                }
            }
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        work?.cancel()
        chain.stopped()
        delayMs = LIVE_UPDATE_MIN_INTERVAL_MS
        return true
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val JOB_ID = 7244
        private const val LOG_TAG = "BeaconPush"
        @Volatile private var delayMs = LIVE_UPDATE_MIN_INTERVAL_MS

        private val chain = LiveUpdateChain<Context>(
            pending = { context -> context.getSystemService(JobScheduler::class.java)?.getPendingJob(JOB_ID) != null },
            schedule = { context, delay ->
                val scheduler = context.getSystemService(JobScheduler::class.java)
                val job = JobInfo.Builder(JOB_ID, ComponentName(context, LiveUpdateRefreshJob::class.java))
                    .setMinimumLatency(delay).build()
                scheduler != null && runCatching { scheduler.schedule(job) == JobScheduler.RESULT_SUCCESS }.getOrDefault(false)
            },
            onFailure = { android.util.Log.w(LOG_TAG, "Android could not schedule the live progress refresh") },
        )

        /** Schedules the single chain of progress reads while an own-turn working notice is alive. */
        internal fun ensure(context: Context) {
            if (liveUpdateSupported(Build.VERSION.SDK_INT)) {
                chain.ensure(context)
            }
        }
    }
}

private fun activeLiveUpdates(context: Context): List<android.service.notification.StatusBarNotification> {
    val app = context.applicationContext as BeaconApplication
    val manager = context.getSystemService(NotificationManager::class.java) ?: return emptyList()
    return manager.activeNotifications.filter { posted ->
        posted.id == 3 && posted.notification.extras.getString("native_kind") == "working" &&
            posted.notification.extras.getBoolean("native_own_turn") &&
            posted.notification.extras.getString("native_prompt_activity").isNullOrBlank() &&
            app.push.permitsIncoming(posted.notification.extras.getString("native_source").orEmpty())
    }
}

internal fun hasActiveLiveUpdate(context: Context): Boolean =
    liveUpdateSupported(Build.VERSION.SDK_INT) && activeLiveUpdates(context).isNotEmpty()

internal suspend fun refreshActiveLiveUpdates(context: Context): LiveUpdateRun {
    if (!liveUpdateSupported(Build.VERSION.SDK_INT)) return LiveUpdateRun(false, false)
    val app = context.applicationContext as BeaconApplication
    val manager = context.getSystemService(NotificationManager::class.java) ?: return LiveUpdateRun(false, false)
    val active = activeLiveUpdates(context)
    if (active.isEmpty()) return LiveUpdateRun(false, false)
    var retry = false
    var supported = false
    var changed = false
    for (posted in active) {
        val extras = posted.notification.extras
        val source = extras.getString("native_source").orEmpty()
        val event = extras.getString("native_work_event").orEmpty().ifBlank { extras.getString("native_event").orEmpty() }
        val activity = extras.getString("native_activity").orEmpty()
        if (!validOpaque(source) || !validOpaque(event) || !validOpaque(activity)) continue
        try {
            val binding = app.push.binding(source) ?: continue
            val expected = Scope(trustedOrigin(binding.getString("origin")), binding.getString("owner"), binding.getString("profile"),
                nativeProvider = binding.string("native_provider"))
            val client = app.push.clientFor(binding)
            val route = withTimeoutOrNull(8_000) {
                if (client.scope != expected || !app.push.permitsIncoming(source)) return@withTimeoutOrNull null
                client.nativeRequest("/api/plugins/beacon/mobile/notifications/events/$event")
            }
            if (route == null) { retry = true; continue }
            if (!matchesWorkingRoute(route, source, event, activity, expected) || !app.push.permitsIncoming(source)) continue
            val current = manager.activeNotifications.firstOrNull { it.tag == posted.tag && it.id == 3 }?.notification ?: continue
            if (current.extras.getString("native_kind") != "working" || !current.extras.getBoolean("native_own_turn") ||
                !current.extras.getString("native_prompt_activity").isNullOrBlank()) continue
            val now = SystemClock.elapsedRealtime()
            if (route.string("state") == "pending") {
                if (route.opt("tool_count") !is Number) continue
                supported = true
                val previous = current.extras.getInt("native_live_segments", 0)
                val segments = nextLiveUpdateSegments(previous, route)
                val last = current.extras.getLong("native_live_update_at", 0L)
                if (segments > previous) changed = true
                if (segments > previous && liveUpdateAllowed(last, now)) {
                    presentNativeActivity(context, source, event, activity, "working", route.optLong("expires_at"), route, ownTurn = true)
                }
            } else if (route.string("state") in setOf("settled", "expired", "answered", "declined", "ended")) {
                presentNativeActivity(context, source, event, activity, "activity_end", route.optLong("expires_at"), outcome = route.string("outcome").ifBlank { "unknown" })
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: ApiFailure) {
            if (error.status !in 400..499) retry = true
        } catch (_: Exception) {
            retry = true
        }
    }
    return LiveUpdateRun((retry || supported) && hasActiveLiveUpdate(context), changed)
}
