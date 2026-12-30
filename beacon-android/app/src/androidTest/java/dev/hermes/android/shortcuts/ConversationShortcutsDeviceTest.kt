package dev.hermes.android.shortcuts

import android.content.Intent
import android.content.pm.ShortcutManager
import androidx.test.core.app.ApplicationProvider
import dev.hermes.android.BeaconActivity
import dev.hermes.android.BeaconApplication
import dev.hermes.android.assist.AssistEntryActivity
import dev.hermes.android.push.serviceText
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rows 161 and 55 on a device: the chats the owner is in are really on the icon as long-lived conversation shortcuts, New chat and Call
 * Beacon are published there with them, and a chat's own entry reaches that chat. Only this platform can answer what a shortcut *is* —
 * the JVM case ([ConversationShortcutsTest]) reads the files, this one asks the phone's own shortcut service.
 */
class ConversationShortcutsDeviceTest {
    private val app get() = ApplicationProvider.getApplicationContext<BeaconApplication>()
    private val manager get() = app.getSystemService(ShortcutManager::class.java)

    @After fun noFixtureChatStaysOnTheIcon() = clear(app)

    private fun index(vararg chats: Pair<String, String>) = JSONObject().put("sessions", JSONArray().apply {
        chats.forEach { (id, title) -> put(JSONObject().put("id", id).put("title", title)) }
    })

    /** The icon carries the newest three, each a long-lived conversation that opens its own chat. */
    @Test fun theIconCarriesTheChatsTheOwnerIsInAsConversations() {
        publish(app, index("fixture-chat-1" to "Fixture one", "fixture-chat-2" to "Fixture two",
            "fixture-chat-3" to "Fixture three", "fixture-chat-4" to "Fixture four"))
        val published = manager.dynamicShortcuts
        // The platform orders the menu itself (rank, then its own use), so the three newest are what is asserted here; the order
        // the app asks for is the JVM case's (shortcutChats). The icon's own two entries are published beside them and are not chats.
        assertEquals("the icon does not carry the three newest chats", setOf("fixture-chat-1", "fixture-chat-2", "fixture-chat-3"),
            published.mapNotNull { sessionOfShortcut(it.id) }.toSet())
        published.filter { sessionOfShortcut(it.id) != null }.forEach { info ->
            assertEquals("${info.id} is not a conversation", true, info.categories.orEmpty().contains(CONVERSATION_CATEGORY))
            assertEquals("${info.id} is not a messaging conversation", true, info.categories.orEmpty().contains(PLATFORM_CONVERSATION_CATEGORY))
            // Long-lived and the chat's person are @SystemApi (hidden-API restricted from the app), so what a device can read
            // here is what the launcher is offered: the two categories, the locus and the chat itself.
            // The same three things a notification names for this chat (115): the shortcut, the locus, and the chat itself.
            assertEquals("${info.id} has no locus", sessionOfShortcut(info.id), info.locusId?.id)
            assertEquals("${info.id} opens something else", OPEN_CHAT_ACTION, info.intent?.action)
            assertEquals("${info.id} opens no chat", "beacon://chat/${sessionOfShortcut(info.id)}", info.intent?.dataString)
            assertEquals("${info.id} leaves Beacon", BeaconActivity::class.java.name, info.intent?.component?.className)
            assertNotNull("${info.id} does not resolve", app.packageManager.resolveActivity(info.intent!!, 0))
        }
        assertEquals("the menu draws the chat's own title", "Fixture one",
            published.first { sessionOfShortcut(it.id) == "fixture-chat-1" }.shortLabel?.toString())
    }

    /** A notice's chat follows the icon's fixed Call Beacon and New chat entries. */
    @Test fun aChatsOwnEntryGoesInFrontOfTheIcon() {
        publish(app, index("fixture-chat-1" to "Fixture one", "fixture-chat-2" to "Fixture two"))
        ensure(app, "fixture-chat-9", "Fixture nine")
        val shortcuts = manager.dynamicShortcuts.associateBy { it.id }
        val chat = requireNotNull(shortcuts[conversationShortcutId("fixture-chat-9")])
        assertTrue("notice chat displaced Call Beacon", requireNotNull(shortcuts[CALL_BEACON_SHORTCUT_ID]).rank < chat.rank)
        assertTrue("notice chat displaced New chat", requireNotNull(shortcuts[NEW_CHAT_SHORTCUT_ID]).rank < chat.rank)
        assertEquals("Fixture nine", chat.shortLabel?.toString())
    }

    /**
     * Must 2: Call Beacon and New chat are published with the chats rather than declared, because a declared entry names one package and
     * debug and stable install as .debug and .stable. The published Call Beacon is the trusted assist entry, in this build's package.
     */
    @Test fun theIconsOwnEntriesArePublished() {
        publish(app, index("fixture-chat-1" to "Fixture one", "fixture-chat-2" to "Fixture two",
            "fixture-chat-3" to "Fixture three"))
        val published = manager.dynamicShortcuts.associateBy { it.id }
        val call = requireNotNull(published[CALL_BEACON_SHORTCUT_ID]) { "the icon lost Call Beacon: ${published.keys}" }
        val newChat = requireNotNull(published[NEW_CHAT_SHORTCUT_ID]) { "the icon has no New chat entry: ${published.keys}" }
        assertEquals("Call Beacon is not the trusted assist entry", Intent.ACTION_ASSIST, call.intent?.action)
        assertEquals("Call Beacon names another package", app.packageName, call.intent?.component?.packageName)
        assertEquals("Call Beacon leaves Beacon", AssistEntryActivity::class.java.name, call.intent?.component?.className)
        assertNotNull("Call Beacon does not resolve", app.packageManager.resolveActivity(call.intent!!, 0))
        assertEquals("Call Beacon does not follow the app's language", serviceText(app, "Call Beacon"), call.shortLabel?.toString())
        assertEquals(NEW_CHAT_ACTION, newChat.intent?.action)
        assertEquals(BeaconActivity::class.java.name, newChat.intent?.component?.className)
        assertEquals("New chat names another package", app.packageName, newChat.intent?.component?.packageName)
        assertNotNull("the New chat entry does not resolve", app.packageManager.resolveActivity(newChat.intent!!, 0))
        assertEquals("the New chat entry opens no empty chat", NEW_CHAT_TARGET, chatTargetOf(newChat.intent))
        assertEquals("New chat does not follow the app's language", serviceText(app, "New chat"), newChat.shortLabel?.toString())
        // Nothing is declared any more: a declared entry is the one that named a package no build type installs.
        assertTrue("the icon still declares its entries: ${manager.manifestShortcuts.map { it.id }}", manager.manifestShortcuts.isEmpty())
    }
}
