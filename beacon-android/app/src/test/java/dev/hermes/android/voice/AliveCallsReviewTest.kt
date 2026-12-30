package dev.hermes.android.voice

import dev.hermes.android.Message
import dev.hermes.android.ui.CallHistoryEntry
import dev.hermes.android.ui.callHistoryLengthFractions
import dev.hermes.android.ui.CallTranscriptGroup
import dev.hermes.android.ui.buildChatFindResult
import dev.hermes.android.ui.callRowLines
import dev.hermes.android.ui.callRibbonSegments
import dev.hermes.android.ui.callToolEndBadge
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Root's review of alive-calls S4 pass 1 (REVIEW-ALIVE-CALLS-P1.md): one case at the seam where each finding lives, red on
 * 629aab1c and green after the fix. The two source scans prove a call site the JVM cannot run.
 */
class AliveCallsReviewTest {
    private val app = requireNotNull(listOf(".", "app", "beacon-android/app").map { File(it) }.firstOrNull { File(it, "src/main/java").isDirectory }) {
        "Run this check from the Beacon app, Android project or repository root."
    }

    private fun source(path: String) = File(app, "src/main/java/dev/hermes/android/$path").readText().replace("\r\n", "\n")

    /** Must 1: a warm socket opens before Hermes admits the call, so the voice dot may not fill the Hermes dot. */
    @Test fun theVoiceSocketOpeningBeforeTheGrantFillsOnlyItsOwnDot() {
        val starting = CallState(active = true, state = "connecting", startedAt = 1_000L, callId = "call-1")
        val voiceFirst = starting.advanceStartStage(CALL_STAGE_VOICE, now = 2_000L)
        assertEquals("only the voice milestone happened", 1, voiceFirst.startStage)
        assertEquals(0L, voiceFirst.timerStartedAt())
        val granted = voiceFirst.advanceStartStage(CALL_STAGE_HERMES, now = 3_000L)
        assertEquals("the grant is the second real event", 2, granted.startStage)
        val live = granted.withCallState("listening", now = 5_000L)
        assertEquals(3, live.startStage)
        assertEquals(5_000L, live.liveAt)
        // The same milestone twice is still one event, and a live call never loses its live bit.
        assertEquals(live, live.advanceStartStage(CALL_STAGE_VOICE, now = 9_000L))
        assertFalse(live.isStarting())
    }

    /** Must 2: every length bar is measured against the longest call of its own day, not against one call per day. */
    @Test fun eachLengthBarIsMeasuredAgainstItsOwnDay() {
        val day = 1_699_963_200L
        fun call(id: String, startedAt: Long, seconds: Long?) =
            CallHistoryEntry(id, "outgoing", "completed", startedAt, seconds, "gemini", "chat-$id", null, null)
        val calls = listOf(
            call("short", day, 5L),
            call("long", day + 3_600, 300L),
            call("next", day + 86_400, 60L),
        )
        val fractions = callHistoryLengthFractions(calls)
        assertEquals("the short first call of the day is not full", 5f / 300f, fractions.getValue("short"), 0.0001f)
        assertEquals(1f, fractions.getValue("long"), 0.0001f)
        assertEquals("another day is its own scale", 1f, fractions.getValue("next"), 0.0001f)
        assertFalse("a call without a length draws no bar", callHistoryLengthFractions(calls + call("none", day, null)).containsKey("none"))
    }

    /** Must 3: a find hit anywhere in the row opens it, and the expanded words keep what an interruption cut. */
    @Test fun findOpensTheRowWhereverTheHitIsAndInterruptedWordsStay() = runBlocking {
        fun line(index: Int, text: String, interrupted: Boolean = false) =
            CallTranscript("call-6:$index", if (index % 2 == 0) "assistant" else "user", text, interrupted = interrupted, turnId = "$index")
        val lines = (1..6).map { line(it, if (it == 6) "the needle is in the last line" else "line $it of the call") }
        suspend fun result(lines: List<CallTranscript>, query: String) = buildChatFindResult(
            listOf(IndexedValue(0, Message("anchor", "assistant", ""))), emptyMap(),
            mapOf("anchor" to "call-6"), listOf(CallTranscriptGroup("call-6", lines)), query,
        )
        suspend fun matches(lines: List<CallTranscript>, query: String) = result(lines, query).ids
        assertEquals("a hit in the last line opens the row", listOf("anchor"), matches(lines, "needle"))
        assertEquals("only the matching call line is marked", setOf("the needle is in the last line"), result(lines, "needle").marks.keys)
        val firstHit = listOf(lines.first().copy(text = "the needle is here")) + lines.drop(1)
        assertEquals("a hit in the first line opens the row", listOf("anchor"), matches(firstHit, "needle"))
        assertEquals("an absent word opens nothing", emptyList<String>(), matches(lines, "haystack"))

        val cut = listOf(line(1, "What time is my meeting"), line(2, "Your meeting is at", interrupted = true))
        assertEquals("an interrupted line keeps what was said", 2, callRowLines(cut).size)
        assertEquals("the ribbon still drops it", 1, callRibbonSegments(cut).size)
    }

    /** Should 1: no live word, and no timer origin, before Hermes admits the call. */
    @Test fun aLiveWordWaitsForTheGrant() {
        val connecting = CallState(active = true, state = "connecting", startedAt = 1_000L, callId = "call-1")
        assertEquals("connecting", connecting.admittedState("listening", admitted = false))
        assertEquals("connecting", connecting.admittedState("speaking", admitted = false))
        assertEquals("listening", connecting.admittedState("listening", admitted = true))
        assertEquals("reconnecting", connecting.admittedState("reconnecting", admitted = false))
        // The gate is what keeps the timer at zero: an ungated listening event would start it.
        assertEquals(0L, connecting.withCallState(connecting.admittedState("listening", admitted = false), now = 4_000L).timerStartedAt())
    }

    /** Should 2: the in-app call banner counts from the same origin as the call screen. */
    @Test fun theReturnBannerCountsFromTheAdmission() {
        assertTrue(
            "BeaconActivity's banner must use the shared glass call pill",
            source("BeaconActivity.kt").contains("CallPill(call,"),
        )
        assertTrue(
            "CallPill must count from timerStartedAt(), not from the tap",
            source("ui/LiveCallUi.kt").contains("callTimerLabel(call.timerStartedAt(), now)"),
        )
    }

    /** Should 3: a completed receipt without a result says "Not confirmed", so its badge may not say Done. */
    @Test fun anUnconfirmedChipWearsTheAttentionBadge() {
        val unconfirmed = CallToolReceipt("r1", "mcp__gmail__send_message", "completed", hasResult = false)
        assertEquals("Attention", callToolEndBadge(unconfirmed).name)
        assertEquals("Not confirmed", unconfirmed.chipLabel())
        assertEquals("Done", callToolEndBadge(unconfirmed.copy(hasResult = true)).name)
        assertEquals("Approval", callToolEndBadge(unconfirmed.copy(status = "needs_approval")).name)
        assertEquals("Error", callToolEndBadge(unconfirmed.copy(status = "failed")).name)
        assertEquals("Error", callToolEndBadge(unconfirmed.copy(status = "uncertain")).name)
    }

    /** Should 4a: only a real success is Done; a failure keeps its word and an unknown status says nothing. */
    @Test fun anUnknownHandoffResultSaysNothing() {
        assertEquals("completed", handoffResultStatus("completed"))
        assertEquals("completed", handoffResultStatus("done"))
        assertEquals("failed", handoffResultStatus("failed"))
        assertEquals("not_sent", handoffResultStatus("not_sent"))
        assertNull("a job still waiting is not a success", handoffResultStatus("needs_approval"))
        assertNull(handoffResultStatus("running"))
        assertNull(handoffResultStatus("still_running"))
        assertNull("a status Hermes adds later is not a success", handoffResultStatus("queued_for_review"))
    }

    /** The check mark says Hermes finished the work: a job it refused, lost or gave up never wears it. */
    @Test fun onlyFinishedWorkWearsTheCheckMark() {
        fun badge(status: String, callback: Boolean = false) = requireNotNull(callHandoffBadge(listOf(CallHandoff("h1", "hermes_work", status, callback, at = 5_000L)), 5_100L)).kind
        for (status in listOf("not_sent", "failed", "uncertain", "cancelled", "denied", "expired")) assertEquals(status, CallHandoffBadgeKind.Failed, badge(status))
        assertEquals(CallHandoffBadgeKind.Done, badge("completed"))
        assertEquals("work Hermes never took rings nobody", CallHandoffBadgeKind.Failed, badge("not_sent", callback = true))
        assertEquals(CallHandoffBadgeKind.Callback, badge("failed", callback = true))
    }

    /** Should 4b: a call back the owner turns on after the hand-off still reaches the badge, on the job Hermes names. */
    @Test fun aLaterCallBackShowsItsGlyph() {
        val running = listOf(
            CallHandoff("h1", "hermes_work", "running", at = 1_000L, jobId = "job-a"),
            CallHandoff("h2", "hermes_work", "running", at = 2_000L, jobId = "job-b"),
        )
        // Hermes' answer names the jobs it subscribed: the newest job, and only it.
        val latest = running.markCallBack(listOf("job-b"))
        assertTrue("the job Hermes named is the one that rings back", latest.last().callback)
        assertFalse("a job Hermes did not name keeps its own answer", latest.first().callback)
        assertEquals(CallHandoffBadgeKind.Running, requireNotNull(callHandoffBadge(latest, 2_100L)).kind)

        val all = running.markCallBack(listOf("job-a", "job-b"))
        assertTrue(all.all { it.callback })
        // An answer that names no job, or one this call does not hold, marks nothing at all.
        assertEquals(running, running.markCallBack(emptyList()))
        assertEquals(running, running.markCallBack(listOf("job-someone-else")))

        // The job's own result then wears the Callback mark instead of Done, while another job still running keeps its count.
        val single = listOf(running.last())
        val finished = mergeCallHandoff(single.markCallBack(listOf("job-b")), CallHandoff("h2", "hermes_work", "completed", at = 5_000L))
        assertEquals(CallHandoffBadgeKind.Callback, requireNotNull(callHandoffBadge(finished, 5_100L)).kind)
        assertEquals(CallHandoffBadgeKind.Done, requireNotNull(callHandoffBadge(mergeCallHandoff(single, CallHandoff("h2", "hermes_work", "completed", at = 5_000L)), 5_100L)).kind)
        assertEquals(CallHandoffBadgeKind.Running, requireNotNull(callHandoffBadge(mergeCallHandoff(latest, CallHandoff("h2", "hermes_work", "completed", at = 5_000L)), 5_100L)).kind)
        // A call back with nothing held changes nothing.
        assertEquals(emptyList<CallHandoff>(), emptyList<CallHandoff>().markCallBack(listOf("job-a")))
    }

    /**
     * Review 2: the owner hands off A (still running), then B (finished at once), then asks to be called back. Hermes' answer names
     * B, so B wears the mark and A does not: the badge may not promise a ring on a job that will not ring.
     */
    @Test fun aCallBackMarksHermesOwnJobNotTheNewestRunningOne() {
        val a = CallHandoff("h-a", "hermes_work", "running", at = 1_000L, jobId = "job-a")
        val b = CallHandoff("h-b", "hermes_work", "completed", at = 2_000L, jobId = "job-b")
        val marked = listOf(a, b).markCallBack(listOf("job-b"))
        assertFalse("the running job is not the one Hermes subscribed", marked.first().callback)
        assertTrue("the finished job Hermes subscribed wears the mark", marked.last().callback)
        assertEquals("the running job keeps its count", CallHandoffBadgeKind.Running, requireNotNull(callHandoffBadge(marked, 2_100L)).kind)
        // B's own result arrives after the mark and keeps it; nothing else moves.
        val afterResult = mergeCallHandoff(marked, b.copy(at = 3_000L))
        assertTrue(afterResult.last().callback)
        assertFalse(afterResult.first().callback)
        // A status that repeats no job id keeps the one it has, so a later call back still finds it.
        assertEquals("job-b", mergeCallHandoff(listOf(b), b.copy(jobId = "")).last().jobId)
    }

    /** The subject is a tool name and the outcome is a standalone status in every language. */
    @Test fun theChipEndingLineIsATemplateInEveryLanguage() {
        val failed = CallToolReceipt("r1", "web_search", "failed")
        assertEquals("{0} · Failed", failed.chipTemplate())
        assertEquals("Web search", failed.chipSubject())
        assertEquals("Web search · Failed", failed.chipLabel())

        val complete = CallToolReceipt("r2", "mcp__gmail__send_message", "completed", hasResult = true)
        assertEquals("{0} · Complete", complete.chipTemplate())
        assertEquals("Send message · Gmail", complete.chipSubject())
        assertEquals("Send message · Gmail · Complete", complete.chipLabel())

        val unclear = CallToolReceipt("r3", "write_file", "uncertain")
        assertEquals("{0} outcome unclear", unclear.chipTemplate())
        assertEquals("Write a file", unclear.chipSubject())

        assertEquals("Not confirmed", CallToolReceipt("r4", "read_file", "completed", hasResult = false).chipLabel())
        assertEquals("Create event · Google Calendar", CallToolReceipt("r5", "mcp__google_calendar__create_event", "failed").chipSubject())
        assertEquals("List directory", CallToolReceipt("r6", "list_directory", "failed").chipSubject())
        assertEquals("Edit file", CallToolReceipt("r7", "edit_file", "failed").chipSubject())

        // Every template a chip can show is in the list the translation test reads.
        listOf("{0} · Complete", "{0} · Failed", "{0} outcome unclear")
            .forEach { key -> assertTrue("$key is missing from CallToolStrings", key.lowercase() in CallToolStrings.map { it.lowercase() }) }
    }
}
