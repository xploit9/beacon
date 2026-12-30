package dev.hermes.android.push

import dev.hermes.android.data.changeBox
import dev.hermes.android.data.claimQueued
import dev.hermes.android.data.finishQueued
import dev.hermes.android.data.replacePending

import dev.hermes.android.BEACON_REOPEN_HOLD
import dev.hermes.android.OFFLINE_OUTCOME
import dev.hermes.android.SEND_PREPARING
import dev.hermes.android.core.Draft
import dev.hermes.android.core.PendingSend
import dev.hermes.android.core.QueuedMessage
import dev.hermes.android.core.ReplacementRewind
import dev.hermes.android.core.Scope
import dev.hermes.android.core.json
import dev.hermes.android.data.NativeOperationsTest
import dev.hermes.android.data.NativePromptRefused
import dev.hermes.android.data.NativeRefusal
import dev.hermes.android.data.NativeTurnNotSent
import dev.hermes.android.data.QueueClaim
import dev.hermes.android.data.RUNNING_TURN_KIND
import dev.hermes.android.data.endUpload
import dev.hermes.android.data.restoreUnsent
import dev.hermes.android.data.stoppableUpload
import dev.hermes.android.matches
import dev.hermes.android.nextOutboxToSend
import dev.hermes.android.pendingAttachmentsKind
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException

/**
 * 210 (UX-IDEAS-R2): a queued message's own send. The app cannot be built here (no Robolectric: `data/AccountCacheBoundaryTest` records that),
 * so the job's rules are driven directly through the seam its box leaves open. Synthetic ids only.
 *
 * Root's review of 7dbb7a57 (REVIEW-LIVE-CHAT-S2, 15 Dec) found that this job kept its own rules where the app's closed drain had better ones, so the
 * cases below are grouped by the finding they hold: the claim the request leaves under (1), the chats the job never sends into (2), a chat's second
 * row (3), a refusal (6) and an owner whose box waits for nothing (7).
 */
class OutboxJobTest {
    private val chat = Scope("https://hermes.example.com", "owner-1", "work", "20261215_090000_abc123", nativeProvider = "fixture")
    private val words = QueuedMessage("On my way", id = "row-1", submissionId = "sub-1", createdAt = 1_000L)
    private val file = json("name" to "Synthetic report.pdf", "size" to 2048)

    @Test fun aPreparingDirectKickoffKeepsItsBadgeWhenTheClosedJobSynthesizesARow() = runBlocking {
        val store = dev.hermes.android.data.InMemoryProjectionCache()
        val send = PendingSend.create(chat, Draft("/goal ship", wire = "Ship it", sentAsGoal = true)).copy(state = "preparing")
        assertTrue(store.cache.replacePending(chat, null, send))
        val row = requireNotNull(store.cache.finishQueued(send, send.encode()) { it.copy(state = "queued", outcome = OFFLINE_OUTCOME) })
            .queued.single()
        assertTrue(row.sentAsGoal)
        assertEquals("Ship it", row.wire)
    }

    @Test fun aGoalTheJobSettlesKeepsItsMark() = runBlocking {
        val send = PendingSend("row-1", chat, Draft("Ship it", sentAsGoal = true), submissionId = "sub-1")
        assertEquals("1", outboxJobEvidence(send, json("status" to "started", "user_row_id" to "41"))["message-goal:41"])
        assertTrue(outboxJobEvidence(send, json("status" to "queued")).keys.none { it.startsWith("message-goal:") })
        assertTrue(outboxJobEvidence(send.copy(draft = Draft("Ship it")), json("status" to "started", "user_row_id" to "41")).keys.none { it.startsWith("message-goal:") })
    }

    @Test fun reconnectIgnoresFutureRowsAndCoalescesAnImmediateWake() = runBlocking {
        var pending: Long? = 4_000L
        val runs = OutboxRuns()
        val wakes = mutableListOf<Long>()
        val scheduled = Draft(queued = listOf(words.copy(sendAtMs = 5_000L)))
        assertTrue(sendableChats(listOf("chat"), nowMs = 4_999L, includeFuture = false) { scheduled }.isEmpty())
        assertEquals(listOf("chat"), sendableChats(listOf("chat"), nowMs = 5_000L, includeFuture = false) { scheduled })
        repeat(2) {
            runs.reconnected({ pending }) { wakes += it; pending = it }
        }
        assertEquals(listOf(0L), wakes)
    }

    @Test fun aLinkFlapAfterTheDrainedAccountDoesNotWakeTheJob() {
        val source = listOf(".", "app", "beacon-android/app").map {
            java.io.File(it, "src/main/java/dev/hermes/android/push/KeepConnectedService.kt")
        }.first { it.isFile }.readText()
        val reconnect = source.substringAfter("if (status(this) == STATUS_RECONNECTING)").substringBefore("setStatus(this, STATUS_CONNECTED")
        assertTrue("the reconnect passes the owning account to the due-work check", "OutboxJob.reconnected(" in reconnect)
    }

    @Test fun anAccountIsArmedUnderWhateverNameItsSignInGives() {
        for (owner in listOf("owner-1", "sam${'@'}example.com", "auth0|5f7c8ec7c33c6c004bbafe82", "Zoë Öz"))
            assertTrue(owner, OutboxJob.outboxArmable(Scope("https://hermes.example.com", owner, "work", nativeProvider = "basic")))
        assertFalse("no account", OutboxJob.outboxArmable(Scope("https://hermes.example.com", "", "work", nativeProvider = "basic")))
        assertFalse("one chat is no account", OutboxJob.outboxArmable(chat))
    }

    /** The phone's saved box and its one claim, as `claimQueued` / `finishQueued` leave them, without Room and without a view model. */
    private class Phone(box: Draft) : OutboxBox {
        var saved = box
        /** The saved receipt: what the next writer reads, and what its own expected value is checked against. */
        var claim: String? = null
        /** The receipt a settle last left for the app. */
        var kept: PendingSend? = null
        /** The running-turn marker each settle left, in order. */
        val evidences = mutableListOf<Map<String, String>>()
        var settledBox: Draft? = null
        var claimRows = emptyList<JSONObject>()
        var nowMs = System.currentTimeMillis()
        override suspend fun load(scope: Scope) = saved
        override suspend fun receipt(scope: Scope) = claim
        override suspend fun claim(send: PendingSend, rows: List<JSONObject>): QueueClaim? {
            if (claim != null) return null
            claimRows = rows
            settledBox?.let { saved = it; return QueueClaim(it, ready = false) }
            val head = nextOutboxToSend(saved, nowMs)?.takeIf { send.matches(it) && it.state == "queued" } ?: return null
            saved = saved.copy(queued = saved.queued.map {
                if (it.id == head.id && it.submissionId == head.submissionId) it.copy(state = "sending") else it
            })
            claim = send.encode()
            return QueueClaim(saved, ready = true)
        }
        override suspend fun canonical(send: PendingSend, expected: String): Boolean {
            if (claim != expected) return false
            claim = send.encode()
            return true
        }
        override suspend fun settle(send: PendingSend, expected: String, next: PendingSend?, evidence: Map<String, String>,
            change: (QueuedMessage) -> QueuedMessage?): Draft? {
            if (claim != expected) return null
            evidences += evidence
            // As ProjectionCache.finishQueued does: a send with no box row yet (a replacement carrier) gets one before the change runs.
            val rows = if (!send.queued && saved.queued.none { it.id == send.id }) saved.queued +
                QueuedMessage(send.draft.text, send.draft.attachments, send.model, send.provider, id = send.id,
                    createdAt = send.createdAt, submissionId = send.submissionId, afterRowId = send.afterRowId, sentAt = send.sentAt, wire = send.draft.wire)
            else saved.queued
            saved = saved.copy(queued = rows.mapNotNull { if (send.matches(it)) change(it) else it })
            claim = next?.takeIf { saved.queued.any(send::matches) }?.encode()
            kept = next
            return saved
        }
        override suspend fun restoreToDraft(send: PendingSend, expected: String): Draft? {
            if (claim != expected) return null
            saved = saved.copy(queued = saved.queued.filterNot(send::matches)).restoreUnsent(send.draft)
            claim = null
            return saved
        }
        override suspend fun forgetIfEmpty(scope: Scope) { }
        /** The sends whose kept files went from the phone, in order. */
        val released = mutableListOf<String>()
        override suspend fun fileRecord(send: PendingSend): String? = evidences.firstNotNullOfOrNull { it[pendingAttachmentsKind(send.submissionId)] }
        override suspend fun releaseFiles(send: PendingSend) { released += send.submissionId }
    }

    /** Hermes' own answers about one chat, and the two things a start must be able to say. */
    private class Hermes(private val phone: Phone) : OutboxHermes {
        var turn: OutboxTurn = OutboxTurn.Idle
        var storedSession = ""
        var sessionRows: List<JSONObject> = listOf(json("role" to "user", "row_id" to "41"), json("role" to "assistant", "row_id" to "42"))
        var answer: JSONObject = json("status" to "started", "admission_id" to "adm-1", "user_row_id" to "41")
        var failure: Throwable? = null
        /** Whether this Hermes can name a send by its submission id (a native session authority). */
        var namesSends = true
        /** What `/api/mobile/receipts` answers for a claim, or null while it answers nothing this build can settle. */
        var held: JSONObject? = null
        val starts = mutableListOf<PendingSend>()
        /** How many of [starts] were the same request once more. */
        var asks = 0
        /** What happens while the message's files are on their way. */
        var upload: suspend () -> Unit = { }
        /** The claim's state at the moment the request was made: what the phone saved before the bytes left. */
        var claimAtSubmit: String? = null
        /** The uploaded files as Hermes names them, and the ones the claim held when the request was made. */
        var staged = JSONArray()
        var stagedAtSubmit = ""
        override suspend fun canNameSends(scope: Scope): Boolean = namesSends
        override suspend fun idle(scope: Scope): OutboxTurn = turn
        override suspend fun session(scope: Scope): JSONObject =
            json("session_id" to scope.session, "stored_session_id" to storedSession,
                "running" to (turn == OutboxTurn.Running), "messages" to JSONArray(sessionRows))
        override suspend fun admission(scope: Scope, send: PendingSend): JSONObject? = held
        override suspend fun start(send: PendingSend, again: Boolean, beforeSubmit: suspend (Boolean, JSONArray) -> Unit): JSONObject {
            starts += send
            if (again) asks++
            stoppableUpload(send.submissionId) { upload() }
            beforeSubmit(namesSends, staged)
            val saved = phone.claim?.let { runCatching { PendingSend.decode(send.scope, it) }.getOrNull() }
            claimAtSubmit = saved?.state
            stagedAtSubmit = saved?.staged.orEmpty()
            failure?.let { throw it }
            return answer
        }
    }

    private class Fixture(box: Draft) {
        val phone = Phone(box)
        val hermes = Hermes(phone)
        /** The messages the phone said "Sent" for, in order. */
        val told = mutableListOf<String>()
        val drain = OutboxDrain(phone, hermes) { told += it.submissionId }
    }

    private fun fixture(vararg rows: QueuedMessage) = Fixture(Draft(queued = rows.toList()))
    private fun state(fixture: Fixture): String? = fixture.phone.claim?.let { runCatching { PendingSend.decode(chat, it).state }.getOrNull() }

    @Test fun aDesktopPauseLeavesThePhonesBackgroundRowWaiting() = runBlocking {
        val wire = NativeOperationsTest.Fixture(canonical = true).apply {
            snapshotOverride = json("session_id" to "stored-a", "stored_session_id" to "stored-a", "running" to false, "queue_held" to true,
                "pending" to JSONArray().put(json("admission_id" to "desktop-1", "input_id" to "desktop-1", "status" to "queued")),
                "prompts" to JSONArray(), "info" to json("profile_name" to "default"))
        }
        val scope = wire.client.scope.session("stored-a")
        val phone = Phone(Draft(queued = listOf(words)))
        try {
            assertEquals(OutboxPass.Waiting, OutboxDrain(phone, BeaconOutboxHermes(wire.client)).sendNext(scope))
            assertEquals(listOf(words), phone.saved.queued)
            assertNull(phone.claim)
            assertFalse(wire.methods.any { it == "prompt.submit" || it == "prompt.resume_queue" })
        } finally { wire.client.closeNative() }
    }

    @Test fun aQueuedTextRowGoesOnceUnderItsSubmissionId() = runBlocking {
        val fixture = fixture(words)
        assertEquals(OutboxPass.Sent, fixture.drain.sendNext(chat))
        assertEquals(1, fixture.hermes.starts.size)
        val send = fixture.hermes.starts.single()
        assertEquals("sub-1", send.submissionId)
        val body = outboxJobBody(send)
        assertEquals("the row's own submission id names the request", "sub-1", body.getString("client_request_id"))
        assertEquals(chat.session, body.getString("session_id"))
        assertEquals("On my way", body.getString("message"))
        assertFalse("a first send is no resubmit", body.has("resubmit"))
        assertTrue("the row is Hermes' now, not the box's", fixture.phone.saved.queued.none { it.state == "queued" || it.state == "sending" })
        assertNull("its receipt is settled", fixture.phone.claim)
        assertEquals("308/255: a started phone turn stays indexed for its own Working notice",
            listOf(mapOf(RUNNING_TURN_KIND to "sub-1")), fixture.phone.evidences)
        assertEquals("a second pass sends nothing more", OutboxPass.Stop, fixture.drain.sendNext(chat))
        assertEquals(1, fixture.hermes.starts.size)
    }

    @Test fun aHeldRowStaysPut() = runBlocking {
        val held = words.copy(held = "Stopped. Send it when you are ready.")
        val fixture = fixture(held)
        assertEquals(OutboxPass.Stop, fixture.drain.sendNext(chat))
        assertTrue(fixture.hermes.starts.isEmpty())
        assertEquals("its hold is the owner's to release", held, fixture.phone.saved.queued.single())
    }

    @Test fun aSavedTurnIsNeverPostedAgainFromAnOldBox() = runBlocking {
        val fixture = fixture(words)
        val row = json("role" to "user", "row_id" to 41, "display_metadata" to json("submission_id" to words.submissionId))
        fixture.hermes.sessionRows = listOf(row)
        fixture.hermes.storedSession = "20261215_090100_def456"
        fixture.phone.settledBox = Draft(queued = listOf(words.copy(state = "sent", rowId = "41")))
        assertEquals(OutboxPass.Sent, fixture.drain.sendNext(chat))
        assertEquals(listOf(row), fixture.phone.claimRows)
        assertEquals(OutboxPass.Stop, fixture.drain.sendNext(chat))
        assertTrue("the stamped turn is already in Hermes", fixture.hermes.starts.isEmpty())
        assertTrue(fixture.phone.saved.queued.none { it.state == "queued" })
    }

    @Test fun aQueuedCommandKeepsItsExpandedRequestBody() = runBlocking {
        val expanded = "Synthetic expanded command"
        val fixture = fixture(words.copy(text = "/example", wire = expanded))
        assertEquals(OutboxPass.Sent, fixture.drain.sendNext(chat))
        val send = fixture.hermes.starts.single()
        assertEquals(words.submissionId, outboxJobBody(send).getString("client_request_id"))
        assertEquals(expanded, outboxJobBody(send).getString("message"))
    }

    @Test fun aRowSentWhileTheBeaconChatWasOpeningGoesOnceHeLeft() = runBlocking {
        val reopen = words.copy(held = BEACON_REOPEN_HOLD, outcome = OFFLINE_OUTCOME)
        val fixture = fixture(reopen)
        assertEquals(OutboxPass.Sent, fixture.drain.sendNext(chat))
        assertEquals(listOf(reopen.submissionId), fixture.hermes.starts.map { it.submissionId })
    }

    /** Audit 158: the wait for the opening chat is no hold of its own, so the failed turn's hold still counts. */
    @Test fun aRowSentWhileTheBeaconChatWasOpeningWaitsBehindAFailedTurnAsAnyOther() = runBlocking {
        val endedAt = System.currentTimeMillis() - 60_000
        val fixture = fixture(words.copy(held = BEACON_REOPEN_HOLD, outcome = OFFLINE_OUTCOME, createdAt = endedAt - 30_000))
        fixture.hermes.sessionRows = listOf(json("role" to "user", "row_id" to "39"), failedReply(endedAt))
        assertEquals(OutboxPass.Stop, fixture.drain.sendNext(chat))
        assertTrue(fixture.hermes.starts.isEmpty())
    }

    /** Audit 158: claimed after he left and cut before its write (he came back while its photo went up), it waits as any other message, not for another opening. */
    @Test fun aClaimedRowNoLongerWaitsForTheBeaconChatToOpen() = runBlocking {
        val store = dev.hermes.android.data.InMemoryProjectionCache()
        val row = words.copy(held = BEACON_REOPEN_HOLD, outcome = OFFLINE_OUTCOME)
        store.cache.changeBox(chat) { Draft(queued = listOf(row)) }
        val send = PendingSend.create(chat, Draft(row.text), row)
        assertTrue(requireNotNull(store.cache.claimQueued(send, closed = true)).ready)
        val back = requireNotNull(store.cache.finishQueued(send, send.encode()) { it.copy(state = "queued") }).queued.single()
        assertEquals("queued" to "", back.state to back.held)
    }

    @Test fun aMessageWithAFileGoesOnceAndSaysSent() = runBlocking {
        val fixture = fixture(words.copy(attachments = listOf(file)))
        fixture.hermes.staged = JSONArray().put(json("name" to "Synthetic report.pdf", "staged" to "file-1"))
        assertEquals("he left Beacon and it goes", OutboxPass.Sent, fixture.drain.sendNext(chat))
        val send = fixture.hermes.starts.single()
        assertEquals("sub-1", send.submissionId)
        assertEquals("Synthetic report.pdf", outboxJobBody(send).getJSONArray("attachments").getJSONObject(0).getString("name"))
        assertEquals("a lost answer asks again with the same uploaded files", fixture.hermes.staged.toString(), fixture.hermes.stagedAtSubmit)
        val record = fixture.phone.evidences.single()["attachments:41"]
        assertEquals("the message keeps its file in the chat", "Synthetic report.pdf",
            JSONObject(requireNotNull(record)).getJSONArray("attachments").getJSONObject(0).getString("name"))
        assertEquals("the phone's own copy goes", listOf("sub-1"), fixture.phone.released)
        assertEquals("a second pass sends nothing more", OutboxPass.Stop, fixture.drain.sendNext(chat))
        assertEquals(1, fixture.hermes.starts.size)
        assertEquals("one quiet Sent", listOf("sub-1"), fixture.told)
    }

    @Test fun aTextMessageSaysNothing() = runBlocking {
        val fixture = fixture(words)
        assertEquals(OutboxPass.Sent, fixture.drain.sendNext(chat))
        assertTrue(fixture.told.isEmpty())
    }

    @Test fun aFileThatDidNotGoSaysNothingAndStaysOnThePhone() = runBlocking {
        val withFile = words.copy(attachments = listOf(file))
        val offline = fixture(withFile).also { it.hermes.failure = ConnectException("The link went") }
        assertEquals(OutboxPass.Waiting, offline.drain.sendNext(chat))
        val cancelled = fixture(withFile).also { it.hermes.answer = json("status" to "terminal", "outcome" to "cancelled", "admission_id" to "adm-1") }
        assertEquals(OutboxPass.Sent, cancelled.drain.sendNext(chat))
        for (fixture in listOf(offline, cancelled)) {
            assertTrue(fixture.told.isEmpty())
            assertTrue(fixture.phone.released.isEmpty())
            assertEquals("the row keeps its file", listOf(file), fixture.phone.saved.queued.single().attachments)
        }
    }

    @Test fun aQueuedAdmissionKeepsItsFileUntilHermesSavesIt() = runBlocking {
        val fixture = fixture(words.copy(attachments = listOf(file))).also { it.hermes.answer = json("status" to "queued", "admission_id" to "adm-1") }
        assertEquals(OutboxPass.Sent, fixture.drain.sendNext(chat))
        assertTrue("it can still be cancelled", fixture.phone.released.isEmpty())
        val first = fixture.phone.evidences.single().getValue(pendingAttachmentsKind("sub-1"))
        fixture.hermes.held = json("status" to "terminal", "outcome" to "completed", "admission_id" to "adm-1", "user_row_id" to "43")
        assertEquals(OutboxPass.Sent, fixture.drain.sendNext(chat))
        assertEquals("the saved row gets the record its first answer left", first, fixture.phone.evidences.last()["attachments:43"])
        assertEquals(listOf("sub-1"), fixture.phone.released)
        assertEquals("said once, not again when it settles", listOf("sub-1"), fixture.told)
    }

    @Test fun aSendWithAFileThatAndroidCutOffGoesFromTheJob() = runBlocking {
        val direct = PendingSend.create(chat, Draft("On my way", attachments = listOf(file))).copy(state = SEND_PREPARING)
        val fixture = fixture().also { it.phone.claim = direct.encode() }
        assertEquals("nothing reached Hermes, so the message waits in the box", OutboxPass.Sent, fixture.drain.sendNext(chat))
        assertEquals(OutboxPass.Sent, fixture.drain.sendNext(chat))
        assertEquals(listOf(direct.submissionId), fixture.hermes.starts.map(PendingSend::submissionId))
        assertEquals(listOf(file.toString()), fixture.hermes.starts.single().draft.attachments.map(JSONObject::toString))
        assertEquals(listOf(direct.submissionId), fixture.told)
    }

    // The job's run is what keeps Android from freezing Beacon's own upload after he leaves.
    @Test fun theJobStaysWhileTheAppsOwnSendIsOnItsWay() = runBlocking {
        assertTrue(dev.hermes.android.sendsBeforeWrite.add("sub-upload"))
        try { assertNull("the upload still runs", withTimeoutOrNull(600) { awaitAppSends() }) }
        finally { dev.hermes.android.sendsBeforeWrite -= "sub-upload" }
        assertNotNull(withTimeoutOrNull(5_000) { awaitAppSends() })
        assertTrue("a file needs minutes on a slow link, and Android ends a job at ten", OUTBOX_JOB_BUDGET_MILLIS in 5 * 60_000L until 10 * 60_000L)
    }

    /** 494: Stop's one save takes the claim and the row, so the job finds only what waited behind. */
    @Test fun aSendHeStoppedIsNeverPostedAndTheNextOneGoes() = runBlocking {
        val direct = PendingSend.create(chat, Draft("On my way", attachments = listOf(file))).copy(state = SEND_PREPARING)
        val behind = words.copy(id = "row-2", submissionId = "sub-2", createdAt = 2_000L)
        val fixture = fixture(behind).also { it.phone.claim = direct.encode() }
        assertNotNull(fixture.phone.restoreToDraft(direct, direct.encode()))
        repeat(2) { fixture.drain.sendNext(chat) }
        assertEquals(listOf("sub-2"), fixture.hermes.starts.map(PendingSend::submissionId))
        assertEquals("On my way", fixture.phone.saved.text)
        assertEquals(listOf(file.toString()), fixture.phone.saved.attachments.map(JSONObject::toString))
    }

    /** 494: he opens the chat while the job uploads its file and taps Stop: the upload ends, nothing is posted, and the job goes on. */
    @Test fun stopEndsTheUploadOfTheJobAndNothingIsPosted() = runBlocking {
        val fixture = fixture(words.copy(attachments = listOf(file)))
        fixture.hermes.upload = {
            val raw = requireNotNull(fixture.phone.claim)
            fixture.phone.restoreToDraft(PendingSend.decode(chat, raw), raw)
            endUpload("sub-1")
            awaitCancellation()
        }
        assertEquals(OutboxPass.Stop, withTimeoutOrNull(5_000) { fixture.drain.sendNext(chat) })
        assertNull("never posted", fixture.hermes.claimAtSubmit)
        assertNull(fixture.phone.claim)
        assertTrue(fixture.phone.saved.queued.isEmpty())
        assertEquals("On my way", fixture.phone.saved.text)
        assertEquals(1, fixture.phone.saved.attachments.size)
        assertNotNull("nothing is held on its way", withTimeoutOrNull(5_000) { awaitAppSends() })
        assertEquals(OutboxPass.Stop, fixture.drain.sendNext(chat))
        assertEquals("tried once", 1, fixture.hermes.starts.size)
    }

    @Test fun anUploadStoppedBeforeItBeganDoesNotRun() = runBlocking {
        endUpload("sub-early")
        val ended = runCatching { withTimeoutOrNull(5_000) { stoppableUpload<Unit>("sub-early") { awaitCancellation() } } }
        assertTrue("ended: $ended", ended.exceptionOrNull() is NativeTurnNotSent)
    }

    @Test fun aTextRowBehindTheBoxsFileRowWaitsItsTurn() = runBlocking {
        val fileRow = words.copy(attachments = listOf(file), createdAt = 1_000L)
        val wordsBehind = words.copy(id = "row-2", submissionId = "sub-2", createdAt = 2_000L)
        val fixture = fixture(fileRow, wordsBehind)
        assertEquals(OutboxPass.Sent, fixture.drain.sendNext(chat))
        assertEquals("the file's message goes first", listOf("sub-1"), fixture.hermes.starts.map(PendingSend::submissionId))
        assertEquals(OutboxPass.Sent, fixture.drain.sendNext(chat))
        assertEquals(listOf("sub-1", "sub-2"), fixture.hermes.starts.map(PendingSend::submissionId))
    }

    @Test fun aRetryOfADeletedChatWaitsForTheOwner() = runBlocking {
        val retry = words.copy(deletedRetryChat = "gone-chat", deletedRetryAdmission = "adm-9")
        val fixture = fixture(retry)
        assertEquals(OutboxPass.Stop, fixture.drain.sendNext(chat))
        assertTrue(fixture.hermes.starts.isEmpty())
        assertEquals(retry, fixture.phone.saved.queued.single())
    }

    // REVIEW-LIVE-CHAT-S2 1: the claim says the request may have left before it does, which is what keeps a lost answer from sending again.
    @Test fun theClaimSaysTheRequestMayHaveLeftBeforeItDoes() = runBlocking {
        val fixture = fixture(words)
        assertEquals(OutboxPass.Sent, fixture.drain.sendNext(chat))
        assertEquals("canonical", fixture.hermes.claimAtSubmit)
        assertNotEquals("never the pre-write claim while the request is out", "preparing", fixture.hermes.claimAtSubmit)
    }

    // REVIEW-LIVE-CHAT-S2 1 (a): a connect failure is proof the request never left, so the words are the box's again under the same id.
    @Test fun aConnectFailurePutsTheWordsBackForTheNextTry() = runBlocking {
        val fixture = fixture(words).also { it.hermes.failure = ConnectException("The link went") }
        assertEquals(OutboxPass.Waiting, fixture.drain.sendNext(chat))
        val back = fixture.phone.saved.queued.single()
        assertEquals("queued", back.state)
        assertEquals("sub-1", back.submissionId)
        assertEquals("it waits for Hermes in the owner's words", OFFLINE_OUTCOME, back.outcome)
        assertNull("its claim is released for the same request", fixture.phone.claim)
        // The same row goes again under the same submission id, so Hermes answers the copy it already holds instead of admitting a second one.
        fixture.hermes.failure = null
        assertEquals(OutboxPass.Sent, fixture.drain.sendNext(chat))
        assertEquals(listOf("sub-1", "sub-1"), fixture.hermes.starts.map(PendingSend::submissionId))
    }

    // REVIEW-LIVE-CHAT-S2 1 (b): a read timeout is no proof the request never left, so the claim stands and the app settles it from the receipt.
    @Test fun aReadTimeoutKeepsTheClaimForTheApp() = runBlocking {
        val fixture = fixture(words).also { it.hermes.failure = SocketTimeoutException("Read timed out") }
        assertEquals(OutboxPass.Waiting, fixture.drain.sendNext(chat))
        assertEquals("canonical", state(fixture))
        assertEquals("the row is still the claim's, not a waiting message", "sending", fixture.phone.saved.queued.single().state)
        assertEquals("a second ask that also fails keeps Android's backoff", OutboxPass.Waiting, fixture.drain.sendNext(chat))
        assertEquals("the claim stands", "canonical", state(fixture))
        assertEquals(1, fixture.hermes.starts.size)
    }

    // REVIEW-LIVE-CHAT-S2 1 (c): an answer the phone cannot read leaves the admission with Hermes, and the claim that names it stands.
    @Test fun anAnswerThePhoneCannotReadKeepsItsClaim() = runBlocking {
        val fixture = fixture(words).also { it.hermes.answer = json("status" to "unknown") }
        assertEquals(OutboxPass.Waiting, fixture.drain.sendNext(chat))
        assertEquals("it was tried once", 1, fixture.hermes.starts.size)
        assertEquals("the claim keeps the submission id the app settles it under", "canonical", state(fixture))
        assertEquals("sending", fixture.phone.saved.queued.single().state)
        assertEquals("and nothing sends it again while the claim stands", OutboxPass.Waiting, fixture.drain.sendNext(chat))
        assertEquals(1, fixture.hermes.starts.size)
    }

    // REVIEW-LIVE-CHAT-S2 6: a prompt Hermes refused says so and is never posted again by the phone.
    @Test fun aRefusedPromptIsSettledAndNotTriedAgain() = runBlocking {
        val fixture = fixture(words).also { it.hermes.failure = NativePromptRefused() }
        assertEquals("the refusal settled the row, so the chat's next row may go", OutboxPass.Sent, fixture.drain.sendNext(chat))
        val refused = fixture.phone.saved.queued.single()
        assertEquals("settled", refused.state)
        assertEquals("cancelled", refused.outcome)
        assertNull("nothing is left for the app to ask about", fixture.phone.claim)
        assertEquals("and it is never posted again", OutboxPass.Stop, fixture.drain.sendNext(chat))
        assertEquals(1, fixture.hermes.starts.size)
    }

    @Test fun aSessionReadOnlyRefusalRestoresTheWordsAndStopsWithoutAnUnknownClaim() = runBlocking {
        val fixture = fixture(words).also { it.hermes.failure = NativeRefusal(4001, "session_read_only", "session_id") }
        assertEquals(OutboxPass.Stop, fixture.drain.sendNext(chat))
        assertEquals("On my way", fixture.phone.saved.text)
        assertTrue("the read-only row left the box", fixture.phone.saved.queued.isEmpty())
        assertNull("no uncertain claim stays for the app to ask again", fixture.phone.claim)
        assertNull("no keep-for-the-app receipt is left", fixture.phone.kept)
        assertEquals("and it is never posted again", OutboxPass.Stop, fixture.drain.sendNext(chat))
        assertEquals(1, fixture.hermes.starts.size)
    }

    // REVIEW-LIVE-CHAT-S2 2: the chat on screen has the app's own drain, on the same claim.
    @Test fun aChatOnScreenWaitsForItsOwnDrain() = runBlocking {
        val fixture = fixture(words)
        ShownChat.scope = chat
        try {
            assertEquals(OutboxPass.Stop, fixture.drain.sendNext(chat))
            assertTrue("the open chat's own drain sends it", fixture.hermes.starts.isEmpty())
            assertEquals("queued", fixture.phone.saved.queued.single().state)
        } finally { ShownChat.scope = null }
        assertEquals("with the screen gone the box is the job's again", OutboxPass.Sent, fixture.drain.sendNext(chat))
        assertEquals(1, fixture.hermes.starts.size)
    }

    // REVIEW-LIVE-CHAT-S2 2 (i), Root's choice: a row queued behind a turn waits for that turn, on the job's own backoff, and goes after it.
    @Test fun aTurnThatStillRunsHoldsTheRowBehindIt() = runBlocking {
        val fixture = fixture(words).also { it.hermes.turn = OutboxTurn.Running }
        assertEquals(OutboxPass.Waiting, fixture.drain.sendNext(chat))
        assertTrue("nothing goes into a running turn", fixture.hermes.starts.isEmpty())
        assertEquals("queued", fixture.phone.saved.queued.single().state)
        fixture.hermes.turn = OutboxTurn.Idle
        assertEquals(OutboxPass.Sent, fixture.drain.sendNext(chat))
        assertEquals(1, fixture.hermes.starts.size)
    }

    // REVIEW-LIVE-CHAT-S2 2: a chat Hermes no longer holds is the app's (it says "Its chat was deleted" and offers Retry), and it must never end
    // the account's run for the chats beside it in the phone's waiting list.
    @Test fun aChatHermesNoLongerHoldsIsTheAppsAndDoesNotEndTheRun() = runBlocking {
        val fixture = fixture(words).also { it.hermes.turn = OutboxTurn.Gone }
        assertEquals(OutboxPass.Stop, fixture.drain.sendNext(chat))
        assertTrue("nothing is posted into a chat Hermes does not hold", fixture.hermes.starts.isEmpty())
        assertEquals("the row is untouched for the app", words.copy(state = "queued"), fixture.phone.saved.queued.single())
        assertNull(fixture.phone.claim)
    }

    // REVIEW-LIVE-CHAT-S2 2: a read that failed says nothing about the message, so the row waits for the next run rather than for the app.
    @Test fun aTurnThePhoneCannotReadWaitsForTheNextRun() = runBlocking {
        val fixture = fixture(words).also { it.hermes.turn = OutboxTurn.Unknown }
        assertEquals(OutboxPass.Waiting, fixture.drain.sendNext(chat))
        assertTrue(fixture.hermes.starts.isEmpty())
        assertNull("nothing is claimed for a read that did not happen", fixture.phone.claim)
    }

    // REVIEW-LIVE-CHAT-S2 2: a failed turn's hold is the app's line and the owner's Send, so the job leaves its rows where they are.
    @Test fun aFailedTurnKeepsTheHoldForTheOwner() = runBlocking {
        val endedAt = System.currentTimeMillis() - 60_000
        val failed = json("role" to "assistant", "content" to "", "display_kind" to "failed_turn", "timestamp" to endedAt / 1000.0,
            "display_metadata" to json("error_surface" to json("layer" to "provider", "code" to "context_overflow", "retryable" to false)))
        val fixture = fixture(words.copy(createdAt = endedAt - 30_000)).also { it.hermes.sessionRows = listOf(json("role" to "user", "row_id" to "39"), failed) }
        assertEquals(OutboxPass.Stop, fixture.drain.sendNext(chat))
        assertTrue("the app holds what waited behind the failure", fixture.hermes.starts.isEmpty())
        assertEquals("", fixture.phone.saved.queued.single().held)
        assertNull(fixture.phone.claim)
    }

    @Test fun aScheduledRowStillGoesAtItsResetAfterAnUnretryableFailedTurn() = runBlocking {
        val endedAt = System.currentTimeMillis() - 60_000
        val failed = json("role" to "assistant", "content" to "", "display_kind" to "failed_turn", "timestamp" to endedAt / 1000.0,
            "display_metadata" to json("error_surface" to json("layer" to "provider", "code" to "context_overflow", "retryable" to false)))
        val fixture = fixture(words.copy(sendAtMs = 5_000L)).also { it.hermes.sessionRows = listOf(json("role" to "user", "row_id" to "39"), failed) }
        assertEquals(OutboxPass.Waiting, fixture.drain.sendNext(chat, nowMs = 4_999L))
        assertTrue(fixture.hermes.starts.isEmpty())
        assertEquals(OutboxPass.Sent, fixture.drain.sendNext(chat, nowMs = 5_000L))
        assertEquals(listOf("sub-1"), fixture.hermes.starts.map(PendingSend::submissionId))
    }

    @Test fun aFailedTurnAfterCompressionKeepsTheHoldForTheOwner() = runBlocking {
        val endedAt = System.currentTimeMillis() - 60_000
        val fixture = fixture(words.copy(createdAt = endedAt - 30_000))
        fixture.hermes.storedSession = "20261215_090100_def456"
        fixture.hermes.sessionRows = listOf(
            json("role" to "user", "row_id" to "39"),
            json("role" to "assistant", "content" to "", "display_kind" to "failed_turn", "timestamp" to endedAt / 1000.0,
                "display_metadata" to json("error_surface" to json("layer" to "provider", "code" to "context_overflow", "retryable" to false))),
        )
        assertEquals(OutboxPass.Stop, fixture.drain.sendNext(chat))
        assertTrue(fixture.hermes.starts.isEmpty())
        assertNull(fixture.phone.claim)
    }

    // REVIEW-LIVE-CHAT-S2 3: Hermes' answer names no row, so its receipt is all the claim has; the chat's next row goes once that receipt settles.
    @Test fun twoRowsInOneChatGoOneAfterTheOther() = runBlocking {
        val second = QueuedMessage("And the keys", id = "row-2", submissionId = "sub-2", createdAt = 2_000L)
        val fixture = fixture(words, second)
        fixture.hermes.answer = json("status" to "queued", "admission_id" to "adm-1")
        assertEquals(OutboxPass.Sent, fixture.drain.sendNext(chat))
        assertEquals("a queued admission is a phone send not yet started", mapOf(RUNNING_TURN_KIND to "sub-1"), fixture.phone.evidences.single())
        assertEquals("the first row is Hermes' admission", listOf("sub-1"), fixture.hermes.starts.map(PendingSend::submissionId))
        assertEquals("its receipt stands for the app", "admitted", state(fixture))
        // The turn the admission waits for runs: nothing of the chat's next row goes into it.
        fixture.hermes.turn = OutboxTurn.Running
        assertEquals(OutboxPass.Waiting, fixture.drain.sendNext(chat))
        assertEquals(listOf("sub-1"), fixture.hermes.starts.map(PendingSend::submissionId))
        // The turn ended, and Hermes' own receipt says what became of the first row.
        fixture.hermes.turn = OutboxTurn.Idle
        fixture.hermes.held = json("status" to "terminal", "outcome" to "completed", "admission_id" to "adm-1", "user_row_id" to "43")
        assertEquals(OutboxPass.Sent, fixture.drain.sendNext(chat))
        val first = fixture.phone.saved.queued.single { it.id == "row-1" }
        assertEquals("settled", first.state)
        assertEquals("completed", first.outcome)
        assertEquals("43", first.rowId)
        // With it settled, the second row has the box's head to itself and goes under its own submission id.
        assertEquals(OutboxPass.Sent, fixture.drain.sendNext(chat))
        assertEquals(listOf("sub-1", "sub-2"), fixture.hermes.starts.map(PendingSend::submissionId))
        assertEquals("308/255: a terminal settlement clears the marker and the next send sets its own",
            listOf(mapOf(RUNNING_TURN_KIND to "sub-1"), emptyMap<String, String>(), mapOf(RUNNING_TURN_KIND to "sub-2")), fixture.phone.evidences)
        assertTrue("the box holds no waiting message", fixture.phone.saved.queued.none { it.state == "queued" || it.state == "sending" })
    }

    // REVIEW-LIVE-CHAT-S2 7: an account whose boxes wait for nothing costs no client and no Hermes round trip.
    @Test fun anOwnerWhoseBoxWaitsForNothingIsSkipped() = runBlocking {
        val boxes = mapOf(
            "a" to Draft(queued = listOf(words)),
            "b" to Draft(),
            "c" to Draft(queued = listOf(words.copy(held = "Stopped. Send it when you are ready."))),
            "d" to Draft(queued = listOf(words.copy(attachments = listOf(file)))),
        )
        assertEquals("only the chats with a row the job may send", listOf("a", "d"), sendableChats(listOf("a", "b", "c", "d")) { boxes[it] })
        assertEquals("an owner with nothing waiting is skipped before any client", emptyList<String>(),
            sendableChats(listOf("b", "c")) { boxes[it] })
        assertEquals("a chat whose box is not saved yet asks for nothing", emptyList<String>(), sendableChats(listOf("e")) { boxes[it] })
    }

    // REVIEW-LIVE-CHAT-S2-FIX 1: a run killed after its claim leaves the head "sending"; the next run must still reach the chat to settle it.
    @Test fun aChatADeadRunClaimedIsStillTheJobs() = runBlocking {
        val boxes = mapOf("a" to Draft(queued = listOf(words.copy(state = "sending"))))
        val dead = PendingSend.create(chat, Draft("On my way"), words).copy(state = "preparing")
        assertEquals("a claimed head alone is nothing the job may send", emptyList<String>(), sendableChats(listOf("a")) { boxes[it] })
        assertEquals("a dead run's claim is the job's to settle", listOf("a"), sendableChats(listOf("a"), { dead }) { boxes[it] })
        assertTrue(dev.hermes.android.sendsBeforeWrite.add(dead.submissionId))
        try {
            assertEquals("a live writer's claim is theirs", emptyList<String>(), sendableChats(listOf("a"), { dead }) { boxes[it] })
        } finally { dev.hermes.android.sendsBeforeWrite -= dead.submissionId }
        val fixture = fixture(words.copy(state = "sending")).also { it.phone.claim = dead.encode() }
        assertEquals(OutboxPass.Sent, fixture.drain.sendNext(chat))
        assertEquals("and the row goes on the next pass", OutboxPass.Sent, fixture.drain.sendNext(chat))
        assertEquals(listOf("sub-1"), fixture.hermes.starts.map(PendingSend::submissionId))
    }

    @Test fun anAdmissionWithNoRowYetKeepsItsReceiptForTheApp() = runBlocking {
        val fixture = fixture(words).also { it.hermes.answer = json("status" to "started", "admission_id" to "adm-1") }
        assertEquals(OutboxPass.Sent, fixture.drain.sendNext(chat))
        val accepted = fixture.phone.saved.queued.single()
        assertEquals("accepted", accepted.state)
        assertEquals("adm-1", accepted.admissionId)
        val receipt = fixture.phone.kept
        assertTrue("the receipt stays for the app to settle the row", receipt != null && receipt.state == "admitted")
        assertEquals("sub-1", receipt?.submissionId)
        assertEquals("adm-1", receipt?.admissionId)
        assertEquals("an admission with no row yet is still a phone send", mapOf(RUNNING_TURN_KIND to "sub-1"), fixture.phone.evidences.single())
    }

    @Test fun aFinishedTurnLeavesTheBoxSettled() = runBlocking {
        val fixture = fixture(words).also {
            it.hermes.answer = json("status" to "terminal", "outcome" to "completed", "admission_id" to "adm-1", "user_row_id" to "41")
        }
        assertEquals(OutboxPass.Sent, fixture.drain.sendNext(chat))
        val done = fixture.phone.saved.queued.single()
        assertEquals("settled", done.state)
        assertEquals("completed", done.outcome)
        assertEquals("41", done.rowId)
        assertTrue("a terminal answer starts no turn to follow", fixture.phone.evidences.single().isEmpty())
    }

    @Test fun aCancelBeforeAdmissionLeavesTheRowNotSent() = runBlocking {
        val fixture = fixture(words).also {
            it.hermes.answer = json("status" to "terminal", "outcome" to "cancelled", "admission_id" to "adm-1")
        }
        assertEquals(OutboxPass.Sent, fixture.drain.sendNext(chat))
        val notSent = fixture.phone.saved.queued.single()
        assertEquals("settled", notSent.state)
        assertEquals("cancelled", notSent.outcome)
        assertEquals("a cancel names no row, so nothing of it is in the chat", "", notSent.rowId)
        assertEquals("its words are the owner's again", "On my way", notSent.text)
        assertTrue("a cancelled send starts no turn to follow", fixture.phone.evidences.single().isEmpty())
    }

    // A claim an earlier run abandoned before the wire is the box's again, so a phone that died mid-send does not block its chat until the app opens.
    @Test fun anAbandonedClaimBeforeTheWireIsTheBoxsAgain() = runBlocking {
        val fixture = fixture(words.copy(state = "sending"))
        fixture.phone.claim = PendingSend.create(chat, Draft("On my way"), words).copy(state = "preparing").encode()
        assertEquals("the claim held nothing of Hermes, so the row is the box's again", OutboxPass.Sent, fixture.drain.sendNext(chat))
        assertTrue("and it did not go on that pass", fixture.hermes.starts.isEmpty())
        assertEquals("the words go under the same submission id", OutboxPass.Sent, fixture.drain.sendNext(chat))
        assertEquals(listOf("sub-1"), fixture.hermes.starts.map(PendingSend::submissionId))
    }

    // A claim another writer in this process holds is theirs: the job never reads it as a dead writer's.
    @Test fun aClaimALiveWriterHoldsIsLeftAlone() = runBlocking {
        val fixture = fixture(words.copy(state = "sending"))
        val live = PendingSend.create(chat, Draft("On my way"), words).copy(state = "preparing")
        fixture.phone.claim = live.encode()
        assertTrue(dev.hermes.android.sendsBeforeWrite.add(live.submissionId))
        try {
            assertEquals(OutboxPass.Waiting, fixture.drain.sendNext(chat))
            assertTrue(fixture.hermes.starts.isEmpty())
            assertEquals("its claim is untouched", live.encode(), fixture.phone.claim)
        } finally { dev.hermes.android.sendsBeforeWrite -= live.submissionId }
    }

    // Review open question: a 212/313 replacement carrier saved before the rewind must never be sent (or queued) by the phone's outbox.
    @Test fun aReplacementCarrierIsLeftForTheAppAndNeverSentBeforeItsRewindCommits() = runBlocking {
        val carrier = PendingSend.create(chat, Draft("Edited words")).copy(state = SEND_PREPARING,
            replacement = ReplacementRewind(targetRowId = 41, tailRowId = 42, editing = true))
        val fixture = fixture().also { it.phone.claim = carrier.encode() }
        assertEquals("the job leaves the replacement to the app's recoverReplacement", OutboxPass.Stop, fixture.drain.sendNext(chat))
        assertTrue("the replacement is never posted as a plain message", fixture.hermes.starts.isEmpty())
        assertEquals("the carrier stays saved for the app", carrier.encode(), fixture.phone.claim)
        assertTrue("and it is not turned into a queued message", fixture.phone.saved.queued.isEmpty())
        assertEquals("the job does not even wake for a replacement-only box", emptyList<String>(),
            sendableChats(listOf("a"), { carrier }) { Draft() })
    }

    // REVIEW-LIVE-CHAT-S2 1: the app's own refusal at the boundary (a Hermes that cannot name a send) hands the row back instead of posting it.
    @Test fun aHermesThatCannotNameASendIsTheApps() = runBlocking {
        var uploads = 0
        val fixture = fixture(words).also {
            it.hermes.namesSends = false
            it.hermes.upload = { uploads++ }
        }
        assertEquals(OutboxPass.Stop, fixture.drain.sendNext(chat))
        assertTrue("the job hands the row back before starting or uploading it", fixture.hermes.starts.isEmpty())
        assertEquals("the job never uploads before the app claims the row", 0, uploads)
        assertEquals("queued", fixture.phone.saved.queued.single().state)
        assertNull("the claim is released for the app's own drain", fixture.phone.claim)
    }

    @Test fun aFailureTheRowDoesNotCauseIsNoRefusal() = runBlocking {
        val fixture = fixture(words).also { it.hermes.failure = IOException("Connection reset") }
        assertEquals(OutboxPass.Waiting, fixture.drain.sendNext(chat))
        assertEquals("canonical", state(fixture))
        assertNotEquals("a reset says nothing about the message itself", "settled", fixture.phone.saved.queued.single().state)
    }

    @Test fun aSendAtRowWaitsForItsResetThenGoesOnceUnderItsSubmissionId() = runBlocking {
        val scheduled = words.copy(sendAtMs = 5_000L)
        val fixture = fixture(scheduled)
        assertEquals(OutboxPass.Waiting, fixture.drain.sendNext(chat, nowMs = 4_999L))
        assertTrue("nothing goes before the reset", fixture.hermes.starts.isEmpty())
        assertEquals("queued", fixture.phone.saved.queued.single().state)
        assertEquals(OutboxPass.Sent, fixture.drain.sendNext(chat, nowMs = 5_000L))
        assertEquals(listOf("sub-1"), fixture.hermes.starts.map(PendingSend::submissionId))
        assertEquals(OutboxPass.Stop, fixture.drain.sendNext(chat, nowMs = 5_000L))
        assertEquals(1, fixture.hermes.starts.size)
    }

    @Test fun aFutureSendAtRowKeepsItsChatInTheJobsListUntilItsReset() = runBlocking {
        val scheduled = Draft(queued = listOf(words.copy(sendAtMs = 5_000L)))
        assertEquals("waiting and due chats both keep the job awake", listOf("a"),
            sendableChats(listOf("a"), nowMs = 4_999L) { scheduled })
        assertEquals(listOf("a"), sendableChats(listOf("a"), nowMs = 5_000L) { scheduled })
    }

    @Test fun anImmediateRowElsewhereArmsTheSendAtResetInsteadOfABackoffRetry() = runBlocking {
        val chatA = chat.copy(session = "20261215_090000_chat_a")
        val chatB = chat.copy(session = "20261215_090000_chat_b")
        val scheduled = fixture(words.copy(sendAtMs = 5_000L))
        val immediate = fixture(words.copy(id = "row-2", submissionId = "sub-2"))
        val pass = outboxRunChats(
            chats = listOf(chatA.session, chatB.session),
            chatScope = { if (it == chatA.session) chatA else chatB },
            drainFor = { if (it == chatA) scheduled.drain else immediate.drain },
            boxFor = { if (it == chatA) scheduled.phone else immediate.phone },
            nowMs = 4_000L,
        )
        assertEquals(listOf("sub-2"), immediate.hermes.starts.map(PendingSend::submissionId))
        assertTrue("the scheduled prompt is not sent before its reset", scheduled.hermes.starts.isEmpty())
        assertFalse("a Send at wait is not a backoff retry", pass.retry)
        val wake = outboxJobWake(pass, nowMs = 4_000L)
        assertFalse(wake.retry)
        assertEquals("the job wakes at chat A's reset delta, not a backoff retry", 1_000L, wake.minimumLatencyMs ?: 0L)
    }

    @Test fun aReconnectDuringARetryingDrainSchedulesOneImmediateWake() {
        val runs = OutboxRuns()
        val jobs = mutableListOf<Long>()
        runs.begin()
        repeat(2) { runs.reconnected({ 0L }) { jobs += it } }
        assertTrue("the active drain was not replaced", jobs.isEmpty())
        runs.end(OutboxJobWake(retry = true)) { jobs += it }
        assertEquals("the finishing drain must queue the wake", listOf(0L), jobs)
        runs.reconnected({ 0L }) { jobs += it }
        assertEquals(listOf(0L), jobs)
        jobs.clear()
        runs.begin()
        runs.end(OutboxJobWake(retry = true)) { jobs += it }
        assertTrue("the prior recovery must not wake the next drain again", jobs.isEmpty())
    }

    @Test fun aRowArmedWhileARunIsActiveAlwaysGetsAJob() {
        val runs = OutboxRuns()
        val jobs = mutableListOf<Long>()
        // Android lists the job that runs, or that has just ended, as pending without a delay.
        fun arm() = runs.ask(0L, { 0L }, { it <= 0L }) { jobs += it }
        fun end(wake: OutboxJobWake) = runs.end(wake) { jobs += it }
        runs.begin(); arm()
        assertTrue("the run is not cut off", runs.active && jobs.isEmpty())
        end(OutboxJobWake(retry = false))
        assertEquals("armed during the run: the job starts again", listOf(0L), jobs)
        arm()
        assertEquals("that job takes the next row too", listOf(0L), jobs)
        jobs.clear(); runs.begin(); end(OutboxJobWake(retry = false))
        assertTrue("nothing was armed", jobs.isEmpty())
        arm(); arm()
        assertEquals("armed while Android still lists the ended run", listOf(0L), jobs)
        jobs.clear(); runs.begin(); arm(); end(OutboxJobWake(retry = false, minimumLatencyMs = 3_600_000L))
        assertEquals("a far reset does not hold the row", listOf(0L), jobs)
        jobs.clear(); runs.begin(); arm(); end(OutboxJobWake(retry = true))
        assertTrue("Android's own backoff runs it again", jobs.isEmpty())
        runs.begin(); end(OutboxJobWake(retry = false, minimumLatencyMs = 3_600_000L))
        assertEquals("an earlier run's flag is gone", listOf(3_600_000L), jobs)
    }

    @Test fun aBoxOfTheProfileHeLeftGoesOnlyToThatProfile() {
        val left = chat.copy(session = "", profile = "work")
        val here = left.copy(profile = "home")
        assertEquals("he switched to another profile", true, outboxOwnerSends(left, left, listOf("home", "work"), selected = "home"))
        assertEquals("the one he is in, on a Hermes without a list", true, outboxOwnerSends(left, left, emptyList(), selected = "work"))
        assertEquals("deleted or renamed: forgotten", false, outboxOwnerSends(left, here, listOf("home", "planner"), selected = "home"))
        assertNull("the list could not be read: nothing goes, and it is asked again", outboxOwnerSends(left, left, emptyList(), selected = "home"))
        assertNull("never into another profile", outboxOwnerSends(left, here, listOf("home", "work"), selected = "home"))
        assertNull("never as another account", outboxOwnerSends(left, left.copy(owner = "owner-2"), listOf("home", "work"), selected = "home"))
    }

    /** Until this release's audit the scheduled message was the head, and everything after it waited for the reset in silence. */
    @Test fun aLaterMessageGoesBeforeTheResetAndTheScheduledOneAtIt() = runBlocking {
        val scheduled = words.copy(sendAtMs = 5_000L)
        val later = words.copy(id = "row-2", submissionId = "sub-2", createdAt = 2_000L)
        val fixture = fixture(scheduled, later).also { it.phone.nowMs = 4_000L }
        suspend fun pass(at: Long) = outboxRunChats(listOf(chat.session), { chat }, { fixture.drain }, { fixture.phone }, nowMs = at)
        fixture.hermes.turn = OutboxTurn.Running
        assertTrue("a message behind a running reply is asked about again, not left until the reset", pass(4_000L).retry)
        fixture.hermes.turn = OutboxTurn.Idle
        assertEquals(OutboxPassResult(earliestSendAtMs = 5_000L), pass(4_000L))
        assertEquals(listOf("sub-2"), fixture.hermes.starts.map(PendingSend::submissionId))
        assertEquals("the scheduled one keeps its place", scheduled, fixture.phone.saved.queued.single { it.id == "row-1" })
        fixture.phone.nowMs = 5_000L
        assertEquals(OutboxPassResult(), pass(5_000L))
        assertEquals(listOf("sub-2", "sub-1"), fixture.hermes.starts.map(PendingSend::submissionId))
    }

    @Test fun twoScheduledMessagesGoEachAtItsTimeAndTheOneBehindThemAtOnce() = runBlocking {
        val fixture = fixture(words.copy(sendAtMs = 5_000L), words.copy(id = "row-2", submissionId = "sub-2", createdAt = 2_000L, sendAtMs = 6_000L),
            words.copy(id = "row-3", submissionId = "sub-3", createdAt = 3_000L))
        suspend fun wakeAfter(at: Long): OutboxJobWake {
            fixture.phone.nowMs = at
            return outboxJobWake(outboxRunChats(listOf(chat.session), { chat }, { fixture.drain }, { fixture.phone }, nowMs = at), nowMs = at)
        }
        fun gone() = fixture.hermes.starts.map(PendingSend::submissionId)
        assertEquals("the job wakes at the first time", OutboxJobWake(retry = false, minimumLatencyMs = 1_000L), wakeAfter(4_000L))
        assertEquals(listOf("sub-3"), gone())
        assertEquals("and then at the second", OutboxJobWake(retry = false, minimumLatencyMs = 1_000L), wakeAfter(5_000L))
        assertEquals(listOf("sub-3", "sub-1"), gone())
        assertEquals(OutboxJobWake(retry = false), wakeAfter(6_000L))
        assertEquals(listOf("sub-3", "sub-1", "sub-2"), gone())
    }

    @Test fun aMessageCutOffOnItsWayDoesNotWaitForAnotherOnesReset() = runBlocking {
        val scheduled = words.copy(sendAtMs = 5_000L)
        val fixture = fixture(scheduled, words.copy(id = "row-2", submissionId = "sub-2", createdAt = 2_000L)).also { it.phone.nowMs = 4_000L }
        fixture.hermes.failure = SocketTimeoutException("Read timed out")
        suspend fun pass() = outboxRunChats(listOf(chat.session), { chat }, { fixture.drain }, { fixture.phone }, nowMs = 4_000L)
        assertEquals("its answer was lost: Hermes is asked soon, not at the reset", OutboxPassResult(retry = true), pass())
        assertEquals("sending", fixture.phone.saved.queued.single { it.id == "row-2" }.state)
        assertEquals("the chat stays the job's, also without a claim it may settle", listOf("a"), sendableChats(listOf("a"), nowMs = 4_000L) { fixture.phone.saved })
        fixture.hermes.held = json("status" to "terminal", "outcome" to "completed", "admission_id" to "adm-2", "user_row_id" to "43")
        assertEquals("settled, and the job wakes for the scheduled one", OutboxPassResult(earliestSendAtMs = 5_000L), pass())
        assertEquals("settled", fixture.phone.saved.queued.single { it.id == "row-2" }.state)
        assertEquals("nothing went twice", listOf("sub-2"), fixture.hermes.starts.map(PendingSend::submissionId))
        assertEquals(scheduled, fixture.phone.saved.queued.single { it.id == "row-1" })
    }

    @Test fun aScheduledMessagePassesOneTheUsageLimitHolds() = runBlocking {
        val held = words.copy(held = "Usage limit reached")
        val scheduled = words.copy(id = "row-2", submissionId = "sub-2", createdAt = 2_000L, sendAtMs = 5_000L)
        val fixture = fixture(held, scheduled)
        suspend fun pass(now: Long): OutboxPassResult { fixture.phone.nowMs = now; return outboxRunChats(listOf(chat.session), { chat }, { fixture.drain }, { fixture.phone }, nowMs = now) }
        assertEquals(OutboxPassResult(earliestSendAtMs = 5_000L), pass(4_999L))
        assertTrue(fixture.hermes.starts.isEmpty())
        assertEquals(OutboxPassResult(), pass(5_000L))
        assertEquals("only the scheduled one goes", listOf("sub-2"), fixture.hermes.starts.map(PendingSend::submissionId))
        assertEquals("the held one waits for him", held, fixture.phone.saved.queued.single { it.id == "row-1" })
    }

    private fun failedReply(atMs: Long) = json("role" to "assistant", "content" to "", "display_kind" to "failed_turn", "timestamp" to atMs / 1000.0,
        "display_metadata" to json("error_surface" to json("layer" to "provider", "code" to "context_overflow", "retryable" to false)))

    /** He sends a photo beside a scheduled message and Android ends Beacon during the upload: it goes at once, also after a reply that failed before it, never past one that failed since. */
    @Test fun aSendWithAFileThatAndroidCutOffWaitsForNoScheduledOne() = runBlocking {
        val now = System.currentTimeMillis()
        val scheduled = words.copy(createdAt = now - 1_000L, sendAtMs = now + 3_600_000L)
        for (failedAt in listOf(null, now - 60_000L, now + 60_000L)) {
            val direct = PendingSend.create(chat, Draft("A photo", attachments = listOf(file))).copy(state = SEND_PREPARING, createdAt = now)
            val fixture = fixture(scheduled).also { it.phone.claim = direct.encode(); it.phone.nowMs = now }
            if (failedAt != null) fixture.hermes.sessionRows = listOf(json("role" to "user", "row_id" to "39"), failedReply(failedAt))
            val pass = outboxRunChats(listOf(chat.session), { chat }, { fixture.drain }, { fixture.phone }, nowMs = now)
            assertEquals("the job still wakes for the scheduled one ($failedAt)", OutboxPassResult(earliestSendAtMs = scheduled.sendAtMs), pass)
            assertEquals("failed at $failedAt", if (failedAt == now + 60_000L) emptyList() else listOf(direct.submissionId), fixture.hermes.starts.map(PendingSend::submissionId))
            assertEquals(scheduled, fixture.phone.saved.queued.single { it.id == scheduled.id })
            assertEquals("its words and file are kept once", 1, fixture.phone.saved.queued.count { it.id == direct.id && it.attachments.size == 1 })
            assertNull(fixture.phone.claim)
        }
    }

    @Test fun aFailedTurnThatHoldsTheLaterMessageStillWakesTheJobAtTheReset() = runBlocking {
        val fixture = fixture(words.copy(sendAtMs = 5_000L), words.copy(id = "row-2", submissionId = "sub-2", createdAt = 2_000L))
        fixture.hermes.sessionRows = listOf(json("role" to "user", "row_id" to "39"), failedReply(System.currentTimeMillis()))
        assertEquals(OutboxPassResult(earliestSendAtMs = 5_000L),
            outboxRunChats(listOf(chat.session), { chat }, { fixture.drain }, { fixture.phone }, nowMs = 4_000L))
        assertTrue(fixture.hermes.starts.isEmpty())
    }

    @Test fun wordsAlreadyBackInTheBoxAreNotAddedAgain() {
        assertEquals("On my way\n\nD", Draft("On my way\n\nD").restoreUnsent(Draft("On my way")).text)
        // Two refused messages: the saved box and the copy kept for the open app put them in the same order.
        val saved = Draft("D").restoreUnsent(Draft("one")).restoreUnsent(Draft("two"))
        assertEquals(saved.text, saved.restoreUnsent(Draft("one").restoreUnsent(Draft("two"))).text)
    }

    // Audit 156: the line died before Hermes had the message and Beacon stays closed. The phone asks again under the same id, and what waits behind it goes too.
    @Test fun aMessageHermesNeverGotGoesOutAgainUnderItsId() = runBlocking {
        val fixture = fixture(words, words.copy(id = "row-2", submissionId = "sub-2", createdAt = 2_000L))
        fixture.hermes.failure = SocketTimeoutException("Read timed out")
        assertEquals(OutboxPass.Waiting, fixture.drain.sendNext(chat))
        fixture.hermes.held = json("status" to "unknown")
        assertEquals("the line fails again: the claim stands for the next run", OutboxPass.Waiting, fixture.drain.sendNext(chat))
        assertEquals("canonical", state(fixture))
        fixture.hermes.failure = NativePromptRefused()
        assertEquals("a refusal is the app's to say, with the words", OutboxPass.Stop, fixture.drain.sendNext(chat))
        assertEquals("canonical", state(fixture))
        fixture.hermes.failure = null
        assertEquals(OutboxPass.Sent, fixture.drain.sendNext(chat))
        assertEquals("the same message each time", listOf(words.submissionId), fixture.hermes.starts.map(PendingSend::submissionId).distinct())
        assertEquals("and only the first one was a new request", fixture.hermes.starts.size - 1, fixture.hermes.asks)
        assertNull("nothing is left to ask about", fixture.phone.claim)
        assertEquals(OutboxPass.Sent, fixture.drain.sendNext(chat))
        assertEquals("sub-2", fixture.hermes.starts.last().submissionId)
    }

    // He tapped Send himself, and Android ended Beacon before Hermes had the message.
    @Test fun aDirectSendHermesNeverGotGoesOutFromAClosedBeacon() = runBlocking {
        val direct = PendingSend.create(chat, Draft("On my way")).copy(state = "canonical")
        val fixture = fixture().also { it.phone.claim = direct.encode(); it.hermes.held = json("status" to "unknown") }
        assertEquals(OutboxPass.Sent, fixture.drain.sendNext(chat))
        assertEquals(listOf(direct.submissionId), fixture.hermes.starts.map(PendingSend::submissionId))
        assertEquals("sent", fixture.phone.saved.queued.single { it.id == direct.id }.state)
        assertNull(fixture.phone.claim)
    }

    // Hermes answered, has no such message and cannot name one: no backoff for it, so another chat's Send at reset keeps its time.
    @Test fun aMessageOnlyTheAppCanSettleDoesNotDelayAnotherChatsReset() = runBlocking {
        val chatA = chat.copy(session = "20261215_090000_chat_a")
        val chatB = chat.copy(session = "20261215_090000_chat_b")
        val lost = fixture(words).also { it.hermes.failure = SocketTimeoutException("Read timed out") }
        lost.drain.sendNext(chatA)
        lost.hermes.held = json("status" to "unknown")
        lost.hermes.namesSends = false
        val scheduled = fixture(words.copy(id = "row-2", submissionId = "sub-2", sendAtMs = 5_000L))
        val pass = outboxRunChats(
            chats = listOf(chatA.session, chatB.session),
            chatScope = { if (it == chatA.session) chatA else chatB },
            drainFor = { if (it == chatA) lost.drain else scheduled.drain },
            boxFor = { if (it == chatA) lost.phone else scheduled.phone },
            nowMs = 4_000L,
        )
        assertEquals("the claim stays for the app", "canonical", state(lost))
        assertEquals("sending", lost.phone.saved.queued.single().state)
        val wake = outboxJobWake(pass, nowMs = 4_000L)
        assertFalse(wake.retry)
        assertEquals(1_000L, wake.minimumLatencyMs ?: 0L)
    }

    @Test fun aRealWaitStillUsesBackoffEvenWithSendAtHeads() = runBlocking {
        val chatA = chat.copy(session = "20261215_090000_chat_a")
        val chatC = chat.copy(session = "20261215_090000_chat_c")
        val scheduled = fixture(words.copy(sendAtMs = 5_000L))
        val running = fixture(words.copy(id = "row-3", submissionId = "sub-3")).also { it.hermes.turn = OutboxTurn.Running }
        val pass = outboxRunChats(
            chats = listOf(chatA.session, chatC.session),
            chatScope = { if (it == chatA.session) chatA else chatC },
            drainFor = { if (it == chatA) scheduled.drain else running.drain },
            boxFor = { if (it == chatA) scheduled.phone else running.phone },
            nowMs = 4_000L,
        )
        assertTrue(pass.retry)
        val wake = outboxJobWake(pass, nowMs = 4_000L)
        assertTrue(wake.retry)
        assertNull(wake.minimumLatencyMs)
    }

}
