package dev.hermes.android.ui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Row 330: the kit's haptic vocabulary and the open chat's wiring, read from the files themselves.
 * The first assertion fails on the base before any production edit (the app moments do not exist yet).
 */
class BeaconHapticsSourceTest {
    private val module = requireNotNull(listOf(".", "app", "beacon-android/app").map { File(it) }.firstOrNull { File(it, "src/main/assets/native-locales.json").isFile }) { "the app module is above this test" }
    private fun source(path: String) = File(module, "src/main/java/dev/hermes/android/$path").readText().replace("\r\n", "\n")

    @Test fun appMomentsAndTheChatWiringExist() {
        val haptics = source("ui/BeaconHaptics.kt")
        assertTrue("the gap is one named rule", haptics.contains("HapticGapMillis = 1_500L"))
        assertTrue("the watch threshold is named", haptics.contains("WatchedJobSeconds = 5L"))
        assertTrue("one gate serves the app moments", haptics.contains("class HapticGate("))
        listOf("Send", "ToggleOn", "ToggleOff", "Allow", "Deny", "NeedsYou", "Finished", "Failed").forEach { kind ->
            assertTrue("the vocabulary has $kind", haptics.contains(kind))
        }
        listOf("fun send()", "fun toggled(", "fun allow()", "fun deny()", "fun needsYou()", "fun finished(", "fun failed()").forEach {
            assertTrue("BeaconHaptics exposes $it", haptics.contains(it))
        }
        assertTrue("the open chat observes its moments", source("ui/ChatScreen.kt").contains("BeaconChatMomentHaptics(vm.chat, chat.sessionId)"))
        // Passive events have no kind and no method: a learning note, a scheduled post or another chat cannot buzz by mistake.
        listOf("fun learned(", "fun scheduled(", "fun cron(", "fun posted(", "fun otherChat(").forEach {
            assertFalse("the kit has no passive haptic $it", haptics.contains(it))
        }
    }
}
