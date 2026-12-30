package dev.hermes.android.ui

import android.content.Context
import android.speech.SpeechRecognizer
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import dev.hermes.android.assist.AssistDictation
import dev.hermes.android.assist.DictationEngine
import dev.hermes.android.assist.DictationEvent

/** The assistant stack by default; a Compose test can supply a fake recognizer through the local. */
internal fun interface DictationFactory {
    fun create(context: Context, onEvent: (DictationEvent) -> Unit): DictationEngine
}

internal val LocalDictationFactory = staticCompositionLocalOf<DictationFactory> {
    DictationFactory { context, onEvent -> AssistDictation(context, onEvent) }
}

/** The draft with [spoken] appended after a space only when the existing text needs one. */
internal fun dictationDraft(base: TextFieldValue, spoken: String): TextFieldValue {
    val words = spoken.trim()
    if (words.isEmpty()) return base
    val separator = if (base.text.isEmpty() || base.text.last().isWhitespace()) "" else " "
    val text = base.text + separator + words
    return TextFieldValue(text, TextRange(text.length))
}

/** Why a dictation ended by itself, in one line. [heard]: some words of it are in the box. */
internal fun dictationStopLine(code: Int, heard: Boolean): String = when (code) {
    SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "Dictation stopped. No connection."
    SpeechRecognizer.ERROR_AUDIO -> "The microphone stopped."
    SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "Allow the microphone to talk"
    SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> if (heard) "Nothing more was heard." else "Didn't catch that"
    SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED, SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE -> "Dictation isn't available in this language."
    else -> "The speech service stopped."
}

/**
 * One live dictation over the draft that existed when the mic was tapped. Partial results replace the live words, and
 * however it ends (a result, an error, a call, another chat) the words heard so far stay in the box.
 */
internal class ComposerDictationState {
    private var base: TextFieldValue? = null
    private var rawDraft: TextFieldValue? = null
    private var applyRaw: ((TextFieldValue) -> Unit)? = null
    var spoken: String = ""
        private set

    /** He tapped Stop himself, so nothing needs to say why it ended. */
    var stopped = false

    val active: Boolean get() = base != null

    fun begin(visible: TextFieldValue, raw: TextFieldValue, apply: (TextFieldValue) -> Unit) {
        base = visible
        rawDraft = raw
        applyRaw = apply
        spoken = ""
        stopped = false
    }

    fun heard(text: String) {
        val start = base ?: return
        val raw = rawDraft ?: return
        val apply = applyRaw ?: return
        val words = text.trim()
        if (words.isEmpty()) return
        spoken = words
        apply(quotedDraftAfterEdit(raw, dictationDraft(start, words)))
    }

    /** The box is left as it is. */
    fun end() {
        base = null
        rawDraft = null
        applyRaw = null
        spoken = ""
    }
}
