package dev.hermes.android.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.flow.update
import dev.hermes.android.BeaconRoot
import dev.hermes.android.BeaconTheme
import dev.hermes.android.Message
import dev.hermes.android.core.json
import dev.hermes.android.phone.PhoneTime
import dev.hermes.android.tasks.ScheduleFormat
import dev.hermes.android.tasks.scheduleNextRun
import dev.hermes.android.tasks.scheduleTime
import dev.hermes.android.uiux.gaps.appFlow
import dev.hermes.android.uiux.gaps.chatFlow
import dev.hermes.android.uiux.gaps.openSyntheticChat
import dev.hermes.android.uiux.gaps.withClientlessVm
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.util.Locale
import java.util.TimeZone
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/**
 * UX review P1-9 on the phone's own ICU: a screen shown in Arabic draws every date in Arabic, with the locale's own joiner. The test host keeps
 * the device in English (as the review's Bot Mode drawer capture did), so a date that followed the device and not the shown language fails here.
 */
class ArabicDatesUiTest {
    @get:Rule val compose = createComposeRule()

    @Test fun anArabicScreenDrawsSchedulesTheDrawerAndTheApprovalTimeInArabicWithoutAnEnglishComma() {
        val shown = linkedMapOf<String, String>()
        compose.setContent {
            NativeLocalization("ar") {
                val locale = uiLocale()
                shown["locale"] = locale.language
                shown["schedule last run"] = scheduleTime("2026-11-12T12:01:00Z", "UTC", "", is24Hour = false, locale = locale)
                shown["schedule far next run"] = scheduleNextRun("2026-12-20T09:00:00Z", "", now = Instant.parse("2026-11-01T00:00:00Z"), zone = ZoneOffset.UTC, is24Hour = false, locale = locale)
                shown["schedule once"] = ScheduleFormat(false, locale).dayAndClock(LocalDateTime.of(2026, 11, 12, 15, 0))
                shown["bot mode space row"] = chatListTime(1_700_000_000_000L, now = 1_762_268_400_000L, zone = TimeZone.getTimeZone("UTC"), locale = locale)
                shown["phone approval time"] = PhoneTime.dayTime(1_762_268_400_000L, ZoneOffset.UTC, locale)
            }
        }
        compose.waitForIdle()
        assertEquals("the shown language decides, not the device's English", "ar", shown["locale"])
        for ((what, text) in shown) if (what != "locale") {
            assertFalse("$what has no English words (month, weekday, AM/PM): $text", Regex("[A-Za-z]{2,}").containsMatchIn(text))
            assertFalse("$what has no English \", \" joiner: $text", text.contains(", "))
        }
    }

    /** An Arabic list in the English app had its bullets at the far left, away from its words; an English one in the Arabic app at the far right. */
    @Test fun aListsBulletsStandWhereItsWordsBeginInEitherApp() = withClientlessVm(compose) { vm ->
        val side = mutableStateOf(LayoutDirection.Ltr)
        compose.setContent {
            CompositionLocalProvider(LocalLayoutDirection provides side.value) {
                BeaconTheme(dark = true) { Column(Modifier.requiredSize(320.dp, 400.dp)) { Markdown("- المطر\n- Rain\n\nThen\n\n1. الريح\n2. Wind", vm, origin = null) } }
            }
        }
        for (app in LayoutDirection.entries) {
            compose.runOnIdle { side.value = app }
            compose.waitUntil(10_000) { compose.onAllNodesWithText("Wind").fetchSemanticsNodes().isNotEmpty() }
            compose.waitForIdle()
            fun at(words: String, index: Int = 0) = compose.onAllNodesWithText(words)[index].getUnclippedBoundsInRoot()
            assertTrue("$app: the Arabic bullet stands right of its words", at("• ").left >= at("المطر").right - 1.dp)
            assertTrue("$app: the English bullet stands left of its words", at("• ", 1).right <= at("Rain").left + 1.dp)
            assertTrue("$app: the Arabic number stands right of its words", at("1. ").left >= at("الريح").right - 1.dp)
            assertTrue("$app: the English number stands left of its words", at("2. ").right <= at("Wind").left + 1.dp)
        }
    }

    /** An Arabic table in the English app had its first column at the left, and an English one in the Arabic app at the right, in the chat and in the full view. */
    @Test fun aTablesFirstColumnStandsWhereItsHeadingBeginsInEitherApp() {
        val side = mutableStateOf(LayoutDirection.Ltr)
        val rows = mutableStateOf(listOf(listOf("النوع", "الصوت"), listOf("رذاذ", "همس")))
        compose.setContent {
            CompositionLocalProvider(LocalLayoutDirection provides side.value) {
                BeaconTheme(dark = true) { Column(Modifier.requiredSize(320.dp, 600.dp)) {
                    NativeTable(rows.value)
                    ViewerLines(FullScreenContentKind.TABLE, "", rows.value, "", rememberViewerPlace())
                } }
            }
        }
        for (app in LayoutDirection.entries) for (table in listOf(listOf("النوع", "الصوت"), listOf("Kind", "Sound"))) {
            compose.runOnIdle { side.value = app; rows.value = listOf(table, listOf("1", "2")) }
            compose.waitUntil(10_000) { compose.onAllNodesWithText(table[1]).fetchSemanticsNodes().size == 2 }
            compose.waitForIdle()
            for (place in 0..1) {
                val first = compose.onAllNodesWithText(table[0])[place].getUnclippedBoundsInRoot().left
                val second = compose.onAllNodesWithText(table[1])[place].getUnclippedBoundsInRoot().left
                assertTrue("$app: ${table[0]} is the first column of view $place", if (table[0] == "Kind") first < second else first > second)
            }
        }
    }

    @Test fun anArabicBubbleShowsItsTimeInArabicWhileThePhoneIsEnglish() {
        val prior = Locale.getDefault()
        Locale.setDefault(Locale.US)
        try {
            val recorded = 1_700_000_000L
            var expected = ""
            var english = ""
            compose.setContent {
                NativeLocalization("ar") {
                    BeaconTheme(dark = true) {
                        val is24 = android.text.format.DateFormat.is24HourFormat(LocalContext.current)
                        expected = messageTimeLabel(recorded, TimeZone.getDefault(), uiLocale(), is24Hour = is24).orEmpty()
                        english = messageTimeLabel(recorded, TimeZone.getDefault(), Locale.US, is24Hour = is24).orEmpty()
                        BubbleMetaRow(recordedAt = recorded, messageId = "bubble", tick = null, speakTime = true)
                    }
                }
            }
            compose.waitForIdle()
            assertNotEquals(english, expected)
            compose.onNodeWithTag("message-time:bubble", useUnmergedTree = true).assertTextEquals(expected)
        } finally {
            Locale.setDefault(prior)
        }
    }

    @Test fun anArabicChatRowShowsItsTimeInArabicWhileThePhoneIsEnglish() {
        val prior = Locale.getDefault()
        Locale.setDefault(Locale.US)
        try {
            val arabic = Locale.forLanguageTag("ar")
            withClientlessVm(compose) { vm ->
                val base = System.currentTimeMillis() / 1000 - 3 * 86_400L
                compose.runOnIdle {
                    vm.openSyntheticChat("dated-chat", "Synthetic trip", scoped = true)
                    vm.appFlow.update { it.copy(setupWizard = false, setupComplete = true, initialChatReady = true, tab = "Chat", showSessions = true,
                        restoringSession = false, launchRestore = false,
                        sessions = listOf(json("session_id" to "dated-chat", "title" to "Synthetic trip", "profile" to "default", "source" to "android",
                            "message_count" to 1, "started_at" to base.toDouble(), "last_active" to base.toDouble()))) }
                    vm.chatFlow.update { it.copy(projectionReady = true,
                        messages = listOf(Message("row-0", "assistant", "Synthetic reply", sessionId = "dated-chat", recordedAt = base))) }
                }
                val expectedRow = chatListTime(base * 1000, locale = arabic)
                val englishRow = chatListTime(base * 1000, locale = Locale.US)
                assertNotEquals(expectedRow, englishRow)
                compose.setContent {
                    CompositionLocalProvider(LocalWindowInfo provides testWindowInfo(360f, 740f)) {
                        NativeLocalization("ar") {
                            BeaconTheme(dark = true) {
                                Box(Modifier.requiredSize(360.dp, 740.dp)) { BeaconRoot(vm) }
                            }
                        }
                    }
                }
                compose.waitUntil(10_000) { compose.onAllNodes(hasTestTag("history-row:dated-chat")).fetchSemanticsNodes().isNotEmpty() }
                compose.onNode(hasText(expectedRow) and hasAnyAncestor(hasTestTag("history-row:dated-chat")), useUnmergedTree = true).assertExists()
                compose.onNode(hasText(englishRow) and hasAnyAncestor(hasTestTag("history-row:dated-chat")), useUnmergedTree = true).assertDoesNotExist()
            }
        } finally {
            Locale.setDefault(prior)
        }
    }
}
