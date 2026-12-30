package dev.hermes.android.ui

import dev.hermes.android.ChatState
import dev.hermes.android.Message
import dev.hermes.android.chatKeepsLook
import dev.hermes.android.chatOnSelection
import dev.hermes.android.data.localizedTurnLine
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** context-129 part 4: the header and the line under a running reply agree, in the app's language, and a chat shown before opens whole. */
class ChatOpenPart4Test {
    /**
     * Owner, 30 Nov: "please shorten the model name to one line so it doesnt bulk up the chat box". The composer chip names the model without a
     * route or provider before it or a note in brackets after it; the sheet keeps the whole name. Real ids from the demo's and the owner's model
     * lists (synthetic copies): Hermes sends each id as its label.
     */
    @Test fun theChipNamesTheModelShortly() {
        val models = listOf("command-code/deepseek-deepseek-v4.1-flash", "gpt-6.2-sol--fast", "opencode-go/hy4-flash-free").map { JSONObject().put("id", it).put("label", it) } +
            JSONObject().put("id", "claude-cli/claude-opus-5-5").put("label", "custom:opencodex/Claude Opus 5.5 (claude-cli)") +
            JSONObject().put("id", "gpt-6-luna").put("label", "GPT-6 Luna")
        val groups = listOf(JSONObject().put("provider_id", "opencodex").put("provider", "OpenCodex").put("models", org.json.JSONArray(models)))
        fun chip(model: String) = chipModelName(chatModelTitle(model, groups))
        assertEquals("Deepseek V4.1 Flash", chip("command-code/deepseek-deepseek-v4.1-flash"))
        assertEquals("a routing prefix goes", "Deepseek V4.1 Flash", chip("custom:opencodex/command-code/deepseek-deepseek-v4.1-flash"))
        assertEquals("GPT 6.2 Sol Fast", chip("gpt-6.2-sol--fast"))
        assertEquals("Hy4 Flash Free", chip("opencode-go/hy4-flash-free"))
        assertEquals("a label's route and note go", "Claude Opus 5.5", chip("claude-cli/claude-opus-5-5"))
        assertEquals("a plain label stays", "GPT-6 Luna", chip("gpt-6-luna"))
        assertEquals("the sheet keeps the whole name", "custom:opencodex/Claude Opus 5.5 (claude-cli)", chatModelTitle("claude-cli/claude-opus-5-5", groups))
        assertEquals("", chipModelName(""))
    }

    @Test fun theHeaderSaysTheLiveLineWhenItNamesSomething() {
        fun header(line: String, text: Boolean = false) = chatHeaderSubtitle(streaming = true, hasReplyText = text, inCall = false, model = "", assistantChat = false, liveLine = line)
        // A line saved before the plain names keeps reading, and a tool's plain name is a live line as written.
        assertEquals("Using Terminal", header("Using Terminal"))
        assertEquals("Run command", header("Run command"))
        assertEquals("Waiting for your answer", header("Waiting for your answer", text = true))
        // The plain working lines keep the header's Telegram words.
        assertEquals("thinking…", header("Thinking"))
        assertEquals("thinking…", header("Working"))
        assertEquals("thinking…", header(""))
        assertEquals("typing…", header("Responding", text = true))
        assertEquals("typing…", header("Finishing", text = true))
        // A line about the link is said by the bar or under the reply, not here as well.
        assertEquals("", header("Couldn't check the reply · your messages are kept"))
        assertEquals("", header("Reconnecting…", text = true))
        assertEquals("a finished turn shows no live line", "Chat and calls",
            chatHeaderSubtitle(streaming = false, hasReplyText = false, inCall = false, model = "", assistantChat = true, liveLine = "Using Terminal"))
    }

    @Test fun aRunningToolReadsInTheAppsLanguage() {
        val arabic = mapOf("Using {0}" to "جارٍ استخدام {0}")
        fun line(text: String, table: Map<String, String>, english: Boolean = false) = localizedTurnLine(text, { table[it] ?: it }, clock = { "T" }, english = english)
        assertEquals("جارٍ استخدام Terminal", line("Using Terminal", arabic))
        assertEquals("a plain name is translated whole too", "تنفيذ الأمر", line("Run command", arabic + ("Run command" to "تنفيذ الأمر")))
        assertEquals("Using Terminal", line("Using Terminal", emptyMap(), english = true))
        assertEquals("other lines are translated whole as before", "قيد العمل", line("Working", mapOf("Working" to "قيد العمل")))
    }

    @Test fun aChatShownBeforeOpensAsItLastLooked() {
        val rows = List(3) { Message("m$it", if (it % 2 == 0) "user" else "assistant", "Synthetic line $it", sessionId = "chat-b") }
        val kept = ChatState(sessionId = "chat-b", title = "Reading list", messages = rows, projectionReady = true, sessionReasoningEffort = "high",
            approval = JSONObject().put("approval_id", "a1"), anchor = 1, anchorId = "m1")
        val shown = chatOnSelection(ChatState(sessionId = "chat-a", title = "Travel"), "chat-b", "", "low", kept)
        assertEquals("Reading list", shown.title)
        assertEquals(rows, shown.messages)
        assertTrue("drawn at once, with no skeleton", chatTranscriptShown(shown))
        // Until its own saved words and box are read back it takes no words and saves none (draftScope, the composer and the send wait on this).
        assertFalse("not ready before its saved draft is read", shown.projectionReady)
        assertEquals("the place it was read at", "m1", shown.anchorId)
        assertEquals("its own reasoning", "high", shown.sessionReasoningEffort)
        assertNull("a question it held is asked about again, not shown from memory", shown.approval)
        // Its turn, an unsettled send and its box are read again as a fresh open reads them: the open's own checks decide on them, never the look kept.
        val busy = chatOnSelection(ChatState(sessionId = "chat-a"), "chat-b", "", "low", kept.copy(streamId = "run-1", liveText = "Half a reply", status = "Sending",
            uncertain = "send-1", queued = listOf(dev.hermes.android.core.QueuedMessage("Synthetic later", state = "sending")), lostWaiting = true))
        assertEquals(rows, busy.messages)
        assertEquals(ChatState(sessionId = "chat-b").let { listOf(it.streamId, it.liveText, it.status, it.uncertain, it.queued, it.lostWaiting) },
            listOf(busy.streamId, busy.liveText, busy.status, busy.uncertain, busy.queued, busy.lostWaiting))
        val unknown = chatOnSelection(ChatState(sessionId = "chat-a"), "chat-c", "Ideas", "low", kept)
        assertEquals("Ideas", unknown.title)
        assertFalse("a chat not shown in this run waits for its saved copy", unknown.projectionReady)
        assertFalse("with the skeleton", chatTranscriptShown(unknown))
        assertTrue("the New chat page's own empty chat has nothing to wait for", chatTranscriptShown(unknown.copy(fresh = true)))
    }

    @Test fun aReadyChatNobodyHasReadYetIsNotCalledEmpty() {
        val opening = ChatState(sessionId = "chat-c", projectionReady = true, reading = true)
        assertFalse("its skeleton stays", chatTranscriptShown(opening))
        assertTrue("and nothing offers a switch for a new chat", composerChat(opening).hasMessages)
        assertTrue("what was just sent is drawn", chatTranscriptShown(opening.copy(uncertain = "send-1", status = "Sending")))
        assertTrue("a running reply is drawn", chatTranscriptShown(opening.copy(streamId = "run-1")))
        assertTrue("a chat that was read is shown, empty or not", chatTranscriptShown(opening.copy(reading = false)))
    }

    @Test fun aChatThatCouldNotBeReadIsNoNewChat() {
        val failed = ChatState(sessionId = "chat-c", status = "Couldn't load this chat · retry")
        assertTrue("its page says so", chatLoadFailed(failed) && chatTranscriptShown(failed))
        assertTrue("and offers no switch for a new chat", composerChat(failed).hasMessages)
        assertFalse("rows on screen keep the small line", chatLoadFailed(failed.copy(messages = listOf(Message("m1", "user", "Synthetic line", sessionId = "chat-c")))))
        assertFalse("an empty chat is empty", chatLoadFailed(failed.copy(status = "")))
    }

    @Test fun onlyASettledChatKeepsItsLook() {
        val saved = ChatState(sessionId = "chat-b", messages = listOf(Message("m1", "user", "Synthetic line", sessionId = "chat-b")), raw = JSONObject().put("message_count", 1))
        assertTrue(chatKeepsLook(saved, sendPending = false))
        assertFalse("still opening", chatKeepsLook(saved.copy(projectionReady = false), false))
        assertFalse("Hermes has saved nothing of it yet (a new chat's first send)", chatKeepsLook(saved.copy(raw = JSONObject().put("message_count", 0)), false))
        assertFalse("a turn runs", chatKeepsLook(saved.copy(streamId = "run-1"), false))
        assertFalse("a send is not settled", chatKeepsLook(saved.copy(uncertain = "send-1"), false))
        assertFalse("its box holds a message", chatKeepsLook(saved.copy(queued = listOf(dev.hermes.android.core.QueuedMessage("Synthetic later"))), false))
        assertFalse("a send is on its way", chatKeepsLook(saved, sendPending = true))
    }
}
