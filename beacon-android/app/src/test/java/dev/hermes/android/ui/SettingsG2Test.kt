package dev.hermes.android.ui

import dev.hermes.android.core.json
import dev.hermes.android.data.NativeUsageDay
import dev.hermes.android.data.NativeUsageModel
import dev.hermes.android.data.busiestDay
import dev.hermes.android.data.parseHermesRecap
import dev.hermes.android.data.recapVersion
import dev.hermes.android.data.recentTokens
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.File
import java.time.LocalDate
import java.util.Locale

/** Rows 326, 396 and 423: what the trend, the figure cards' pictures and the month's card are drawn from. */
class SettingsG2Test {
    @Test fun aTrendRisesToItsHighestDayAndNeverReadsTheFrameClock() {
        assertEquals(listOf(0f, .5f, 1f), sparkHeights(listOf(0, 5, 10)))
        assertEquals("nothing used is a flat line, not a division by zero", listOf(0f, 0f), sparkHeights(listOf(0, 0)))
        val source = requireNotNull(listOf(".", "app", "beacon-android/app").map { File(it, "src/main/java/dev/hermes/android/ui/UsagePictures.kt") }
            .firstOrNull { it.isFile }).readText()
        for (clock in listOf("withFrameNanos", "withFrameMillis", "rememberInfiniteTransition", "animate")) assertFalse(clock, source.contains(clock))
    }

    @Test fun eachFigureCardDrawsItsOwnShareOrCount() {
        val usage = JSONObject().put("input_tokens", 750).put("output_tokens", 250).put("cache_read_tokens", 2_250).put("prompt_tokens", 3_000)
            .put("tokens_per_s", 250).put("api_calls", 12).put("compression_count", 0)
        val pictures = usageFigureCards(sessionUsageCounters(usage), sessionUsageFigures(usage), Locale.US, unreported = false) { it }.map { it.third }
        assertEquals(listOf(
            UsagePicture(UsagePictureKind.InOut, .75f),
            UsagePicture(UsagePictureKind.Cached, .75f),
            UsagePicture(UsagePictureKind.Speed, 1f),
            UsagePicture(UsagePictureKind.Calls, 12f),
            UsagePicture(UsagePictureKind.Compressions, 0f),
        ), pictures)
    }

    @Test fun theLastSevenDaysEndTodayNotOnTheLastDayUsed() {
        val daily = listOf(NativeUsageDay("2026-12-01", 500), NativeUsageDay("2026-12-18", 7))
        assertEquals(listOf(0L, 7L, 0L, 0L, 0L, 0L, 0L), recentTokens(daily, 7, LocalDate.of(2026, 12, 23)))
        assertEquals("Hermes' day ahead of the phone's is still shown", listOf(0L, 0L, 0L, 0L, 0L, 0L, 7L), recentTokens(daily, 7, LocalDate.of(2026, 12, 17)))
    }

    @Test fun theMonthsCardKnowsItsBusiestDayAndTheVersionChange() {
        val recap = parseHermesRecap(json(
            "daily" to JSONArray()
                .put(json("day" to "2026-12-01", "input_tokens" to 10, "output_tokens" to 5))
                .put(json("day" to "2026-12-02", "input_tokens" to 90, "output_tokens" to 10))
                .put(json("day" to "2026-12-03", "input_tokens" to 0, "output_tokens" to 0)),
            "totals" to json("total_input" to 100, "total_output" to 15, "total_sessions" to 2),
        ))!!
        assertEquals("2026-12-02", busiestDay(recap.daily)?.day)
        assertNull("a month with nothing used has no busiest day", busiestDay(recap.daily.takeLast(1)))
        assertEquals("0.9.3 → 0.9.4", recapVersion("0.9.3", "0.9.4"))
        assertEquals("0.9.4", recapVersion("0.9.4", "0.9.4"))
        assertEquals("0.9.4", recapVersion("", "0.9.4"))
        assertNull(recapVersion("0.9.3", ""))
    }

    @Test fun aModelReachedInTwoWaysIsOneRowUnderTheNamePeopleKnow() {
        assertEquals(
            listOf(NativeUsageModel("Deepseek V4.1 Flash", "custom, opencodex", 250), NativeUsageModel("GPT 6 Luna", "custom", 60)),
            usageByModel(listOf(
                NativeUsageModel("gpt-6-luna", "custom", 60),
                NativeUsageModel("command-code/deepseek-deepseek-v4.1-flash", "custom", 200),
                NativeUsageModel("command-code/deepseek/deepseek-v4.1-flash", "opencodex", 50),
            )),
        )
    }
}
