package dev.hermes.android.voice

import dev.hermes.android.ui.callRowLines
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Row 64: a reply cut by the owner keeps its spoken words, dimmed and finished with an em dash. */
class CutCaptionDisplayTest {
    private fun source(path: String): String {
        val app = listOf(".", "app", "beacon-android/app").map(::File)
            .firstOrNull { File(it, "src/main/java/dev/hermes/android/$path").isFile }
            ?: error("Android source root not found")
        return File(app, "src/main/java/dev/hermes/android/$path").readText()
    }

    @Test fun interruptedCaptionKeepsWordsAndGetsTheDash() {
        val cut = CallTranscript("call-64:assistant:1", "assistant", "The meeting is at…", final = true, interrupted = true)
        val shown = callRowLines(listOf(cut)).single()
        assertTrue("played words stay: ${shown.text}", shown.text.contains("The meeting is at"))
        assertTrue("an em dash follows them: ${shown.text}", shown.text.trimEnd().endsWith("—"))
        assertTrue("the line stays marked as interrupted", shown.interrupted)
    }

    @Test fun withdrawnBlankCaptionsNeverDraw() {
        assertTrue(callRowLines(listOf(CallTranscript("call-64:assistant:2", "assistant", "   ", final = true, interrupted = true))).isEmpty())
    }

    @Test fun liveCaptionsKeepCutLinesAndDimThem() {
        val captions = source("ui/LiveCallUi.kt").substringAfter("@Composable internal fun LiveCallCaptions")
            .substringBefore("internal data class CallUiActions")
        assertTrue("live captions read the shared line projection", captions.contains("callRowLines(call.transcripts)"))
        assertFalse("interrupted captions are no longer filtered out", captions.contains("!it.interrupted"))
        assertTrue("the cut line is dimmed", captions.contains("line.interrupted") && captions.contains("CallMuted"))
    }
}
