package dev.hermes.android.ui

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import androidx.compose.runtime.mutableFloatStateOf
import androidx.core.content.ContextCompat
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.sqrt

/** A permission-aware setup microphone meter. Production reads PCM off the main thread; tests replace [SetupMicSource]. */
internal interface SetupMicSource {
    fun start(onLevel: (Float) -> Unit): Boolean
    fun stop()
}

internal fun setupMicLevelFromRms(rms: Float): Float =
    if (rms.isFinite()) (sqrt(rms.coerceIn(0f, 1f)) * 2.5f).coerceIn(0f, 1f) else 0f

internal class MicSetupSensor(
    private val hasPermission: () -> Boolean,
    private val source: SetupMicSource,
) {
    private val levelState = mutableFloatStateOf(0f)
    val level: Float get() = levelState.floatValue
    var running: Boolean = false
        private set

    fun setActive(active: Boolean): Boolean {
        if (!active) { stop(); return false }
        if (!runCatching(hasPermission).getOrDefault(false)) { stop(); return false }
        if (running) return true
        val started = runCatching {
            source.start { value -> levelState.floatValue = if (value.isFinite()) value.coerceIn(0f, 1f) else 0f }
        }.getOrDefault(false)
        running = started
        if (!started) levelState.floatValue = 0f
        return started
    }

    fun stop() {
        if (running) { running = false; runCatching { source.stop() } }
        levelState.floatValue = 0f
    }

    companion object {
        fun android(context: Context) = MicSetupSensor(
            hasPermission = {
                ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
            },
            source = AndroidMicSetupSource(context.applicationContext),
        )
    }
}

private class AndroidMicSetupSource(private val context: Context) : SetupMicSource {
    private val stopped = AtomicBoolean(true)
    private var recorder: AudioRecord? = null
    private var thread: Thread? = null

    @SuppressLint("MissingPermission")
    override fun start(onLevel: (Float) -> Unit): Boolean {
        stop()
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) return false
        val sampleRate = 16_000
        val min = AudioRecord.getMinBufferSize(sampleRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        if (min <= 0) return false
        val audio = runCatching {
            AudioRecord.Builder()
                .setAudioSource(MediaRecorder.AudioSource.MIC)
                .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(sampleRate)
                    .setChannelMask(AudioFormat.CHANNEL_IN_MONO).build())
                .setBufferSizeInBytes(maxOf(min, 4_096))
                .build()
        }.getOrNull() ?: return false
        if (audio.state != AudioRecord.STATE_INITIALIZED || !runCatching { audio.startRecording() }.isSuccess) {
            runCatching { audio.release() }
            return false
        }
        val cancelled = stopped
        cancelled.set(false)
        recorder = audio
        thread = Thread({
            val buffer = ShortArray(maxOf(min / 2, 2_048))
            while (!cancelled.get()) {
                val count = runCatching { audio.read(buffer, 0, buffer.size) }.getOrDefault(-1)
                if (count < 0) break
                if (count == 0) continue
                var sum = 0.0
                for (index in 0 until count) {
                    val sample = buffer[index] / 32_768.0
                    sum += sample * sample
                }
                onLevel(setupMicLevelFromRms((sqrt(sum / count)).toFloat()))
            }
        }, "beacon-setup-mic").also { it.start() }
        return true
    }

    override fun stop() {
        stopped.set(true)
        recorder?.let { runCatching { it.stop() } }
        thread?.let { worker -> if (worker !== Thread.currentThread()) runCatching { worker.join(400) } }
        recorder?.let { runCatching { it.release() } }
        recorder = null
        thread = null
    }
}
