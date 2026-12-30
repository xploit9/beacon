package dev.hermes.android.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.json.JSONObject
import java.io.File

/** Row 68: a lost live line says Reconnecting while a new call still says Connecting. */
class CallReconnectLabelTest {
    @Test fun screenKeepsConnectingDuringStartupAndReconnectingAfterLive() {
        val startup = CallState(active = true, state = "connecting", callId = "call-68", startedAt = 1_000L)
        assertEquals("Connecting", callStatusLabel(startup))
        assertEquals("Connecting", callStatusLabel(startup.copy(state = "reconnecting")))
        val live = startup.copy(state = "listening", startStages = 4, liveAt = 2_000L)
        assertEquals("Reconnecting", callStatusLabel(live.copy(state = "reconnecting")))
        assertEquals("Reconnecting", callStatusLabel(live.copy(state = "connecting")))
    }

    @Test fun notificationKeepsConnectingDuringStartupAndReconnectingAfterLive() {
        val startup = CallState(active = true, state = "reconnecting", callId = "call-68", startedAt = 1_000L)
        assertEquals("Connecting to {0}", callNotificationLine(startup))
        val dropped = startup.copy(state = "reconnecting", startStages = 4, liveAt = 2_000L)
        assertEquals("Reconnecting to {0}", callNotificationLine(dropped))
    }

    @Test fun everyShippedLocaleTranslatesTheReconnectNotification() {
        val root = requireNotNull(listOf(".", "app", "beacon-android/app").map(::File).firstOrNull { File(it, "src/main/assets/native-locales.json").isFile }) {
            "Run this check from the Beacon app, Android project or repository root."
        }
        val catalog = JSONObject(File(root, "src/main/assets/native-locales.json").readText(Charsets.UTF_8))
        val broken = listOf("it", "ja", "ru", "es", "de", "zh", "zh-Hant", "pt", "ko", "fr", "cs", "tr", "pl", "vi", "ar").mapNotNull { language ->
            val value = catalog.optJSONObject(language)?.optString("reconnecting to {0}").orEmpty()
            when {
                value.isBlank() -> "$language is missing the reconnect notification"
                value == "Reconnecting to {0}" -> "$language kept the English notification"
                '?' in value -> "$language lost letters to encoding damage"
                "{0}" !in value -> "$language lost the caller placeholder"
                else -> null
            }
        }
        assertTrue("The reconnect notification cannot be drawn in:\n" + broken.joinToString("\n"), broken.isEmpty())
    }
}
