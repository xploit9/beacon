package dev.hermes.android.voice

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Row 63 and review findings 14/17: the chip counts, Android runs the notification clock, and the chip word is translated. */
class CallStatusTimerTest {
    private val app = listOf(".", "app", "beacon-android/app").map(::File).first { File(it, "src/main/java").isDirectory }

    @Test fun liveChipShowsElapsedTimeWhileNotificationUsesAndroidChronometer() {
        val call = CallState(active = true, state = "speaking", callId = "call-63", startedAt = 134_000L, liveAt = 134_000L)
        assertNull("the clock is the chip: a word would hide it", call.chipText())
        assertEquals("Live", callNotificationLine(call))
        assertEquals(134_000L, call.notificationChronometer())
        // Remote audio alone leaves the notification's line and clock unchanged.
        assertEquals(call.notificationKey(), call.copy(remoteSpeaking = true).notificationKey())
    }

    @Test fun startupHeldReconnectAndEndedHideTheChronometerAndKeepShortChipWords() {
        val starting = CallState(active = true, state = "connecting", callId = "call-63")
        assertEquals("Start", starting.chipText())
        assertNull(starting.notificationChronometer())
        assertEquals("Connecting to {0}", callNotificationLine(starting))

        val held = starting.copy(held = true)
        assertEquals("Hold", held.chipText())
        assertNull(held.notificationChronometer())

        val live = starting.copy(state = "listening", startStages = 4, liveAt = 134_000L)
        val dropped = live.copy(state = "reconnecting")
        assertEquals("Wait", dropped.chipText())
        assertNull(dropped.notificationChronometer())

        val ended = starting.copy(active = false)
        assertEquals("Ended", ended.chipText())
        assertNull(ended.notificationChronometer())
        assertEquals("Ended", callNotificationLine(ended))
    }

    @Test fun theNotificationGetsAChronometerOnlyWhileTheCallIsLive() {
        val live = CallState(active = true, state = "speaking", callId = "call-63", startedAt = 134_000L, liveAt = 134_000L)
        val whens = mutableListOf<Long>()
        val chronometers = mutableListOf<Boolean>()
        val showWhens = mutableListOf<Boolean>()
        applyCallNotificationClock(live, { whens += it }, { chronometers += it }, { showWhens += it })
        assertEquals(listOf(134_000L), whens)
        assertEquals(listOf(true), chronometers)
        assertEquals(listOf(true), showWhens)
        for (closed in listOf(
            live.copy(active = false),
            live.copy(held = true),
            live.copy(state = "connecting", liveAt = 0L, startStages = 0),
            live.copy(state = "reconnecting"),
        )) {
            whens.clear(); chronometers.clear(); showWhens.clear()
            applyCallNotificationClock(closed, { whens += it }, { chronometers += it }, { showWhens += it })
            assertTrue("no elapsed time while closed", chronometers.isEmpty())
            assertEquals("a start time would be counted from in the status chip", listOf(-1L), whens)
            assertEquals(listOf(false), showWhens)
        }
    }

    @Test fun everyChipWordFitsAndroidSixteenShortCriticalTextInAllFifteenCatalogs() {
        val catalog = JSONObject(File(app, "src/main/assets/native-locales.json").readText(Charsets.UTF_8))
        val languages = listOf("it", "ja", "ru", "es", "de", "zh", "zh-Hant", "pt", "ko", "fr", "cs", "tr", "pl", "vi", "ar")
        val words = listOf("live", "hold", "wait", "start", "ended")
        val broken = languages.flatMap { language ->
            words.mapNotNull { word ->
                val value = catalog.optJSONObject(language)?.optString(word).orEmpty()
                when {
                    value.isBlank() -> "$language is missing $word"
                    '?' in value -> "$language lost letters in $word"
                    value.contains(Regex("\\s")) -> "$language $word is not one word: $value"
                    value.length > 7 -> "$language $word is longer than 7 characters: $value"
                    else -> null
                }
            }
        }
        assertTrue("The status chip cannot be drawn in:\n" + broken.joinToString("\n"), broken.isEmpty())
    }
}
