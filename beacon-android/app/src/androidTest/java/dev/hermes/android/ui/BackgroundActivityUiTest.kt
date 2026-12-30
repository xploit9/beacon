package dev.hermes.android.ui

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredHeight
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.lifecycle.SavedStateHandle
import androidx.test.core.app.ApplicationProvider
import dev.hermes.android.BeaconApplication
import dev.hermes.android.BeaconViewModel
import dev.hermes.android.Message
import dev.hermes.android.ChatPlan
import dev.hermes.android.withControl
import dev.hermes.android.encodeChatPlan
import dev.hermes.android.decodeChatPlan
import dev.hermes.android.core.Scope
import dev.hermes.android.core.json
import dev.hermes.android.forgetAccountChats
import dev.hermes.android.uiux.gaps.GapsOwner
import dev.hermes.android.uiux.gaps.appFlow
import dev.hermes.android.uiux.gaps.chatFlow
import dev.hermes.android.uiux.gaps.openSyntheticChat
import dev.hermes.android.uiux.gaps.withClientlessVm
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.util.UUID

class BackgroundActivityUiTest {
    @Test fun loopControlsRemainAfterCachedReopen() {
        val initial = ChatPlan().withControl(json("revision" to "one", "goal" to json("title" to "Synthetic goal", "status" to "active"),
            "loop" to json("prompt" to "Synthetic loop", "status" to "paused")))
        val restored = decodeChatPlan(encodeChatPlan(initial))
        var action = ""
        compose.setContent { MaterialTheme { BackgroundModesBlock(restored, onControl = { action = it }) } }
        compose.onNodeWithText("Synthetic loop").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("chat-control-loop-resume").performScrollTo().performClick()
        assertEquals("loop.resume", action)
    }
    @Test fun aFinishedLoopCannotClearTheSavedHeartbeat() {
        val plan = ChatPlan().withControl(json("revision" to "two", "loop" to json("prompt" to "Finished checks", "status" to "done"),
            "heartbeat" to json("prompt" to "Old heartbeat", "status" to "active")))
        var action = ""
        compose.setContent { MaterialTheme { BackgroundModesBlock(plan, onControl = { action = it }) } }
        compose.onNodeWithText("Finished checks").assertExists()
        compose.onNodeWithTag("chat-control-loop-stop").assertDoesNotExist()
        compose.onNodeWithTag("chat-control-heartbeat-clear").performScrollTo().performClick()
        assertEquals("heartbeat.clear", action)
    }

    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun theBarShowsTheCountAndWorkTitleAcrossTheAvailableWidth() {
        val activity = BackgroundActivitySummary(processes = 1, items = listOf(BackgroundActivityItem("process:one", "Background process", "synthetic build", "Running")))
        compose.setContent { MaterialTheme { Box(Modifier.fillMaxWidth().testTag("bar-parent")) { ChatActivityStrip(activity) {} } } }
        compose.onNodeWithText("1 running").assertIsDisplayed()
        compose.onNodeWithText(" · synthetic build").assertIsDisplayed()
        val parent = compose.onNodeWithTag("bar-parent").fetchSemanticsNode().boundsInRoot.width
        val bar = compose.onNodeWithTag("chat-activity-strip").fetchSemanticsNode().boundsInRoot.width
        val inset = with(compose.density) { 24.dp.toPx() }
        assertTrue("the bar fills the available width", bar >= parent - inset - 1f)
    }

    @Test fun aVisibleRunningItemShowsAnAdvancingClock() {
        val item = BackgroundActivityItem("process:clock", "Background process", "synthetic build", "Running",
            startedAtSeconds = System.currentTimeMillis() / 1000 - 252)
        compose.setContent { MaterialTheme { ChatActivitySheet(BackgroundActivitySummary(processes = 1, items = listOf(item)), onDismiss = {}) } }
        val clock = compose.onNodeWithTag("background-elapsed-process:clock")
        clock.assertIsDisplayed()
        fun shown() = clock.fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsProperties.Text].single().text
        val first = shown()
        assertTrue(first.contains(":"))
        compose.waitUntil(5_000) { shown() != first }
    }

    @Test fun nestedTurnHelpersShowTheirOwnState() {
        val rows = listOf(BackgroundActivityItem("agent:parent", "Helper task", "Synthetic parent", "Running", lastTool = "web_search"),
            BackgroundActivityItem("agent:child", "Helper task", "Synthetic child", "Completed", parentId = "parent"))
        compose.setContent { MaterialTheme { TurnHelperStatus(rows) } }
        compose.onNodeWithTag("turn-helper:agent:parent").assertIsDisplayed()
        compose.onNodeWithTag("turn-helper:agent:child").assertIsDisplayed()
        compose.onNodeWithText("now: Searching the web").assertIsDisplayed()
        compose.onNodeWithText("Done").assertIsDisplayed()
    }

    @Test fun unconfirmedTranscriptJobsSayCheckingAndHoldTheProcessClock() {
        val started = System.currentTimeMillis() / 1000 - 12
        val rows = listOf(BackgroundActivityItem("agent:helper", "Helper task", "Synthetic helper", "Running", startedAtSeconds = started),
            BackgroundActivityItem("process:clock", "Background process", "Synthetic process", "Running", startedAtSeconds = started))
        val availability = mutableStateOf<String?>(null)
        compose.setContent { MaterialTheme { TurnBackgroundStatus(rows, unavailable = availability.value) } }
        val clock = compose.onNodeWithTag("turn-process-clock:process:clock", useUnmergedTree = true)
        compose.runOnIdle { availability.value = "Checking" }
        compose.onAllNodesWithText("Checking", substring = true, useUnmergedTree = true).assertCountEquals(2)
        val held = clock.fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsProperties.Text]
        compose.mainClock.advanceTimeBy(2_000)
        assertEquals(held, clock.fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsProperties.Text])
    }

    @Test fun completedHelperOpensItsWrittenFile() {
        var opened = ""
        val row = BackgroundActivityItem("agent:child", "Helper task", "Synthetic child", "Completed", steps = 12,
            filesWritten = listOf("/example/a.txt", "/example/b.txt"))
        compose.setContent { MaterialTheme { TurnHelperStatus(listOf(row)) { opened = it } } }
        compose.onNodeWithText("Done \u00b7 12 steps \u00b7 2 files").assertIsDisplayed()
        compose.onNodeWithTag("turn-helper-file:/example/a.txt").performClick()
        assertEquals("/example/a.txt", opened)
    }

    @Test fun closedProcessCardShowsLatestLineAndEnded() {
        val item = BackgroundActivityItem("process:one", "Background process", "Synthetic build", "Running",
            outputTail = "old\nnewest\n", terminalClosed = true)
        compose.setContent { MaterialTheme { TurnProcessStatus(item) } }
        compose.onNodeWithText("newest").assertIsDisplayed()
        compose.onNodeWithText("Ended").assertIsDisplayed()
    }

    @Test fun theJobCardTakesItsRowsWidthAndKeepsItsHeightWhenTheNewestLineChanges() {
        val running = BackgroundActivityItem("process:build", "Background process", "Synthetic build", "Running",
            outputTail = "compiling\noldest line\n", startedAtSeconds = System.currentTimeMillis() / 1000 - 12)
        val shown = mutableStateOf(running)
        compose.setContent { MaterialTheme { Box(Modifier.width(240.dp)) { TurnProcessStatus(shown.value) } } }
        val card = compose.onNodeWithTag("turn-process:process:build", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        assertEquals("the card takes the row's width", with(compose.density) { 240.dp.toPx() }, card.width, 1f)
        compose.runOnIdle { shown.value = shown.value.copy(outputTail = "compiling\nnewest line\n") }
        compose.onNodeWithText("newest line", useUnmergedTree = true).assertIsDisplayed()
        val after = compose.onNodeWithTag("turn-process:process:build", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        assertEquals("a new newest line keeps the card's height", card.height, after.height, 1f)
    }

    @Test fun aTapOnTheJobCardOpensTheWholeOutput() {
        var opened = 0
        val open = mutableStateOf<(() -> Unit)?>({ opened++ })
        val item = BackgroundActivityItem("process:tap", "Background process", "Synthetic build", "Running", outputTail = "step 1 of 9\n")
        compose.setContent { MaterialTheme { TurnProcessStatus(item, onOpen = open.value) } }
        compose.onNodeWithTag("turn-process:process:tap").assertIsDisplayed().performClick()
        assertEquals("the card opens the page with the whole output", 1, opened)
        // Without a page to open there is nothing to tap.
        compose.runOnIdle { open.value = null }
        compose.onNodeWithTag("turn-process:process:tap").assertHasNoClickAction()
    }

    @Test fun longNamesLeaveTheStatusAndTheClockInsideTheCard() = longJobCard(FixUx3bLook(true, "en", 2f))
    @Test fun longNamesLeaveTheStatusAndTheClockInsideTheCardInArabic() = longJobCard(FixUx3bLook(true, "ar", 2f))
    private fun longJobCard(look: FixUx3bLook) {
        val long = "n=0; while [ \"\$n\" -lt 9 ]; do n=\$((\$n+1)); echo step \$n of 9; sleep 1; done-with-a-long-tail"
        val item = BackgroundActivityItem("process:long", "Background process", long, "Running",
            outputTail = "compiling\n" + long.reversed() + "\n", startedAtSeconds = System.currentTimeMillis() / 1000 - 3725)
        compose.setContent { FixUx3bTheme(look) { Box(Modifier.width(280.dp)) { TurnProcessStatus(item, onOpen = {}) } } }
        val card = compose.onNodeWithTag("turn-process:process:long", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        val status = compose.onNodeWithTag("turn-process-status:process:long", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        val clock = compose.onNodeWithTag("turn-process-clock:process:long", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        assertTrue("the status stays whole inside the card: $status in $card", status.left >= card.left - 1f && status.right <= card.right + 1f && status.width > 0f)
        assertTrue("the clock stays whole inside the card: $clock in $card", clock.left >= card.left - 1f && clock.right <= card.right + 1f && clock.width > 0f)
    }

    @Test fun turnBackgroundStatusShowsThisTurnsHelpersBeforeProcesses() {
        var opened = ""
        val items = listOf(
            BackgroundActivityItem("process:build", "Background process", "Synthetic build", "Running", outputTail = "old\nnewest\n",
                turnAdmissionId = "turn-a", terminalClosed = true),
            BackgroundActivityItem("agent:other", "Helper task", "Synthetic other", "Running", turnAdmissionId = "turn-b"),
            BackgroundActivityItem("agent:child", "Helper task", "Synthetic child", "Completed", steps = 12,
                filesWritten = listOf("/example/a.txt"), turnAdmissionId = "turn-a"),
        )
        compose.setContent { MaterialTheme { TurnBackgroundStatus(turnActivityItems(items, "turn-a"), onOpenFile = { opened = it }) } }
        val helper = compose.onNodeWithTag("turn-helper:agent:child").assertIsDisplayed().fetchSemanticsNode()
        val process = compose.onNodeWithTag("turn-process:process:build").assertIsDisplayed().fetchSemanticsNode()
        assertTrue("helper rows come first", helper.boundsInRoot.top < process.boundsInRoot.top)
        compose.onNodeWithTag("turn-helper:agent:other").assertDoesNotExist()
        compose.onNodeWithTag("turn-helper-file:/example/a.txt").performClick()
        assertEquals("/example/a.txt", opened)
    }

    @Test fun nestedHelpersDark() = captureNestedHelpers(FixUx3bLook(true, "en", 1f), "dark")
    @Test fun nestedHelpersLight() = captureNestedHelpers(FixUx3bLook(false, "en", 1f), "light")
    @Test fun nestedHelpersArabic() = captureNestedHelpers(FixUx3bLook(true, "ar", 1f), "arabic")
    @Test fun nestedHelpersLarge() = captureNestedHelpers(FixUx3bLook(false, "en", 1.3f), "large")
    private fun captureNestedHelpers(look: FixUx3bLook, name: String) {
        val rows = listOf(BackgroundActivityItem("agent:parent", "Helper task", "Synthetic parent", "Running", lastTool = "web_search"),
            BackgroundActivityItem("agent:child", "Helper task", "Synthetic child", "Completed", parentId = "parent"))
        compose.setContent { FixUx3bTheme(look) { Box(Modifier.padding(top = 40.dp)) { TurnHelperStatus(rows) } } }
        if (look.language == "ar") compose.waitUntil(10_000) { compose.onAllNodesWithText("\u062a\u0645").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Synthetic child").assertIsDisplayed()
        fixUxShot("bg-ui-nested-helper-$name")
    }

    @Test fun turnStatusDefault() = captureTurnStatus(FixUx3bLook(true, "en", 1f), "default")
    @Test fun turnStatusLight() = captureTurnStatus(FixUx3bLook(false, "en", 1f), "light")
    @Test fun turnStatusArabic() = captureTurnStatus(FixUx3bLook(true, "ar", 1f), "arabic")
    @Test fun turnStatusLarge() = captureTurnStatus(FixUx3bLook(false, "en", 1.3f), "large")
    private fun captureTurnStatus(look: FixUx3bLook, name: String) {
        val items = listOf(
            BackgroundActivityItem("process:build", "Background process", "Synthetic build", "Running",
                outputTail = "compiling\nnewest line\n", startedAtSeconds = System.currentTimeMillis() / 1000 - 65,
                turnAdmissionId = "turn-a"),
            BackgroundActivityItem("process:done", "Background process", "Synthetic finished build", "Completed",
                outputTail = "compiling\nbuilt\n", turnAdmissionId = "turn-a"),
            BackgroundActivityItem("process:failed", "Background process", "Synthetic failed build", "Failed",
                outputTail = "compiling\ncannot find the target\n", turnAdmissionId = "turn-a"),
            BackgroundActivityItem("agent:parent", "Helper task", "Synthetic parent", "Running", lastTool = "web_search", turnAdmissionId = "turn-a"),
            BackgroundActivityItem("agent:child", "Helper task", "Synthetic child", "Completed", parentId = "parent", steps = 12,
                filesWritten = listOf("/example/a.txt"), turnAdmissionId = "turn-a"),
        )
        compose.setContent { FixUx3bTheme(look) { Column(Modifier.fillMaxWidth().padding(16.dp)) { TurnBackgroundStatus(turnActivityItems(items, "turn-a")) } } }
        if (look.language == "ar") compose.waitUntil(10_000) { compose.onAllNodesWithText("\u062a\u0645", substring = true).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Synthetic child").assertIsDisplayed()
        compose.onNodeWithText("Synthetic build").assertIsDisplayed()
        compose.onNodeWithText("Synthetic finished build").assertIsDisplayed()
        compose.onNodeWithText("Synthetic failed build").assertIsDisplayed()
        fixUxShot("bg-ui-turn-status-$name")
    }

    @Test fun globalPauseBarResumesFromTheVisibleControl() {
        var resumed = false
        compose.setContent { MaterialTheme { GlobalPauseBar("Synthetic reason") { resumed = true } } }
        compose.onNodeWithText("Paused \u00b7 Synthetic reason").assertIsDisplayed()
        compose.onNodeWithTag("global-pause").assert(SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite))
        compose.onNodeWithTag("global-pause-resume").performClick()
        assertTrue(resumed)
    }

    @Test fun globalPauseBarHidesResumeWhenTheChatCannotRunCommands() {
        var resumed = false
        compose.setContent { MaterialTheme { GlobalPauseBar("Synthetic reason", resumeEnabled = false) { resumed = true } } }
        compose.onNodeWithText("Paused \u00b7 Synthetic reason").assertIsDisplayed()
        compose.onNodeWithTag("global-pause-resume").assertDoesNotExist()
        assertFalse(resumed)
    }

    @Test fun runningNowSheetDark() = captureRunningNowSheet(FixUx3bLook(true, "en", 1f), "dark")
    @Test fun runningNowSheetLight() = captureRunningNowSheet(FixUx3bLook(false, "en", 1f), "light")
    @Test fun runningNowSheetArabic() = captureRunningNowSheet(FixUx3bLook(true, "ar", 1f), "arabic")
    @Test fun runningNowSheetLarge() = captureRunningNowSheet(FixUx3bLook(false, "en", 1.3f), "large")
    @Test fun helperActionsDark() = captureHelperActions(FixUx3bLook(true, "en", 1f), "dark")
    @Test fun helperActionsLight() = captureHelperActions(FixUx3bLook(false, "en", 1f), "light")
    @Test fun helperActionsArabic() = captureHelperActions(FixUx3bLook(true, "ar", 1f), "arabic")
    @Test fun helperActionsLarge() = captureHelperActions(FixUx3bLook(false, "en", 1.3f), "large")
    @Test fun commandCardsDark() = captureCommandCards(FixUx3bLook(true, "en", 1f), "dark")
    @Test fun commandCardsLight() = captureCommandCards(FixUx3bLook(false, "en", 1f), "light")
    @Test fun commandCardsArabic() = captureCommandCards(FixUx3bLook(true, "ar", 1f), "arabic")
    @Test fun commandCardsLarge() = captureCommandCards(FixUx3bLook(false, "en", 1.3f), "large")
    @Test fun stopUndoDark() = captureStopUndo(FixUx3bLook(true, "en", 1f), "dark")
    @Test fun stopUndoLight() = captureStopUndo(FixUx3bLook(false, "en", 1f), "light")
    @Test fun stopUndoArabic() = captureStopUndo(FixUx3bLook(true, "ar", 1f), "arabic")
    @Test fun stopUndoLarge() = captureStopUndo(FixUx3bLook(false, "en", 1.3f), "large")

    private fun captureStopUndo(look: FixUx3bLook, name: String) {
        compose.setContent { FixUx3bTheme(look) { ChatActivitySheet(process("running"), stopBackground = { null }, onDismiss = {}) } }
        if (look.language == "ar") compose.waitUntil(10_000) { compose.onAllNodesWithText("قيد التشغيل").fetchSemanticsNodes().isNotEmpty() }
        compose.mainClock.autoAdvance = false
        try {
            compose.onNodeWithTag("chat-activity-stop-process:process-a").performClick()
            compose.mainClock.advanceTimeBy(32)
            compose.onNodeWithTag("chat-activity-stop-undo").assertIsDisplayed()
            fixUxShot("bg-ui-stop-undo-$name")
        } finally { compose.mainClock.autoAdvance = true }
    }

    private fun captureCommandCards(look: FixUx3bLook, name: String) {
        val plan = ChatPlan().withControl(json("revision" to "fixture", "goal" to json("title" to "Synthetic goal", "status" to "active"),
            "loop" to json("prompt" to "Synthetic loop", "status" to "paused")))
        compose.setContent { FixUx3bTheme(look) { BackgroundModesBlock(plan, onControl = {}) } }
        if (look.language == "ar") compose.waitUntil(10_000) { compose.onAllNodesWithText("مهمة متكررة").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Synthetic loop").performScrollTo().assertIsDisplayed()
        fixUxShot("bg-ui-command-cards-$name")
        if (look.fontScale > 1f) {
            compose.onNodeWithTag("chat-control-loop-resume").performScrollTo().assertIsDisplayed()
            fixUxShot("bg-ui-command-cards-large-scrolled")
        }
    }

    private fun captureHelperActions(look: FixUx3bLook, name: String) {
        val row = BackgroundActivityItem("agent:child", "Helper task", "Synthetic helper", "Running", lastTool = "web_search", steps = 12, acceptingSteer = true)
        compose.setContent { FixUx3bTheme(look) { ChatActivitySheet(BackgroundActivitySummary(agents = 1, items = listOf(row)),
            helperTail = { json("available" to true, "text" to "Synthetic output") }, helperSteer = { _, _ -> true }, openHelper = { _, _ -> json("available" to true) }, onDismiss = {}) } }
        compose.onNodeWithText("Synthetic helper").assertIsDisplayed()
        fixUxShot("bg-ui-helper-actions-$name")
    }

    private fun captureRunningNowSheet(look: FixUx3bLook, name: String) {
        val rows = listOf(
            BackgroundActivityItem("agent:one", "Helper task", "Synthetic research", "Running", elapsedSeconds = 65, lastTool = "web_search", steps = 12),
            BackgroundActivityItem("process:one", "Background process", "synthetic build", "Running", elapsedSeconds = 252,
                outputTail = "Compiling synthetic modules\nBuilt 12 files"),
            BackgroundActivityItem("process:done", "Background process", "Synthetic finished build", "Completed"),
            BackgroundActivityItem("agent:failed", "Helper task", "Synthetic failure", "Failed"),
        )
        compose.setContent { FixUx3bTheme(look) { ChatActivitySheet(BackgroundActivitySummary(agents = 1, processes = 1, items = rows), onDismiss = {}) } }
        compose.onNodeWithText("synthetic build").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Synthetic finished build").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Synthetic failure").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Synthetic research").performScrollTo().assertIsDisplayed()
        if (look.language == "en") compose.onNodeWithText("Searching the web · 12 steps").assertIsDisplayed()
        compose.onNodeWithText("Built 12 files").performScrollTo().assertIsDisplayed()
        val titleNode = compose.onNodeWithTag("chat-activity-title").fetchSemanticsNode()
        assertEquals("sheet font scale", look.fontScale, titleNode.layoutInfo.density.fontScale, .01f)
        if (look.fontScale > 1f) assertTrue("large text grows the title", titleNode.boundsInRoot.height > with(compose.density) { 30.dp.toPx() })
        fixUxShot("bg-ui-sheet-$name")
        compose.onNodeWithText("synthetic build").performScrollTo().performClick()
        compose.onNodeWithTag("process-output-process:one").performScrollTo().assertIsDisplayed()
        fixUxShot("bg-ui-process-$name")
    }

    @Test fun anUnavailableRefreshKeepsConfirmedFailuresDistinct() {
        val rows = listOf(BackgroundActivityItem("agent:running", "Helper task", "Synthetic research", "Running"),
            BackgroundActivityItem("agent:failed", "Helper task", "Synthetic failure", "Failed"))
        compose.setContent { MaterialTheme { ChatActivitySheet(BackgroundActivitySummary(agents = 1, available = false, items = rows), onDismiss = {}) } }
        compose.onNodeWithText("Can't check now").assertIsDisplayed()
        compose.onNodeWithText("Failed").assertIsDisplayed()
    }

    @Test fun processOutputUpdatesAndCanBeExpandedAndCopied() {
        val clipboard = compose.activity.getSystemService(android.content.ClipboardManager::class.java)
        compose.runOnUiThread { clipboard.clearPrimaryClip() }
        val item = BackgroundActivityItem("process:one", "Background process", "synthetic build", "Running", outputTail = "first line\nold line")
        var activity by mutableStateOf(BackgroundActivitySummary(processes = 1, items = listOf(item)))
        compose.setContent { MaterialTheme { ChatActivitySheet(activity, onDismiss = {}) } }
        compose.onNodeWithText("old line").assertIsDisplayed()
        compose.runOnIdle { activity = activity.copy(items = listOf(item.copy(outputTail = "first line\nnew line"))) }
        compose.onNodeWithText("new line").assertIsDisplayed()
        compose.onNodeWithText("synthetic build").performClick()
        compose.onNodeWithTag("process-output-process:one").assertTextContains("first line\nnew line")
        compose.onNodeWithTag("process-copy-process:one").performClick()
        compose.runOnIdle { assertEquals("first line\nnew line", clipboard.primaryClip?.getItemAt(0)?.text?.toString()) }
    }

    @Test fun helperCanBeWatchedSteeredAndOpenedWithoutPolling() {
        var reads = 0
        var sends = 0
        var opened = 0
        val row = BackgroundActivityItem("agent:child", "Helper task", "Synthetic helper", "Running", steps = 1, acceptingSteer = true)
        var activity by mutableStateOf(BackgroundActivitySummary(agents = 1, items = listOf(row)))
        compose.setContent { MaterialTheme { ChatActivitySheet(activity,
            helperTail = { reads++; json("available" to true, "text" to "Synthetic output $reads") },
            helperSteer = { _, _ -> ++sends > 1 }, openHelper = { _, cursor ->
                opened++
                if (cursor == null) json("available" to true, "rows" to JSONArray().put(json("role" to "assistant", "content" to "Synthetic child reply")), "next_cursor" to "older")
                else json("available" to true, "rows" to JSONArray().put(json("role" to "user", "content" to "Synthetic earlier task")))
            }, onDismiss = {}) } }
        compose.onNodeWithText("Watch").performClick()
        compose.waitUntil(5_000) { reads == 1 }
        compose.onNodeWithText("Synthetic output 1").assertIsDisplayed()
        compose.runOnIdle { activity = activity.copy(items = listOf(row.copy(steps = 2))) }
        compose.waitUntil(5_000) { reads == 2 }
        compose.runOnIdle { activity = activity.copy(items = listOf(row.copy(steps = 2, eventRevision = 1))) }
        compose.waitUntil(5_000) { reads == 3 }
        compose.onNodeWithText("Refresh").performClick()
        compose.waitUntil(5_000) { reads == 4 }
        compose.onNodeWithText("Close").performClick()
        compose.onNodeWithText("Steer").performClick()
        compose.onNodeWithTag("helper-steer-message").performTextInput("Check the source")
        compose.onNodeWithText("Send").performClick()
        compose.onNodeWithText("Couldn't send. Try again.").assertIsDisplayed()
        compose.onNodeWithTag("helper-steer-message").assertTextContains("Check the source")
        compose.onNodeWithText("Send").performClick()
        compose.onNodeWithTag("helper-steer-message").assertDoesNotExist()
        compose.onNodeWithText("Open chat").performClick()
        compose.onNodeWithText("Synthetic child reply").assertIsDisplayed()
        compose.onNodeWithText("Load more").performClick()
        compose.onNodeWithText("Synthetic earlier task").assertIsDisplayed()
        assertEquals(2, opened)
        assertEquals("No reads occur after watching closes", 4, reads)
    }

    @Test fun anOpenWithNoKnownRowsShowsLoadingInsteadOfClaimingNothingRuns() {
        var activity by mutableStateOf<BackgroundActivitySummary?>(null)
        compose.setContent { MaterialTheme { ChatActivitySheet(activity, onDismiss = {}) } }
        compose.onNodeWithTag("chat-activity-loading").assertIsDisplayed()
        compose.onNodeWithText("Nothing running in the background.").assertDoesNotExist()
        val settled = conversationBackgroundActivity(json("subagents" to JSONArray()),
            json("processes" to JSONArray().put(json("session_id" to "process-b", "command" to "synthetic build", "status" to "running", "started_epoch" to 100))), 150)
        compose.runOnIdle { activity = settled }
        compose.onNodeWithTag("chat-activity-loading").assertDoesNotExist()
        compose.onNodeWithText("synthetic build").assertExists()
    }

    @Test fun anOpenWithCachedRowsPaintsThemWhileTheFreshReadIsOnItsWay() {
        val cached = conversationBackgroundActivity(json("subagents" to JSONArray()),
            json("processes" to JSONArray().put(json("session_id" to "process-b", "command" to "synthetic build", "status" to "running", "started_epoch" to 100))), 150)
        var activity by mutableStateOf<BackgroundActivitySummary?>(cached)
        compose.setContent { MaterialTheme { ChatActivitySheet(activity, onDismiss = {}) } }
        compose.onNodeWithText("synthetic build").assertExists()
        compose.onNodeWithText("Running").assertExists()
        compose.onNodeWithTag("chat-activity-loading").assertDoesNotExist()
        compose.runOnIdle { activity = reconcileBackgroundActivity(cached, conversationBackgroundActivity(json("subagents" to JSONArray()), json("processes" to JSONArray()), 200)) }
        compose.onAllNodesWithText("No longer listed", substring = true).assertCountEquals(1)
    }

    @Test fun anEncryptedSnapshotPaintsTheFirstFrameAndTheAccountSweepPurgesIt() {
        val app = ApplicationProvider.getApplicationContext<BeaconApplication>()
        val scope = Scope("https://example.com", "fixture-${UUID.randomUUID()}", "default", "stored-a")
        val account = scope.copy(profile = "", session = "")
        val snapshot = BackgroundActivitySnapshot(scope.key, 1_000L, process("running"))
        val cached = runBlocking {
            BackgroundActivityStore(app.cache) { 1L }.write(scope, snapshot) { true }
            val restartedStore = BackgroundActivityStore(app.cache)
            assertNull(restartedStore.read(scope.copy(profile = "another-profile")))
            assertNull(restartedStore.read(scope.copy(owner = "another-account")))
            assertNull(restartedStore.read(scope.session("stored-b")))
            requireNotNull(restartedStore.read(scope))
        }
        try {
            compose.setContent { MaterialTheme { ChatActivityStrip(cached.visible(1_500L)) {} } }
            compose.onNodeWithTag("chat-activity-strip").assertIsDisplayed()
            compose.onNodeWithText("1 running").assertIsDisplayed()
        } finally {
            runBlocking {
                forgetAccountChats(app.cache, account, listOf(scope.copy(session = "")), removal = null)
                assertNull(BackgroundActivityStore(app.cache).read(scope))
            }
        }
    }

    @Test fun theCompactCountOpensTheSheetAndReducedMotionRemovesTheStripImmediately() {
        var compact by mutableStateOf(true)
        var running by mutableStateOf<BackgroundActivitySummary?>(process("running"))
        var open by mutableStateOf(false)
        compose.setContent { MaterialTheme {
            Column {
                if (compact) running?.let { CompactBackgroundActivity(it) { open = true } }
                else AnimatedBackgroundActivityStrip(running, motionEnabled = false) { open = true }
            }
            if (open) ChatActivitySheet(running) { open = false }
        } }
        compose.onNodeWithTag("chat-activity-header-count").assertIsDisplayed().assertTextEquals("· 1 running").performClick()
        compose.onNodeWithText("synthetic build").assertExists()
        compose.onNodeWithTag("chat-activity-close").performClick()
        compose.runOnIdle { compact = false }
        compose.onNodeWithTag("chat-activity-strip").assertIsDisplayed()
        compose.runOnIdle { running = null }
        compose.onNodeWithTag("chat-activity-strip").assertDoesNotExist()
    }

    /** Unfolded (724 x 784 dp, either way round) running work is the count in the header, so the chat keeps half the window; upright it is the strip. */
    private fun runningWorkTag() = compose.activity.resources.configuration.run {
        if (screenWidthDp >= 600 && screenHeightDp in 600..819) "chat-activity-header-count" else "chat-activity-strip"
    }

    @Test fun aCachedBeaconReopenKeepsTheBackgroundStripAndRowsVisible() = withClientlessVm(compose) { vm ->
        val id = "cached-beacon-background"
        val scope = GapsOwner.session(id)
        compose.runOnIdle {
            vm.openSyntheticChat(id, raw = json("session_id" to id), scoped = true)
            val saved = BeaconViewModel::class.java.getDeclaredField("saved").apply { isAccessible = true }.get(vm) as SavedStateHandle
            saved["beacon:${GapsOwner.key}"] = id
            vm.chatFlow.value = vm.chat.value.copy(backgroundActivity = BackgroundActivitySnapshot(scope.key, System.currentTimeMillis(), process("running")))
            vm.appFlow.value = vm.ui.value.copy(tab = "Beacon", beaconOpening = true,
                bootstrap = json("optional_features" to json("plugin" to "available")))
        }
        compose.setContent { FixUx3bTheme(FixUx3bLook(true, "en", 1f)) { ChatScreen(vm, beacon = true) } }
        compose.onNodeWithTag(runningWorkTag()).assertIsDisplayed().performClick()
        compose.onNodeWithText("synthetic build").assertExists()
        compose.onNodeWithText("Running").assertExists()
    }

    @Test fun theStripChangesTheViewportGraduallyAndKeepsTheTranscriptAnchor() {
        var running by mutableStateOf<BackgroundActivitySummary?>(null)
        compose.setContent { MaterialTheme {
            Column(Modifier.fillMaxSize()) {
                Box(Modifier.weight(1f).testTag("activity-test-viewport")) { Text("Synthetic transcript", Modifier.testTag("activity-test-anchor")) }
                AnimatedBackgroundActivityStrip(running, motionEnabled = true) {}
                Text("Message", Modifier.testTag("activity-test-composer"))
            }
        } }
        fun top(tag: String) = compose.onNodeWithTag(tag).fetchSemanticsNode().boundsInRoot.top
        fun viewport() = compose.onNodeWithTag("activity-test-viewport").fetchSemanticsNode().boundsInRoot.height
        val originalAnchor = top("activity-test-anchor")
        val withoutStrip = viewport()
        compose.mainClock.autoAdvance = false
        try {
            compose.runOnUiThread { running = process("running") }
            compose.mainClock.advanceTimeBy(64)
            val partway = viewport()
            compose.mainClock.advanceTimeBy(240)
            val withStrip = viewport()
            assertTrue("Viewport should pass through an intermediate height", withStrip < partway && partway < withoutStrip)
            assertEquals(originalAnchor, top("activity-test-anchor"), 0f)
            compose.runOnUiThread { running = null }
            compose.mainClock.advanceTimeBy(320)
            assertEquals(withoutStrip, viewport(), 0f)
            assertEquals(originalAnchor, top("activity-test-anchor"), 0f)
        } finally { compose.mainClock.autoAdvance = true }
    }

    @Test fun completedWorkFoldsAfterSixSecondsButFailuresRemain() {
        val row = BackgroundActivityItem("process:done", "Background process", "synthetic build", "Running")
        var current by mutableStateOf(BackgroundActivitySummary(processes = 1, items = listOf(row)))
        compose.setContent { MaterialTheme { AnimatedBackgroundActivityStrip(current, motionEnabled = false) {} } }
        compose.mainClock.autoAdvance = false
        try {
            compose.mainClock.advanceTimeBy(100)
            compose.runOnUiThread { current = BackgroundActivitySummary(items = listOf(row.copy(status = "Completed"))) }
            compose.mainClock.advanceTimeBy(100)
            compose.onNodeWithText("Done · synthetic build").assertIsDisplayed()
            compose.mainClock.advanceTimeBy(6_100)
            compose.onNodeWithTag("chat-activity-strip").assertDoesNotExist()
            compose.runOnUiThread { current = BackgroundActivitySummary(processes = 1, items = listOf(row)) }
            compose.mainClock.advanceTimeBy(100)
            compose.runOnUiThread { current = BackgroundActivitySummary(items = listOf(row.copy(status = "Failed"))) }
            compose.mainClock.advanceTimeBy(6_200)
            compose.onNodeWithText("Failed · synthetic build").assertIsDisplayed()
        } finally { compose.mainClock.autoAdvance = true }
    }

    private fun statusStackFixture(vm: BeaconViewModel, id: String) {
        val scope = GapsOwner.session(id)
        compose.runOnIdle {
            vm.openSyntheticChat(id, raw = json("session_id" to id), scoped = true)
            val plan = ChatPlan().withControl(json("revision" to id, "goal" to json("title" to "Goal", "status" to "active"),
                "loop" to json("prompt" to "Loop fixture", "status" to "active"),
                "heartbeat" to json("prompt" to "Heartbeat fixture", "status" to "active")))
            // With a message, as every chat with a goal has: an empty one also shows the private-chat switch, a whole row.
            vm.chatFlow.value = vm.chat.value.copy(messages = listOf(Message.from(json("role" to "assistant", "text" to "Synthetic transcript", "row_id" to 1), 0, id)),
                plan = plan, backgroundActivity = BackgroundActivitySnapshot(scope.key, System.currentTimeMillis(), process("running")))
            vm.chatNotices.show(scope, "notice-$id", "notice-1", "Notice fixture", "Details", 60000, "info")
        }
    }

    private fun assertStatusStack() {
        compose.waitUntil(5_000) { compose.onAllNodesWithText("Notice fixture").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Notice fixture").assertIsDisplayed()
        compose.onNodeWithTag("chat-plan").assertIsDisplayed()
        compose.onNodeWithTag("chat-activity-header-count").assertIsDisplayed()
        compose.onNodeWithTag("chat-activity-strip").assertDoesNotExist()
        compose.onNodeWithTag("chat-modes").assertIsDisplayed()
        compose.onNodeWithTag("chat-control-loop-pause").assertIsDisplayed()
        compose.onNodeWithTag("chat-control-loop-stop").assertIsDisplayed()
        compose.onNodeWithTag("chat-control-heartbeat-pause").assertIsDisplayed()
        compose.onNodeWithTag("chat-control-heartbeat-clear").assertIsDisplayed()
    }

    @Test fun sidewaysFoldKeepsHalfTheWindowForChatWithStatusStack() = withClientlessVm(compose) { vm ->
        val id = "fold-${UUID.randomUUID()}"
        statusStackFixture(vm, id)
        compose.setContent { CompositionLocalProvider(LocalDensity provides Density(1f, 1f)) {
            FixUx3bTheme(FixUx3bLook(true, "en", 1f)) { Box(Modifier.requiredSize(784.dp, 724.dp)) { ChatScreen(vm) } }
        } }
        assertStatusStack()
        val viewport = compose.onNodeWithTag("transcript-layer").fetchSemanticsNode().boundsInRoot.height
        assertTrue("Chat should retain at least half the fold window; got $viewport", viewport >= 362f)
        fixUxShot("bg-ui-s2-p5-fold")
    }

    @Test fun uprightFoldShowsBackgroundPanelWithinActualWindow() = withClientlessVm(compose) { vm ->
        org.junit.Assume.assumeTrue("Needs the unfolded window", runningWorkTag() == "chat-activity-header-count")
        val id = "upright-${UUID.randomUUID()}"
        statusStackFixture(vm, id)
        compose.setContent { FixUx3bTheme(FixUx3bLook(true, "en", 1f)) {
            Box(Modifier.fillMaxSize().safeDrawingPadding()) { ChatScreen(vm) }
        } }
        assertStatusStack()
        fixUxShot("bg-ui-s2-p7-upright-fold")
    }

    @Test fun theChatPutsRunningWorkInTheHeaderWhenItsComposerCannotFitTheStrip() = withClientlessVm(compose) { vm ->
        val id = "background-visual-fixture"
        val scope = GapsOwner.session(id)
        data class Look(val file: String, val dark: Boolean, val language: String = "en", val scale: Float = 1f, val compact: Boolean = false)
        val looks = listOf(Look("dark", true), Look("light", false), Look("arabic", true, "ar"), Look("large", false, scale = 1.3f), Look("compact", true, compact = true))
        var look by mutableStateOf(looks.first())
        fun loadLook(next: Look) {
            look = next
            vm.chatFlow.value = vm.chat.value.copy(backgroundActivity = BackgroundActivitySnapshot(scope.key, System.currentTimeMillis(), process("running")))
        }
        compose.runOnIdle {
            vm.openSyntheticChat(id, title = "Background activity sample", raw = json("session_id" to id), scoped = true)
            vm.chatFlow.value = vm.chat.value.copy(messages = listOf(Message.from(json("role" to "assistant", "text" to "Synthetic transcript", "row_id" to 1), 0, id)))
            loadLook(looks.first())
        }
        compose.setContent {
            key(look.file) {
                FixUx3bTheme(FixUx3bLook(look.dark, look.language, look.scale)) {
                    val window = if (look.compact) Modifier.fillMaxWidth().requiredHeight(400.dp) else Modifier.fillMaxSize()
                    Box(window) { ChatScreen(vm) }
                }
            }
        }
        for (next in looks) {
            compose.runOnIdle { loadLook(next) }
            val tag = if (next.compact) "chat-activity-header-count" else runningWorkTag()
            compose.onNodeWithTag(tag).assertIsDisplayed()
            if (tag == "chat-activity-header-count") compose.onNodeWithTag("chat-activity-strip").assertDoesNotExist()
            if (next.language == "ar") compose.waitUntil(10_000) {
                compose.onAllNodesWithText("1 قيد التشغيل", substring = true).fetchSemanticsNodes().isNotEmpty()
            }
            fixUxShot("live-chat-s1a-background-${next.file}")
        }
    }

    @Test fun sheetShowsRealRowsAndRemainsReviewableAfterWorkEndsOrDisconnects() {
        val listed = conversationBackgroundActivity(
            json("subagents" to JSONArray().put(json("subagent_id" to "child-a", "goal" to "Check synthetic notes", "status" to "running", "started_at" to 100))),
            json("processes" to JSONArray().put(json("session_id" to "process-a", "command" to "synthetic build", "status" to "running", "started_epoch" to 110))), 150)
        var current by mutableStateOf(listed.copy(items = listed.items.map { it.copy(startedAtSeconds = null) }))
        var open by mutableStateOf(false)
        compose.setContent { MaterialTheme {
            ChatActivityStrip(current) { open = true }
            if (open) ChatActivitySheet(current) { open = false }
        } }
        compose.onNodeWithTag("chat-activity-strip").assertHeightIsAtLeast(48.dp).performClick()
        compose.onNodeWithText("Read-only status from this conversation").assertDoesNotExist()
        compose.onNodeWithText("Check synthetic notes").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("background-elapsed-agent:child-a").assertTextEquals(" · 0:50")
        compose.onNodeWithText("Working...").assertIsDisplayed()
        compose.onAllNodesWithText("Running").assertCountEquals(1)
        compose.onNodeWithText("synthetic build").performScrollTo().assertIsDisplayed()
        compose.onAllNodesWithText("watch", substring = true).assertCountEquals(0)
        compose.runOnIdle { current = reconcileBackgroundActivity(current, BackgroundActivitySummary(available = false)) }
        compose.onNodeWithTag("background-elapsed-agent:child-a").assertTextEquals(" · 0:50")
        compose.onNodeWithTag("background-elapsed-process:process-a").assertTextEquals(" · 0:40")
        compose.runOnIdle { current = reconcileBackgroundActivity(current, conversationBackgroundActivity(json("subagents" to JSONArray()), json("processes" to JSONArray()), 200)) }
        compose.onNodeWithTag("chat-activity-strip").assertDoesNotExist()
        compose.onNodeWithTag("chat-activity-sheet").assertIsDisplayed()
        compose.onAllNodesWithText("No longer listed", substring = true).assertCountEquals(2)
        compose.onNodeWithTag("chat-activity-close").performClick()
        compose.onNodeWithTag("chat-activity-sheet").assertDoesNotExist()
    }

    @Test fun aLongRosterScrollsAndKeepsStatusAndCloseControlsAccessible() {
        val rows = JSONArray().apply { repeat(40) { index -> put(json("subagent_id" to "child-$index", "goal" to "Synthetic worker $index", "status" to "running")) } }
        val current = conversationBackgroundActivity(json("subagents" to rows), json("processes" to JSONArray()))
        compose.setContent { MaterialTheme { ChatActivitySheet(current) {} } }
        compose.onNodeWithText("Synthetic worker 39").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("chat-activity-close").performScrollTo().assertHeightIsAtLeast(48.dp).assertIsDisplayed()
    }

    private fun process(status: String, completion: String? = null, exit: Int = 1): BackgroundActivitySummary {
        val now = System.currentTimeMillis() / 1000
        return conversationBackgroundActivity(json("subagents" to JSONArray()),
            json("processes" to JSONArray().put(json("session_id" to "process-a", "command" to "synthetic build", "status" to status,
                "exit_code" to exit, "completion_reason" to completion, "started_epoch" to now - 40, "exited_at" to now - 10))), now)
    }

    /** The live run of 25 Dec: "Done" stood, the chat was opened anew, and the line left as "Can't check now", the words from before the end. */
    @Test fun aFinishedLineLeavesAsItStood() {
        var activity by mutableStateOf<BackgroundActivitySummary?>(process("running"))
        compose.setContent { MaterialTheme { AnimatedBackgroundActivityStrip(activity, motionEnabled = true) {} } }
        compose.onNodeWithText("1 running").assertIsDisplayed()
        compose.runOnIdle { activity = process("exited", "completed", exit = 0) }
        compose.waitUntil(5_000) { compose.onAllNodesWithText("Done", substring = true).fetchSemanticsNodes().isNotEmpty() }
        compose.mainClock.autoAdvance = false
        try {
            compose.runOnUiThread { activity = null }
            compose.mainClock.advanceTimeBy(100)
            compose.onNodeWithText("Done", substring = true).assertExists()
            compose.onNodeWithText("1 running").assertDoesNotExist()
        } finally { compose.mainClock.autoAdvance = true }
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("chat-activity-strip").fetchSemanticsNodes().isEmpty() }
    }

    @Test fun undoCancelsAStopAndOtherwiseItWaitsThreeSeconds() {
        var stops = 0
        compose.setContent { MaterialTheme { ChatActivitySheet(process("running"), stopBackground = { stops += 1; null }, onDismiss = {}) } }
        compose.mainClock.autoAdvance = false
        try {
            compose.onNodeWithTag("chat-activity-stop-process:process-a").assertIsDisplayed().performClick()
            compose.mainClock.advanceTimeBy(32)
            compose.onNodeWithText("Stopping in 3").assertIsDisplayed()
            compose.mainClock.advanceTimeBy(2_900)
            assertEquals(0, stops)
            compose.onNodeWithText("Undo").performClick()
            compose.mainClock.advanceTimeBy(3_100)
            assertEquals("Undo stops nothing", 0, stops)
            compose.onNodeWithTag("chat-activity-stop-process:process-a").performClick()
            compose.mainClock.advanceTimeBy(3_100)
            assertEquals(1, stops)
        } finally { compose.mainClock.autoAdvance = true }
    }

    @Test fun aFinishedRowNeverOffersStop() {
        compose.setContent { MaterialTheme { ChatActivitySheet(process("exited", "exited"), stopBackground = { null }, onDismiss = {}) } }
        compose.onNodeWithTag("chat-activity-stop-process:process-a").assertDoesNotExist()
        compose.onNodeWithText("Failed", substring = true).assertExists()
    }

    @Test fun pendingStopSurvivesClosingTheSheet() {
        var stops = 0
        var open by mutableStateOf(true)
        compose.setContent { MaterialTheme {
            val scope = androidx.compose.runtime.rememberCoroutineScope()
            val queue = androidx.compose.runtime.remember(scope) { BackgroundStopQueue(scope) }
            if (open) ChatActivitySheet(process("running"), stopBackground = { stops++; null }, stopQueue = queue, onDismiss = { open = false })
        } }
        compose.mainClock.autoAdvance = false
        try {
            compose.onNodeWithTag("chat-activity-stop-process:process-a").performClick()
            compose.onNodeWithTag("chat-activity-close").performClick()
            compose.mainClock.advanceTimeBy(3_200)
            assertEquals(1, stops)
        } finally { compose.mainClock.autoAdvance = true }
    }

    @Test fun stopCountdownUsesTheRealClock() {
        compose.setContent { MaterialTheme { ChatActivitySheet(process("running"), stopBackground = { null }, onDismiss = {}) } }
        compose.mainClock.autoAdvance = false
        try {
            compose.onNodeWithTag("chat-activity-stop-process:process-a").performClick()
            compose.mainClock.advanceTimeBy(32)
            compose.onNodeWithText("Stopping in 3").assertIsDisplayed()
            android.os.SystemClock.sleep(1_100)
            compose.mainClock.advanceTimeBy(1_100)
            compose.onNodeWithText("Stopping in 2").assertIsDisplayed()
            compose.onNodeWithText("Undo").performClick()
        } finally { compose.mainClock.autoAdvance = true }
    }

    @Test fun aSheetShownWithoutAStopCallbackStaysReadOnly() {
        compose.setContent { MaterialTheme { ChatActivitySheet(process("running"), onDismiss = {}) } }
        compose.onNodeWithText("synthetic build").assertExists()
        compose.onAllNodesWithTag("chat-activity-stop-process:process-a").assertCountEquals(0)
    }

    @Test fun aStopInFlightShowsStoppingAndCannotBeRepeated() {
        val gate = CompletableDeferred<String?>()
        compose.setContent { MaterialTheme { ChatActivitySheet(process("running"), stopBackground = { gate.await() }, onDismiss = {}) } }
        compose.onNodeWithTag("chat-activity-stop-process:process-a").performClick()
        compose.waitUntil(5_000) { compose.onAllNodesWithText("Stopping…").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Stopping…").assertExists()
        compose.onNodeWithTag("chat-activity-stop-process:process-a").assertIsNotEnabled()
        compose.runOnIdle { gate.complete(null) }
        compose.waitForIdle()
        compose.onAllNodesWithText("Stopping…").assertCountEquals(0)
        compose.onNodeWithTag("chat-activity-stop-process:process-a").assertIsEnabled()
    }

    @Test fun aRefusedStopSaysItMayStillBeRunningAndLeavesTheRowStoppable() {
        compose.setContent { MaterialTheme { ChatActivitySheet(process("running"), stopBackground = { "Couldn't stop this process. It may still be running." }, onDismiss = {}) } }
        compose.onNodeWithTag("chat-activity-stop-process:process-a").performClick()
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("chat-activity-stop-error").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Couldn't stop this process. It may still be running.").assertExists()
        compose.onNodeWithTag("chat-activity-stop-process:process-a").assertIsEnabled().performClick()
        compose.onNodeWithText("Undo").assertIsDisplayed()
    }

    @Test fun theStopActionAndUndoStayReachableInRtlAtLargeText() {
        compose.setContent {
            val density = LocalDensity.current
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl, LocalDensity provides Density(density.density, 2f)) {
                MaterialTheme { ChatActivitySheet(process("running"), stopBackground = { null }, onDismiss = {}) }
            }
        }
        compose.onNodeWithTag("chat-activity-stop-process:process-a").assertIsDisplayed().performClick()
        compose.onNodeWithText("Undo").assertIsDisplayed()
    }

    /** 338: a running helper said what it was doing with no sense of time. 13: one step read "1 steps". */
    @Test fun aRunningHelperSaysWhatItDoesNowAndForHowLongAndOneStepIsSingular() {
        val rows = listOf(BackgroundActivityItem("agent:running", "Helper task", "Synthetic running", "Running", lastTool = "web_search",
            startedAtSeconds = System.currentTimeMillis() / 1000 - 65),
            BackgroundActivityItem("agent:done", "Helper task", "Synthetic done", "Completed", steps = 1, filesWritten = listOf("notes.md")))
        compose.setContent { MaterialTheme { TurnHelperStatus(rows) } }
        compose.onNodeWithText("Done \u00b7 1 step \u00b7 1 file").assertIsDisplayed()
        fun seconds(): Int {
            val line = compose.onNodeWithText("now: Searching the web", substring = true).fetchSemanticsNode()
                .config[SemanticsProperties.Text].single().text
            val clock = line.substringAfterLast(' ').split(':').map { it.toInt() }
            return clock[0] * 60 + clock[1]
        }
        assertTrue("starts at the run's age", seconds() in 65..75)
        compose.mainClock.advanceTimeBy(60_000)
        assertTrue("moves on with the clock", seconds() >= 120)
    }
}
