package dev.hermes.android

import dev.hermes.android.core.json
import dev.hermes.android.core.Draft
import dev.hermes.android.core.QueuedMessage
import dev.hermes.android.data.TimelineStep
import dev.hermes.android.data.TurnFix
import dev.hermes.android.data.REACTION_EMOJIS
import dev.hermes.android.data.browserScreenshotPath
import dev.hermes.android.data.catchUpContext
import dev.hermes.android.data.catchUpEnabled
import dev.hermes.android.data.catchUpLines
import dev.hermes.android.data.catchUpRequest
import dev.hermes.android.data.failureShareText
import dev.hermes.android.data.messageReactions
import dev.hermes.android.data.reactionParams
import dev.hermes.android.data.reactionRowId
import dev.hermes.android.data.RollbackCheckpoint
import dev.hermes.android.data.RollbackDiff
import dev.hermes.android.data.ROLLBACK_FILES_CHANGED
import dev.hermes.android.data.RollbackRestoreResult
import dev.hermes.android.data.RollbackUndoTarget
import dev.hermes.android.data.rollbackPointParams
import dev.hermes.android.data.rollbackDiffState
import dev.hermes.android.data.rollbackEpochSeconds
import dev.hermes.android.data.rollbackFileCount
import dev.hermes.android.data.rollbackListParams
import dev.hermes.android.data.rollbackRestoreResult
import dev.hermes.android.data.rollbackSamePoint
import dev.hermes.android.data.rollbackSelectCheckpoint
import dev.hermes.android.data.rollbackShortensChat
import dev.hermes.android.data.rollbackState
import dev.hermes.android.data.rollbackTimestampMillis
import dev.hermes.android.data.rollbackUndoFromAnswer
import dev.hermes.android.data.rollbackUndoStart
import dev.hermes.android.data.sendAtOnPhoneClock
import dev.hermes.android.data.sendAtSameReset
import dev.hermes.android.data.turnLineFix
import dev.hermes.android.data.toolPicturePath
import dev.hermes.android.data.turnLineResetsAt
import dev.hermes.android.data.validScreenshotPath
import dev.hermes.android.ui.AttachedMedia
import dev.hermes.android.ui.FoldedToolResult
import dev.hermes.android.ui.QueueRowLook
import dev.hermes.android.ui.failedTurnTimeline
import dev.hermes.android.ui.picturesHermesSaw
import dev.hermes.android.ui.picturesNotYetInTurn
import dev.hermes.android.ui.queueRowLook
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** CHAT B6 rows 213, 231, 238, 239, 292 and 294: the data rules first. */
class ChatB6RulesTest {
    @Test fun explicitEmptyCheckpointDiffIsAnAnswerAndMalformedRepliesAreNot() {
        assertEquals(RollbackDiff("", ""), rollbackDiffState(json("stat" to "", "diff" to "")))
        assertNull(rollbackDiffState(json("stat" to "")))
        assertNull(rollbackDiffState(json("stat" to "", "diff" to 3)))
        assertNull(rollbackDiffState(null))
    }

    @Test fun anEmptyPreviewUsesTheUnreadablePointsRetryRow() {
        val pointChanges = java.io.File("src/main/java/dev/hermes/android/ui/ChatB6.kt").readText()
            .substringAfter("private fun RollbackPointChanges(", "").substringBefore("val changes =")
        val retry = pointChanges.substringAfter("SettingsErrorRow(", "")
        assertTrue(retry.contains("No changes found") && retry.contains("onRetry"))
    }

    @Test fun aSuccessfulRestoreWithoutAFileListExplainsThatNewerFilesRemain() {
        val renderer = Class.forName("dev.hermes.android.ui.ChatB6Kt").getDeclaredMethod(
            "rollbackNotice", RollbackRestoreResult::class.java, Function1::class.java, Function2::class.java,
        ).apply { isAccessible = true }
        val lookup: (String) -> String = { it }
        val plural: (String, Int) -> String = { line, count -> line.replace("{n}", count.toString()) }
        assertEquals("Files restored. Newer files are still there.",
            renderer.invoke(null, rollbackRestoreResult(json("success" to true)), lookup, plural))
        assertEquals("Couldn't confirm the restore. Check the files on your computer.",
            renderer.invoke(null, RollbackRestoreResult(unconfirmed = true), lookup, plural))
    }

    @Test fun usageWindowOffersSendAtOnlyWhileTheResetIsAhead() {
        val surface = json("layer" to "gateway", "code" to "usage_window", "retryable" to true, "resets_at" to 1_700_000_600.0)
        val event = json("error_surface" to surface)
        val now = 1_700_000_000_000L
        assertEquals(TurnFix.SendAt, turnLineFix(event, nowMs = now))
        assertEquals(1_700_000_600_000L, turnLineResetsAt(surface, now))
        assertEquals(0L, turnLineResetsAt(surface, 1_700_000_600_000L))
        assertNull(turnLineFix(event, nowMs = 1_700_000_600_000L))
        assertEquals(0L, turnLineResetsAt(json("code" to "server_error", "resets_at" to 1_700_000_600.0), now))
        assertNull(turnLineFix(json("error_surface" to json("code" to "server_error", "retryable" to false)), nowMs = now))
    }

    @Test fun sendAtIsPersistedAsAHeldQueueRowAndNeverGoesBeforeItsReset() {
        val row = QueuedMessage("Synthetic prompt", id = "q1", submissionId = "sub-1", sendAtMs = 600_000L)
        val saved = Draft(queued = listOf(row))
        val restored = Draft.decodeStored(saved.encode()).queued.single()
        assertEquals("q1", restored.id)
        assertEquals("sub-1", restored.submissionId)
        assertEquals(600_000L, restored.sendAtMs)
        assertEquals(600_000L, restored.encode().getLong("send_at"))
        assertFalse(QueuedMessage("Plain prompt").encode().has("send_at"))
        assertNull(nextOutboxToSend(saved, nowMs = 599_999L))
        assertEquals("q1", nextOutboxToSend(saved, nowMs = 600_000L)?.id)
        val withLater = listOf(row.copy(createdAt = 1L), QueuedMessage("Later words", id = "q2", createdAt = 2L))
        assertEquals("a later message does not wait for it", "q2", queueHead(withLater, nowMs = 599_999L)?.id)
        assertEquals("at its time it is the oldest again", "q1", queueHead(withLater, nowMs = 600_000L)?.id)
        val behindHeld = listOf(QueuedMessage("Held words", id = "q0", createdAt = 0L, held = "Usage limit reached")) + withLater
        assertEquals("what he writes after the hold passes the held one", "q2", queueHead(behindHeld, nowMs = 599_999L)?.id)
        assertFalse("so Send says Send, not Queue", behindHeld.first().goesBeforeANewOne(599_999L))
        assertEquals("a held one alone stays the head", "q0", queueHead(behindHeld.take(2), nowMs = 599_999L)?.id)
        assertEquals("one waiting for Beacon's chat to open keeps its place", "q0", queueHead(behindHeld.map { if (it.id == "q0") it.copy(held = BEACON_REOPEN_HOLD) else it }, nowMs = 599_999L)?.id)
        assertEquals("at its time it passes the held one", "q1", queueHead(behindHeld, nowMs = 600_000L)?.id)
        for (state in listOf("accepted", "sending")) assertEquals("one on its way behind the held one still goes first", "qa",
            queueHead(listOf(QueuedMessage("On its way", id = "qa", createdAt = 0L, state = state)) + behindHeld.map { it.copy(createdAt = it.createdAt - if (it.id == "q0") 1L else 0L) }, nowMs = 600_000L)?.id)
        assertEquals("his own Send still takes the oldest", "q0", queueHead(behindHeld, nowMs = 600_000L, passHeld = false)?.id)
        assertTrue(passiveDrainSkips(restored, explicit = false, nowMs = 599_999L))
        assertTrue("a tap cannot send it before the reset either", passiveDrainSkips(restored, explicit = true, nowMs = 599_999L))
        assertFalse(passiveDrainSkips(restored, explicit = false, nowMs = 600_000L))
        assertEquals(QueueRowLook.Held, queueRowLook(restored, nowMs = 599_999L))
        assertEquals(QueueRowLook.Waiting, queueRowLook(restored, nowMs = 600_000L))
        assertEquals(QueueBoxAction.None, queueBoxAction(restored, replying = false))
        assertEquals("a scheduled send Hermes refused can still be retried", QueueBoxAction.Retry,
            queueBoxAction(restored.copy(state = "settled", outcome = "cancelled"), replying = false))
    }

    @Test fun aFailedFileDoesNotStandBeforeAnotherSend() {
        val failed = QueuedMessage("Photo", id = "photo", createdAt = 1L, outcome = FILE_NOT_SENT_OUTCOME)
        val next = QueuedMessage("New words", id = "words", createdAt = 2L)
        assertFalse(failed.goesBeforeANewOne())
        assertNull(queueHead(listOf(failed)))
        assertEquals(next, queueHead(listOf(failed, next)))
        assertEquals(next, nextOutboxToSend(Draft(queued = listOf(failed, next))))
        assertTrue(failed.fileGoesAgain().goesBeforeANewOne())
    }

    @Test fun sendAtIsStoredOnThePhoneClockFromHermesResetTime() {
        val reset = 1_700_000_600_000L
        assertEquals(1_700_000_480_000L, sendAtOnPhoneClock(reset, 120_000L))
        assertEquals(1_700_000_720_000L, sendAtOnPhoneClock(reset, -120_000L))
        assertEquals(reset, sendAtOnPhoneClock(reset, 0L))
        val scheduled = QueuedMessage("Synthetic prompt", id = "q-clock", submissionId = "sub-clock",
            sendAtMs = sendAtOnPhoneClock(reset, 120_000L))
        assertTrue(scheduled.sendAtPending(nowMs = 1_700_000_479_999L))
        assertFalse(scheduled.sendAtPending(nowMs = 1_700_000_480_000L))
        // A later answer re-learns the offset with jitter; the row still counts as this reset, so Send at stays hidden.
        assertTrue(sendAtSameReset(scheduled.sendAtMs, sendAtOnPhoneClock(reset, 121_400L)))
        assertFalse(sendAtSameReset(scheduled.sendAtMs, sendAtOnPhoneClock(reset + 3_600_000L, 120_000L)))
    }

    @Test fun browserScreenshotsComeFromPathOrSummaryAndRefusedPathsShowNothing() {
        val path = "/home/synthetic/computer_use_0123456789abcdef0123456789abcdef.png"
        assertEquals(path, browserScreenshotPath(json("screenshot_path" to path).toString()))
        assertEquals(path, browserScreenshotPath(json("content" to json("meta" to json("screenshot_path" to path))).toString()))
        assertEquals("C:/Users/Synthetic/shots.png", browserScreenshotPath("Done (shareable screenshot saved to C:/Users/Synthetic/shots.png)"))
        assertNull(browserScreenshotPath(json("screenshot_path" to "/home/../secret.png").toString()))
        assertNull(browserScreenshotPath("/tmp/notes.txt"))
        assertNull(browserScreenshotPath("relative/pic.png"))
        assertNull(browserScreenshotPath("https://example.com/pic.png"))
        assertNull(browserScreenshotPath(""))
        assertNull(validScreenshotPath("/home/../secret.png"))
        assertNull(validScreenshotPath("C:\\Users\\..\\secret.png"))
        assertEquals("/srv/shots/synthetic.png", validScreenshotPath("/srv/shots/synthetic.png"))
        // A network path would make Hermes reach out to a stranger's server.
        listOf("//example.com/a.png", "\\\\example.com\\a.png", "/\\example.com\\a.png").forEach { assertNull(it, validScreenshotPath(it)) }
    }

    @Test fun picturesHermesMadeOrLookedAtAreShownOnceAndOnlyWhenTheCallWorked() {
        fun call(id: String, name: String, vararg args: Pair<String, Any?>) = json("id" to id, "function" to json("name" to name, "arguments" to json(*args).toString()))
        fun result(content: String, error: Boolean = false) = FoldedToolResult("r", content, error)
        val steps = Message("steps", "assistant", "", tools = listOf(
            call("make", "image_generate", "prompt" to "a boat"),
            call("look", "vision_analyze", "image_url" to "/home/synthetic/pics/cat.webp", "question" to "what is it"),
            call("look-web", "vision_analyze", "image_url" to "https://example.com/dog.png"),
            call("look-failed", "vision_analyze", "image_url" to "/home/synthetic/pics/gone.png"),
            call("look-error", "vision_analyze", "image_url" to "/home/synthetic/pics/refused.png"),
            call("browse", "browser_exec", "code" to "shot()"),
            call("write", "write_file", "path" to "/home/synthetic/pics/written.png"),
            call("running", "vision_analyze", "image_url" to "/home/synthetic/pics/running.png"),
        ))
        val results = mapOf(
            "make" to result(json("success" to true, "image" to "C:\\synthetic\\cache\\boat.png").toString()),
            "look" to result(json("success" to true, "analysis" to "A cat.").toString()),
            "look-web" to result(json("success" to true, "analysis" to "A dog.").toString()),
            "look-failed" to result(json("success" to false, "error" to "Not found").toString()),
            "look-error" to result("Refused", error = true),
            "browse" to result(json("exit_code" to 0, "output" to "ok", "screenshot_path" to "/tmp/shot.png").toString()),
            "write" to result(json("success" to true, "path" to "/home/synthetic/pics/written.png").toString()),
        )
        assertEquals(listOf("C:\\synthetic\\cache\\boat.png", "/home/synthetic/pics/cat.webp", "/tmp/shot.png"), picturesHermesSaw(steps, results))
        // The reply hands over the one it made, and the other is the photo the owner sent.
        val chat = listOf(Message("p", "user", "What is this?", media = listOf(AttachedMedia(true, "/home/synthetic/pics/cat.webp"))), steps,
            Message("reply", "assistant", "Here it is.\nMEDIA:C:/synthetic/cache/boat.png"))
        assertEquals(listOf("/tmp/shot.png"), picturesNotYetInTurn(picturesHermesSaw(steps, results), chat, "steps"))
        // Row 231: made again under its name in the next turn, which sends nothing: a new picture, shown there. The first turn's rows stay as they were.
        val later = chat + listOf(Message("p2", "user", "Make it red"), steps.copy(id = "steps2"), Message("reply2", "assistant", "Done."))
        assertEquals("the next turn shows its own, and not the photo the owner sent", listOf("C:\\synthetic\\cache\\boat.png", "/tmp/shot.png"), picturesNotYetInTurn(picturesHermesSaw(steps, results), later, "steps2"))
        assertEquals("the first turn as before", listOf("/tmp/shot.png"), picturesNotYetInTurn(picturesHermesSaw(steps, results), later, "steps"))
        val steered = later.dropLast(1) + Message("steer", "user", "Bigger", displayKind = "steer") + Message("reply2", "assistant", "MEDIA:/tmp/shot.png")
        assertFalse("a steer does not end the turn", "/tmp/shot.png" in picturesNotYetInTurn(picturesHermesSaw(steps, results), steered, "steps2"))
        assertNull("a failed picture has no file", toolPicturePath("image_generate", null, json("success" to false, "image" to JSONObject.NULL, "error" to "no").toString()))
    }

    @Test fun rollbackListSendsBothUndoBoundsOrNeither() {
        val plain = rollbackListParams("s1")
        assertEquals("s1", plain.optString("session_id"))
        assertFalse(plain.has("undo_since"))
        assertFalse(plain.has("undo_message_id"))
        val scoped = rollbackListParams("s1", RollbackUndoTarget(1_766_000_000.75, 4_242))
        assertEquals(1_766_000_000.75, scoped.optDouble("undo_since"), 0.001)
        assertEquals(4_242L, scoped.optLong("undo_message_id"))
        assertTrue(scoped.opt("undo_message_id") is Number)
        // Hermes trusts undo_since on its own, so either field missing means send neither.
        assertEquals(setOf("session_id"), rollbackListParams("s1", RollbackUndoTarget(0.0, 4_242)).keys().asSequence().toSet())
        assertEquals(setOf("session_id"), rollbackListParams("s1", RollbackUndoTarget(1_766_000_000.0, 0)).keys().asSequence().toSet())
    }

    @Test fun undoReceiptNamesTheRewoundRowAndParsesOffsetAndSecondStamps() {
        val stamp = "2026-12-20T10:00:00.75+04:00"
        val expected = java.time.OffsetDateTime.parse(stamp).toInstant().toEpochMilli() / 1000.0
        val receipt = json("rewound_count" to 1,
            "target_message" to json("id" to 4_242, "role" to "user", "timestamp" to stamp))
        val target = rollbackUndoFromAnswer(receipt)
        assertNotNull("the rewind receipt names the turn it took back", target)
        assertEquals(4_242L, target!!.rowId)
        assertEquals(expected, target.sinceSeconds, 0.001)
        assertEquals(1_766_000_000.75, rollbackEpochSeconds(1_766_000_000.75)!!, 0.001)
        assertEquals(1_766_000_000.75, rollbackEpochSeconds("1766000000750")!!, 0.001)
        assertEquals(1_766_000_000.75, rollbackEpochSeconds("1766000000.75 ")!!, 0.001)
        assertEquals(expected, rollbackEpochSeconds(stamp)!!, 0.001)
        assertNull(rollbackEpochSeconds(0))
        assertNull(rollbackEpochSeconds(-1.0))
        assertNull(rollbackEpochSeconds("not a date"))
        assertNull(rollbackEpochSeconds(true))
        assertEquals(java.time.OffsetDateTime.parse(stamp).toInstant().toEpochMilli(), rollbackTimestampMillis(stamp))
        assertEquals(1_766_000_000_750L, rollbackTimestampMillis("1766000000750"))
        // A stock session.undo names no row, and a row without both id and stamp cannot bound a span.
        assertNull(rollbackUndoFromAnswer(json("removed" to 1,
            "undo_hint" to json("files" to JSONArray().put("app/src/a.kt")))))
        assertNull(rollbackUndoFromAnswer(json("target_message" to json("role" to "user", "timestamp" to stamp))))
        assertNull(rollbackUndoFromAnswer(json("target_message" to json("id" to 4_242, "role" to "user"))))
        assertNull(rollbackUndoFromAnswer(null))
    }

    @Test fun undoStartAndOldestRestorePointUseTheKeptRowsAndWholeSeconds() {
        val base = "2026-12-20T10:00:"
        fun at(second: String) = java.time.OffsetDateTime.parse(base + second + "+04:00").toInstant().toEpochMilli() / 1000.0
        fun stamp(second: String) = base + second + "+04:00"
        val target = RollbackUndoTarget(at("00.5"), 4_242)
        val kept = listOf(
            json("id" to 1, "role" to "user", "timestamp" to stamp("00.1")),
            json("id" to 2, "role" to "assistant", "timestamp" to stamp("01.25")),
            json("id" to 3, "role" to "user", "timestamp" to stamp("05")),
            json("_compressed_summary" to true, "role" to "user", "timestamp" to "2026-12-20T10:00:20+04:00"),
            json("id" to 4, "role" to "user", "timestamp" to stamp("25"), "content" to
                "prior tail\n[END OF PRIOR CONTEXT \u2014 COMPACTION SUMMARY BELOW]\n[CONTEXT COMPACTION \u2014 REFERENCE ONLY] Earlier turns"),
        )
        val start = rollbackUndoStart(target, kept)
        assertEquals(4_242L, start.rowId)
        assertEquals(at("05"), start.sinceSeconds, 0.001)
        val smaller = rollbackUndoStart(target, listOf(json("id" to 1, "role" to "user", "timestamp" to stamp("00.2"))))
        assertEquals(at("00.5"), smaller.sinceSeconds, 0.001)
        // Newest first: the oldest restore point taken since the span, ignoring one before it.
        val c3 = RollbackCheckpoint("c3", "step 3", stamp("12"))
        val c2 = RollbackCheckpoint("c2", "step 2", stamp("06"))
        val c1 = RollbackCheckpoint("c1", "step 1", stamp("02"))
        val older = RollbackCheckpoint("older", "earlier", "2026-12-20T09:59:58+04:00")
        val invalid = RollbackCheckpoint("bad", "bad", "not a date")
        assertEquals(c1, rollbackSelectCheckpoint(listOf(c3, c2, c1, older, invalid), at("00.75")))
        // The list begins after the message: its oldest listed checkpoint is chosen.
        assertEquals(c1, rollbackSelectCheckpoint(listOf(c3, c2, c1), at("00.0") - 2.0 + 0.1))
        assertNull(rollbackSelectCheckpoint(listOf(c3, c2, c1), at("30")))
        assertNull(rollbackSelectCheckpoint(emptyList(), at("00")))
        assertNull(rollbackSelectCheckpoint(listOf(c1), Double.NaN))
        // A snapshot in the same whole second as the start counts as since the start.
        val sameSecond = RollbackCheckpoint("same", "same second", "2026-12-20T10:00:00+04:00")
        assertEquals(sameSecond, rollbackSelectCheckpoint(listOf(sameSecond), at("00.9")))
        // A queued/later kept row moves the start forward, excluding the snapshots taken before it.
        val cOld = RollbackCheckpoint("old", "before the queued row", stamp("00"))
        assertEquals("old", rollbackSelectCheckpoint(listOf(c3, c2, c1, cOld), target.sinceSeconds)?.hash)
        assertEquals("c2", rollbackSelectCheckpoint(listOf(c3, c2, c1, cOld), start.sinceSeconds)?.hash)
    }

    @Test fun aPointIsFoundAgainOnlyWhenItIsSurelyTheSame() {
        fun cp(hash: String, second: String = "11", reason: String = "before write_file") = RollbackCheckpoint(hash, reason, "2026-12-20T10:00:$second+04:00")
        val point = cp("old")
        assertEquals("new", rollbackSamePoint(listOf(cp("a", second = "12"), cp("new"), cp("b", reason = "before patch")), point, allowRenumbering = true)?.hash)
        assertNull("two points of that second and reason: no button", rollbackSamePoint(listOf(cp("new1"), cp("new2")), point, allowRenumbering = true))
        assertEquals("the exact id wins", "old", rollbackSamePoint(listOf(cp("new1"), cp("old"), cp("new2")), point, allowRenumbering = false)?.hash)
        assertNull(rollbackSamePoint(listOf(cp("a", second = "12"), cp("b", reason = "before patch")), point, allowRenumbering = true))
        assertNull("another folder's matching time and reason are no substitute", rollbackSamePoint(listOf(cp("new")), point, allowRenumbering = false))
    }

    @Test fun rollbackShortensChatFollowsHermesWholeSecondUnknownTimeRule() {
        val base = "2026-12-20T10:00:"
        fun stamp(second: String) = base + second + "+04:00"
        fun cp(second: String) = RollbackCheckpoint("c", "point", stamp(second))
        val rows = listOf(
            json("id" to 1, "role" to "user", "timestamp" to stamp("00"), "content" to "earlier"),
            json("id" to 2, "role" to "user", "timestamp" to stamp("10"), "content" to "newest kept ask"),
            json("id" to 3, "role" to "assistant", "timestamp" to stamp("11.5"), "content" to "answer"),
        )
        assertTrue(rollbackShortensChat(cp("05"), rows))
        assertTrue(rollbackShortensChat(cp("10"), rows))
        assertTrue(rollbackShortensChat(cp("11"), rows)) // the answer's own second: Hermes compares exact times, so the turn may go
        assertFalse(rollbackShortensChat(cp("12"), rows))
        assertFalse(rollbackShortensChat(cp("05"), listOf(
            json("role" to "assistant", "timestamp" to stamp("05")),
            json("role" to "user", "display_kind" to "hidden", "timestamp" to stamp("06")),
            json("role" to "user", "timestamp" to stamp("07"), "content" to "[System: note]"),
            json("_compressed_summary" to true, "role" to "user", "timestamp" to stamp("08")),
        )))
        val steerOnly = listOf(json("role" to "user", "display_kind" to "steer", "timestamp" to stamp("10"), "content" to "change it"))
        assertTrue(rollbackShortensChat(cp("05"), steerOnly))
        assertTrue(rollbackShortensChat(cp("05"), listOf(
            json("role" to "user", "timestamp" to stamp("10"), "content" to "newest kept ask"),
            json("role" to "assistant", "content" to "no timestamp"),
        )))
        assertTrue(rollbackShortensChat(RollbackCheckpoint("bad", "bad", "not a date"), rows))
        assertFalse(rollbackShortensChat(RollbackCheckpoint("bad", "bad", "not a date"), emptyList()))
        // A missing timestamp on a compaction summary is ignored, while a same-second message is kept.
        assertFalse(rollbackShortensChat(cp("12"), rows + json("_compressed_summary" to true, "role" to "user", "content" to "summary")))
    }

    @Test fun rollbackShortensChatKeepsAMergedSummaryCarrierWithItsLiveHumanPrompt() {
        val base = "2026-12-20T10:00:"
        fun stamp(second: String) = base + second + "+04:00"
        val point = RollbackCheckpoint("c", "point", stamp("05"))
        val merged = "[PRIOR CONTEXT — for reference only; not a new message]\nkeep this ask\n" +
            "[END OF PRIOR CONTEXT — COMPACTION SUMMARY BELOW]\n[CONTEXT COMPACTION — REFERENCE ONLY] Earlier turns"
        val rows = listOf(
            json("id" to 1, "role" to "user", "timestamp" to stamp("00"), "content" to "earlier"),
            json("id" to 2, "role" to "assistant", "timestamp" to stamp("02"), "content" to "reply"),
            json("id" to 3, "role" to "user", "timestamp" to stamp("10"), "content" to merged),
        )
        assertTrue("Hermes keeps the live prompt a merged carrier holds and rewinds it", rollbackShortensChat(point, rows))
        val standalone = listOf(
            json("id" to 1, "role" to "user", "timestamp" to stamp("00"), "content" to "earlier"),
            json("id" to 2, "role" to "user", "timestamp" to stamp("10"), "content" to
                "[CONTEXT COMPACTION — REFERENCE ONLY] Earlier turns"),
        )
        assertFalse("a standalone summary carries no live human prompt", rollbackShortensChat(point, standalone))
        val headerOnly = json("id" to 2, "role" to "user", "timestamp" to stamp("10"), "content" to
            "[PRIOR CONTEXT — for reference only; not a new message]\n" +
            "[END OF PRIOR CONTEXT — COMPACTION SUMMARY BELOW]\n[CONTEXT COMPACTION — REFERENCE ONLY] Earlier turns")
        assertFalse("a header without a human prompt is not a user turn", rollbackShortensChat(point, listOf(standalone.first(), headerOnly)))
    }

    @Test fun anUnreadRollbackUsesTheListCountUntilTheDiffIsRead() {
        val source = listOf(".", "app", "beacon-android/app").map {
            java.io.File(it, "src/main/java/dev/hermes/android/BeaconViewModel.kt")
        }.first { it.isFile }.readText()
        val review = source.substringAfter("internal fun requestRollbackReview(").substringBefore("internal fun openRollbackReview(")
        assertTrue(review.contains("?: listed?.hintedFiles?.size"))
    }

    @Test fun rollbackFileCountReadsGitShortstatOnly() {
        assertEquals(3, rollbackFileCount(" 3 files changed, 5 insertions(+), 1 deletion(-)"))
        assertEquals(1, rollbackFileCount("1 file changed, 2 insertions(+)"))
        assertEquals(10, rollbackFileCount("10 files changed"))
        assertEquals(0, rollbackFileCount("0 files changed"))
        assertEquals(0, rollbackFileCount("no files changed"))
        assertEquals(0, rollbackFileCount("3 files modified"))
        assertEquals(0, rollbackFileCount(""))
        assertEquals(0, rollbackFileCount(null))
    }

    @Test fun aReviewStillCheckingThePointCannotRestoreEvenWithACachedDiff() {
        val point = RollbackCheckpoint("step1", "before patch", "2026-12-20T10:00:11+04:00")
        val review = BeaconViewModel.RollbackReviewUi(files = 1, selected = point,
            selectedDiff = rollbackDiffState(json("stat" to "1 file changed", "diff" to "+line")),
            folder = "/project", selectedFolder = "/project", checkpoints = listOf(point))
        assertTrue(review.canRestore)
        assertFalse(review.copy(reading = true).canRestore)
        assertFalse(review.copy(folder = "").canRestore)
        assertFalse(review.copy(restoring = point.hash).canRestore)
        assertFalse(review.copy(result = RollbackRestoreResult(unconfirmed = true)).canRestore)
        assertFalse(review.copy(result = RollbackRestoreResult(success = true)).canRestore)
    }

    private val point = RollbackCheckpoint("step1", "before patch", "2026-12-20T10:00:11+04:00")
    private val older = point.copy(hash = "old", timestamp = "2026-12-20T10:00:00+04:00")
    private val preview = RollbackDiff("a | 1 +\n 1 file changed, 1 insertion(+)", "+line")
    private val review = BeaconViewModel.RollbackReviewUi(files = 1, selected = point, selectedDiff = preview,
        checkpoints = listOf(point, older), folder = "/project", selectedFolder = "/project")

    @Test fun restoreChecksTheCurrentDiffBeforeTheWrite() {
        fun refusal(fresh: RollbackDiff?) = review.refusal(review.folder, review.checkpoints, preview, fresh)
        assertNull(refusal(preview.copy()))
        assertEquals(RollbackRestoreResult(), refusal(null))
        val empty = RollbackDiff("", "")
        val refused = requireNotNull(refusal(empty))
        assertEquals(ROLLBACK_FILES_CHANGED, refused.error)
        val refreshed = review.refreshed(point.hash, empty, 0).copy(result = refused)
        assertEquals(empty, refreshed.selectedDiff)
        assertFalse(refreshed.finished)
        assertNotNull(refreshed.closed())
        for (fresh in listOf(preview.copy(stat = preview.stat.replace("a |", "b |")),
            RollbackDiff("a | 2 ++\n 1 file changed, 2 insertions(+)", "+line\n+another"),
            preview.copy(diff = "+replacement"))) {
            assertEquals(ROLLBACK_FILES_CHANGED, refusal(fresh)?.error)
            assertEquals(fresh, review.refreshed(point.hash, fresh, 1).selectedDiff)
            val changedOlder = review.refreshed(older.hash, fresh, 1)
            assertEquals(fresh, changedOlder.revisedOlder[older.hash])
            assertEquals(preview, changedOlder.selectedDiff)
        }
        assertTrue(review.refusal("/elsewhere", review.checkpoints, preview, preview) != null)
        assertTrue(review.refusal(review.folder, listOf(point), preview, preview) != null)
    }

    @Test fun aMissingPointCannotExposeTheWholeListAsOlder() {
        assertEquals(listOf(older), review.older)
        for (lost in listOf(review.copy(folder = "/elsewhere"), review.copy(checkpoints = listOf(older)))) {
            assertTrue(lost.older.isEmpty())
            assertFalse(lost.canRestore)
        }
    }

    @Test fun closingTheSheetKeepsAnUnconfirmedWrite() {
        val unknown = review.copy(result = RollbackRestoreResult(unconfirmed = true), told = true)
        assertEquals(unknown, unknown.closed())
        assertTrue(unknown.finished)
        assertFalse(unknown.canRestore)
        assertNull(unknown.copy(files = 0).closed())
        assertEquals(review, review.copy(result = RollbackRestoreResult(), told = true).closed())
    }

    @Test fun failedConfirmationCannotEraseThePreview() {
        val failed = review.copy(reading = true).failedRead()
        assertFalse(failed.canRestore)
        assertTrue(failed.readFailed)
        assertEquals(preview, failed.selectedDiff)
        assertNull(review.copy(selectedDiff = RollbackDiff("", "")).failedRead().selectedDiff)
        assertEquals(point, failed.selected)
        assertEquals("/project", failed.selectedFolder)
    }

    @Test fun onlyACompleteRestoreClosesTheReview() {
        val answer = json("success" to true, "restored_to" to "01234567", "directory" to "/project")
        assertFalse(rollbackRestoreResult(answer).complete)
        answer.put("restored_files", JSONArray())
        assertFalse(rollbackRestoreResult(answer).complete)
        answer.put("restored_files", JSONArray().put("brief.md").put("notes.txt"))
        assertTrue(rollbackRestoreResult(answer).complete)
        for (field in listOf("skipped_user_edits", "skipped_oversize", "failed_deletes")) {
            answer.put(field, JSONArray().put("other.md"))
            assertFalse(field, rollbackRestoreResult(answer).complete)
            answer.remove(field)
        }
        assertFalse(rollbackRestoreResult(json("success" to false)).complete)
        assertFalse(RollbackRestoreResult(unconfirmed = true).complete)
    }

    @Test fun rollbackRestoreReadsRestoredKeptAndRefusalFields() {
        val full = rollbackRestoreResult(json("success" to true, "history_removed" to 2,
            "restored_files" to JSONArray().put("a.kt").put("b.kt"),
            "skipped_user_edits" to JSONArray().put("c.kt"),
            "skipped_oversize" to JSONArray().put(" d.kt ").put("c.kt"),
            "failed_deletes" to JSONArray().put("e.kt")))
        assertTrue(full.success)
        assertEquals(listOf("a.kt", "b.kt"), full.restoredFiles)
        assertEquals(listOf("c.kt", "d.kt", "e.kt"), full.keptFiles)
        assertEquals("", full.error)
        assertEquals(2, full.historyRemoved)
        val none = rollbackRestoreResult(json("success" to true, "restored_files" to JSONArray(),
            "skipped_user_edits" to JSONArray().put("hand.kt")))
        assertTrue(none.success)
        assertEquals(emptyList<String>(), none.restoredFiles)
        assertEquals(listOf("hand.kt"), none.keptFiles)
        val missing = rollbackRestoreResult(json("success" to true))
        assertNull(missing.restoredFiles)
        val nullField = rollbackRestoreResult(json("success" to true, "restored_files" to JSONObject.NULL))
        assertNull(nullField.restoredFiles)
        // Hermes' own sentences (agent/checkpoints/manager.py). Only the one about nested repositories is fit to show.
        fun refused(error: String) = rollbackRestoreResult(json("success" to false, "error" to error)).also { assertFalse(it.success); assertNull(it.restoredFiles) }
        val nested = "Checkpoint contains nested git repositories that were not captured (vendor/lib, tools); rollback was not performed"
        assertEquals(RollbackRestoreResult(error = nested), refused(nested))
        for (hidden in listOf(
            "checkpoint store is busy: C:\\synthetic-home\\.hermes\\checkpoints\\store.lock",
            "Could not compute changed files: working directory not found: /home/synthetic/project",
            "Checkpoint '0123456789abcdef0123456789abcdef01234567' not found",
            "Checkpoints are not taken for terminal.backend=docker: the files are in the container",
            "No checkpoints exist for this directory",
        )) assertEquals(hidden, RollbackRestoreResult(), refused(hidden))
        // This one comes after Hermes began to change files, so some may be back.
        assertEquals(RollbackRestoreResult(unconfirmed = true), refused("Restore failed: error: unable to unlink old 'src/a.kt': Permission denied"))
    }

    @Test fun rollbackSheetKeepsHermesRestorePointsAndTheirDiffs() {
        assertTrue(rollbackState(json("enabled" to false, "checkpoints" to JSONArray())).checkpoints.isEmpty())
        val on = rollbackState(json("enabled" to true, "checkpoints" to JSONArray()
            .put(json("hash" to "abc1234", "message" to "Edited 2 files", "timestamp" to "2026-12-20T10:00:00Z"))
            .put(json("hash" to "", "message" to "skipped")),
            "undo_hint" to json("files" to JSONArray().put(" app/src/a.kt ").put(" "), "text" to "Run /rollback")))
        assertEquals(1, on.checkpoints.size)
        assertEquals("abc1234", on.checkpoints.first().hash)
        assertEquals("Edited 2 files", on.checkpoints.first().message)
        assertEquals(listOf("app/src/a.kt"), on.hintedFiles)
        assertTrue(rollbackState(json("enabled" to true, "checkpoints" to JSONArray())).hintedFiles.isEmpty())
        val diff = rollbackDiffState(json("stat" to "3 files changed, 5 insertions(+)", "diff" to "diff --git a/x b/x\n+added"))
        assertEquals("3 files changed, 5 insertions(+)", diff?.stat)
        assertTrue(diff?.diff?.contains("+added") == true)
        // Hermes drops its own error here, so an answer without any change is one that was not read.
        assertNull(rollbackDiffState(json("stat" to "", "diff" to " \n")))
        assertNotNull(rollbackDiffState(json("stat" to "", "diff" to "+added")))
        val params = rollbackPointParams("s1", "abc1234")
        assertEquals("s1", params.optString("session_id"))
        assertEquals("abc1234", params.optString("hash"))
        assertFalse(params.has("file_path"))
    }

    @Test fun reactionsReadDisplayMetadataAndReactTargetsTheNumericRow() {
        assertEquals(listOf("👍", "❤️", "😂", "😮", "😢", "🙏"), REACTION_EMOJIS)
        val meta = json("reactions" to JSONArray()
            .put(json("emoji" to "👍", "author" to "user", "at" to 1_700_000_000.0))
            .put(json("emoji" to "❤️", "author" to "agent"))
            .put(json("emoji" to " "))
            .put(json("emoji" to "x".repeat(17))))
        val rows = messageReactions(meta)
        assertEquals(listOf("👍", "❤️"), rows.map { it.emoji })
        assertEquals("user", rows.first().author)
        assertEquals("agent", rows[1].author)
        assertEquals(1_700_000_000_000L, rows.first().atMs)
        assertEquals(0L, reactionRowId(null))
        assertEquals(77L, reactionRowId(json("row_id" to "77")))
        assertEquals(88L, reactionRowId(json("_row_id" to 88)))
        val params = reactionParams("s1", 77L, "👍")
        assertEquals(setOf("session_id", "row_id", "emoji", "author"), params.keys().asSequence().toSet())
        assertEquals("s1", params.optString("session_id"))
        assertEquals(77L, params.optLong("row_id"))
        assertEquals("👍", params.optString("emoji"))
        assertEquals("user", params.optString("author"))
    }

    @Test fun catchUpAsksTheSessionsOneShotAndKeepsThreeShortLines() {
        val messages = listOf(
            Message("old", "user", "Earlier question"),
            Message("old-reply", "assistant", "Earlier answer"),
            Message("anchor", "user", "Unread question"),
            Message("tool", "tool", "secret tool payload"),
            Message("learned", "assistant", "Learned thing", displayKind = "learning"),
            Message("hidden", "assistant", "Hidden thing", displayKind = "hidden"),
            Message("failed", "assistant", "Gateway error card", displayKind = "failed_turn"),
            Message("new-reply", "assistant", "Unread answer"),
        )
        val unread = catchUpContext(messages, unreadAnchorId = "anchor")
        assertTrue(unread.contains("Unread question"))
        assertTrue(unread.contains("Unread answer"))
        assertFalse(unread.contains("Earlier question"))
        assertFalse(unread.contains("secret tool payload"))
        assertFalse(unread.contains("Learned thing"))
        assertFalse(unread.contains("Hidden thing"))
        assertFalse(unread.contains("Gateway error card"))
        val recent = catchUpContext(messages)
        assertTrue(recent.contains("Earlier answer"))
        assertEquals("another person in a shared chat keeps their name", "User: Noon?\n\nSara: Friday",
            catchUpContext(listOf(Message("1", "user", "Noon?"), Message("2", "user", "Friday", sender = "Sara"))))
        val request = catchUpRequest("s1", unread)
        assertEquals("s1", request.optString("session_id"))
        assertTrue(request.optString("instructions").isNotBlank())
        assertEquals(unread, request.optString("input"))
        assertTrue(request.keys().asSequence().all { it in setOf("session_id", "instructions", "input", "max_tokens", "temperature") })
        val longText = (1..500).joinToString("\n") { "message $it " + "x".repeat(30) }
        val bounded = catchUpContext(listOf(Message("long", "assistant", longText)))
        assertTrue(bounded.length <= 8_000)
        assertTrue(bounded.contains("message 500"))
        assertFalse(bounded.contains("message 1 "))
        assertFalse(catchUpEnabled(null))
        assertFalse(catchUpEnabled(json("catch_me_up" to false)))
        assertTrue(catchUpEnabled(json("catch_me_up" to true)))
        val lines = catchUpLines("First line\n\n- Second line\n• Third line\nFourth line")
        assertEquals(listOf("First line", "Second line", "Third line"), lines)
        val longLines = catchUpLines("x".repeat(400))
        assertEquals(1, longLines.size)
        assertTrue(longLines.first().length <= 160)
        assertTrue(longLines.first().endsWith("…"))
        assertTrue(catchUpLines("  ").isEmpty())
    }

    @Test fun failureTimelineSaysWhatWasSentTriedAndWhatStoppedItWithoutCodes() {
        fun tool(name: String) = json("id" to "call-$name", "function" to json("name" to name, "arguments" to "{}"))
        val surface = json("layer" to "provider", "code" to "server_error", "retryable" to true, "provider" to "synthetic-provider",
            "provider_label" to "Synthetic Provider", "model" to "maker/small-model")
        val failed = Message("failed", "assistant", "The turn failed.", displayKind = "failed_turn", failure = surface.toString(), recordedAt = 9)
        val turn = listOf(
            Message("p0", "user", "Earlier question", recordedAt = 1),
            Message("a0", "assistant", "Earlier answer", tools = listOf(tool("web_extract")), recordedAt = 2),
            Message("p1", "user", "Book the table", recordedAt = 3),
            Message("a1", "assistant", "", tools = listOf(tool("tool_search"), tool("execute_code")), recordedAt = 4),
            Message("s1", "user", "For four people", displayKind = "steer", recordedAt = 5),
            Message("n1", "user", "[System: synthetic note]", recordedAt = 6),
            Message("a2", "assistant", "", tools = listOf(tool("execute_code"), tool("browser_navigate")), recordedAt = 7),
            failed,
        )
        val words = mapOf("You sent" to "Du hast gesendet", "Run code" to "Code ausführen")
        fun steps(messages: List<Message>, reason: String = "The model is busy.") = failedTurnTimeline(messages, failed, reason, { words[it] ?: it }) { "t$it" }
        assertEquals(listOf(
            TimelineStep("Du hast gesendet", "Book the table", "t3"),
            TimelineStep("Model", "Synthetic Provider · small-model", model = true),
            TimelineStep("Steps", "Code ausführen, Open web page"),
            TimelineStep("Why it stopped", "The model is busy.", "t9"),
        ), steps(turn))
        val shown = failureShareText(steps(turn))
        listOf("server_error", "layer", "synthetic-provider").forEach { assertFalse(it, shown.contains(it)) }
        assertTrue(shown.startsWith("Du hast gesendet (t3): Book the table\n"))
        // A failure the phone has no line for still says that it stopped, in words.
        assertEquals("Hermes couldn't do that. Try again.", steps(turn, reason = "").last().detail)
        // Another person's words in a shared chat, and a prompt that is not loaded, are never called the owner's.
        val other = listOf(Message("p2", "user", "Not mine", sender = "Synthetic Sam", recordedAt = 3), turn[3], failed)
        assertEquals(listOf("Model", "Steps", "Why it stopped"), steps(other).map { it.label })
        assertEquals(listOf("Model", "Why it stopped"), steps(listOf(turn[3], failed)).map { it.label })
        assertEquals(201, steps(listOf(Message("p3", "user", "x".repeat(400)), failed)).first().detail.length)
    }

    @Test fun failureShareNamesTheModelAndStillHidesTheHostInItsProviderAndIdsElsewhere() {
        for (model in listOf("claude-sonnet-4-6", "grok-5-fast-reasoning")) {
            val surface = json("provider_label" to "My box llm.example.com", "model" to model)
            val failed = Message("failed", "assistant", "The turn failed.", displayKind = "failed_turn", failure = surface.toString(), recordedAt = 9)
            val sent = Message("p", "user", "Look up order-abc123def456gh", recordedAt = 1)
            val share = failureShareText(failedTurnTimeline(listOf(sent, failed), failed, "Busy.", { it }) { "" })
            assertEquals("You sent: Look up <id>\nModel: My box <host> · $model\nWhy it stopped: Busy.", share)
        }
    }

    @Test fun failureShareRedactsIdsAndHosts() {
        val share = failureShareText(listOf(TimelineStep("Failed", "Request failed session_id=abc12345 row 1234567890123 at https://chat.example.com/x from 192.168.1.5 id 12345678-1234-1234-1234-1234567890ab token abcdef0123456789abcdef0123456789")))
        assertTrue(share.startsWith("Failed: Request failed"))
        assertFalse(share.contains("abc12345"))
        assertFalse(share.contains("1234567890123"))
        assertFalse(share.contains("chat.example.com"))
        assertFalse(share.contains("192.168.1.5"))
        assertFalse(share.contains("12345678-1234-1234-1234-1234567890ab"))
        assertFalse(share.contains("abcdef0123456789abcdef0123456789"))
        assertTrue(share.contains("session_id=<id>"))
        assertTrue(share.contains("<url>"))
        assertTrue(share.contains("<host>"))
    }
}
