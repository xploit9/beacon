package dev.hermes.android.ui

import dev.hermes.android.phone.joinDots

import android.content.Context
import android.media.MediaRecorder
import android.os.Build
import android.os.SystemClock
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitLongPressOrCancellation
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.dp
import dev.hermes.android.core.Scope
import dev.hermes.android.data.BeaconClient
import dev.hermes.android.data.ChatAttachmentStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** A finished recording, kept on disk until transcription and the send read it. */
internal data class VoiceNoteClip(val file: File, val mime: String = VOICE_NOTE_MIME, val durationMs: Long)

/** Android's microphone to an AAC/MP4 file Hermes' audio route accepts, with loudness samples for the waveform. */
internal class VoiceNoteRecorder(private val context: Context) {
    private var recorder: MediaRecorder? = null
    private var file: File? = null
    private var startedAt = 0L

    fun start(): Boolean {
        val target = runCatching { File.createTempFile("voice-note-", ".m4a", context.cacheDir) }.getOrNull() ?: return false
        val created = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) MediaRecorder(context) else {
            @Suppress("DEPRECATION")
            val legacy = MediaRecorder()
            legacy
        }
        return try {
            created.setAudioSource(MediaRecorder.AudioSource.MIC)
            created.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            created.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            created.setAudioChannels(1)
            created.setAudioSamplingRate(16000)
            created.setAudioEncodingBitRate(32000)
            created.setOutputFile(target.absolutePath)
            created.prepare()
            created.start()
            recorder = created
            file = target
            startedAt = SystemClock.elapsedRealtime()
            true
        } catch (_: Exception) {
            runCatching { created.release() }
            target.delete()
            false
        }
    }

    fun elapsedMs(): Long = if (startedAt == 0L) 0L else (SystemClock.elapsedRealtime() - startedAt).coerceAtLeast(0L)

    fun sample(): Float = runCatching { (recorder?.maxAmplitude ?: 0) / 32767f }.getOrDefault(0f).coerceIn(0f, 1f).let { kotlin.math.sqrt(it) }

    fun stop(): VoiceNoteClip? {
        val r = recorder ?: return null
        recorder = null
        val duration = elapsedMs()
        val target = file
        file = null
        val ok = runCatching { r.stop() }.isSuccess
        runCatching { r.release() }
        if (!ok || target == null || !target.isFile || target.length() <= 0L) { target?.delete(); return null }
        return VoiceNoteClip(target, VOICE_NOTE_MIME, duration)
    }

    fun cancel() {
        val r = recorder
        recorder = null
        val target = file
        file = null
        if (r != null) { runCatching { r.stop() }; runCatching { r.release() } }
        target?.delete()
    }
}

/** A hold gesture's state and its recorder; the composer owns one and disposes it with the chat. */
internal class VoiceNoteController(private val context: Context, private val scope: CoroutineScope, private val onState: (VoiceNoteRecording) -> Unit) {
    var state: VoiceNoteRecording = VoiceNoteRecording(); private set
    private var recorder: VoiceNoteRecorder? = null
    private var ticker: Job? = null

    fun start(): Boolean {
        if (state.active) return true
        val created = VoiceNoteRecorder(context)
        if (!created.start()) return false
        recorder = created
        state = voiceRecordingStart()
        onState(state)
        ticker = scope.launch {
            while (isActive && state.active) {
                delay(60)
                val active = recorder ?: break
                val next = voiceRecordingTick(state, active.elapsedMs(), active.sample())
                if (next != state) { state = next; onState(next) }
            }
        }
        return true
    }

    fun drag(dxDp: Float, dyDp: Float) {
        val next = voiceRecordingDrag(state, dxDp, dyDp)
        if (next != state) { state = next; onState(next) }
    }

    fun finish(): Pair<VoiceNoteRelease, VoiceNoteClip?> {
        ticker?.cancel(); ticker = null
        val active = recorder
        recorder = null
        val release = voiceNoteRelease(state)
        val clip = if (release == VoiceNoteRelease.Send) active?.stop() else { active?.cancel(); null }
        state = VoiceNoteRecording(); onState(state)
        return (if (release == VoiceNoteRelease.Send && clip == null) VoiceNoteRelease.TooShort else release) to clip
    }

}

/** Holds the composer's mic to record: a short tap still dictates, a hold records and slides away to cancel. */
@Composable
internal fun VoiceNoteMicButton(
    enabled: Boolean, recording: Boolean, transcribing: Boolean, dictating: Boolean = false,
    onClick: () -> Unit, onHoldStart: () -> Boolean, onHoldDrag: (Float, Float) -> Unit, onHoldEnd: () -> Unit, onHoldCancel: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val density = LocalDensity.current
    val click = rememberUpdatedState(onClick)
    val holdStart = rememberUpdatedState(onHoldStart)
    val holdDrag = rememberUpdatedState(onHoldDrag)
    val holdEnd = rememberUpdatedState(onHoldEnd)
    val holdCancel = rememberUpdatedState(onHoldCancel)
    val tapLabel = uiText("Dictate message")
    val holdLabel = uiText("Record voice note")
    val recordingLabel = uiText("Release to send")
    val stopLabel = uiText("Stop dictation")
    val description = when {
        transcribing -> uiText("Transcribing…")
        recording -> recordingLabel
        dictating -> stopLabel
        else -> joinDots(tapLabel, holdLabel)
    }
    Box(
        modifier.size(48.dp)
            .pointerInput(enabled, transcribing, dictating) {
                if (!enabled || transcribing) return@pointerInput
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    val pressed = if (dictating) null else awaitLongPressOrCancellation(down.id)
                    if (pressed == null) {
                        click.value()
                    } else {
                        if (!holdStart.value()) return@awaitEachGesture
                        var letGo = false
                        try {
                            while (true) {
                                val event = awaitPointerEvent()
                                val change = event.changes.firstOrNull { it.id == down.id } ?: break
                                val dx = with(density) { (change.position.x - down.position.x).toDp().value }
                                val dy = with(density) { (change.position.y - down.position.y).toDp().value }
                                holdDrag.value(dx, dy)
                                if (!change.pressed) { letGo = !change.isConsumed; break }  // Android took the touch (a call, a dark screen): he did not let go.
                            }
                        } finally { if (letGo) holdEnd.value() else holdCancel.value() }  // Also when the button goes or turns off under his finger.
                    }
                }
            }
            .semantics(mergeDescendants = true) {
                role = Role.Button
                contentDescription = description
                if (enabled && !transcribing) onClick(label = if (dictating) stopLabel else tapLabel) { click.value(); true } else disabled()
            },
        contentAlignment = Alignment.Center,
    ) {
        if (transcribing) BeaconDustCore(20.dp, Modifier.testTag("voice-transcribing"))
        else Icon(
            if (recording || dictating) Icons.Rounded.Stop else Icons.Rounded.Mic,
            null,
            Modifier.size(24.dp),
            tint = if (recording) MaterialTheme.colorScheme.error else LocalContentColor.current,
        )
    }
}

/** The live take above the composer's action row: elapsed time, its bars, and the slide-to-cancel hint. */
@Composable
internal fun VoiceNoteRecordingStrip(recording: VoiceNoteRecording, modifier: Modifier = Modifier) {
    val bars = remember(recording.samples) { voiceWaveformBars(recording.samples, 36) }
    val seconds = (recording.elapsedMs / 1000L).toInt()
    val elapsed = "%d:%02d".format(java.util.Locale.ROOT, seconds / 60, seconds % 60)
    val tint = if (recording.cancelling) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary
    Surface(modifier.testTag("voice-recording"), shape = RoundedCornerShape(BeaconCorners.Field), color = MaterialTheme.colorScheme.surfaceContainerHigh) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Box(Modifier.size(8.dp).background(tint, CircleShape))
            Text(elapsed, Modifier.testTag("voice-recording-time"), style = MaterialTheme.typography.labelMedium.copy(textDirection = TextDirection.Ltr), color = MaterialTheme.colorScheme.onSurface)
            VoiceWaveform(bars, Modifier.weight(1f).height(24.dp), tint)
            Text(uiText("Slide to cancel"), Modifier.testTag("voice-recording-hint"), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
        }
    }
}

@Composable
internal fun VoiceWaveform(bars: List<Float>, modifier: Modifier = Modifier, color: Color = MaterialTheme.colorScheme.primary) {
    Canvas(modifier) {
        if (bars.isEmpty()) return@Canvas
        val gap = size.width / (bars.size * 3f)
        val barWidth = gap * 2f
        bars.forEachIndexed { index, value ->
            val height = (size.height * value.coerceIn(0.08f, 1f)).coerceAtLeast(2.dp.toPx())
            drawRoundRect(color, Offset(index * (barWidth + gap), (size.height - height) / 2f), Size(barWidth, height), CornerRadius(barWidth / 2f, barWidth / 2f))
        }
    }
}

/** The waveform a sent voice note kept with its audio attachment. */
@Composable
internal fun VoiceNoteBubbleWaveform(voice: JSONObject, modifier: Modifier = Modifier, color: Color = MaterialTheme.colorScheme.primary) {
    val bars = remember(voice.toString()) {
        val array = voice.optJSONArray("waveform")
        if (array != null && array.length() > 0) (0 until array.length()).map { array.optDouble(it, 0.0).toFloat().coerceIn(0.08f, 1f) }
        else voiceWaveformBars(emptyList())
    }
    VoiceWaveform(bars, modifier.testTag("voice-note-waveform"), color)
}

internal suspend fun transcribeVoiceNote(client: BeaconClient, clip: VoiceNoteClip): String {
    val bytes = withContext(Dispatchers.IO) { clip.file.readBytes() }
    val response = client.nativeRequest("/api/audio/transcribe", "POST", voiceNoteBody(bytes, clip.mime),
        params = mapOf("profile" to client.auth.profile), timeoutMillis = 120_000)
    return voiceTranscript(response)
}

/** The recording as a sent attachment receipt, carrying the waveform and duration the bubble draws. */
internal fun voiceNoteAttachment(scope: Scope, clip: VoiceNoteClip, waveform: List<Float>, id: String): JSONObject? {
    if (ChatAttachmentStore.dir == null) return null
    val picked = ChatAttachmentStore.picked(clip.file, VOICE_NOTE_NAME, clip.mime, scope, null)
    // The recording keeps the id its saved retry names, so no moment leaves its file without a record; only one that could not be stored yet moves here.
    if (id.isNotBlank()) picked.put("id", id) else ChatAttachmentStore.adopt(clip.file, picked.getString("id"), scope, original = true)
    return picked.put("voice_note", JSONObject().put("waveform", JSONArray(waveform.map { it.toDouble() })).put("duration_ms", clip.durationMs))
}
