package dev.hermes.android.chatqa

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.text.input.TextFieldValue
import dev.hermes.android.BeaconViewModel
import dev.hermes.android.ChatState
import dev.hermes.android.core.Draft
import dev.hermes.android.core.PendingSend
import dev.hermes.android.core.Scope
import dev.hermes.android.core.json
import dev.hermes.android.ui.quoteExcerpt
import dev.hermes.android.ui.quotedDraft
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * CHATQA-121 D10 regression (was MidFlightComposerProofTest): the words a send is taking leave the composer at tap time and stay in the
 * PendingSend. Until the composer lets go of them (the moment between the tap and the saved receipt) a quote, dictation or share builds on
 * an empty composer, so the sent words never go a second time; typed words, once there, are the next message and are kept.
 */
class SentWordsComposerTest {
    private val unsafe = Class.forName("sun.misc.Unsafe").getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
    private val chat = Scope("https://hermes.example.com", "owner-a", "default", "chat-1")
    private val sent = Draft("Book the 9am slot", attachments = listOf(json("id" to "file-1", "name" to "Photo.png")))
    private val send = PendingSend.create(chat, sent)

    private fun viewModel(composer: String, attachments: List<JSONObject>, state: ChatState, sending: PendingSend? = send, edits: Long = 0L): BeaconViewModel {
        val vm = unsafe.javaClass.getMethod("allocateInstance", Class::class.java).invoke(unsafe, BeaconViewModel::class.java) as BeaconViewModel
        fun set(name: String, value: Any?) = BeaconViewModel::class.java.getDeclaredField(name).apply { isAccessible = true }.set(vm, value)
        listOf("clientDrawn", "sourceScopeDrawn", "cachedOwnerDrawn", "newChatDrawn").forEach { set(it, mutableStateOf(Any())) }
        set("sourceScope", chat)
        set("openingSend\$delegate", mutableStateOf<PendingSend?>(null))
        set("pending", mutableMapOf<String, PendingSend>().apply { if (sending != null) put(chat.key, sending) })
        // steer-129 part 4 (delta3 NIT 10): the send's edit count, as send() records it at the tap; [edits] is the composer's count now.
        set("sentComposerEdits", mutableMapOf<String, Pair<String, Long>>().apply { if (sending != null) put(chat.key, sending.id to 0L) })
        set("pendingStored", mutableMapOf<String, Pair<PendingSend, String>>())
        set("composerEdits", edits)
        set("_chat", MutableStateFlow(state))
        set("_composer", MutableStateFlow(TextFieldValue(composer)))
        set("_attachments", MutableStateFlow(attachments))
        return vm
    }
    private val sendingChat = ChatState(sessionId = "chat-1", uncertain = send.id, status = "Sending")

    @Test fun aCommandKeepsOneRowAcrossTheHandoffAndLeavesNewWordsAlone() {
        val words = sent.copy(text = "> Quote\n\n/goal write")
        val early = send.copy(draft = words)
        val vm = viewModel(words.text, words.attachments, sendingChat, sending = null)
        BeaconViewModel::class.java.getDeclaredField("openingSend\$delegate").apply { isAccessible = true }.set(vm, mutableStateOf(early))
        val first = requireNotNull(vm.pendingTimelineCopy(sendingChat))
        assertEquals(words.text, first.text)
        assertEquals(words.attachments, first.attachments)
        assertTrue(vm.heldBySend())
        val saved = early.copy(draft = words.copy(text = "write", sentAsGoal = true))
        val next = viewModel("next", emptyList(), sendingChat, saved, edits = 1)
        val handoff = requireNotNull(next.pendingTimelineCopy(sendingChat))
        assertEquals(first.id, handoff.id)
        assertEquals(first.sentAt, handoff.sentAt)
        assertTrue(handoff.sentAsGoal)
        assertEquals("next", next.composerBase())
        assertEquals(null, next.pendingTimelineCopy(sendingChat.copy(queued = listOf(handoff))))
    }

    @Test fun aQuoteDuringTheSendDoesNotCarryTheSentWords() {
        val vm = viewModel(sent.text, sent.attachments, sendingChat)
        assertTrue(vm.heldBySend())
        assertEquals("", vm.composerBase())
        val quoted = quotedDraft(quoteExcerpt("Which slot do you want?"), vm.composerBase())
        assertFalse("the sent words are not quoted again", quoted.contains(sent.text))
        assertEquals("Book it", (vm.composerBase() + " " + "Book it").trim())
    }

    /** steer-129 part 4 (delta3 MUST 1): the same words given again after the tap (an edit since it) are the next message, not the send's. */
    @Test fun theSameWordsGivenAgainAfterTheTapAreKept() {
        val vm = viewModel(sent.text, sent.attachments, sendingChat, edits = 1L)
        assertFalse(vm.heldBySend())
        assertEquals(sent.text, vm.composerBase())
    }

    @Test fun wordsTypedSinceTheTapAreKept() {
        val vm = viewModel("and remind me", emptyList(), sendingChat)
        assertFalse(vm.heldBySend())
        assertEquals("and remind me", vm.composerBase())
    }

    @Test fun onlyADirectSendInFlightHoldsTheComposer() {
        assertFalse("no send", viewModel(sent.text, sent.attachments, sendingChat, sending = null).heldBySend())
        assertFalse("a queued send never held the composer", viewModel(sent.text, sent.attachments, sendingChat, sending = send.copy(queued = true)).heldBySend())
        assertFalse("the send already answered", viewModel(sent.text, sent.attachments, sendingChat.copy(uncertain = "", status = "")).heldBySend())
        assertFalse("other files", viewModel(sent.text, emptyList(), sendingChat).heldBySend())
    }
}
