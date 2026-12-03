package dev.hermes.android

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** A Bot Mode switch is a navigation step: a chat that did not reopen leaves its own retry line, never the toggle on. */
class BotModeToggleTest {
    private val app = requireNotNull(listOf(".", "app", "beacon-android/app").map { File(it) }.firstOrNull { File(it, "src/main/assets/native-locales.json").isFile }) {
        "Run from the Android project"
    }

    @Test fun leavingBotModeNeverStopsForAChatThatDidNotReopen() {
        val vm = File(app, "src/main/java/dev/hermes/android/BeaconViewModel.kt").readText().replace("\r\n", "\n")
        val leaving = vm.substringAfter("} else {\n                    val target = requireNotNull(normalModeReturn)")
            .substringBefore("app.cache.delete(modeCacheScope(owner), \"bot-mode-return\")")
        assertTrue("the leaving branch is where the test looks", leaving.contains("Couldn't reopen your chat") || leaving.contains("The account changed while restoring your chat"))
        assertFalse("a chat that did not reopen must not keep Bot Mode on", leaving.contains("Couldn't reopen your chat"))
        assertTrue("a changed account still stops the switch", leaving.contains("The account changed while restoring your chat"))
    }
}
