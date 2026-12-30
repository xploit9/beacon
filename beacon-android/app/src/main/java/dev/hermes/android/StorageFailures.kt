package dev.hermes.android

import android.database.sqlite.SQLiteException
import androidx.datastore.core.CorruptionException
import dev.hermes.android.agentphone.TicketRefused
import dev.hermes.android.data.ApiFailure
import dev.hermes.android.data.AppLog
import dev.hermes.android.data.LoopbackSessionRefreshFailed
import dev.hermes.android.data.NativeAuthExpiredException
import dev.hermes.android.data.phoneStorageFull
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableSharedFlow
import org.json.JSONException
import java.io.IOException

internal val storageAlerts = MutableSharedFlow<Throwable>(extraBufferCapacity = 1)

internal fun reportLocalFailure(error: Throwable, announce: Boolean = true) {
    AppLog.record("request_failed", "local work " + AppLog.crashDetail(error).removePrefix("crash "), error = true)
    if (announce) storageAlerts.tryEmit(error)
}

internal fun handleStorageFailure(error: Throwable, announce: Boolean = true): Boolean {
    val seen = mutableSetOf<Throwable>()
    val causes = generateSequence(error) { it.cause }.takeWhile { it !is CancellationException && seen.add(it) }.toList()
    val failure = causes.firstOrNull { it is IOException || it is SQLiteException || it is JSONException } ?: return false
    val local = announce && causes.none { it is ApiFailure || it is TicketRefused || it is NativeAuthExpiredException || it is LoopbackSessionRefreshFailed } &&
        (causes.any { it is SQLiteException || it is CorruptionException } || phoneStorageFull(failure))
    reportLocalFailure(failure, announce = local)
    return true
}

internal val storageFailures = CoroutineExceptionHandler { _, error ->
    if (!handleStorageFailure(error)) {
        val thread = Thread.currentThread()
        thread.uncaughtExceptionHandler?.uncaughtException(thread, error)
    }
}

internal fun CoroutineScope.withStorageFailures() = CoroutineScope(coroutineContext + storageFailures)

internal inline fun <T> recoverStorage(announce: Boolean = true, block: () -> T): T? = try {
    block()
} catch (error: Exception) {
    if (!handleStorageFailure(error, announce)) throw error
    null
}
