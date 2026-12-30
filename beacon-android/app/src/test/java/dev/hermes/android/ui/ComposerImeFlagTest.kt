package dev.hermes.android.ui

import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import androidx.compose.ui.platform.PlatformTextInputMethodRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Proxy

class ComposerImeFlagTest {
    private fun fakeConnection(): InputConnection = Proxy.newProxyInstance(
        InputConnection::class.java.classLoader, arrayOf(InputConnection::class.java),
    ) { _, _, _ -> null } as InputConnection

    @Test fun theRequestCarriesTheFlagIntoThePlatformEditorInfo() {
        val connection = fakeConnection()
        var handed: EditorInfo? = null
        val delegate = PlatformTextInputMethodRequest { attributes ->
            handed = attributes
            attributes.imeOptions = EditorInfo.IME_ACTION_SEND
            connection
        }
        val info = EditorInfo()
        val returned = ComposerImeFlagRequest(delegate).createInputConnection(info)
        assertSame(connection, returned)
        assertSame(info, handed)
        assertTrue(info.imeOptions and EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING != 0)
        assertEquals(EditorInfo.IME_ACTION_SEND or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING, info.imeOptions)
    }
}
