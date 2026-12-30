package dev.hermes.android.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ClipboardPrivacyTest {
    @Test
    fun secretLookingCopiesAreSensitiveAndOrdinaryMessagesStayNormal() {
        assertTrue(isSecretClipboardText("sk-proj-fixture-452-not-a-real-key"))
        assertTrue(isSecretClipboardText("xai-fixture-452-not-a-real-key"))
        assertTrue(isSecretClipboardText("AIzaFixture452NotARealProviderKey"))
        assertTrue(isSecretClipboardText("Authorization: Bearer fixture-token-452"))
        assertTrue(isSecretClipboardText("hermes update --token=fixture-token-452"))
        assertTrue(isSecretClipboardText("password = fixture-secret-452")) // gitleaks:allow -- synthetic fixture

        assertFalse(isSecretClipboardText("This is an ordinary synthetic message."))
        assertFalse(isSecretClipboardText("My secret plan is to buy apples at five."))
        assertFalse(isSecretClipboardText("The conversation ID is chat-fixture-452."))
    }

    @Test
    fun oneTimeCodesAreSensitiveAndOrdinaryNumbersStayNormal() {
        assertTrue(isSecretClipboardText("Your verification code is 483920"))
        assertTrue(isSecretClipboardText("G-4821 is your one-time passcode"))
        assertTrue(isSecretClipboardText("483920"))
        assertTrue(isSecretClipboardText(" 483-920\n"))
        assertTrue(isSecretClipboardText("\u0631\u0645\u0632 \u0627\u0644\u062a\u062d\u0642\u0642 4821"))

        assertFalse(isSecretClipboardText("Call +1 202 555 0100"))
        assertFalse(isSecretClipboardText("Order 123456 shipped"))
        assertFalse(isSecretClipboardText("2026"))
        assertFalse(isSecretClipboardText("12345678"))
        assertFalse(isSecretClipboardText("The code is on page two."))
    }

    /** 275: without a clipboard a paste is forgotten (null) and anything else keeps the paste known so far. */
    @Test
    fun aKeyPastedOverAnotherCountsAsAPasteAndAKeystrokeDoesNot() {
        val key = "sk-synthetic-" + "a".repeat(27)
        assertNull(pastedClipAt(null, key, "sk-synthetic-" + "b".repeat(27), 7L))
        assertNull(pastedClipAt(null, "", key, 7L))
        assertNull(pastedClipAt(null, key, "", 7L))
        assertEquals(7L, pastedClipAt(null, key, key + "x", 7L))
        assertEquals(7L, pastedClipAt(null, key, key.dropLast(1), 7L))
    }
}
