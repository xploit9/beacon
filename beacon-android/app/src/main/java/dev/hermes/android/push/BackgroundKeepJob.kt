package dev.hermes.android.push

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context

/**
 * steer-129 part 6: ends the chat socket's short grace after the app goes to the background ([dev.hermes.android.BACKGROUND_KEEP_MS]) even when
 * Android has frozen the app meanwhile, which stops the app's own timer. No wakelock: a dozing phone runs it at its next window.
 */
class BackgroundKeepJob : JobService() {
    override fun onStartJob(params: JobParameters): Boolean { dev.hermes.android.data.PhoneMetrics.jobRan(); end(params.jobId); return false }
    override fun onStopJob(params: JobParameters) = false
    companion object {
        /** The first id this process hands a model: each model keeps its own job, so one model's cancel or end never ends another's grace. */
        private const val FIRST_ID = 7247
        private val nextId = java.util.concurrent.atomic.AtomicInteger(FIRST_ID)
        /** Each live grace's end, by its owner's own job id; a process started only for a job has none, and nothing is open in it. */
        private val ends = java.util.concurrent.ConcurrentHashMap<Int, () -> Unit>()
        /** A job id for one model; it keeps the same id for every background until it is cleared. */
        internal fun newId(): Int = nextId.getAndIncrement()
        /** Registers [onEnd] for [id] before its job is scheduled. */
        internal fun hold(id: Int, onEnd: () -> Unit) { ends[id] = onEnd }
        /** The system ran this grace's job: its own end runs once, never another model's. */
        internal fun end(id: Int) { ends.remove(id)?.invoke() }
        internal fun schedule(context: Context, id: Int, afterMs: Long) {
            runCatching { context.getSystemService(JobScheduler::class.java)?.schedule(JobInfo.Builder(id, ComponentName(context, BackgroundKeepJob::class.java))
                .setMinimumLatency(afterMs).setOverrideDeadline(afterMs + 30_000).build()) }
        }
        fun cancel(context: Context, id: Int) { ends.remove(id); runCatching { context.getSystemService(JobScheduler::class.java)?.cancel(id) } }
    }
}
