package dev.hermes.android.ui

import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.platform.InterceptPlatformTextInput
import androidx.compose.ui.platform.PlatformTextInputInterceptor
import androidx.compose.ui.platform.PlatformTextInputMethodRequest
import androidx.compose.ui.platform.PlatformTextInputSession

internal class ComposerImeFlagRequest(private val delegate: PlatformTextInputMethodRequest) : PlatformTextInputMethodRequest {
    override fun createInputConnection(outAttributes: EditorInfo): InputConnection {
        val connection = delegate.createInputConnection(outAttributes)
        outAttributes.imeOptions = outAttributes.imeOptions or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
        return connection
    }
}

@OptIn(ExperimentalComposeUiApi::class)
private class ComposerImeFlagInterceptor(private val incognito: Boolean) : PlatformTextInputInterceptor {
    override suspend fun interceptStartInputMethod(request: PlatformTextInputMethodRequest, nextHandler: PlatformTextInputSession): Nothing =
        nextHandler.startInputMethod(if (incognito) ComposerImeFlagRequest(request) else request)
}

/** Wraps the input session of every field in [content] without changing its own keyboard options. Off, it leaves alone what a field inside asked for itself. */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun IncognitoKeyboard(incognito: Boolean, content: @Composable () -> Unit) {
    val interceptor = remember(incognito) { ComposerImeFlagInterceptor(incognito) }
    InterceptPlatformTextInput(interceptor) { content() }
}
