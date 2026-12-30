package dev.hermes.android.data

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableJob
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.util.concurrent.ConcurrentHashMap

enum class UploadProgressState { PREPARING, UPLOADING, COMPLETE, FAILED }

data class UploadProgress(val state: UploadProgressState, val acknowledged: Long = 0L, val total: Long = -1L) {
    val percent: Int?
        get() = if (total > 0L && state != UploadProgressState.FAILED) {
            (acknowledged.coerceIn(0L, total) * 100L / total).toInt()
        } else null
}

/** A small process-local view of the pieces Hermes has acknowledged; saved attachment cards never read it. */
object UploadProgressStore {
    private const val LIMIT = 256
    private val lock = Any()
    private val values = LinkedHashMap<String, UploadProgress>()
    private val mutable = MutableStateFlow<Map<String, UploadProgress>>(emptyMap())
    val states: StateFlow<Map<String, UploadProgress>> = mutable

    fun key(scopeKey: String, attachmentId: String): String = "$scopeKey\u0000$attachmentId"

    fun start(key: String) = put(key, UploadProgress(UploadProgressState.PREPARING))

    fun progress(key: String, acknowledged: Long, total: Long) = update(key) { current ->
        if (current.state == UploadProgressState.COMPLETE || current.state == UploadProgressState.FAILED) current
        else UploadProgress(UploadProgressState.UPLOADING, acknowledged.coerceAtLeast(0L), total)
    }

    fun complete(key: String) = update(key) { current ->
        current.copy(state = UploadProgressState.COMPLETE, acknowledged = if (current.total > 0L) current.total else current.acknowledged)
    }

    fun fail(key: String) = update(key) { current -> current.copy(state = UploadProgressState.FAILED) }

    fun clear(key: String) {
        synchronized(lock) {
            if (values.remove(key) != null) mutable.value = LinkedHashMap(values)
        }
    }

    private fun update(key: String, change: (UploadProgress) -> UploadProgress) {
        synchronized(lock) {
            val current = values[key] ?: UploadProgress(UploadProgressState.PREPARING)
            putLocked(key, change(current))
        }
    }

    private fun put(key: String, value: UploadProgress) {
        synchronized(lock) { putLocked(key, value) }
    }

    private fun putLocked(key: String, value: UploadProgress) {
        values.remove(key)
        values[key] = value
        while (values.size > LIMIT) values.remove(values.keys.first())
        mutable.value = LinkedHashMap(values)
    }
}

/** Row 494: what ends the upload of one message, by submission id, whichever sender of this process runs it. */
private val uploadStops = ConcurrentHashMap<String, CompletableJob>()

/** Ends [submission]'s upload, also one that has not begun yet. */
internal fun endUpload(submission: String) { uploadStops.getOrPut(submission) { Job() }.cancel() }

/** Runs [upload] until it ends or [endUpload] does it; its sender then sees a message that was not sent, and goes on. */
internal suspend fun <T> stoppableUpload(submission: String, upload: suspend () -> T): T = coroutineScope {
    val stop = uploadStops.getOrPut(submission) { Job() }
    val work = async { upload() }
    val stopping = stop.invokeOnCompletion { work.cancel() }
    try {
        work.await()
    } catch (e: CancellationException) {
        ensureActive()
        throw NativeTurnNotSent("This message changed before sending")
    } finally {
        stopping.dispose()
        uploadStops.remove(submission, stop)
    }
}

suspend fun <T> trackUpload(key: String, block: suspend () -> T): T {
    UploadProgressStore.start(key)
    try {
        return block().also { UploadProgressStore.complete(key) }
    } catch (error: Throwable) {
        UploadProgressStore.fail(key)
        throw error
    }
}
