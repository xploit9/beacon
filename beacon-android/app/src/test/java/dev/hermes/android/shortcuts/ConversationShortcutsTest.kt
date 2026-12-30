package dev.hermes.android.shortcuts

import dev.hermes.android.core.Scope
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Row 55: the icon's own menu. New chat and the chats the owner is in are long-lived conversation shortcuts, and because the same
 * shortcuts are declared as share targets, the share sheet offers those chats too (what Android calls direct share).
 *
 * The launcher and the share sheet read these two files before the app runs, so what they must carry is asserted here, in the JVM,
 * rather than after a device draws them.
 */
class ConversationShortcutsTest {
    private val app = requireNotNull(listOf(".", "app", "beacon-android/app").map { File(it) }.firstOrNull { File(it, "src/main/java").isDirectory }) {
        "Run this check from the Beacon app, Android project or repository root."
    }
    private val shortcuts = File(app, "src/main/res/xml/shortcuts.xml").readText()
    private val strings = File(app, "src/main/res/values/strings.xml").readText()

    @Test fun shortcutLifecycleTracksTheSignedInAccount() {
        val model = File(app, "src/main/java/dev/hermes/android/BeaconViewModel.kt").readText()
        assertTrue("logout function missing", model.contains("fun logout("))
        assertTrue("logout boundary missing", model.contains("fun tab(value:"))
        val logout = model.substringAfter("fun logout(").substringBefore("fun tab(value:")
        assertTrue("sign-out leaves account shortcuts published", logout.contains("shortcuts.clear(app)"))
        val shortcuts = File(app, "src/main/java/dev/hermes/android/shortcuts/ConversationShortcuts.kt").readText()
        assertTrue("long-lived chat shortcuts survive clearing", shortcuts.contains("removeLongLivedShortcuts"))
    }

    @Test fun accountAndProfileChangesRefreshTheShortcutList() {
        val model = File(app, "src/main/java/dev/hermes/android/BeaconViewModel.kt").readText()
        assertTrue("account replacement does not clear old shortcuts", model.substringAfter("private fun adoptClient(").substringBefore("private fun publishClient(").contains("shortcuts.clear(app)"))
        assertTrue("profile switch does not refresh shortcuts", model.substringAfter("private fun switchProfile(").substringBefore("private fun reloadCommandsAfterSwitch(").contains("shortcuts.publishSaved(app)"))
        assertTrue("updated chat index does not refresh shortcuts", model.substringAfter("app.cache.write(scope, \"conversation-index\", index)", "").substringBefore("noteIndexListed(").contains("shortcuts.publishSaved(app, askedAt = if (mayBeSaved) listedAfter else 0)"))
    }

    /** N3: the list is asked for, a new chat's notice arrives, then the list's answer comes without that chat. */
    @Test fun aNoticeThatCameAfterTheListWasAskedForOutlivesItsAnswer() {
        val scope = Scope("https://example.com", "owner", "default")
        val noticed = linkedMapOf("gone" to Triple(scope, "Deleted", 10L), "new" to Triple(scope, "New", 30L), "named" to Triple(scope, "Named", 30L))
        settleNotices(noticed, listed = listOf("named"), askedAt = 20)
        assertEquals(listOf("new"), noticed.keys.toList())
    }

    /** One `<shortcut …>…</shortcut>` or `<share-target …>…</share-target>` block, with its whitespace collapsed. */
    private fun blocks(tag: String): List<String> =
        Regex("<$tag\\b.*?</$tag>", RegexOption.DOT_MATCHES_ALL).findAll(shortcuts)
            .map { it.value.replace(Regex("\\s+"), " ") }.toList()

    /** Every attribute of an `<intent>` inside [block], so a target can be read without guessing its order. */
    private fun attribute(block: String, name: String): String =
        Regex("android:$name=\"([^\"]*)\"").find(block)?.groupValues?.get(1).orEmpty()

    /**
     * Must 2 of Root's review: the icon's own New chat and Call Beacon are published with the chats rather than declared, because a
     * declared entry names one package and debug and stable install as .debug and .stable. Their labels are the app's own words.
     */
    @Test fun theIconOffersANewChatBesideCallBeacon() {
        assertTrue("the icon still declares New chat, which names one package", blocks("shortcut").none { it.contains("android:shortcutId=\"new_chat\"") })
        assertTrue("the icon still declares Call Beacon, which names one package", blocks("shortcut").none { it.contains("android:shortcutId=\"call_beacon\"") })
        val code = File(app, "src/main/java/dev/hermes/android/shortcuts/ConversationShortcuts.kt").readText()
        assertTrue("the icon's menu lost New chat", code.contains("internal fun newChatShortcut(") && code.contains("NEW_CHAT_SHORTCUT_ID"))
        assertTrue("the icon's menu lost Call Beacon", code.contains("internal fun callBeaconShortcut(") && code.contains("CALL_BEACON_SHORTCUT_ID"))
        assertTrue("Call Beacon skips the trusted entry", code.contains("AssistEntryActivity::class.java).setAction(Intent.ACTION_ASSIST)"))
        assertTrue("the labels do not follow the app's language", code.contains("serviceText(context, \"New chat\")") &&
            code.contains("serviceText(context, \"Call Beacon\")"))
        assertTrue("the two entries are not published with the chats", code.contains("listOf(callBeaconShortcut(context), newChatShortcut(context))"))
        // A label Android reads from a resource is English only, so neither entry may have one any more.
        assertTrue("shortcut_new_chat is still a string resource", !strings.contains("<string name=\"shortcut_new_chat\">"))
        assertTrue("shortcut_call_beacon is still a string resource", !strings.contains("<string name=\"shortcut_call_beacon\">"))
    }

    @Test fun theChatsOnTheIconAreTargetsOfTheShareSheet() {
        val target = blocks("share-target").singleOrNull()
        assertTrue("no share target is declared, so the chats on the icon cannot be shared to", target != null)
        assertEquals("the share target names another activity than the app's own share sheet", "dev.hermes.android.share.ShareActivity",
            attribute(target!!.substringAfter("<intent"), "targetClass").ifBlank { attribute(target.substringAfter("<intent"), "class") })
        assertEquals("the share target is not a share", attribute(target.substringAfter("<intent"), "action"), "android.intent.action.SEND")
        // Only a shortcut carrying this very category is the chat a share was aimed at (Intent.EXTRA_SHORTCUT_ID decides which).
        assertTrue("the share target declares no conversation category",
            target.contains("android:name=\"dev.hermes.android.category.CONVERSATION\""))
        // Text, links and the images a chat can send: the app's own share sheet handles the same three.
        listOf("text/*", "image/*", "application/*").forEach { mime ->
            assertTrue("the share target takes no $mime", target.contains("android:mimeType=\"$mime\""))
        }
        // One string, two files: the category the shortcuts are published with is the category the share target names.
        assertTrue("the code and the manifest disagree about the category",
            target.contains("android:name=\"$CONVERSATION_CATEGORY\""))
    }

    /** A chat's shortcut id is the chat's own, so its icon entry and its notice (115) name the same conversation. */
    @Test fun aChatsShortcutIdNamesThatChatAndNoOther() {
        val chat = "0b8a1e2c-0000-4000-8000-00000000abcd"
        val id = conversationShortcutId(chat)
        assertEquals("the same chat has one id", id, conversationShortcutId(chat))
        assertNotEquals("two chats never share an id", id, conversationShortcutId("0b8a1e2c-0000-4000-8000-00000000abce"))
        assertTrue("the id is not one of Beacon's chat ids", id.startsWith(CONVERSATION_SHORTCUT_PREFIX))
        assertNotEquals("a chat's id collides with the New chat entry", NEW_CHAT_SHORTCUT_ID, id)
        assertEquals("the chat the icon names is the chat it opens", chat, sessionOfShortcut(id))
        assertNull("a declared shortcut names no chat", sessionOfShortcut(NEW_CHAT_SHORTCUT_ID))
        assertNull("an id without a chat names none", sessionOfShortcut("chat-"))
        assertNull("nothing names no chat", sessionOfShortcut(null))
    }

    /** The icon shows the chats the owner is in: the newest three that Hermes gave a title to, never the assistant's chat twice. */
    @Test fun theIconShowsTheThreeNewestChatsWithWords() {
        val index = JSONObject().put("sessions", JSONArray().apply {
            put(chat("c1", "Chat one")); put(chat("c2", "Chat two")); put(chat("c3", "  ")); put(chat("c4", "Chat four"))
            put(chat("c5", "Chat five")); put(chat("beacon", "Beacon"))
        })
        assertEquals(listOf("c1", "c2", "c4"), shortcutChats(index, assistantChat = "beacon").map { it.first })
        assertEquals("Chat two", shortcutChats(index).first { it.first == "c2" }.second)
        assertTrue("an index the phone never saved shows no chat", shortcutChats(null).isEmpty())
        assertTrue("an index without rows shows no chat", shortcutChats(JSONObject()).isEmpty())
        // A chat the share sheet could not open is not put on the icon either.
        val archived = JSONObject().put("sessions", JSONArray().put(chat("c6", "Read only").put("archived", true)))
        assertTrue("an archived chat is on the icon", shortcutChats(archived).isEmpty())
    }

    @Test fun aChatLabelIsOneMenuLine() {
        assertEquals("Chat one", conversationLabel("  Chat one  "))
        assertEquals(CONVERSATION_LABEL_LIMIT, conversationLabel("x".repeat(120)).length)
        assertEquals("a chat with no title has no label", "", conversationLabel("   "))
    }

    private fun chat(id: String, title: String) = JSONObject().put("id", id).put("title", title)
}
