package dev.hermes.android.ui

import android.speech.SpeechRecognizer
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ComposerDictationTest {
    @Test fun spokenWordsAppendAfterOneSpaceAndIgnoreBlankResults() {
        val base = TextFieldValue("hello", TextRange(2))
        val heard = dictationDraft(base, "  world  ")
        assertEquals("hello world", heard.text)
        assertEquals(TextRange(11), heard.selection)
        assertEquals(base, dictationDraft(base, "   "))
        assertEquals("words", dictationDraft(TextFieldValue(""), "words").text)
        assertEquals("hello words", dictationDraft(TextFieldValue("hello ", TextRange(6)), "words").text)
    }

    @Test fun livePartialsReplaceThemselvesAndDoneCommitsTheFinalText() {
        val raw = TextFieldValue("alpha", TextRange(5))
        var applied = raw
        val state = ComposerDictationState()
        state.begin(raw, raw) { applied = it }
        state.heard("hel")
        assertEquals("alpha hel", applied.text)
        state.heard("hello")
        assertEquals("alpha hello", applied.text)
        state.heard("hello there"); state.end()
        assertEquals("alpha hello there", applied.text)
        assertFalse(state.active)
        // The recognizer's late, repeated events change nothing.
        state.heard("hello")
        state.heard(""); state.end()
        state.heard("other"); state.end()
        assertEquals("alpha hello there", applied.text)
    }

    @Test fun aFinalResultWithNoWordsKeepsWhatWasHeard() {
        val raw = TextFieldValue("alpha", TextRange(5))
        var applied = raw
        val state = ComposerDictationState()
        state.begin(raw, raw) { applied = it }
        state.heard("a long message")
        state.heard("  "); state.end()
        assertEquals("alpha a long message", applied.text)
        assertFalse(state.active)
    }

    @Test fun endingWithoutAResultKeepsTheHeardWordsUnderTheQuote() {
        val raw = TextFieldValue("> excerpt\n\nalpha", TextRange(18))
        var applied = raw
        val state = ComposerDictationState()
        state.begin(quotedFieldValue(raw), raw) { applied = it }
        state.heard("beta")
        assertEquals("> excerpt\n\nalpha beta", applied.text)
        state.end()
        assertEquals("> excerpt\n\nalpha beta", applied.text)
        assertFalse(state.active)
        state.heard("late")
        state.end()
        assertEquals("> excerpt\n\nalpha beta", applied.text)
        // The next dictation goes on after the kept words.
        state.begin(quotedFieldValue(applied), applied) { applied = it }
        state.heard("gamma")
        assertEquals("> excerpt\n\nalpha beta gamma", applied.text)
    }

    @Test fun theLineNamesWhyDictationStopped() {
        assertEquals("Dictation stopped. No connection.", dictationStopLine(SpeechRecognizer.ERROR_NETWORK, heard = true))
        assertEquals("Dictation stopped. No connection.", dictationStopLine(SpeechRecognizer.ERROR_NETWORK_TIMEOUT, heard = false))
        assertEquals("The speech service stopped.", dictationStopLine(SpeechRecognizer.ERROR_SERVER, heard = true))
        assertEquals("The speech service stopped.", dictationStopLine(99, heard = true))
        assertEquals("Nothing more was heard.", dictationStopLine(SpeechRecognizer.ERROR_SPEECH_TIMEOUT, heard = true))
        assertEquals("Didn't catch that", dictationStopLine(SpeechRecognizer.ERROR_NO_MATCH, heard = false))
    }

    @Test fun aRecognizerThatNeverStartsLeavesTheDraftAlone() {
        val raw = TextFieldValue("alpha", TextRange(5))
        var writes = 0
        val state = ComposerDictationState()
        state.begin(quotedFieldValue(raw), raw) { writes++ }
        state.end()
        assertEquals(0, writes)
        assertFalse(state.active)
        assertTrue(state.spoken.isEmpty())
    }
}
