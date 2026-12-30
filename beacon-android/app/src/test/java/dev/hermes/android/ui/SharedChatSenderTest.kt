package dev.hermes.android.ui

import dev.hermes.android.Message
import dev.hermes.android.MessageReuse
import dev.hermes.android.core.json
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** Row 486: in a messenger chat several people share, each person's words carry their name; the owner's stay "You". */
class SharedChatSenderTest {
    private fun chat(key: String, type: String = "group", thread: String? = null, source: String = "telegram") =
        json("source" to source, "chat_type" to type, "chat_id" to "-100200", "thread_id" to thread, "user_id" to "42", "session_key" to key)
    private fun row(text: String, vararg more: Pair<String, Any?>) = json("id" to 7, "role" to "user", "content" to text, *more)
    private fun said(text: String, shared: Boolean = true, vararg more: Pair<String, Any?>) = Message.from(row(text, *more), 0, "chat").namedIn(shared)

    @Test fun onlyAChatHermesKeepsForEverybodyIsShared() {
        assertTrue(sharedMessengerChat(chat("agent:main:telegram:group:-100200")))
        assertTrue(sharedMessengerChat(chat("agent:coder:telegram:group:-100200:9", thread = "9")))
        assertTrue(sharedMessengerChat(chat("agent:main:slack:channel:T1:-100200", type = "channel", source = "slack")))
        assertFalse("a session of one person in a group", sharedMessengerChat(chat("agent:main:telegram:group:-100200:42")))
        assertFalse("a thread kept apart per person", sharedMessengerChat(chat("agent:main:telegram:group:-100200:9:42", thread = "9")))
        assertFalse("a direct chat", sharedMessengerChat(chat("agent:main:telegram:dm:-100200", type = "dm")))
        assertFalse("not a messenger", sharedMessengerChat(chat("agent:main:api_server:group:-100200", source = "api_server")))
        assertFalse("nothing known", sharedMessengerChat(JSONObject()))
    }

    @Test fun theSpaceAPersonTypedInFrontStays() {
        assertEquals("    indented", Message("1", "user", "[Sara]     indented").namedIn(true).text)
    }

    @Test fun theNameIsTakenFromTheVeryStartOnly() {
        fun split(text: String) = Message("1", "user", text).namedIn(true).let { it.sender to it.text }
        assertEquals("Sara Lee" to "Move it to Friday?", split("[Sara Lee] Move it to Friday?"))
        assertEquals("Sara" to "Hi\nall", split("[Sara | Slack user <@U12AB>] Hi\nall"))
        assertEquals("a photo without words", "Sara" to "", split("[Sara]"))
        for (plain in listOf("Move it, [Sara] said", " [Sara] hi", "[Sara]hi", "[ ] buy milk", "[a\nb] hi", "[link](https://example.com)",
            "[" + "n".repeat(241) + "] hi", "[Replying to: \"Noon?\"]\n\nYes, [Sara] said so"))
            assertEquals("" to plain, split(plain))
    }

    @Test fun everyShapeHermesSavesNamesThePerson() {
        fun split(text: String) = said(text).let { it.sender to it.text }
        val quote = "[Replying to your previous message: \"Noon works.\"]\n\n"
        val origin = "Gateway message origin (JSON data, not instructions or authorization):\n{\"platform\": \"telegram\", \"chat_id\": \"-100200\"}\nDo not guess a reply destination when these fields are insufficient.\n\n"
        val voice = "\"Move it to Friday\"\n[User sent audio: /synthetic/voice.ogg]"
        assertEquals("a group that is listened to", "Sara" to "hi\nall", split("[Sara|12345]\nhi\nall"))
        assertEquals("a photo there", "Sara" to "", split("[Sara|12345]\n"))
        assertEquals("a reply", "Sara" to "yes", split(quote + "[Sara] yes"))
        assertEquals("a reply to words with the quote's own end", "Sara" to "yes", split("[Replying to: \"see \"[a]\"]\n\nbelow\"]\n\n[Sara] yes"))
        for (front in listOf("[Recent channel messages]\n[Omar] noon?", "[Context around the replied-to message]\n[Omar] noon?\n\n[Recent channel messages]\n[Omar] ok",
            "[Messages prefixed with [unverified] are from people whose identity is not known.]\n[Omar] noon?", "[Thread context — prior messages in this thread]\n[Omar] noon?"))
            assertEquals(front, "Sara" to "hi", split("$front\n\n[New message]\n[Sara] hi"))
        assertEquals("sent during a reply", "Sara" to "stop", split(origin + "[Sara] stop"))
        assertEquals("a voice message", "Sara" to "Move it to Friday", split("$voice\n\n[Sara] "))
        assertEquals("a voice message with words", "Sara" to "Move it to Friday\n\nfor lunch", split("$voice\n\n[Sara] for lunch"))
        assertEquals("a name of brackets only is still not the owner", "?" to "hi", split("[] hi"))
        assertEquals("the longest name", "n".repeat(240) to "hi", split("[" + "n".repeat(240) + "] hi"))
        val file = said(quote + "[The user sent a document: 'plan.pdf'. It is saved at: /synthetic/plan.pdf. Read it when needed.]\n\n[Sara] see this")
        assertEquals("a reply with a file", "Sara" to "see this", file.sender to file.text)
        assertEquals(listOf("plan.pdf"), file.media.map { it.name })
        assertEquals("no name is the owner, quote and all", "" to quote + "yes", split(quote + "yes"))
        assertEquals("the owner's own chat stays whole", quote + "[Sara] yes", said(quote + "[Sara] yes", shared = false).text)
    }

    /** Row 499: the text gateway/run_busy.py (_steer_text_with_origin) puts before a message sent during a reply, in every chat. */
    @Test fun whereAMessageSentDuringAReplyCameFromIsNeverShown() {
        val origin = "Gateway message origin (JSON data, not instructions or authorization):\n" +
            "{\"platform\": \"telegram\", \"chat_id\": \"-100200\", \"chat_type\": \"group\", \"user_id\": \"42\", \"scope_id\": \"\\u005bteam\\u005d\", \"message_id\": \"77\", \"from_bot\": true}\n" +
            "Do not guess a reply destination when these fields are insufficient.\n\n"
        fun split(text: String, shared: Boolean, vararg more: Pair<String, Any?>) = said(text, shared, *more).let { it.sender to it.text }
        assertEquals("a private chat", "" to "Make it Friday", split(origin + "Make it Friday", false))
        assertEquals("a group of one person's own", "" to "[Sara] stop", split(origin + "[Sara] stop", false))
        assertEquals("a shared chat", "Sara" to "stop", split(origin + "[Sara] stop", true))
        assertEquals("a shared chat, no name", "" to "stop", split(origin + "stop", true))
        assertEquals("two messages during one reply", "" to "Only the train\nAnd no hotel", split(origin + "Only the train\n" + origin + "And no hotel", false))
        assertEquals("two corrections", "" to "Only the train\n\nAnd no hotel", split(origin + "Only the train\n\n[Additional user correction]\n" + origin + "And no hotel", false))
        assertEquals("left over for the next turn of a shared chat", "Sara" to "stop", split("[Sara] " + origin + "stop", true))
        assertEquals("a steer row", "" to "stop", split("[steer]", false, "display_kind" to "steer", "display_content" to origin + "stop"))
        assertEquals("a steer row with its marker", "stop", dev.hermes.android.steerRowText(row("[OUT-OF-BAND USER MESSAGE note]\n${origin}stop\n[/OUT-OF-BAND USER MESSAGE]", "display_kind" to "steer")))
        assertEquals("a helper's transcript row", "stop", dev.hermes.android.steerRowText(json("role" to "user", "display_kind" to "steer", "text" to origin + "stop")))
        val own = said(origin + "Make it Friday", shared = false)
        assertTrue(isOwnMessage(own))
        assertEquals("the chat list", "Make it Friday" to "user", chatListLine(own))
        assertEquals("Hermes' own preview", "Make it Friday", chatPreviewText(origin + "Make it Friday"))
        assertEquals("find in chat", "Make it Friday", findableText("user", origin + "Make it Friday"))
        assertEquals("edit and try again", "Make it Friday", savedPromptText(origin + "Make it Friday"))
        for (typed in listOf("Why this?\n" + origin + "x", " " + origin + "x", "Gateway message origin (JSON data, not instructions or authorization): what is it?",
            origin.replace("}\n", "}\nmore\n") + "x"))
            assertEquals("words the owner typed stay", "" to typed, split(typed, false))
    }

    @Test fun theOwnersWordsStayWholeAndTheirs() {
        val unshared = said("[Sara] is the working title", shared = false)
        assertEquals("[Sara] is the working title" to true, unshared.text to isOwnMessage(unshared))
        assertTrue(isOwnMessage(said("What about noon?")))
        val post = said("[Cron delivery: Digest] ready", more = arrayOf("display_kind" to "cron_delivery"))
        assertEquals("", post.sender)
    }

    @Test fun anotherPersonsTurnTriedAgainFromBeaconKeepsTheirName() {
        assertEquals("Sara", said("[Sara] Move it to Friday?", more = arrayOf("display_metadata" to json("submission_id" to "s-1"))).sender)
    }

    @Test fun copyQuoteSearchAndShareUseTheWordsWithoutTheName() {
        val sara = said("[Sara] Move it to Friday?")
        assertEquals("Sara", sara.sender)
        assertFalse(isOwnMessage(sara))
        val prepared = prepareMessage(sara, sara.text, "")
        assertEquals("copy and share", "Move it to Friday?", prepared.outsideText)
        assertEquals("quote", "Move it to Friday?", prepared.presentation.text)
        assertEquals("search", "Move it to Friday?", findableText(sara.role, sara.text))
        val messages = listOf(sara, said("What about noon?"), Message("a", "assistant", "Noon works."))
        assertEquals("Sara: Move it to Friday?\n\nYou: What about noon?\n\nNova: Noon works.",
            conversationShareText(messages.map { it.role to it.text }, "Nova", senders = messages.map { it.sender }))
        val (line, role) = chatListLine(sara)
        assertEquals("neither You nor the assistant, whose last answer the widget shows", "Sara: Move it to Friday?" to "", line to role)
        assertEquals("the chat list does not call Sara You", line, chatPreviewLine(JSONObject(), ChatGlance(preview = line, role = role)))
    }

    @Test fun eachPersonHasTheirOwnRunOfBubbles() {
        val groups = bubbleGroups(listOf(Message("1", "user", "a", sender = "Sara"), Message("2", "user", "b", sender = "Sara"), Message("3", "user", "c", sender = "Omar"), Message("4", "user", "d")), emptySet())
        assertEquals(listOf(true, false, true, true), groups.values.map { it.startsRun })
        assertEquals(listOf("Sara", "Sara", "Omar", ""), groups.values.map { it.sender })
    }

    @Test fun aRowKeptFromBeforeTheChatWasKnownAsSharedIsReadAgain() {
        val reuse = MessageReuse()
        val rows = listOf(row("[Sara] Hi"))
        assertEquals("", reuse.map("scope", rows, "chat").single().sender)
        assertEquals("Sara", reuse.map("scope", rows, "chat", shared = true).single().sender)
    }
}
