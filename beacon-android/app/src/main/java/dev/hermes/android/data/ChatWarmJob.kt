package dev.hermes.android.data

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.os.PersistableBundle
import androidx.datastore.preferences.core.booleanPreferencesKey
import dev.hermes.android.BeaconApplication
import dev.hermes.android.core.Scope
import dev.hermes.android.core.sessionRowId
import dev.hermes.android.core.string
import dev.hermes.android.preferences
import dev.hermes.android.ui.rowActivityMillis
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray

/**
 * Row 187: Android prefetches a few recent transcripts while Beacon is closed, and the last [NIGHT_CHATS] while the phone lies unused on
 * its charger and Wi-Fi; every authority check is repeated here.
 */
class ChatWarmJob : JobService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    /** The day's job and the night's can overlap in one service; both callbacks come on the main thread. */
    private val work = mutableMapOf<Int, Job>()

    override fun onStartJob(params: JobParameters): Boolean {
        PhoneMetrics.jobRan()
        work.remove(params.jobId)?.cancel()
        work[params.jobId] = scope.launch {
            try {
                run(params)
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
            } finally {
                if (isActive) jobFinished(params, false)
            }
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        work.remove(params.jobId)?.cancel()
        return true
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private suspend fun run(params: JobParameters) {
        val origin = params.extras.getString(ORIGIN).orEmpty()
        if (origin.isBlank()) return
        val most = if (params.jobId == NIGHT_JOB_ID) NIGHT_CHATS else WARM_CHATS
        val app = application as BeaconApplication
        suspend fun current(owner: Scope): Boolean {
            val prefs = app.preferences.data.first()
            if (prefs[booleanPreferencesKey("setup_complete")] != true || savedWarmOrigin(prefs) != origin ||
                app.calls.state.value.active) return false
            return runCatching { app.auth.read(origin).cachedScopeFor(origin, replacingAccount = false) == owner }.getOrDefault(false)
        }
        val prefs = app.preferences.data.first()
        if (prefs[booleanPreferencesKey("setup_complete")] != true || savedWarmOrigin(prefs) != origin) return
        val conditions = readWarmConditions(app)
        val saved = app.auth.read(origin)
        val owner = saved.cachedScopeFor(origin, replacingAccount = false) ?: return
        if (!current(owner)) return
        val selected = app.cache.read(owner, "selected-session").orEmpty()
        val deleted = app.cache.deletedHistory(owner).mapTo(HashSet()) { it.id }
        val beacon = app.cache.beaconChat(owner).orEmpty()
        val client = BeaconClient(saved, app.auth, persistContext = false)
        try {
            client.bootstrap()
            if (client.scope != owner || !current(owner)) return
            val page = withTimeoutOrNull(WARM_INDEX_WAIT) {
                client.nativeGet("/api/sessions", mapOf("profile" to owner.profile, "archived" to "exclude", "order" to "recent",
                    "min_messages" to "1", "limit" to "$most", "offset" to "0"))
            } ?: return
            val items = listOf("sessions", "items", "data").firstNotNullOfOrNull { page.opt(it) as? JSONArray } ?: return
            val listed = (0 until items.length()).mapNotNull(items::optJSONObject)
            if (!readPluginMarks(client, listed.map(::sessionRowId))) return
            app.privateChats.continued(owner, listed).forEach { app.privateChats.mark(it) }
            val rows = mutableListOf<WarmRow>()
            for (index in 0 until items.length()) {
                val row = items.optJSONObject(index) ?: continue
                val id = sessionRowId(row)
                val profile = row.string("profile", owner.profile)
                if (!id.matches(nativeSessionId) || profile.isNotBlank() && profile != owner.profile || id == selected || id in deleted ||
                    row.optBoolean("_local_deleted") || nativeSessionFlag(row, "hidden") || nativeSessionFlag(row, "archived")) continue
                rows += WarmRow(id, rowActivityMillis(row))
            }
            val limit = warmChatLimit(conditions, most)
            val candidates = startupWarmCandidates(rows, beacon, limit)
            suspend fun readSavedAt(id: String): Long = try {
                app.cache.updatedAt(owner.session(id), "session") ?: 0L
            } catch (error: CancellationException) { throw error } catch (_: Exception) { 0L }
            val savedAt = candidates.associate { it.id to readSavedAt(it.id) }
            val targets = startupWarmTargets(rows, beacon, limit, { savedAt[it] ?: 0L }, System.currentTimeMillis())
            withTimeoutOrNull(WARM_CHAT_BUDGET * most / WARM_CHATS) {
                val slots = kotlinx.coroutines.sync.Semaphore(WARM_CHAT_PARALLELISM)
                coroutineScope {
                    targets.forEach { row -> launch {
                        slots.acquire()
                        try {
                            if (!current(owner)) return@launch
                            try {
                                warmTranscriptData(app, client, owner, row.id) { current(owner) }
                            } catch (error: CancellationException) { throw error } catch (_: Exception) { }
                        } finally { slots.release() }
                    } }
                }
            }
        } finally {
            client.closeNative()
        }
    }

    companion object {
        private const val JOB_ID = 7300
        private const val NIGHT_JOB_ID = 7301
        /** Short enough that a night has its own run after a charge in the day; a chat whose copy is current is not read again. */
        private const val NIGHT_PERIOD = 6 * 60 * 60_000L
        private const val ORIGIN = "origin"

        internal fun schedule(context: Context, origin: String) {
            if (origin.isBlank()) return
            val scheduler = context.getSystemService(JobScheduler::class.java) ?: return
            for (id in listOf(JOB_ID, NIGHT_JOB_ID)) runCatching {
                val pending = scheduler.getPendingJob(id)
                if (pending != null) {
                    if (pending.extras.getString(ORIGIN) == origin) return@runCatching
                    scheduler.cancel(id)
                }
                val extras = PersistableBundle().apply { putString(ORIGIN, origin) }
                val job = JobInfo.Builder(id, ComponentName(context, ChatWarmJob::class.java)).setExtras(extras)
                if (id == NIGHT_JOB_ID) job.setRequiredNetworkType(JobInfo.NETWORK_TYPE_UNMETERED)
                    .setRequiresCharging(true)
                    .setRequiresDeviceIdle(true)
                    .setPeriodic(NIGHT_PERIOD)
                else job.setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                    .setPrefetch(true)
                scheduler.schedule(job.build())
            }
        }
    }
}
