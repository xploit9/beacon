package dev.hermes.android.voice

import dev.hermes.android.core.Scope
import dev.hermes.android.core.json
import org.junit.Assert.*
import org.junit.Test

class CallPresentationTest {
    private val owner=Scope("https://demo.invalid","synthetic-owner","default")
    private val call=CallState(active=true,state="listening",callId="call",conversationScope=owner.session("chat"))
    @Test fun onlyAPositivePermissionForThisPendingCallAsksToRetrySharing() {
        val waiting = call.copy(state = "reconnecting")
        assertTrue(waiting.retrySharing("call", true))
        assertTrue(waiting.copy(state = "connecting").retrySharing("call", true))
        assertFalse(waiting.retrySharing("call", false))
        assertFalse(waiting.retrySharing("other", true))
        assertFalse(waiting.copy(active = false).retrySharing("call", true))
        assertFalse(call.retrySharing("call", true))
    }

    @Test fun aConstantNoticeLineStillSwitchesBetweenClockAndWait() {
        val live = call.withCallState("listening", 2000L).copy(screenSharing = true)
        val pending = live.copy(state = "reconnecting")
        assertEquals(callNotificationLine(live), callNotificationLine(pending))
        assertNotEquals(live.notificationKey(), pending.notificationKey())
        assertNotEquals(pending.notificationKey(), pending.copy(startStages = 0, liveAt = 0).notificationKey())
        assertNotEquals(live.notificationKey(), live.copy(liveAt = 3000L).notificationKey())
        assertEquals(live.notificationKey(), live.copy(remoteSpeaking = true).notificationKey())
    }

    @Test fun aLostLinkBlocksNewCameraAndScreenSharingUntilItReturns() {
        assertTrue(call.canStartSharing)
        for (state in listOf("connecting", "reconnecting")) {
            val waiting = call.copy(state = state, userSpeaking = true)
            assertFalse(waiting.canStartSharing)
            assertEquals(0f, waiting.voiceAmplitude())
        }
    }
    @Test fun overlayRequiresCurrentCallOwnerProfileAuthenticationAndUnlockedScreen() {
        assertTrue(overlayOwnsCall(call,"call",owner,true,true))
        assertFalse(overlayOwnsCall(call,"other",owner,true,true))
        assertFalse(overlayOwnsCall(call,"call",owner.copy(origin="https://other.invalid"),true,true))
        assertFalse(overlayOwnsCall(call,"call",owner.copy(owner="another"),true,true))
        assertFalse(overlayOwnsCall(call,"call",owner.copy(profile="work"),true,true))
        assertFalse(overlayOwnsCall(call,"call",owner,false,true))
        assertFalse(overlayOwnsCall(call,"call",owner,true,false))
        assertFalse(overlayOwnsCall(call.copy(active=false),"call",owner,true,true))
        assertFalse("the phone app has the screen",overlayOwnsCall(call.copy(held=true),"call",owner,true,true))
    }
    @Test fun levelsAndActivityNeverInventOutputForInactiveHeldOrConnectingCall() {
        assertNull(normalizedVoiceLevel(Float.NaN)); assertNull(normalizedVoiceLevel(-1f))
        assertEquals(1f,normalizedVoiceLevel(2f)!!,0f)
        assertEquals(0f,call.copy(active=false,remoteSpeaking=true).voiceAmplitude(),0f)
        assertEquals(0f,call.copy(held=true,remoteSpeaking=true).voiceAmplitude(),0f)
        assertTrue(call.copy(userSpeaking=true,localAudioLevel=.7f).voiceAmplitude() > 0f)
        assertTrue(call.copy(state="speaking",remoteAudioLevel=.7f).voiceAmplitude() >= .7f)
    }
    @Test fun theGreetingWaitReusesTheTranslatedThinkingLabelWithoutInventingSpeech() {
        val waiting=call.copy(state="thinking")
        assertEquals("Thinking",callStatusLabel(waiting))
        assertTrue("No new label: the existing translated one",callStatusLabel(waiting) in CallStrings)
        assertEquals(0f,waiting.voiceAmplitude(),0f)
        assertEquals("The microphone stays live while the greeting renders","00:00",callTimerLabel(waiting.timerStartedAt(),1_000L))
        assertEquals("Speaking",callStatusLabel(waiting.copy(state="speaking",remoteSpeaking=true)))
        assertEquals("Listening",callStatusLabel(waiting.copy(state="listening")))
    }
    /** Row 497: on hold the button offered Mute, which changes nothing there. */
    @Test fun mutesPlaceSaysResumeWhileTheTalkIsHeld() {
        assertEquals("Mute",call.muteLabel())
        assertEquals("Unmute",call.copy(muted=true).muteLabel())
        for(muted in listOf(false,true)) {
            assertEquals("Resume",call.copy(muted=muted,held=true).muteLabel())
            assertEquals("Call on hold",call.copy(muted=muted,held=true).microphoneLabel())
            // The notice said "Microphone muted" or "Reconnecting" beside its Resume.
            for(state in listOf("listening","connecting","reconnecting")) assertEquals("Call on hold",callNotificationLine(call.copy(state=state,muted=muted,held=true)))
        }
    }
    @Test fun captionProjectionPreservesCanonicalTextAndHidesAtEnd() {
        val values=listOf(CallTranscript("user","user","Current caller text",false),CallTranscript("bot","assistant","Current assistant text",false))
        assertEquals("Current caller text",call.copy(transcripts=values).latestCaption("user"))
        assertEquals("",call.copy(active=false,transcripts=values).latestCaption("user"))
        assertEquals(values,call.copy(transcripts=values).transcripts)
        assertEquals("",call.copy(transcripts=values+CallTranscript("cancelled","assistant","",true,interrupted=true)).latestCaption("assistant"))
    }
    @Test fun failedCallRetainsItsOriginalConversationForRetryAndClose() {
        val target=owner.session("source-chat")
        val failed=call.copy(active=false,state="idle",callId="failed-call",conversationScope=target,failureReason="Voice did not connect.")
        assertEquals(target,failed.failedCallConversation("failed-call"))
        assertNull(failed.failedCallConversation("other-call"))
        assertNull(failed.copy(failureReason="").failedCallConversation("failed-call"))
    }
    @Test fun navigationUsesAvailableDpAndLargeTextFallback() {
        assertFalse(persistentCallNavigation(390f,1f)); assertTrue(persistentCallNavigation(864f,1f))
        assertFalse(persistentCallNavigation(720f,1.6f)); assertTrue(persistentCallNavigation(1200f,1.6f))
    }
    @Test fun draggingClampsBothEdgesAndSafeSystemInsets() {
        assertEquals(0 to 24,clampBubblePosition(-100,-100,64,64,400,800,24,32))
        assertEquals(336 to 704,clampBubblePosition(2000,2000,64,64,400,800,24,32))
    }
    @Test fun automaticApprovalReceiptKeepsItsOutcomeAndTheToolHasOneWording() {
        val receipt = requireNotNull(CallToolReceipt.from(json(
            "request_id" to "request-1", "tool_name" to "mcp__gmail__search_messages", "status" to "running", "approved_by" to "chat_yolo",
        )))

        assertEquals("chat_yolo", receipt.approvedBy)
        // The tool card and the status line say the same thing, so a tool reads "Search messages · Gmail" wherever it is named.
        assertEquals("Search messages · Gmail", receipt.statusLabel())
        val busy = call.copy(toolReceipts = listOf(receipt))
        assertEquals("Search messages · Gmail", callStatusLabel(busy))
        assertEquals("Buscar · Gmail", callStatusLabel(busy) { if (it == "Search messages") "Buscar" else "?" })
        assertEquals("Call on hold", callStatusLabel(busy.copy(held = true)))
        // Where the tool has a line of its own, the status is the state alone.
        assertEquals("Listening", callStatusLabel(call.copy(toolReceipts = listOf(receipt)), withTool = false))
        assertEquals("Thinking", callStatusLabel(call.copy(state = "thinking", toolReceipts = listOf(receipt)), withTool = false))
        assertEquals("You're muted", callStatusLabel(call.copy(muted = true)))
    }

    @Test fun fileToolReceiptHasAReadableActivityLabel() {
        val receipt = requireNotNull(CallToolReceipt.from(json(
            "request_id" to "request-2", "tool_name" to "write_file", "status" to "ready", "approved_by" to "owner",
        )))

        assertEquals("Write a file", receipt.statusLabel())
        assertNull(CallToolReceipt.from(json("request_id" to "request-3", "tool_name" to "send_email", "status" to "needs_approval"))?.statusLabel())
    }

    @Test fun toolChipRetainsFailureAndUncertaintyBesideAuthorization() {
        val failed = requireNotNull(CallToolReceipt.from(json(
            "request_id" to "request-4", "tool_name" to "mcp__gmail__search_messages", "status" to "failed", "approved_by" to "smart",
        )))
        val uncertain = requireNotNull(CallToolReceipt.from(json(
            "request_id" to "request-5", "tool_name" to "write_file", "status" to "uncertain", "approved_by" to "call_allowance",
        )))

        assertEquals("Search messages · Gmail · Failed", failed.chipLabel())
        assertEquals("Write a file outcome unclear", uncertain.chipLabel())
    }

    @Test fun approvedReceiptsNeverProduceAnOwnerApprovalPrompt() {
        val proposal = json("id" to "p".repeat(32), "arguments" to json("to" to "owner@example.invalid"))
        for (approvedBy in listOf("chat_yolo", "profile_off", "smart", "memory", "call_allowance", "owner")) {
            val receipt = json("status" to "needs_approval", "approved_by" to approvedBy, "proposal" to proposal)
            assertNull(callProposalNeedingOwnerApproval(receipt))
        }
        assertNotNull(callProposalNeedingOwnerApproval(json("status" to "needs_approval", "proposal" to proposal)))
        assertNull(callProposalNeedingOwnerApproval(json("status" to "running", "proposal" to proposal)))
    }

    @Test fun eachAutomaticApprovalSourceKeepsItsOutcomeOnTheReceipt() {
        listOf("chat_yolo", "profile_off", "smart", "memory", "call_allowance").forEach { approvedBy ->
            val receipt = requireNotNull(CallToolReceipt.from(json(
                "request_id" to approvedBy, "tool_name" to "read_file", "status" to "completed", "approved_by" to approvedBy,
            )))
            assertEquals(approvedBy, receipt.approvedBy)
        }
    }

    @Test fun callTimerUsesElapsedTimeWithoutNegativeOrMissingDurations() {
        assertEquals("01:05", callTimerLabel(1_000, 66_000))
        assertEquals("00:00", callTimerLabel(10_000, 5_000))
        assertEquals("00:00", callTimerLabel(0, 5_000))
    }
}
