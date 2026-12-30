package dev.hermes.android.ui

import dev.hermes.android.core.Scope
import dev.hermes.android.voice.CallState
import dev.hermes.android.voice.CallToolReceipt
import dev.hermes.android.voice.afterTerminalControls
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class CallReceiptCardTest {
    private val scope = Scope("https://hermes.example", "owner", "default", "chat-1")

    @Test fun endedCallKeepsDurationReceiptsSavedTickAndChatTarget() {
        val receipt = CallToolReceipt("r1", "mcp__notes__search", "completed", hasResult = true)
        val ended = CallState(active = false, callId = "call-1", liveAt = 1_000, endedAt = 61_000,
            conversationScope = scope, transcriptStatus = "saved", toolReceipts = listOf(receipt))
        val card = callReceiptCard(ended)
        assertEquals("1:00", card.duration)
        assertEquals(listOf("r1"), card.receipts.map { it.requestId })
        assertTrue(card.saved)
        assertEquals("chat-1", card.conversationId)
        assertEquals("call-1", card.callId)
        assertEquals("the terminal state keeps what the card shows", listOf("r1"),
            ended.afterTerminalControls(null).toolReceipts.map { it.requestId })
    }

    @Test fun openedChatTargetIsAccountScopedAndConsumedOnce() {
        CallHistoryMemory.clear()
        try {
            val account = scope.copy(session = "")
            CallHistoryMemory.open(account, "chat-1", "call-1")
            assertNull(CallHistoryMemory.pendingFor(account.copy(owner = "someone-else")))
            val target = CallHistoryMemory.pendingFor(account)!!
            assertEquals("chat-1", target.conversationId)
            assertEquals("call-1", target.callId)
            CallHistoryMemory.consume(target)
            assertNull(CallHistoryMemory.pendingFor(account))
        } finally { CallHistoryMemory.clear() }
    }

    @Test fun aFailedEndedCallKeepsItsCompletedReceiptsDurationAndChatTarget() {
        val receipt = CallToolReceipt("r1", "mcp__notes__search", "completed", hasResult = true)
        val failed = CallState(active = false, callId = "call-1", liveAt = 1_000, endedAt = 61_000, failureReason = "The connection dropped",
            conversationScope = scope, transcriptStatus = "saved", toolReceipts = listOf(receipt))
        val card = callReceiptCard(failed)
        assertEquals("1:00", card.duration)
        assertEquals(listOf("r1"), card.receipts.map { it.requestId })
        assertTrue(card.saved)
        assertEquals("chat-1", card.conversationId)
        assertEquals("call-1", card.callId)
    }

    @Test fun anEndCardWithNoChatTargetDoesNotAnnounceAButtonAndTapsFallToTheBackdrop() {
        val ended = CallState(active = false, callId = "call-1", conversationScope = scope)
        assertTrue(callReceiptCard(ended).canOpen)
        assertFalse(callReceiptCard(ended).copy(conversationId = "").canOpen)
        val root = listOf(File("src/main/java/dev/hermes/android/ui"), File("app/src/main/java/dev/hermes/android/ui"),
            File("beacon-android/app/src/main/java/dev/hermes/android/ui")).first { it.isDirectory }
        assertTrue(File(root, "LiveCallUi.kt").readText().contains("val model = callReceiptCard(call).let { if (onOpen == null) it.copy(conversationId = \"\") else it }"))
    }
}
