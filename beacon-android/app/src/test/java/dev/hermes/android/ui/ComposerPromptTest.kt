package dev.hermes.android.ui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ComposerPromptTest {
    @Test fun shortPromptsStayPlainAndLongOnesEarnTheCorner() {
        assertFalse(composerPromptNeedsExpand(""))
        assertFalse(composerPromptNeedsExpand("a".repeat(ComposerExpandMinChars - 1)))
        assertTrue(composerPromptNeedsExpand("a".repeat(ComposerExpandMinChars)))
        assertFalse(composerPromptNeedsExpand("one\ntwo\nthree"))
        assertTrue(composerPromptNeedsExpand("one\ntwo\nthree\nfour"))
    }
}
