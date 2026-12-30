package dev.hermes.android.ui

import android.content.ClipboardManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.assertTouchHeightIsEqualTo
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.test.core.app.ApplicationProvider
import dev.hermes.android.BeaconApplication
import dev.hermes.android.BeaconTheme
import dev.hermes.android.CardMoveProbe
import dev.hermes.android.CompletionResult
import dev.hermes.android.CompletionStatus
import dev.hermes.android.FallbackReply
import dev.hermes.android.LearningNote
import dev.hermes.android.Message
import dev.hermes.android.core.json
import dev.hermes.android.unsavedReplyNote
import dev.hermes.android.core.rows
import dev.hermes.android.core.string
import dev.hermes.android.uiux.gaps.appFlow
import dev.hermes.android.uiux.gaps.chatFlow
import dev.hermes.android.uiux.gaps.withClientlessVm
import dev.hermes.android.withAnimatorScale
import kotlinx.coroutines.flow.update
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/** The chat's cards (rows 313, 317, 335, 337, 340, 341, 342, 524) with synthetic data: nothing reaches Hermes. */
class AliveChatCardsDeviceTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private fun show(content: @androidx.compose.runtime.Composable () -> Unit) = compose.setContent {
        NativeLocalization("en") { BeaconTheme(dark = true) { Column { content() } } }
    }

    /** CHAT-N2: the line a reply Hermes could not save leaves, in this app's own words (gateway/session_settlement_recovery.py:126-136). */
    @Test fun anUnsavedReplyStandsWithItsOwnLineAndTheDiskSentence() {
        val note = requireNotNull(unsavedReplyNote(json("text" to "The reply.", "unsaved" to "disk"), 3))
        show { ChatNoteView(note) }
        compose.onNodeWithTag("learning-line:${note.id}").assertExists()
        compose.onNodeWithText("This reply was not saved. Hermes' disk is full.").assertExists()
    }

    @Test fun aGoalNextAndHermesOwnContinuationDrawOneQuietLine() {
        val base = rollbackBaseSeconds()
        val goal = "[Continuing toward your standing goal]\nGoal: Write three haikus\n\nContinue working toward this goal. Take the next concrete step."
        val automatic = json("presentation" to "user", "gateway_input_owner" to "owner:synthetic")
        val rows = listOf(
            json("row_id" to 101L, "role" to "user", "content" to goal, "text" to goal, "timestamp" to base + 10.0,
                "display_metadata" to json("submission_id" to "synthetic-goal", "presentation" to "user")),
            json("row_id" to 102L, "role" to "assistant", "content" to "One haiku.", "text" to "One haiku.", "timestamp" to base + 12.0),
            json("row_id" to 103L, "role" to "user", "content" to "next", "text" to "next", "timestamp" to base + 20.0,
                "display_metadata" to json("submission_id" to "synthetic-next", "presentation" to "user")),
            json("row_id" to 104L, "role" to "assistant", "content" to "Two haikus.", "text" to "Two haikus.", "timestamp" to base + 22.0),
            json("row_id" to 105L, "role" to "user", "content" to goal, "text" to goal, "timestamp" to base + 30.0,
                "display_kind" to "internal_notification", "display_metadata" to automatic),
            json("row_id" to 106L, "role" to "assistant", "content" to "Three haikus.", "text" to "Three haikus.", "timestamp" to base + 32.0),
        )
        withRollbackFixture(compose, rows) { _ ->
            compose.waitForTag("automatic-turn:105")
            compose.waitForTag("message-bubble:101")
            compose.onNodeWithTag("message-bubble:101").assertExists()
            compose.onNodeWithTag("message-bubble:103").assertExists()
            compose.onAllNodesWithTag("message-bubble:105", useUnmergedTree = true).assertCountEquals(0)
            compose.onNodeWithTag("automatic-turn:105").assertExists()
            compose.onNodeWithTag("automatic-turn-label:105", useUnmergedTree = true).assertTextEquals("Goal continued")
            compose.onNodeWithText("/goal Write three haikus", useUnmergedTree = true).assertExists()
            compose.onNodeWithText("next", useUnmergedTree = true).assertExists()
            compose.onAllNodesWithText("Goal: Write three haikus", substring = true, useUnmergedTree = true).assertCountEquals(0)
            // The owner's own two messages carry the tick, the line Hermes began does not.
            compose.onAllNodesWithTag("send-tick:answered", useUnmergedTree = true).assertCountEquals(2)
            // A long press on the quiet line opens no menu, and the reply after it has no Try again.
            compose.onNodeWithTag("automatic-turn:105").performTouchInput { longClick() }
            compose.waitForIdle()
            for (action in listOf("message-edit:105", "message-try-again:105", "message-copy:105", "message-share:105"))
                compose.onAllNodesWithTag(action, useUnmergedTree = true).assertCountEquals(0)
            // The owner's own /goal bubble still opens Edit.
            compose.onNodeWithTag("message-bubble:101").performScrollTo().performTouchInput { longClick() }
            compose.waitForIdle()
            compose.onNodeWithTag("message-edit:101", useUnmergedTree = true).assertExists()
        }
    }

    @Test fun summarizedAboveIsThePillBetweenTwoThinLines() {
        show { ChatNoteView(LearningNote("compact-1", "Context compression complete", 3, "compaction")) }
        compose.onNodeWithTag("compaction:compact-1").assertExists()
        compose.onAllNodesWithTag("service-line").assertCountEquals(2)
    }

    @Test fun aLongSideAnswerFoldsAndABackgroundOneSaysItIsDone() {
        val long = (1..40).joinToString("\n") { "synthetic line $it" }
        show {
            ChatNoteView(LearningNote("bg-1", long, 1, "background", json("question" to "Count slowly")))
            ChatNoteView(LearningNote("bg-2", "Short.", 2, "background"))
        }
        compose.onAllNodesWithText("Done in the background").assertCountEquals(2)
        // Without a question the card says it on Dismiss's own line, and Dismiss stays at the end, not the start.
        val card = compose.onNodeWithTag("side-answer:bg-2").fetchSemanticsNode().boundsInRoot
        val dismiss = compose.onNodeWithTag("side-answer-dismiss:bg-2").fetchSemanticsNode().boundsInRoot
        val done = compose.onNode(hasText("Done in the background") and hasAnyAncestor(hasTestTag("side-answer:bg-2")), useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        assertEquals("Dismiss ends where the card's words end", card.right - with(compose.density) { 12.dp.toPx() }, dismiss.right, with(compose.density) { 2.dp.toPx() })
        assertTrue("the label stands beside Dismiss", done.right <= dismiss.left && done.center.y in dismiss.top..dismiss.bottom)
        fun height() = compose.onNodeWithTag("side-answer:bg-1").fetchSemanticsNode().size.height
        val folded = height()
        compose.onNodeWithText(long).performClick()
        compose.waitForIdle()
        assertTrue("a tap opens the whole answer", height() > folded)
    }

    @Test fun theBackupModelChipIsANamedButtonThatDoesNotGrowItsLine() {
        show {
            BubbleMetaRow(1L, "plain", null, modifier = Modifier.testTag("meta-plain"))
            Spacer(Modifier.height(40.dp))
            BubbleMetaRow(1L, "reply", null, fallback = FallbackReply("model-x", "The first model did not answer."), modifier = Modifier.testTag("meta-via"))
        }
        val chip = compose.onNodeWithTag("fallback-chip:reply")
        chip.assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
            .assertContentDescriptionEquals("Backup model: model-x").assertTouchHeightIsEqualTo(48.dp)
        fun lineHeight(tag: String) = compose.onNodeWithTag(tag).fetchSemanticsNode().size.height
        assertEquals("the chip does not make its line higher", lineHeight("meta-plain"), lineHeight("meta-via"))
        // A finger just above the small words still opens the reason.
        chip.performTouchInput { click(Offset(centerX, -12.dp.toPx())) }
        compose.onNodeWithText("The first model did not answer.").assertExists()
    }

    @Test fun aNoteArrivingLiveGetsItsEntranceAndTheSameNoteAfterAReopenDoesNot() = withAnimatorScale("1") {
        withRollbackFixture(compose, rowsForOneReply()) { session ->
            val tag = "compaction:compact-live"
            fun show() {
                compose.activityRule.scenario.onActivity { activity -> activity.setContent {
                    NativeLocalization("en") { BeaconTheme(dark = true) {
                        CompositionLocalProvider(LocalAssistantName provides "Beacon", LocalBeaconSettings provides JSONObject()) { ChatScreen(session.vm) }
                    } }
                } }
            }
            fun width() = compose.onAllNodesWithTag(tag).fetchSemanticsNodes().singleOrNull()?.boundsInRoot?.width
            // One frame at a time, so the width read is the one the note is first drawn with.
            fun firstDrawnWidth(): Float {
                repeat(300) {
                    compose.mainClock.advanceTimeByFrame()
                    width()?.let { return it }
                    Thread.sleep(10)
                }
                throw AssertionError("the note was never drawn")
            }
            fun settledWidth(): Float {
                compose.mainClock.advanceTimeBy(600)
                return requireNotNull(width())
            }
            show()
            compose.waitForTag("message-bubble:202")
            compose.mainClock.autoAdvance = false
            compose.runOnIdle {
                session.vm.chatFlow.update { it.copy(streamId = "synthetic-stream",
                    learningNotes = listOf(LearningNote("compact-live", "Context compression complete", System.currentTimeMillis(), "compaction"))) }
            }
            val arriving = firstDrawnWidth()
            val settled = settledWidth()
            assertTrue("a live note grows into place: $arriving, then $settled", arriving < settled)
            // Older than the live window, then the screen is built again, as after a fold or a reopen.
            Thread.sleep(1_600)
            compose.mainClock.autoAdvance = true
            compose.activityRule.scenario.recreate()
            compose.mainClock.autoAdvance = false
            show()
            val reopened = firstDrawnWidth()
            assertEquals("the same note after a reopen is already in place", settledWidth(), reopened, .5f)
        }
    }

    @Test fun aTapOpensAFinishedProcessReportAndCopyCopiesIt() = withClientlessVm(compose) { vm ->
        val report = "synthetic line one\nsynthetic line two"
        show {
            CompletionCard(Message("done-1", "user", "Background process finished", recordedAt = 5,
                completion = CompletionResult("process", "Synthetic scan", report, CompletionStatus.Done)), vm, null)
        }
        compose.onNodeWithTag("completion-report:done-1").assertDoesNotExist()
        compose.onNodeWithText("Synthetic scan").performClick()
        compose.onNodeWithTag("completion-log:done-1").assertTextEquals(report)
        compose.onNodeWithTag("completion-copy:done-1").performClick()
        compose.waitForIdle()
        val clipboard = ApplicationProvider.getApplicationContext<BeaconApplication>().getSystemService(ClipboardManager::class.java)
        assertEquals(report, clipboard.primaryClip!!.getItemAt(0).text.toString())
    }

    @Test fun aFinishedHelperCardShowsAndCopiesTheResultWithoutRecoveryDirections() = withClientlessVm(compose) { vm ->
        val row = json("id" to "delegate", "role" to "user", "display_kind" to "async_delegation_complete",
            "display_metadata" to json("display_text" to "Subagent Task Timed Out: Find the report"),
            "content" to "[ASYNC DELEGATION COMPLETE — deleg_a]\n" +
                "A background subagent you dispatched earlier has finished. You may have moved on since dispatching it; the full task source is below so you can act on the result or re-dispatch if things have changed.\n\n" +
                "Original goal: Find the report\nRole: leaf\nStatus: timeout   Duration: 5s\n--- RESULT ---\n" +
                "The subagent did not complete successfully (status=timeout).\n" +
                "Last persisted unit status: running (before owner exit; not current liveness). Unrecorded outcomes remain unknown; inspect evidence before retrying side effects.\n" +
                "Task index 0 transcript (may be incomplete): fixture/transcript.jsonl\n" +
                "Partial output:\nHarbour lights are still on.")
        show { CompletionCard(Message.from(row, 0), vm, null) }
        compose.onNodeWithText("Subagent Task Timed Out: Find the report").performClick()
        compose.onNodeWithText("Harbour lights are still on.", substring = true).assertExists()
        compose.onNodeWithText("re-dispatch", substring = true).assertDoesNotExist()
        compose.onNodeWithText("Original goal:", substring = true).assertDoesNotExist()
        compose.onNodeWithText("inspect evidence", substring = true).assertDoesNotExist()
        compose.onNodeWithTag("completion-copy:delegate").performClick()
        compose.waitForIdle()
        val clipboard = ApplicationProvider.getApplicationContext<BeaconApplication>().getSystemService(ClipboardManager::class.java)
        assertEquals("Partial output:\nHarbour lights are still on.", clipboard.primaryClip!!.getItemAt(0).text.toString())
    }

    /** Three turns, and the menu of the first prompt open. */
    private fun withThreeTurns(block: (RollbackSession) -> Unit) {
        val rows = listOf("First ask", "Second ask", "Third ask").flatMapIndexed { turn, ask ->
            val at = rollbackBaseSeconds() + turn * 10
            listOf(json("row_id" to 101 + turn * 2, "role" to "user", "content" to ask, "text" to ask, "timestamp" to at),
                json("row_id" to 102 + turn * 2, "role" to "assistant", "content" to "Reply ${turn + 1}", "text" to "Reply ${turn + 1}", "timestamp" to at + 5))
        }
        withRollbackFixture(compose, rows) { session ->
            compose.waitForTag("message-bubble:101")
            compose.onNodeWithTag("message-bubble:101").performScrollTo().performTouchInput { longClick() }
            compose.waitForTag("message-edit:101")
            block(session)
        }
    }

    private fun RollbackSession.sent(method: String) = fixture.requests.filter { it.string("method") == method }.map { it.getJSONObject("params") }

    @Test fun editOnTheFirstOfThreeTurnsStaysInTheSameChat() = withThreeTurns { session ->
        compose.onNodeWithTag("message-edit:101").performClick()
        compose.onNodeWithTag("message-replacement-text").performTextReplacement("First ask, edited")
        compose.onNodeWithTag("message-replacement-confirm").performClick()
        compose.waitUntil(30_000) { session.sent("prompt.submit").any { it.string("text") == "First ask, edited" } }
        val mutation = session.sent("session.mutate").single()
        assertEquals("Edit rewinds, it never branches", "rewind", mutation.string("operation"))
        assertEquals(101L, mutation.getJSONObject("payload").getLong("target_message_id"))
        assertEquals("chat-a", session.vm.chat.value.sessionId)
    }

    @Test fun branchFromHereStillOpensANewChat() = withThreeTurns { session ->
        compose.onNodeWithTag("message-actions-more:101").performClick()
        compose.onNodeWithText("Branch from here").performClick()
        compose.waitUntil(30_000) { session.vm.chat.value.sessionId.startsWith("branch-") }
        val mutation = session.sent("session.mutate").single()
        assertEquals("branch", mutation.string("operation"))
        assertEquals(101L, mutation.getJSONObject("payload").getLong("through_message_id"))
        assertEquals("chat-a keeps its three turns", 6, session.fixture.sessions.getValue("chat-a").getJSONArray("messages").length())
    }

    /** #345: one question with two choices, on the chat's own card. */
    @Test fun aTappedChoiceTurnsGoldAtOnceComesBackWhenRefusedAndOtherStillSends() = withRollbackFixture(compose, rowsForOneReply()) { session ->
        val fixture = session.fixture
        val prompt = json("prompt_id" to "gold-choice", "clarify_id" to "gold-choice", "kind" to "clarify", "execution_generation" to 7,
            "question" to "Which color?", "choices" to JSONArray().put("Amber").put("Blue"))
        fixture.canonicalOpenPrompts += prompt
        fixture.holdAnswerAcknowledgement = true
        fixture.refuseCanonicalAnswer = true
        try {
            compose.runOnIdle { session.vm.chatFlow.update { it.copy(clarification = prompt) } }
            compose.waitForTag("clarify-choice")
            compose.onNodeWithText("Blue").performScrollTo()
            CardMoveProbe.waitToSettle(compose, "Blue")
            compose.onNodeWithText("Blue").performClick()
            compose.waitUntil(15_000) { fixture.requests.any { it.string("method") == "clarify.respond" } }
            compose.onNodeWithText("Blue").assertIsSelected()
            compose.onNodeWithText("Amber").assertExists()

            fixture.holdAnswerAcknowledgement = false
            fixture.releaseCreateAcknowledgement()
            compose.waitForNoTag("prompt-answer")
            compose.onAllNodesWithTag("clarify-choice").assertCountEquals(3)

            fixture.refuseCanonicalAnswer = false
            compose.runOnIdle { session.vm.clearMessage() }
            compose.onNodeWithText("Other…").performScrollTo()
            CardMoveProbe.waitToSettle(compose, "Other…")
            compose.onNodeWithText("Other…").performClick()
            compose.onNode(hasSetTextAction() and hasText("Your answer")).performTextReplacement("Green")
            compose.onNodeWithText("Continue").performScrollTo()
            CardMoveProbe.waitToSettle(compose, "Continue")
            compose.onNodeWithText("Continue").performClick()
            compose.waitUntil(15_000) { session.vm.chat.value.clarification == null }
            assertEquals(listOf("gold-choice" to "Green"), fixture.respondedPrompts.toList())
        } finally {
            fixture.holdAnswerAcknowledgement = false
            fixture.refuseCanonicalAnswer = false
            fixture.releaseCreateAcknowledgement()
        }
    }

    /** #524: a schedule's result is the message, so its words stand in the card at once; a tap opens them whole. */
    @Test fun aShortScheduleResultShowsItsWordsWithNoTapInIt() = withClientlessVm(compose) { vm ->
        show {
            CompletionCard(Message("mint-1", "user", "", recordedAt = 5,
                completion = CompletionResult("cron", "Mint", "mint", CompletionStatus.Done)), vm, null)
        }
        compose.onNodeWithText("Mint").assertExists()
        compose.onNodeWithText("mint").assertExists()
        // Six lines hold it, so the card carries no arrow and no dead tap: the arrow stands under the same condition.
        compose.onNodeWithTag("completion-card:mint-1").assert(SemanticsMatcher.keyNotDefined(SemanticsActions.OnClick))
    }

    @Test fun aLongScheduleResultHoldsSixLinesOnItsFirstFrameAndOpensWhole() = withClientlessVm(compose) { vm ->
        val long = "synthetic words ".repeat(80)
        val tag = "completion-card:long-1"
        fun height() = compose.onAllNodesWithTag("completion-fold:long-1", useUnmergedTree = true).fetchSemanticsNodes().singleOrNull()?.size?.height
        fun firstDrawnHeight(): Int {
            repeat(300) {
                compose.mainClock.advanceTimeByFrame()
                height()?.let { return it }
                Thread.sleep(10)
            }
            throw AssertionError("the card was never drawn")
        }
        compose.mainClock.autoAdvance = false
        show {
            CompletionCard(Message("long-1", "user", "", recordedAt = 5,
                completion = CompletionResult("cron", "Mint", long, CompletionStatus.Done)), vm, null)
        }
        val first = firstDrawnHeight()
        compose.mainClock.advanceTimeBy(600)
        val settled = requireNotNull(height())
        compose.mainClock.autoAdvance = true
        assertEquals("the card keeps the height it is first drawn with", settled, first)
        val density = compose.density
        val six = with(density) { (6 * 23).sp.toPx() }
        assertEquals("six lines of the body style stand in the fold", six.toDouble(), settled.toDouble(), with(density) { 2.dp.toPx() }.toDouble())
        compose.onNodeWithTag(tag).assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Collapsed"))
        compose.onNodeWithTag(tag).performClick()
        compose.waitForIdle()
        assertTrue("a tap opens the whole result", requireNotNull(height()) > settled * 2)
        compose.onNodeWithTag(tag).assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Expanded"))
        compose.onNodeWithTag(tag).performClick()
        compose.waitForIdle()
        assertEquals("a second tap folds it again", settled, requireNotNull(height()))
    }

    @Test fun aFailedScheduleCardShowsTheShortLineOneWayOnAndKeepsTheRawReportBehindATap() = withClientlessVm(compose) { vm ->
        val report = "\u26A0\uFE0F Cron 'Morning security brief' ran, but delivering its result failed: live adapter send failed: " +
            "That thread is no longer available. See `hermes cron runs job-fixture`."
        show {
            CompletionCard(Message("failed-schedule-1", "user", "", recordedAt = 5,
                completion = CompletionResult("cron", "Morning security brief", report, CompletionStatus.Failed, "job-fixture",
                    requireNotNull(dev.hermes.android.data.scheduleFailure(report, "Morning security brief")))),
                vm, null, scheduledJob = json("id" to "job-fixture"))
        }
        compose.onNodeWithText("Morning security brief").assertExists()
        compose.onNodeWithText("Its chat is gone.").assertExists()
        compose.onNodeWithTag("completion-status:failed-schedule-1", useUnmergedTree = true).assertTextEquals("Failed")
        compose.onAllNodesWithTag("event-badge:Failed", useUnmergedTree = true).assertCountEquals(1)
        compose.onAllNodesWithTag("event-badge:Done", useUnmergedTree = true).assertCountEquals(0)
        compose.onAllNodesWithText("hermes cron", substring = true, useUnmergedTree = true).assertCountEquals(0)
        compose.onAllNodesWithTag("completion-open-schedule:failed-schedule-1").assertCountEquals(1)
        compose.onNodeWithTag("completion-copy:failed-schedule-1").assertDoesNotExist()
        compose.onNodeWithTag("completion-report:failed-schedule-1", useUnmergedTree = true).assertDoesNotExist()
        compose.onNodeWithTag("completion-card:failed-schedule-1").performClick()
        compose.waitForIdle()
        compose.onNodeWithTag("completion-report:failed-schedule-1", useUnmergedTree = true).assertTextEquals(report)
    }

    /** #524, point 5: what a helper or a process says still waits behind its header, as before. */
    @Test fun helperAndProcessCardsStillOpenClosed() = withClientlessVm(compose) { vm ->
        show {
            CompletionCard(Message("helper-1", "user", "", recordedAt = 5,
                completion = CompletionResult("helper", "Subagent finished", "Helper words.", CompletionStatus.Done)), vm, null)
            CompletionCard(Message("process-1", "user", "", recordedAt = 6,
                completion = CompletionResult("process", "Synthetic scan", "Synthetic log.", CompletionStatus.Done)), vm, null)
        }
        compose.onNodeWithTag("completion-report:helper-1").assertDoesNotExist()
        compose.onNodeWithTag("completion-report:process-1").assertDoesNotExist()
        compose.onNodeWithText("Subagent finished").performClick()
        compose.onNodeWithTag("completion-report:helper-1").assertExists()
    }

    @Test fun aScheduledPostTakesTheFullWidthOfTheList() {
        val at = rollbackBaseSeconds()
        val rows = rowsForOneReply() + listOf(
            json("row_id" to 203, "role" to "user", "display_kind" to "process_complete", "content" to "synthetic log", "timestamp" to at + 20,
                "display_metadata" to json("display_text" to "Synthetic scan finished")),
            json("row_id" to 204, "role" to "user", "display_kind" to "cron_delivery", "content" to "[Cron delivery: Morning brief]\nAll clear.", "timestamp" to at + 30,
                "display_metadata" to json("job" to "Morning brief", "job_id" to "synthetic-job")),
        )
        withRollbackFixture(compose, rows) {
            compose.waitForTag("completion-card:204")
            fun width(tag: String) = compose.onNodeWithTag(tag).fetchSemanticsNode().boundsInRoot.width
            val edges = with(compose.density) { 24.dp.toPx() }
            assertEquals(width("conversation-transcript") - edges, width("completion-card:204"), 1.5f)
            assertTrue("a process result keeps a bubble's width", width("completion-card:203") < width("completion-card:204"))
        }
    }

    /** #349: every chip under a reply's steps opens what it names. */
    @Test fun anOutcomeChipOpensWhatItNames() {
        val at = rollbackBaseSeconds()
        fun call(id: String, name: String, args: JSONObject) = json("id" to id, "function" to json("name" to name, "arguments" to args.toString()))
        fun answer(row: Int, id: String, body: JSONObject) = json("row_id" to row, "role" to "tool", "tool_call_id" to id, "content" to body.toString(), "timestamp" to at + 2)
        val rows = listOf(
            json("row_id" to 201, "role" to "user", "content" to "Set it up", "text" to "Set it up", "timestamp" to at),
            json("row_id" to 202, "role" to "assistant", "content" to "", "timestamp" to at + 1, "tool_calls" to JSONArray()
                .put(call("c1", "cronjob_manage", json("action" to "create", "schedule" to "8:00")))
                .put(call("c2", "write_file", json("path" to "/work/a.txt"))).put(call("c3", "write_file", json("path" to "/work/b.txt")))),
            answer(203, "c1", json("success" to true, "job_id" to "task-a")),
            answer(204, "c2", json("files_modified" to JSONArray().put("/work/a.txt"))),
            answer(205, "c3", json("files_modified" to JSONArray().put("/work/b.txt"))),
            json("row_id" to 206, "role" to "assistant", "content" to "All set", "text" to "All set", "timestamp" to at + 5),
        )
        withRollbackFixture(compose, rows) { session ->
            compose.runOnIdle { session.vm.chatFlow.update { it.copy(learningNotes = listOf(
                LearningNote("learn-1", "Memory updated", ((at + 6) * 1000).toLong(), "memory", json("content" to "Prefers mornings")),
                LearningNote("learn-2", "Skill 'brief' created", ((at + 7) * 1000).toLong(), "skill", json("action" to "create", "name" to "brief")))) } }
            compose.waitForTag("outcome-chip")
            compose.onNodeWithText("Learned 2").performScrollTo().performClick()
            compose.waitForTag("chat-learning-sheet")
            compose.onNodeWithTag("chat-learning-close").performClick()
            compose.waitForNoTag("chat-learning-sheet")

            compose.onNodeWithText("2 files").performClick()
            compose.onNodeWithTag("outcome-file:/work/b.txt").assertExists()
            compose.onNodeWithTag("outcome-file:/work/a.txt").performClick()
            compose.waitUntil(15_000) { session.vm.editor.value.path == "/work/a.txt" }

            compose.onNodeWithText("Scheduled job · 08:00").performClick()
            compose.waitUntil(15_000) { session.vm.appFlow.value.tab == "Tasks" }
            assertEquals("task-a", session.vm.data.value[SCHEDULE_ASKED_KEY]?.string("id"))
        }
    }
}
