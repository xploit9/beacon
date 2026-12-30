package dev.hermes.android.data

import android.app.Activity
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.CancellationSignal
import android.os.ProfilingResult
import android.util.Log
import androidx.core.content.FileProvider
import androidx.core.os.SystemTraceRequestBuilder
import androidx.core.os.requestProfiling
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference
import java.util.function.Consumer

internal const val SLOW_SEND_THRESHOLD_MS = 3_000L
private const val CHAT_SEND_START = "/api/chat/start"
private const val CHAT_SEND_STEER = "/api/chat/steer"

internal fun isChatSendPath(path: String): Boolean = path == CHAT_SEND_START || path == CHAT_SEND_STEER

/**
 * Calls [requestProfiling] once when [send] is still running after [thresholdMs], turning [enabled] off for that one
 * request, and returns the handle that stops the capture when the send ends. Off never calls it.
 */
internal suspend fun <T> traceSlowSend(
    enabled: MutableStateFlow<Boolean>,
    thresholdMs: Long = SLOW_SEND_THRESHOLD_MS,
    requestProfiling: () -> () -> Unit,
    send: suspend () -> T,
): T {
    if (!enabled.value) return send()
    val stop = AtomicReference<(() -> Unit)?>(null)
    return coroutineScope {
        val timer = launch {
            delay(thresholdMs)
            if (enabled.compareAndSet(true, false)) stop.set(runCatching(requestProfiling).getOrNull())
        }
        try {
            send()
        } finally {
            withContext(NonCancellable) { timer.cancelAndJoin() }
            runCatching { stop.getAndSet(null)?.invoke() }
        }
    }
}

/**
 * Row 205: while the hidden "Record the next slow send" switch is on, a chat send still waiting after 3 s asks
 * ProfilingManager for one system trace and turns the switch off. Results stay in this app's files; the owner shares
 * the last one by hand from Logs and nothing uploads it.
 */
internal object SlowSendTrace {
    private const val TAG = "SlowSendTrace"
    private const val FILE = "slow-send-trace"
    private const val ENABLED = "enabled"
    private const val RESULT = "result_path"

    private val _enabled = MutableStateFlow(false)
    val enabled: StateFlow<Boolean> = _enabled.asStateFlow()
    private val _result = MutableStateFlow<String?>(null)
    val result: StateFlow<String?> = _result.asStateFlow()

    @Volatile private var app: Context? = null
    private val executor = Executors.newSingleThreadExecutor { work -> Thread(work, "beacon-slow-send-trace").apply { isDaemon = true } }

    /** Loads the saved switch and result once per process; called off the main thread from BeaconApplication. */
    fun attach(context: Context) {
        val application = context.applicationContext
        app = application
        val saved = application.getSharedPreferences(FILE, Context.MODE_PRIVATE)
        val on = saved.getBoolean(ENABLED, false)
        val savedPath = saved.getString(RESULT, null)
        val path = savedPath?.takeIf { it.isNotBlank() && File(it).isFile }
        if (savedPath != null && path == null) saved.edit().remove(RESULT).apply()
        _enabled.value = on
        _result.value = path
    }

    fun setEnabled(context: Context, on: Boolean) {
        val application = context.applicationContext
        app = application
        _enabled.value = on
        application.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit().putBoolean(ENABLED, on).apply()
    }

    suspend fun <T> around(send: suspend () -> T): T = traceSlowSend(_enabled, SLOW_SEND_THRESHOLD_MS, ::request, send)

    private fun request(): () -> Unit {
        val context = app ?: return {}
        if (Build.VERSION.SDK_INT >= 35) {
            setEnabled(context, false)
            val signal = CancellationSignal()
            val request = SystemTraceRequestBuilder().setTag("slow-send").setCancellationSignal(signal).build()
            executor.execute {
                runCatching { requestProfiling(context, request, executor, Consumer<ProfilingResult> { onResult(it) }) }
                    .onFailure { Log.w(TAG, "Slow-send trace request failed: ${it.javaClass.simpleName}") }
            }
            return { signal.cancel() }
        }
        return {}
    }

    @androidx.annotation.RequiresApi(35) private fun onResult(result: ProfilingResult) {
        val path = result.resultFilePath?.takeIf { it.isNotBlank() }
        if (result.errorCode != ProfilingResult.ERROR_NONE || path == null || !File(path).isFile) {
            Log.w(TAG, "Profiling result failed: ${result.errorCode}")
            return
        }
        if (path == _result.value) return
        val context = app
        if (context != null) deleteProfilingFile(context, _result.value)
        context?.getSharedPreferences(FILE, Context.MODE_PRIVATE)?.edit()?.putString(RESULT, path)?.apply()
        _result.value = path
    }

    /** Keeps at most one trace: delete the previous result when it lives in this app's own profiling directory. */
    private fun deleteProfilingFile(context: Context, path: String?) {
        val previous = path?.let(::File) ?: return
        val directory = runCatching { File(context.filesDir, "profiling").canonicalFile }.getOrNull() ?: return
        val target = runCatching { previous.canonicalFile }.getOrNull() ?: return
        if (target.isFile && target.path.startsWith(directory.path + File.separator)) runCatching { target.delete() }
    }

    /** Shares the last delivered trace file itself; nothing in Beacon uploads it. */
    fun share(context: Context, file: File) {
        if (!file.isFile) return
        runCatching {
            val uri: Uri = FileProvider.getUriForFile(context, context.packageName + ".files", file)
            val send = Intent(Intent.ACTION_SEND).setType("application/octet-stream").putExtra(Intent.EXTRA_STREAM, uri)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            send.clipData = ClipData.newRawUri(file.name, uri)
            val chooser = Intent.createChooser(send, null)
            if (context !is Activity) chooser.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(chooser)
        }.onFailure { Log.w(TAG, "Could not share the trace: ${it.javaClass.simpleName}") }
    }
}
