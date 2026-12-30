package dev.hermes.android.ui

import android.view.KeyEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class KeyboardShortcutsTest {
    private fun shortcut(
        keyCode: Int,
        action: Int = KeyEvent.ACTION_DOWN,
        ctrl: Boolean = false,
        shift: Boolean = false,
        alt: Boolean = false,
        meta: Boolean = false,
        repeat: Int = 0,
    ): KeyboardShortcut? = keyboardShortcut(keyCode, action, ctrl, shift, alt, meta, repeat)

    @Test fun ctrlNStartsANewChat() {
        assertEquals(KeyboardShortcut.NewChat, shortcut(KeyEvent.KEYCODE_N, ctrl = true))
    }

    @Test fun ctrlKOpensOrFocusesChatSearch() {
        assertEquals(KeyboardShortcut.FindChat, shortcut(KeyEvent.KEYCODE_K, ctrl = true))
    }

    @Test fun plainEscapeDismisses() {
        assertEquals(KeyboardShortcut.Dismiss, shortcut(KeyEvent.KEYCODE_ESCAPE))
    }

    @Test fun keyUpRepeatsAndModifiedChordsAreNotShortcuts() {
        assertNull(shortcut(KeyEvent.KEYCODE_N, action = KeyEvent.ACTION_UP, ctrl = true))
        assertNull(shortcut(KeyEvent.KEYCODE_N, ctrl = true, repeat = 1))
        assertNull(shortcut(KeyEvent.KEYCODE_N, ctrl = true, shift = true))
        assertNull(shortcut(KeyEvent.KEYCODE_K, ctrl = true, alt = true))
        assertNull(shortcut(KeyEvent.KEYCODE_N, ctrl = true, meta = true))
        assertNull(shortcut(KeyEvent.KEYCODE_ESCAPE, ctrl = true))
    }

    @Test fun normalTypingAndExistingComposerKeysAreNotClaimed() {
        assertNull(shortcut(KeyEvent.KEYCODE_A))
        assertNull(shortcut(KeyEvent.KEYCODE_N))
        assertNull(shortcut(KeyEvent.KEYCODE_K))
        assertNull(shortcut(KeyEvent.KEYCODE_ENTER))
        assertNull(shortcut(KeyEvent.KEYCODE_ENTER, ctrl = true))
        assertNull(shortcut(KeyEvent.KEYCODE_V, ctrl = true))
    }

    @Test fun systemShortcutListAdvertisesEveryChordMetaSlashLists() {
        val lookedUp = mutableListOf<String>()
        val shortcuts = systemKeyboardShortcuts { key ->
            lookedUp += key
            "localized:$key"
        }
        assertEquals(listOf("New chat", "Find in chat", "Call", "Previous chat", "Next chat"), lookedUp)
        assertEquals(
            listOf(
                SystemKeyboardShortcut("localized:New chat", KeyEvent.KEYCODE_N, KeyEvent.META_CTRL_ON),
                SystemKeyboardShortcut("localized:Find in chat", KeyEvent.KEYCODE_K, KeyEvent.META_CTRL_ON),
                SystemKeyboardShortcut("localized:Call", KeyEvent.KEYCODE_C, KeyEvent.META_CTRL_ON or KeyEvent.META_SHIFT_ON),
                SystemKeyboardShortcut("localized:Previous chat", KeyEvent.KEYCODE_LEFT_BRACKET, KeyEvent.META_CTRL_ON),
                SystemKeyboardShortcut("localized:Next chat", KeyEvent.KEYCODE_RIGHT_BRACKET, KeyEvent.META_CTRL_ON),
            ),
            shortcuts,
        )
    }

    @Test fun ctrlShiftCCallsAndCtrlBracketsSwitchChats() {
        assertEquals(KeyboardShortcut.Call, shortcut(KeyEvent.KEYCODE_C, ctrl = true, shift = true))
        assertEquals(KeyboardShortcut.PreviousChat, shortcut(KeyEvent.KEYCODE_LEFT_BRACKET, ctrl = true))
        assertEquals(KeyboardShortcut.NextChat, shortcut(KeyEvent.KEYCODE_RIGHT_BRACKET, ctrl = true))
        // The chords the app already had are unchanged.
        assertEquals(KeyboardShortcut.NewChat, shortcut(KeyEvent.KEYCODE_N, ctrl = true))
        assertEquals(KeyboardShortcut.FindChat, shortcut(KeyEvent.KEYCODE_K, ctrl = true))
        assertEquals(KeyboardShortcut.Dismiss, shortcut(KeyEvent.KEYCODE_ESCAPE))
    }

    @Test fun theNewChordsLeavePlainKeysAndOtherModifiersAlone() {
        assertNull("C alone types", shortcut(KeyEvent.KEYCODE_C))
        assertNull("plain brackets type", shortcut(KeyEvent.KEYCODE_LEFT_BRACKET))
        assertNull(shortcut(KeyEvent.KEYCODE_C, ctrl = true))
        assertNull(shortcut(KeyEvent.KEYCODE_C, ctrl = true, shift = true, alt = true))
        assertNull(shortcut(KeyEvent.KEYCODE_LEFT_BRACKET, ctrl = true, shift = true))
        assertNull(shortcut(KeyEvent.KEYCODE_LEFT_BRACKET, alt = true))
        assertNull(shortcut(KeyEvent.KEYCODE_C, action = KeyEvent.ACTION_UP, ctrl = true, shift = true))
        assertNull(shortcut(KeyEvent.KEYCODE_RIGHT_BRACKET, ctrl = true, repeat = 1))
    }

    @Test fun theNextChatIsTheRowAfterTheOpenOneAndWrapsAtEitherEnd() {
        val keys = listOf("work:one", "work:two", "work:three")
        assertEquals("work:two", chatSwitchTarget(keys, "work:one", 1))
        assertEquals("work:one", chatSwitchTarget(keys, "work:three", 1))
        assertEquals("work:three", chatSwitchTarget(keys, "work:one", -1))
        assertEquals("work:one", chatSwitchTarget(keys, "work:two", -1))
        assertEquals("with no open chat the first row opens", "work:one", chatSwitchTarget(keys, "", 1))
        assertNull(chatSwitchTarget(emptyList(), "work:one", 1))
    }

    @Test fun theCallShortcutAsksOnlyWhenTheCallButtonWould() {
        assertTrue(callShortcutReady(canonical = true, callAvailable = true, callActive = false, readOnly = false, streaming = false, offered = true))
        assertFalse("a reply is streaming", callShortcutReady(true, true, false, false, true, true))
        assertFalse("a read-only chat cannot call", callShortcutReady(true, true, false, true, false, true))
        assertFalse("this chat is already in a call", callShortcutReady(true, true, true, false, false, true))
        assertFalse("Hermes does not offer calls", callShortcutReady(true, true, false, false, false, false))
        assertFalse("not this account's chat", callShortcutReady(false, true, false, false, false, true))
        assertFalse("a send is still held", callShortcutReady(true, true, false, false, false, true, heldBySend = true))
    }

    @Test fun escapeDismissesTopmostLiveSurfaceBeforeSearch() {
        assertEquals(
            DismissTarget.ModelSheet,
            topmostDismissTarget(catalogOpen = true, searchOpen = true),
        )
        assertEquals(
            DismissTarget.Search,
            topmostDismissTarget(catalogOpen = false, searchOpen = true),
        )
        assertNull(topmostDismissTarget(catalogOpen = false, searchOpen = false))
    }

    @Test fun composerPickerHandlerOutranksChatAndHistoryAndClaimsOnlyDismiss() {
        val registry = WindowShortcutRegistry()
        val composerOwner = Any()
        val historyOwner = Any()
        val chatOwner = Any()
        var composerDismissals = 0
        var historyCalls = 0
        var chatCalls = 0
        fun claim(shortcut: KeyboardShortcut?) = composerPickerShortcutFor(shortcut) { composerDismissals++ }

        assertFalse("Ctrl+K is left for the chat or History handler", claim(KeyboardShortcut.FindChat))
        assertFalse("Ctrl+N is left for the chat or History handler", claim(KeyboardShortcut.NewChat))
        assertFalse("No shortcut is not claimed", claim(null))
        assertEquals(0, composerDismissals)
        assertTrue("plain Dismiss is claimed", claim(KeyboardShortcut.Dismiss))
        assertEquals(1, composerDismissals)

        registry.register(chatOwner, 20) { chatCalls++; true }
        registry.register(historyOwner, 30) { historyCalls++; true }
        registry.register(composerOwner, 50) { composerPickerShortcutFor(KeyboardShortcut.Dismiss) { composerDismissals++ } }
        val event = KeyEvent(0L, 0L, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ESCAPE, 0, 0)
        assertTrue(registry.dispatch(event))
        assertEquals("composer 50 claims Dismiss before History 30 and chat 20", 2, composerDismissals)
        assertEquals(0, historyCalls)
        assertEquals(0, chatCalls)

        registry.unregister(composerOwner)
        assertTrue(registry.dispatch(event))
        assertEquals("History 30 outranks chat 20 after composer is gone", 1, historyCalls)
        assertEquals(0, chatCalls)

        registry.unregister(historyOwner)
        assertTrue(registry.dispatch(event))
        assertEquals("chat 20 receives the fall-through", 1, chatCalls)
    }

    @Test fun windowShortcutRegistryRoutesToTheHighestPriorityPane() {
        val registry = WindowShortcutRegistry()
        val event = KeyEvent(0L, 0L, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_K, 0, KeyEvent.META_CTRL_ON)
        val history = Any()
        val chat = Any()
        var routed = ""
        registry.register(history, 10) { routed = "history"; true }
        assertTrue(registry.dispatch(event))
        assertEquals("history", routed)

        registry.register(chat, 20) { routed = "chat"; true }
        assertTrue(registry.dispatch(event))
        assertEquals("chat", routed)

        registry.unregister(chat)
        registry.register(history, 30) { routed = "drawer"; true }
        assertTrue(registry.dispatch(event))
        assertEquals("drawer", routed)

        registry.unregister(history)
        assertFalse(registry.dispatch(event))
    }

    @Test fun windowShortcutRegistryFallsThroughWhenAHigherModalDeclines() {
        val registry = WindowShortcutRegistry()
        val event = KeyEvent(0L, 0L, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_K, 0, KeyEvent.META_CTRL_ON)
        val modal = Any()
        val chat = Any()
        var declined = false
        var routed = ""
        registry.register(modal, 40) { declined = true; false }
        registry.register(chat, 20) { routed = "chat"; true }
        assertTrue(registry.dispatch(event))
        assertTrue("the higher modal was offered the key", declined)
        assertEquals("an unclaimed shortcut reaches the normal active-pane handler", "chat", routed)
    }
}
