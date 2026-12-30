package dev.hermes.android

import dev.hermes.android.data.CHAT_GONE_LINE
import dev.hermes.android.data.COULDNT_FINISH_LINE
import dev.hermes.android.data.MAYBE_DELIVERED_LINE
import dev.hermes.android.data.MessageHit
import dev.hermes.android.data.MODEL_BUSY_ERROR
import dev.hermes.android.data.MODEL_NO_ANSWER_ERROR
import dev.hermes.android.data.MODEL_REJECTED_ERROR
import dev.hermes.android.data.MODEL_SIGN_IN_ERROR
import dev.hermes.android.data.MODEL_TIMED_OUT_ERROR
import dev.hermes.android.data.NativeInboxItem
import dev.hermes.android.data.NOT_DELIVERED_LINE
import dev.hermes.android.data.OUT_OF_CREDITS_ERROR
import dev.hermes.android.data.SCHEDULE_PROVIDER_BLOCKED_LINE
import dev.hermes.android.data.SCHEDULE_TOO_LONG_LINE
import dev.hermes.android.data.ScheduleFailureCause
import dev.hermes.android.data.ScheduleFailureKind
import dev.hermes.android.data.failureWords
import dev.hermes.android.data.scheduleDeliveryTargets
import dev.hermes.android.data.scheduleDeliveryFailure
import dev.hermes.android.data.scheduleFailure
import dev.hermes.android.ui.ChatGlance
import dev.hermes.android.ui.JobLane
import dev.hermes.android.ui.JobRun
import dev.hermes.android.ui.chatListLine
import dev.hermes.android.ui.chatPreviewLine
import dev.hermes.android.ui.chatPreviewText
import dev.hermes.android.ui.conversationShareMessages
import dev.hermes.android.ui.conversationShareText
import dev.hermes.android.ui.findableText
import dev.hermes.android.ui.historySearchPreview
import dev.hermes.android.ui.hitWords
import dev.hermes.android.ui.inboxPreviewText
import dev.hermes.android.ui.scheduleRunLine
import dev.hermes.android.ui.translateUi
import java.io.File
import java.util.Locale
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Hermes' schedule notices become one short line; synthetic names and ids only. */
class ScheduleFailureTest {
    private fun provider(name: String, id: String, cause: String, transient: Boolean = true): String =
        "\u26A0\uFE0F Cron '$name' failed: $cause. " + if (transient) {
            "No backup provider is configured. It will run again at its next scheduled time; `hermes cron run $id` tries now. Run log: `hermes cron runs $id`."
        } else {
            "Sign in again with /login (or `hermes auth add <provider>` in a terminal), then `hermes cron run $id` to retry. Run log: `hermes cron runs $id`."
        }

    private fun generic(name: String, id: String, error: String): String =
        "\u26A0\uFE0F Cron '$name' failed: $error. See the full run with `hermes cron runs $id` (output saved under " +
            "~/.hermes/cron/output/$id/); run it again with `hermes cron run $id`, edit it with `hermes cron edit $id`, " +
            "or pause it with `hermes cron pause $id`."

    private fun delivery(name: String, id: String, reason: String, uncertain: Boolean = false): String {
        val outcome = if (uncertain) "its result may not have been delivered" else "delivering its result failed"
        return "\u26A0\uFE0F Cron '$name' ran, but $outcome: $reason. The output is saved under ~/.hermes/cron/output/$id/; " +
            "see `hermes cron runs $id`, or change where it goes with `hermes cron edit $id --deliver <target>`."
    }

    private fun scriptTimeout(name: String, id: String): String =
        "\u26A0\uFE0F Cron '$name' failed: its script timed out. No model was invoked. Check the script's output under " +
            "~/.hermes/cron/output/$id/ or `hermes cron runs $id`, then run it again with `hermes cron run $id`."

    private fun inactivity(name: String, id: String): String =
        "\u26A0\uFE0F Cron '$name' failed: the job stalled \u2014 it stopped doing anything for too long and was cut off. " +
            "Check what it was doing in the saved output under ~/.hermes/cron/output/$id/ (`hermes cron runs $id`), " +
            "then run it again with `hermes cron run $id`."

    private fun scriptFailed(name: String, id: String, detail: String = ""): String {
        val shown = detail.trim().let { if (it.isNotEmpty() && it.last() !in ".!?") "$it." else it }
        val head = if (shown.isNotEmpty()) "\u26A0\uFE0F Cron '$name' failed: $shown No model was invoked."
        else "\u26A0\uFE0F Cron '$name' failed: its script or monitor source did not finish successfully. No model was invoked."
        return "$head The captured output is in ~/.hermes/cron/output/$id/ (`hermes cron runs $id`) and may contain credentials " +
            "the script printed \u2014 read it there, then fix the script or source and retry with `hermes cron run $id` " +
            "(or pause it: `hermes cron pause $id`)."
    }

    private fun blocked(name: String, reason: String): String =
        "\u26D4 Cron '$name' did not run: $reason Nothing was charged. Hermes will try again at the next scheduled time " +
            "and will not repeat this alert; check with `hermes cron doctor`."

    private val live = "\u26A0\uFE0F Cron 'Morning security brief' ran, but delivering its result failed: " +
        "live adapter send failed: That thread is no longer available; live adapter delivery to phone:synthetic-thread failed: " +
        "That thread is no longer available; delivery error: Fixture. The output is saved under ~/hermes-fixture/cron/output/job-live/; " +
        "see `hermes cron runs job-live`, or change where it goes with `hermes cron edit job-live --deliver <target>`."

    private fun assertNoRawText(line: String, id: String = "job-live") {
        for (forbidden in listOf("Cron", "hermes ", "~/ ", "~/", "live adapter", "\u2014")) {
            assertFalse("$forbidden leaked in $line", line.contains(forbidden, ignoreCase = forbidden.startsWith("~/") || forbidden == "live adapter"))
        }
        assertFalse("terminal command leaked in $line", line.contains("hermes cron"))
        if (id.isNotBlank()) assertFalse("id leaked in $line", line.contains(id))
    }

    @Test fun retiredChatsDoNotMarkTheHomeDestination() {
        val gone = "delivery error: That thread is no longer available (target phone:gone)"
        assertTrue(scheduleDeliveryTargets(gone, listOf("phone", "local")).isEmpty())
        val other = "bot-chat:other failed (receipt fixture): not completed"
        assertTrue(scheduleDeliveryTargets(other, listOf("bot-chat")).isEmpty())
        assertEquals(mapOf("bot-chat:other" to NOT_DELIVERED_LINE), scheduleDeliveryTargets(other, listOf("bot-chat:other")))
    }

    @Test fun aResolvedHomeChatNamesTheOnlyPlatformChip() {
        val error = "delivery error: refused (target telegram:123)"
        assertEquals(mapOf("telegram" to NOT_DELIVERED_LINE), scheduleDeliveryTargets(error, listOf("telegram", "phone:one")))
        assertTrue(scheduleDeliveryTargets(error, listOf("telegram", "telegram:456")).isEmpty())
        assertEquals(mapOf("telegram:123" to NOT_DELIVERED_LINE), scheduleDeliveryTargets(error, listOf("telegram", "telegram:123")))
    }

    @Test fun topicNamesKeepTheirPunctuationAndDoNotBlameAShorterTopic() {
        val topic = "telegram:123:News Archive; Updates (West)"
        val targets = listOf("telegram:123:News", topic)
        assertEquals(mapOf(topic to NOT_DELIVERED_LINE), scheduleDeliveryTargets("live adapter delivery to $topic failed: refused", targets))
        assertEquals(mapOf(topic to MAYBE_DELIVERED_LINE), scheduleDeliveryTargets("standalone send to $topic timed out after 60s (the send may still be in flight)", targets))
        val both = "delivery error: refused (target $topic); delivery to telegram:123:News failed: refused"
        assertEquals(targets.toSet(), scheduleDeliveryTargets(both, targets).keys)
        assertTrue(scheduleDeliveryTargets(both, listOf(topic, topic)).isEmpty())
        val embedded = "telegram:123:News failed: earlier"
        assertEquals(mapOf(embedded to NOT_DELIVERED_LINE),
            scheduleDeliveryTargets("live adapter delivery to $embedded failed: refused", targets + embedded))
        assertTrue(scheduleDeliveryTargets("bot-chat delivery to profile 'work' unverified: offline", listOf("work")).isEmpty())
        assertTrue(scheduleDeliveryTargets("delivery to $topic failed: refused", targets.take(1)).isEmpty())
    }

    @Test fun aLocalChatTimeoutOutweighsAnEarlierGoneThread() {
        val gone = "live adapter delivery to phone:gone failed: That thread is no longer available"
        val late = "local chat session-a: delivery not confirmed: TimeoutError()"
        assertEquals(ScheduleFailureKind.MaybeDelivered, scheduleDeliveryFailure("$gone; $late"))
    }

    @Test fun aMissingThreadCannotSettleAnUnconfirmedSend() {
        val gone = "live adapter delivery to phone:gone failed: That thread is no longer available"
        val unknown = "live adapter send to phone:other returned unconfirmed result (None, error=no response from adapter)"
        assertEquals(ScheduleFailureKind.MaybeDelivered, scheduleDeliveryFailure("$gone; $unknown"))
        val targets = listOf("phone:gone", "phone:other", "phone", "local", "room:work", "telegram:123:4", "bot-chat")
        val expected = mapOf("phone:gone" to CHAT_GONE_LINE, "phone:other" to MAYBE_DELIVERED_LINE)
        assertEquals(expected, scheduleDeliveryTargets("$gone; $unknown", targets))
        assertEquals(expected, scheduleDeliveryTargets("$unknown; delivery error: That thread is no longer available (target phone:gone)", targets))
        assertEquals(mapOf("phone:gone" to MAYBE_DELIVERED_LINE),
            scheduleDeliveryTargets("$gone; standalone send to phone:gone timed out after 60s (the send may still be in flight)", targets))
        val lost = "delivery error: Gateway finished delivery but could not persist its outcome; send was not retried. (target phone:other)"
        assertEquals(expected, scheduleDeliveryTargets("$gone; $lost", targets))
        assertEquals(mapOf("room:work" to NOT_DELIVERED_LINE, "telegram:123:4" to NOT_DELIVERED_LINE),
            scheduleDeliveryTargets("room:work: no live Group Chat with that id on this machine; 1 media attachment(s) not delivered to telegram:123:4: timeout", targets))
        assertTrue(scheduleDeliveryTargets("live adapter send failed: That thread is no longer available", targets).isEmpty())
        assertEquals(mapOf("phone" to NOT_DELIVERED_LINE), scheduleDeliveryTargets("delivery error: refused (target phone:phone)", targets))
        assertEquals(mapOf("bot-chat" to MAYBE_DELIVERED_LINE), scheduleDeliveryTargets("bot-chat:(own) claimed (receipt fixture): completion unverified; do not resend", targets))
    }

    @Test fun everyProviderCauseBecomesItsKnownExistingCauseLine() {
        val cases = listOf(
            "the AI model service did not respond in time" to ScheduleFailureCause.Timeout,
            "the AI model service was rate-limited (too many requests)" to ScheduleFailureCause.Busy,
            "the AI model service is overloaded right now" to ScheduleFailureCause.Busy,
            "the AI model service returned an internal error" to ScheduleFailureCause.NoAnswer,
            "the AI model service says the account's usage or credit limit is reached" to ScheduleFailureCause.Credits,
            "the AI model service rejected the sign-in" to ScheduleFailureCause.SignIn,
            "a firewall/CDN in front of the AI model service blocked the request" to ScheduleFailureCause.Blocked,
            "the AI model service does not serve requests from this region" to ScheduleFailureCause.Rejected,
            "the AI model service does not allow the configured reasoning level for this model" to ScheduleFailureCause.ReasoningLevel,
            "the AI model service's prompt-injection guardrail rejected the request" to ScheduleFailureCause.Blocked,
            "the model this job uses was not found at the AI model service" to ScheduleFailureCause.Rejected,
            "the AI model service's safety filter rejected the request" to ScheduleFailureCause.Rejected,
            "the AI model service refused the request because of a policy on the account" to ScheduleFailureCause.Blocked,
            "the job's context holds a connected-app result that needs a model that does not train on data" to ScheduleFailureCause.Rejected,
            "the job's request grew too large for the model" to ScheduleFailureCause.TooLong,
        )
        for ((cause, expected) in cases) {
            val id = "job-provider"
            val full = provider("Morning brief", id, cause, transient = expected != ScheduleFailureCause.SignIn)
            val parsed = requireNotNull(scheduleFailure(full)) { "provider notice should parse: $cause" }
            assertEquals(ScheduleFailureKind.Finish, parsed.kind)
            assertEquals("Morning brief", parsed.name)
            assertEquals(id, parsed.jobId)
            assertEquals(expected, parsed.cause)
            val line = failureWords(parsed)
            assertEquals(expected.line, line)
            assertNoRawText(line, id)
        }
    }

    @Test fun aScheduleTooLongForItsModelGetsTheScheduleLine() {
        val full = provider("Morning brief", "job-too-long", "the job's request grew too large for the model")
        val parsed = requireNotNull(scheduleFailure(full))
        assertEquals(ScheduleFailureCause.TooLong, parsed.cause)
        assertEquals(SCHEDULE_TOO_LONG_LINE, failureWords(parsed))
        assertFalse(failureWords(parsed).contains("chat", ignoreCase = true))
    }

    @Test fun onlyTheCausesAnotherModelHelpsKeepPickAnotherModel() {
        val blocked = listOf(
            "a firewall/CDN in front of the AI model service blocked the request",
            "the AI model service's prompt-injection guardrail rejected the request",
            "the AI model service refused the request because of a policy on the account",
        )
        val rejected = listOf(
            "the AI model service does not serve requests from this region",
            "the model this job uses was not found at the AI model service",
            "the AI model service's safety filter rejected the request",
            "the job's context holds a connected-app result that needs a model that does not train on data",
        )
        for (cause in blocked) {
            val line = failureWords(requireNotNull(scheduleFailure(provider("Morning brief", "job-blocked", cause))))
            assertTrue(cause, line.contains(SCHEDULE_PROVIDER_BLOCKED_LINE))
            assertFalse(cause, line.contains("Pick another model"))
        }
        for (cause in rejected) {
            val line = failureWords(requireNotNull(scheduleFailure(provider("Morning brief", "job-model", cause))))
            assertTrue(cause, line.contains(MODEL_REJECTED_ERROR))
        }
    }

    @Test fun aGenericNoticeWithNoNamedCauseStaysNeutral() {
        val parsed = requireNotNull(scheduleFailure(generic("Morning brief", "job-generic", "RuntimeError: synthetic failure")))
        assertEquals(ScheduleFailureKind.Finish, parsed.kind)
        assertEquals("Morning brief", parsed.name)
        assertNull(parsed.cause)
        assertEquals("Couldn't finish.", failureWords(parsed))
        assertNoRawText(failureWords(parsed), parsed.jobId)
    }

    @Test fun runnerNoticesNameTheCauseWithoutExposingDetails() {
        val name = "Daily brief"
        val job = "job-runner"
        assertEquals("The script timed out.", scheduleFailure(scriptTimeout(name, job))?.let(::failureWords))
        assertEquals("Its script failed.", scheduleFailure(scriptFailed(name, job))?.let(::failureWords))
        assertEquals("Its script failed.", scheduleFailure(scriptFailed(name, job, "Script not found: report.py"))?.let(::failureWords))
        assertEquals("It stopped responding.", scheduleFailure(inactivity(name, job))?.let(::failureWords))
        assertEquals("The model doesn't allow this reasoning level.", scheduleFailure(provider(name, job,
            "the AI model service does not allow the configured reasoning level for this model"))?.let(::failureWords))
    }

    @Test fun quoteHeavyReportKeepsTheFirstHeaderAndTheWholeScheduleName() {
        val name = "Nightly watch " + "x".repeat(130)
        val full = generic(name, "job-own", "the check " + "'export' failed: ".repeat(1200))
        for (known in listOf("", name, name.take(120))) {
            assertEquals(name, scheduleFailure(full, known)?.name)
            assertEquals("job-own", scheduleFailure(full, known)?.jobId)
        }
        assertEquals(name, scheduleFailure(full.replace(name, name.take(120)), name)?.name)
        val start = System.nanoTime()
        repeat(5) { assertEquals(name, scheduleFailure(full)?.name) }
        assertTrue("parsing five 20,000-character reports exceeded 100 ms", System.nanoTime() - start < 100_000_000)
    }

    @Test fun anUncertainDeliveryStaysUncertainInNoticesAndScheduleRecords() {
        for (reason in listOf(
            "Gateway exited during delivery; send outcome is unknown and was not retried.",
            "Gateway finished delivery but could not persist its outcome; send was not retried.",
            "timed out while gateway delivery was in progress; outcome is unknown and was not retried",
            "It may not have been delivered.",
            "standalone send to telegram:123 timed out after 60s (the send may still be in flight)",
            "live adapter send to telegram:123 returned unconfirmed result (None, error=no response from adapter)",
            "bot-chat:(own) claimed (receipt fixture): completion unverified; do not resend",
            "bot-chat:(own) ambiguous (receipt fixture): not completed",
            "bot-chat delivery to profile '(own)' unverified: receipt read failed",
        )) {
            val stored = JSONObject().put("last_status", "delivery_failed").put("last_delivery_error", reason)
            assertEquals(reason, "It may not have been delivered.", dev.hermes.android.tasks.scheduleDeliveryError(stored))
            assertEquals("It may not have been delivered.",
                scheduleFailure(delivery("Morning brief", "job-maybe", reason))?.let(::failureWords))
        }
        assertEquals(NOT_DELIVERED_LINE,
            scheduleFailure(delivery("Morning brief", "job-unchecked", "thread not found in the cache"))?.let(::failureWords))
    }

    @Test fun aMessengerMirrorIsAResultButTheSameBeaconPasteIsAMessage() {
        val text = "[Cron delivery: Morning security brief]\n$live"
        val row = JSONObject().put("role", "user").put("content", text)
        assertNull(completionResult(row))
        val mirrored = completionResult(row.put("source", "telegram"))
        assertEquals(CompletionStatus.Failed, mirrored?.status)
        assertEquals(CHAT_GONE_LINE, mirrored?.failure?.let(::failureWords))
    }

    @Test fun deliveryNoticesKeepChatGoneDeliveryAndMaybeApart() {
        val gone = requireNotNull(scheduleFailure(live))
        assertEquals(ScheduleFailureKind.ChatGone, gone.kind)
        assertEquals("Morning security brief", gone.name)
        assertEquals("job-live", gone.jobId)
        assertEquals(CHAT_GONE_LINE, failureWords(gone))

        val refused = requireNotNull(scheduleFailure(delivery("Morning brief", "job-refused", "the destination refused the result")))
        assertEquals(ScheduleFailureKind.DeliveryFailed, refused.kind)
        assertEquals(NOT_DELIVERED_LINE, failureWords(refused))

        val uncertain = requireNotNull(scheduleFailure(delivery("Morning brief", "job-maybe", "the connection dropped", uncertain = true)))
        assertEquals(ScheduleFailureKind.MaybeDelivered, uncertain.kind)
        assertEquals("It may not have been delivered.", failureWords(uncertain))

        assertEquals(ScheduleFailureKind.ChatGone, scheduleDeliveryFailure("live adapter delivery to phone:fixture failed: That thread is no longer available"))
        assertEquals(ScheduleFailureKind.ChatGone, scheduleDeliveryFailure("delivery error: That thread is no longer available (target phone:fixture)"))
        assertEquals(ScheduleFailureKind.DeliveryFailed, scheduleDeliveryFailure("connection refused"))
        assertEquals(ScheduleFailureKind.DeliveryFailed, scheduleDeliveryFailure("worker thread pool was not found"))
        assertNull(scheduleDeliveryFailure("   "))
    }

    @Test fun theLastRunLogNamesTheScheduleEvenWhenItsNameOrErrorQuotesAnother() {
        val name = "Report on hermes cron runs nightly"
        val full = "\u26A0\uFE0F Cron '$name' failed: RuntimeError: see hermes cron runs job-quoted for details. " +
            "Run log: hermes cron runs job-own."
        val parsed = requireNotNull(scheduleFailure(full))
        assertEquals(ScheduleFailureKind.Finish, parsed.kind)
        assertEquals("job-own", parsed.jobId)
    }

    @Test fun blockedConfigurationSaysItDidNotStart() {
        val parsed = requireNotNull(scheduleFailure(blocked("Nightly", "delivery platform 'phone' is not a known channel.")))
        assertEquals(ScheduleFailureKind.NotStart, parsed.kind)
        assertEquals("Nightly", parsed.name)
        assertEquals("", parsed.jobId)
        assertEquals("Didn't run.", failureWords(parsed))
        assertNoRawText(failureWords(parsed), "")
    }

    @Test fun quotesApostrophesArabicBomAndKnownNameAreRespected() {
        val name = "O'Brien's \"Daily\" \u0645\u0631\u0627\u062c\u0639\u0629"
        val full = " \uFEFF " + provider(name, "job-quoted", "the AI model service was rate-limited (too many requests)")
        val parsed = requireNotNull(scheduleFailure(full))
        assertEquals(name, parsed.name)
        assertEquals(ScheduleFailureCause.Busy, parsed.cause)
        assertEquals(parsed, scheduleFailure(full, name))
        val suffixLike = "Bob' failed: brief"
        val suffixNotice = provider(suffixLike, "job-suffix", "the AI model service was overloaded right now")
        assertEquals(suffixLike, scheduleFailure(suffixNotice, suffixLike)?.name)
        assertEquals("Bob", scheduleFailure(suffixNotice)?.name)
        assertNull("a known schedule name that differs leaves the text alone", scheduleFailure(full, "Other schedule"))
        assertNull("a notice quoted in the middle is not a notice", scheduleFailure("Result first\n$live"))
        assertNull("a cut before the closing name is not parsed", scheduleFailure("\u26A0\uFE0F Cron 'Morning"))
    }

    @Test fun cutPreviewKeepsTheKindAndOnlyUsesAnIntactCause() {
        val partialCause = scheduleFailure("\u26A0\uFE0F Cron 'Morning brief' failed: the AI model service was rai")
        assertEquals(ScheduleFailureKind.Finish, partialCause?.kind)
        assertNull(partialCause?.cause)
        assertEquals("Couldn't finish.", failureWords(requireNotNull(partialCause)))

        val causeDone = scheduleFailure("\u26A0\uFE0F Cron 'Morning brief' failed: the AI model service was rate-limited (too many requests). Run log cut")
        assertEquals(ScheduleFailureCause.Busy, causeDone?.cause)

        val preview = scheduleFailure(live.take(60))
        assertEquals("the sixty-character preview still names the delivery kind", ScheduleFailureKind.DeliveryFailed, preview?.kind)
        assertEquals(NOT_DELIVERED_LINE, preview?.let(::failureWords))
        assertEquals("a preview cut before the run log leaves the id to its caller", "", preview?.jobId)

        val partialBlocked = scheduleFailure("\u26D4 Cron 'Nightly' did not r")
        assertEquals(ScheduleFailureKind.NotStart, partialBlocked?.kind)
    }

    @Test fun aCutStoredNameStillRecognizesTheFullNoticeWithoutShowingRawText() {
        val fullName = "Harbour's watch (night shift) \"tide\" " + "x".repeat(280)
        assertTrue(fullName.length > 300)
        val stored = fullName.take(120)
        val notice = live.replace("Morning security brief", fullName)

        assertEquals(fullName, requireNotNull(scheduleFailure(notice, stored)).name)
        assertEquals(fullName, requireNotNull(scheduleFailure(notice, fullName.take(300))).name)
        assertNull("a different stored name still rejects the notice", scheduleFailure(notice, stored.take(119) + "!"))

        val content = "[Cron delivery: $stored]\n$notice"
        val row = JSONObject().put("role", "user").put("display_kind", "cron_delivery").put("content", content)
            .put("display_metadata", JSONObject().put("job", stored).put("job_id", "job-live"))
        val completion = requireNotNull(completionResult(row))
        assertEquals(CompletionStatus.Failed, completion.status)
        assertEquals(fullName.take(300), completion.title)
        assertEquals("job-live", completion.jobId)

        val message = Message("cut-name", "user", content, completion = completion)
        // A list names the schedule, a long name cut so the reason still follows.
        val listed = "${fullName.take(39).trimEnd()}\u2026: $CHAT_GONE_LINE"
        assertEquals(listed to "assistant", chatListLine(message))
        assertEquals(listed, chatPreviewLine(JSONObject().put("title", "Thread").put("preview", content), null))
        assertEquals(listed, chatPreviewText(content))
        val unlabelledNotice = chatPreviewText(notice)
        assertTrue("an unlabelled notice stays as written", unlabelledNotice.contains("Cron '") && unlabelledNotice.contains("Harbour's watch"))
        assertFalse(unlabelledNotice == CHAT_GONE_LINE)
        val inbox = NativeInboxItem(sessionId = "chat-cut", jobId = "job-live", jobName = stored, deliveredAt = 1.0,
            preview = notice, unread = false, running = false)
        assertEquals(CHAT_GONE_LINE, inboxPreviewText(inbox))
        assertEquals("the row's heading names the schedule", CHAT_GONE_LINE, inboxPreviewText(inbox.copy(preview = "[Cron delivery: Harbour watch]\n$notice")))
        assertEquals("", inboxPreviewText(inbox.copy(preview = "[Cron delivery: Harbour wa")))
    }

    @Test fun aPreviewCutInsideTheScheduleNameKeepsTheNameAndNeverTheRawNotice() {
        val fullName = "Harbour's watch (night shift) \"tide\" " + "x".repeat(80)
        val cutLabel = ("[Cron delivery: $fullName").take(60)
        assertFalse(cutLabel.endsWith("]"))
        val partial = cutLabel.removePrefix("[Cron delivery:").trim()

        assertEquals(partial, chatPreviewText(cutLabel))
        assertEquals(partial, chatPreviewLine(JSONObject().put("title", "Thread").put("preview", cutLabel).put("message_count", 2), null))
        assertEquals(partial, chatPreviewLine(JSONObject(), ChatGlance(preview = cutLabel, role = "user")))
        assertEquals(partial, historySearchPreview(JSONObject().put("snippet", cutLabel), "Harbour", "Earlier message"))
        assertEquals(partial, inboxPreviewText(NativeInboxItem(sessionId = "chat-cut", jobId = "job-cut", jobName = "",
            deliveredAt = 1.0, preview = cutLabel, unread = false, running = false)))
        assertFalse(chatPreviewText(cutLabel).contains("[Cron delivery:"))

        val rawPrefix = "\u26A0\uFE0F Cron '"
        val cutNotice = (rawPrefix + fullName + "' failed: the output was cut").take(60)
        assertFalse(cutNotice.contains("failed"))
        val cutNoticeName = fullName.take(60 - rawPrefix.length)
        val cutNoticeWords = chatPreviewText(cutNotice)
        assertTrue("an unlabelled cut notice stays as written", cutNoticeWords.contains("Cron '"))
        assertFalse(cutNoticeWords == cutNoticeName)
        assertTrue(chatPreviewLine(JSONObject(), ChatGlance(preview = cutNotice, role = "assistant")).contains("Cron '"))
        assertEquals("You: $cutNotice", chatPreviewLine(JSONObject(), ChatGlance(preview = cutNotice, role = "user")))
        val schedule = JSONObject().put("id", "job-cut").put("name", fullName)
        val run = JobRun("run-cut", "", "Failed", 1L, 2L, cutNotice)
        assertEquals(cutNoticeWords, scheduleRunLine(JobLane("schedule:default:job-cut", "default", fullName, emptyList(), schedule = schedule), run))

        // The complete delivery label already names the job Hermes cut out of the preview's notice.
        val shortName = "Harbour watch (night shift) tide"
        val labelled = "[Cron delivery: $shortName]\n" + provider(shortName, "job-cut", "the AI model service is overloaded right now")
        val cutLabelled = labelled.take(60)
        assertFalse(cutLabelled.contains("failed"))
        assertEquals(shortName, chatPreviewText(cutLabelled))
        assertEquals(shortName, chatPreviewLine(JSONObject().put("title", "Thread").put("preview", cutLabelled), null))
    }

    @Test fun everyOlderFailureCardWithAJobIdKeepsItsScheduleAction() {
        val job = JSONObject().put("id", "job-live").put("name", "Morning security brief")
        val failure = requireNotNull(scheduleFailure(live))
        val older = Message("older-failure", "user", "", completion =
            CompletionResult("cron", "Morning security brief", live, CompletionStatus.Failed, "job-live", failure))
        val newer = Message("newer-success", "user", "", completion =
            CompletionResult("cron", "Morning security brief", "All clear.", CompletionStatus.Done, "job-live"))
        val stored = newer.copy(completion = newer.completion?.copy(report = "All clear.", failure = failure))

        assertEquals(setOf("newer-success"), newestScheduledPostJobs(listOf(older, newer), listOf(job)).keys)
        assertEquals("job-live", scheduledJobForFailure(older.completion, listOf(job))?.getString("id"))
        assertEquals("a stored failure needs no rescan", "job-live", scheduledJobForFailure(stored.completion, listOf(job))?.getString("id"))
        assertNull("a successful older post still gets no footer", scheduledJobForFailure(newer.completion, listOf(job)))
        assertNull(scheduledJobForFailure(older.completion, emptyList()))
        val removedId = older.copy(completion = older.completion?.copy(jobId = ""))
        assertNull(scheduledJobForFailure(removedId.completion, listOf(job)))

        val ended = JSONObject(job.toString()).put("state", "completed").put("enabled", false)
        assertTrue(newestScheduledPostJobs(listOf(older), listOf(ended)).isEmpty())
        assertEquals("job-live", scheduledJobForFailure(older.completion, listOf(ended))?.getString("id"))
    }

    @Test fun aKnownCauseTranslatesWithoutTheGenericLine() {
        val notice = provider("Morning brief", "job-provider", "the AI model service is overloaded right now")
        val parsed = requireNotNull(scheduleFailure(notice))
        val translated = failureWords(parsed) { key ->
            when (key) {
                "Couldn't finish." -> "FR-BASE"
                MODEL_BUSY_ERROR -> "FR-BUSY"
                else -> key
            }
        }
        assertEquals("FR-BUSY", translated)
    }

    @Test fun previewsFindShareAndRunRowsUseTheShortSentence() {
        val message = Message("failed-1", "user", "", completion = CompletionResult("cron", "Morning security brief", live, CompletionStatus.Failed, "job-live", requireNotNull(scheduleFailure(live))))
        val translate: (String) -> String = { key -> when (key) {
            CHAT_GONE_LINE -> "CHAT-GONE"
            "Didn't run." -> "NO-RUN"
            else -> key
        } }

        assertEquals("Morning security brief: CHAT-GONE" to "assistant", chatListLine(message, translate))
        val noticePreview = chatPreviewText(live, translate)
        assertTrue("an unlabelled notice keeps its words", noticePreview.contains("Cron '"))
        assertFalse(noticePreview == "CHAT-GONE")
        assertEquals(noticePreview, chatPreviewLine(JSONObject().put("title", "Other").put("preview", live).put("message_count", 1), null, "You", "1 message", "{0} messages", translate))
        val assistantPreview = chatPreviewLine(JSONObject(), ChatGlance(preview = live, role = "assistant"), "You", "1 message", "{0} messages", translate)
        assertTrue("an unlabelled glance stays as written", assistantPreview.contains("Cron '"))
        assertFalse(assistantPreview == "CHAT-GONE")
        val userPreview = chatPreviewLine(JSONObject(), ChatGlance(preview = live, role = "user"), "You", "1 message", "{0} messages", translate)
        assertTrue("the owner's quoted notice stays under their name", userPreview.startsWith("You: ") && userPreview.contains("Cron '"))
        // The search shows the found passage, a list row only its first part.
        assertTrue(historySearchPreview(JSONObject().put("snippet", live), "thread", "Earlier message", translate).startsWith(noticePreview))
        val quotedHit = MessageHit("work", "chat-a", 7, "chat-a", "user", live, "Morning security brief", 1.0, "android", "android", "")
        assertTrue(hitWords(quotedHit, translate).startsWith(noticePreview))
        val lateSearchWord = "synthetic-thread"
        assertTrue(lateSearchWord !in noticePreview)
        assertTrue(lateSearchWord in historySearchPreview(JSONObject().put("snippet", live), "thread", "Earlier message", translate))
        assertTrue(lateSearchWord in hitWords(quotedHit, translate))
        assertEquals("CHAT-GONE", hitWords(MessageHit("work", "chat-a", 7, "chat-a", "user", live, "Morning security brief", 1.0, "android", "cron_delivery", "Morning security brief", failure = scheduleFailure(live)), translate))
        assertEquals("CHAT-GONE", historySearchPreview(JSONObject().put("snippet", live).put("kind", "cron_delivery"), "thread", "Earlier message", translate))
        assertEquals("CHAT-GONE", historySearchPreview(JSONObject().put("snippet", live).put("display_kind", "cron_delivery"), "thread", "Earlier message", translate))
        val labelled = "[Cron delivery: Morning security brief]\n$live"
        assertEquals("Morning security brief: CHAT-GONE", chatPreviewLine(JSONObject().put("preview", labelled), null, "You", "1 message", "{0} messages", translate))
        assertEquals("Morning security brief: CHAT-GONE", chatPreviewLine(JSONObject(), ChatGlance(preview = labelled, role = "assistant"), "You", "1 message", "{0} messages", translate))
        assertEquals("Morning security brief: CHAT-GONE", historySearchPreview(JSONObject().put("snippet", labelled), "thread", "Earlier message", translate))
        assertEquals("Morning security brief: CHAT-GONE" to "assistant", chatListLine(Message("delivery-1", "user", labelled, displayKind = "cron_delivery"), translate))
        val otherLabel = "[Cron delivery: Other schedule]\n$live"
        assertFalse(chatPreviewLine(JSONObject().put("preview", otherLabel), null, "You", "1 message", "{0} messages", translate) == "CHAT-GONE")

        val findable = findableText(message, translate)
        assertTrue(findable.contains("Morning security brief"))
        assertTrue(findable.contains("CHAT-GONE"))
        assertTrue(findable.contains("hermes cron runs job-live"))

        val shared = conversationShareMessages(listOf(message), translate)
        assertEquals(listOf("assistant" to "Morning security brief: CHAT-GONE"), shared)
        assertTrue(conversationShareText(shared, "Beacon").contains("Morning security brief: CHAT-GONE"))

        val schedule = JSONObject().put("id", "job-live").put("name", "Morning security brief")
        val lane = JobLane("schedule:default:job-live", "default", "Morning security brief", emptyList(), schedule = schedule)
        val run = JobRun("run-1", "", "Failed", 1L, 2L, live)
        assertEquals("CHAT-GONE", scheduleRunLine(lane, run, translate))
        val quoted = run.copy(output = "Other result\n$live")
        assertEquals(quoted.lastLine, scheduleRunLine(lane, quoted, translate))
        assertNull(scheduleFailure(quoted.output, "Morning security brief"))
    }

    @Test fun completionReadsTheRowMetadataAndTextIdAndLeavesMismatchesUntouched() {
        val byMetadata = completionResult(JSONObject()
            .put("role", "user").put("display_kind", "cron_delivery")
            .put("content", "[Cron delivery: Morning security brief]\n$live")
            .put("display_metadata", JSONObject().put("native_job_id", "job-metadata").put("job_name", "Morning security brief")))
        assertNotNull(byMetadata)
        assertEquals("Morning security brief", byMetadata?.title)
        assertEquals(CompletionStatus.Failed, byMetadata?.status)
        assertEquals("job-metadata", byMetadata?.jobId)
        assertEquals(CHAT_GONE_LINE, byMetadata?.failure?.let(::failureWords))

        val byText = completionResult(JSONObject()
            .put("role", "user").put("display_kind", "cron_delivery")
            .put("content", "[Cron delivery: Morning security brief]\n$live")
            .put("display_metadata", JSONObject().put("job", "Morning security brief")))
        assertEquals("job-live", byText?.jobId)
        assertEquals(CompletionStatus.Failed, byText?.status)
        assertEquals(CHAT_GONE_LINE, byText?.failure?.let(::failureWords))

        val mismatch = completionResult(JSONObject()
            .put("role", "user").put("display_kind", "internal_notification").put("content",
                "Cronjob Response: Mine\n(job_id: job-mine)\n-------------\n\n" + provider("Other", "job-other", "the AI model service is overloaded right now"))
            .put("display_metadata", JSONObject().put("presentation", "notice")))
        assertNotNull(mismatch)
        assertEquals("Mine", mismatch?.title)
        assertEquals(CompletionStatus.Done, mismatch?.status)
        assertNull(mismatch?.failure)

        val quoted = completionResult(JSONObject()
            .put("role", "user").put("display_kind", "internal_notification").put("content",
                "Cronjob Response: Morning brief\n(job_id: job-brief)\n-------------\n\nAll clear.\n\n$live")
            .put("display_metadata", JSONObject().put("presentation", "notice")))
        assertEquals(CompletionStatus.Done, quoted?.status)
        assertNull(quoted?.failure)

        val legacy = completionResult(JSONObject()
            .put("role", "user").put("display_kind", "process_complete")
            .put("content", live)
            .put("display_metadata", JSONObject().put("display_text", "Morning security brief").put("completion_note", "cron")))
        assertEquals("cron", legacy?.kind)
        assertEquals(CHAT_GONE_LINE, legacy?.failure?.let(::failureWords))
    }

    @Test fun cronFailureViewsUseTheStoredFailure() {
        val app = requireNotNull(listOf(".", "app", "beacon-android/app").map(::File).firstOrNull { File(it, "src/main/assets/native-locales.json").isFile })
        fun source(relative: String) = File(app, "src/main/java/dev/hermes/android/$relative").readText()
        for (name in listOf("ui/AliveChatRows.kt", "ui/ChatScreen.kt", "ui/ConversationPosition.kt", "ui/HermesUserNotes.kt")) {
            assertFalse("$name reparses a completion's schedule failure", source(name).contains("scheduleFailure("))
        }
    }

    @Test fun everyCatalogCarriesTheFixedLinesAndTheShortOutputNeverLeaksRawText() {
        val app = requireNotNull(listOf(".", "app", "beacon-android/app").map(::File).firstOrNull { File(it, "src/main/assets/native-locales.json").isFile })
        val catalog = JSONObject(File(app, "src/main/assets/native-locales.json").readText(Charsets.UTF_8).removePrefix("\uFEFF"))
        assertEquals(16, catalog.length())
        for (language in catalog.keys().asSequence()) {
            val strings = catalog.getJSONObject(language)
            for (key in listOf(SCHEDULE_TOO_LONG_LINE, SCHEDULE_PROVIDER_BLOCKED_LINE)) {
                assertTrue("$language lacks $key", strings.optString(key.lowercase(Locale.ROOT)).isNotBlank())
            }
            val keys = listOf(COULDNT_FINISH_LINE, "Didn't run.", CHAT_GONE_LINE, NOT_DELIVERED_LINE, MAYBE_DELIVERED_LINE, "Open schedule", "That schedule is gone.") +
                ScheduleFailureCause.entries.map { it.line }
            for (key in if (language == "en") emptyList() else keys) {
                val value = strings.optString(key.lowercase(Locale.ROOT))
                assertTrue("$language lacks $key", value.isNotBlank())
                assertFalse("$language has an em dash in $key", value.contains('\u2014'))
            }
            val translate: (String) -> String = { key -> translateUi(strings, key, language) }
            val failure = requireNotNull(scheduleFailure(live))
            val line = failureWords(failure, translate)
            assertTrue("$language output is blank", line.isNotBlank())
            assertNoRawText(line)
            val providerFailure = requireNotNull(scheduleFailure(provider("Morning brief", "job-provider", "the AI model service was rate-limited (too many requests)")))
            val causeLine = failureWords(providerFailure, translate)
            assertTrue("$language cause is blank", causeLine.isNotBlank())
            if (language == "en") assertEquals(MODEL_BUSY_ERROR, causeLine)
            else assertFalse("$language cause is untranslated", causeLine == MODEL_BUSY_ERROR)
            assertNoRawText(causeLine)
            val longLine = failureWords(requireNotNull(scheduleFailure(provider("Morning brief", "job-too-long", "the job's request grew too large for the model"))), translate)
            if (language == "en") assertEquals(SCHEDULE_TOO_LONG_LINE, longLine)
            else assertFalse("$language schedule-too-long is untranslated", longLine == SCHEDULE_TOO_LONG_LINE)
            val blockedLine = failureWords(requireNotNull(scheduleFailure(provider("Morning brief", "job-blocked", "the AI model service's prompt-injection guardrail rejected the request"))), translate)
            if (language == "en") assertEquals(SCHEDULE_PROVIDER_BLOCKED_LINE, blockedLine)
            else assertFalse("$language provider-blocked is untranslated", blockedLine == SCHEDULE_PROVIDER_BLOCKED_LINE)
            assertNoRawText(longLine)
            assertNoRawText(blockedLine)
        }
        assertFalse(failureWords(requireNotNull(scheduleFailure(live))).contains("hermes cron"))
    }
}
