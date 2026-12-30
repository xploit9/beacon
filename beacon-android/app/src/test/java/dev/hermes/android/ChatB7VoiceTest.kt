package dev.hermes.android

import dev.hermes.android.data.ApiFailure
import dev.hermes.android.data.NativeOperationPolicy
import dev.hermes.android.ui.VOICE_NOTE_MAX_MS
import dev.hermes.android.ui.VOICE_NOTE_MIN_MS
import dev.hermes.android.ui.VOICE_NOTE_SAMPLES
import dev.hermes.android.ui.VoiceNoteRelease
import dev.hermes.android.ui.voiceNoteBody
import dev.hermes.android.ui.voiceNoteErrorText
import dev.hermes.android.ui.voiceNoteRelease
import dev.hermes.android.ui.voiceRecordingDrag
import dev.hermes.android.ui.voiceRecordingStart
import dev.hermes.android.ui.voiceRecordingTick
import dev.hermes.android.ui.voiceTranscript
import dev.hermes.android.ui.voiceWaveformBars
import java.io.IOException
import java.util.Base64
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatB7VoiceTest {
    @Test fun recordingTicksKeepBoundedSamplesAndLoudness() {
        var state = voiceRecordingStart()
        assertTrue(state.active)
        repeat(VOICE_NOTE_SAMPLES + 20) { index ->
            state = voiceRecordingTick(state, 1_000L + index * 10L, if (index % 2 == 0) .8f else Float.NaN)
        }
        assertEquals(VOICE_NOTE_SAMPLES, state.samples.size)
        assertEquals(.8f, state.samples.first())
        assertEquals(0f, state.samples.last())
        assertEquals(VOICE_NOTE_MAX_MS, voiceRecordingTick(state, VOICE_NOTE_MAX_MS * 4, 1f).elapsedMs)
        val inactive = state.copy(active = false)
        assertEquals(inactive, voiceRecordingTick(inactive, 5_000L, 1f))
    }

    @Test fun slidingPastTheCancelEdgeCancelsAndCannotBeUndone() {
        val start = voiceRecordingStart()
        assertFalse(voiceRecordingDrag(start, -71.9f, 0f).cancelling)
        val cancelled = voiceRecordingDrag(start, -72f, 0f)
        assertTrue(cancelled.cancelling)
        assertTrue(voiceRecordingDrag(start, 0f, -72f).cancelling)
        assertTrue(voiceRecordingDrag(cancelled, 0f, 0f).cancelling)
    }

    @Test fun releaseCancelsOrRejectsShortTakesBeforeSending() {
        val short = voiceRecordingTick(voiceRecordingStart(), VOICE_NOTE_MIN_MS - 1, .2f)
        assertEquals(VoiceNoteRelease.TooShort, voiceNoteRelease(short))
        val ready = voiceRecordingTick(short, VOICE_NOTE_MIN_MS, .2f)
        assertEquals(VoiceNoteRelease.Send, voiceNoteRelease(ready))
        assertEquals(VoiceNoteRelease.Cancelled, voiceNoteRelease(ready.copy(cancelling = true)))
    }

    @Test fun waveformBarsUseEachSlicePeakAndAVisibleFloor() {
        assertEquals(28, voiceWaveformBars(emptyList()).size)
        assertTrue(voiceWaveformBars(emptyList()).all { it == .12f })
        val bars = voiceWaveformBars(listOf(.1f, .8f, .3f, .2f), bars = 4)
        assertEquals(.208f, bars[0], .0001f)
        assertEquals(.824f, bars[1], .0001f)
        assertEquals(.384f, bars[2], .0001f)
        assertEquals(.296f, bars[3], .0001f)
        assertTrue(voiceWaveformBars(emptyList(), bars = 0).isEmpty())
    }

    @Test fun theTranscriptionBodyIsTheHermesDataUrlRecording() {
        val bytes = "synthetic voice".toByteArray()
        val body = voiceNoteBody(bytes, "audio/mp4; codecs=x")
        assertEquals("data:audio/mp4;base64," + Base64.getEncoder().encodeToString(bytes), body.getString("data_url"))
        assertEquals("audio/mp4", body.getString("mime_type"))
        assertEquals("Synthetic transcript", voiceTranscript(JSONObject().put("transcript", "  Synthetic transcript\n")))
        assertEquals("", voiceTranscript(JSONObject()))
    }

    @Test fun transcriptionIsPostOnlyAndItsBodyIsClosedToOtherFieldsAndTypes() {
        val path = "/api/audio/transcribe"
        assertTrue(NativeOperationPolicy.direct(path, "POST"))
        for (method in listOf("GET", "PUT", "PATCH", "DELETE")) assertFalse(method, NativeOperationPolicy.direct(path, method))
        val valid = JSONObject().put("data_url", "data:audio/mp4;base64," + "A".repeat(32)).put("mime_type", "audio/mp4")
        assertTrue(NativeOperationPolicy.installBodyAllowed(path, valid))
        assertFalse(NativeOperationPolicy.installBodyAllowed(path, null))
        assertFalse(NativeOperationPolicy.installBodyAllowed(path, valid.put("extra", true)))
        assertFalse(NativeOperationPolicy.installBodyAllowed(path, JSONObject().put("data_url", "data:image/png;base64," + "A".repeat(32))))
        assertFalse(NativeOperationPolicy.installBodyAllowed(path, JSONObject().put("data_url", "not-a-data-url")))
        assertFalse(NativeOperationPolicy.installBodyAllowed(path, JSONObject().put("data_url", "data:audio/mp4;base64," + "A".repeat(32)).put("mime_type", 7)))
        assertTrue(NativeOperationPolicy.installBodyAllowed(path, JSONObject().put("data_url", "data:video/webm;base64," + "A".repeat(32))))
    }

    @Test fun missingTranscriptionAndTransportFailuresReadPlainly() {
        assertEquals("This Hermes can't transcribe voice notes.", voiceNoteErrorText(ApiFailure(404, "Not found")))
        assertEquals("That recording is too long.", voiceNoteErrorText(ApiFailure(413, "Too large")))
        assertEquals("Reconnect before sending a voice note.", voiceNoteErrorText(ApiFailure(401, "Expired")))
        assertEquals("Reconnect before sending a voice note.", voiceNoteErrorText(ApiFailure(403, "Forbidden")))
        assertEquals("Hermes is busy. Wait a moment and try again.", voiceNoteErrorText(ApiFailure(429, "Synthetic provider busy")))
        assertEquals("Hermes is reconnecting. Try again in a moment.", voiceNoteErrorText(ApiFailure(502, "Synthetic gateway")))
        assertEquals("Hermes is reconnecting. Try again in a moment.", voiceNoteErrorText(ApiFailure(503, "Synthetic unavailable")))
        assertEquals("Hermes is reconnecting. Try again in a moment.", voiceNoteErrorText(ApiFailure(504, "Synthetic timeout")))
        assertEquals("Can't reach Hermes. Check your connection.", voiceNoteErrorText(IOException("offline")))
        assertEquals("Couldn't transcribe the voice note. Try again.", voiceNoteErrorText(ApiFailure(500, "Synthetic provider failure")))
        assertEquals("Couldn't transcribe the voice note. Try again.", voiceNoteErrorText(ApiFailure(500, "x".repeat(201))))
        assertEquals("Couldn't transcribe the voice note. Try again.", voiceNoteErrorText(IllegalStateException("unexpected")))
    }
}
