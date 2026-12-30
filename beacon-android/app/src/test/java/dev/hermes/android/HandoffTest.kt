package dev.hermes.android

import org.junit.Assert.*
import org.junit.Test

class HandoffTest {
    @Test fun payloadContainsOnlyTheThreeAllowedValues() {
        val fields = handoffFields("https://example.com", "default", "chat-1")
        assertEquals(mapOf("dev.hermes.android.handoff.origin" to "https://example.com", "dev.hermes.android.handoff.profile" to "default", "dev.hermes.android.handoff.chat" to "chat-1"), fields)
    }

    @Test fun malformedFieldsAreRefused() {
        assertNull(handoffTarget("https://example.com/path", "default", "chat-1"))
        assertNull(handoffTarget("https://example.com", "../bad", "chat-1"))
        assertNull(handoffTarget("https://example.com", "default", "../bad"))
        assertNull(handoffTarget("https://example.com", "default", ""))
        assertNotNull(handoffTarget("https://example.com", "default", "chat-1"))
    }

    @Test fun receiverNeverUsesForeignOrPrivateChat() {
        val target = requireNotNull(handoffTarget("https://example.com", "default", "chat-1"))
        assertEquals(HandoffRoute.SignIn, handoffRoute(target, false, "https://example.com", setOf("default"), false))
        assertEquals(HandoffRoute.SignIn, handoffRoute(target, false, "", emptySet(), false))
        assertEquals(HandoffRoute.Refuse, handoffRoute(target, true, "https://other.example.com", setOf("default"), false))
        assertEquals(HandoffRoute.Refuse, handoffRoute(target, true, "", emptySet(), false))
        assertEquals(HandoffRoute.Refuse, handoffRoute(target, true, "https://example.com", setOf("other"), false))
        assertEquals(HandoffRoute.Refuse, handoffRoute(target, true, "https://example.com", setOf("default"), true))
        assertEquals(HandoffRoute.Refuse, handoffRoute(target, true, "https://example.com", setOf("default"), null))
        assertEquals(HandoffRoute.SignIn, handoffRoute(target, false, "", emptySet(), null))
        assertEquals(HandoffRoute.Open, handoffRoute(target, true, "https://example.com", setOf("default"), false))
        assertEquals(HandoffRoute.Open, handoffRoute(target, true, "https://example.com", emptySet(), false))
    }

    @Test fun sendingIsRestrictedToAnOpenOrdinaryChat() {
        val scope = dev.hermes.android.core.Scope("https://example.com", "owner", "default", "chat-1")
        val ui = AppState(origin = scope.origin, owner = scope.owner, profile = scope.profile, authenticated = true, restoringSession = false)
        val chat = ChatState(sessionId = scope.session, messages = listOf(Message("1", "user", "Hello")))
        val layout = dev.hermes.android.ui.NavigationLayout.Page
        fun allowed(u: AppState = ui, c: ChatState = chat, s: dev.hermes.android.core.Scope? = scope, locked: Boolean = false, secure: Boolean = false, call: Boolean = false) =
            handoffAllowed(u, c, s, layout, locked, secure, call)
        assertTrue(allowed())
        assertFalse(allowed(u = ui.copy(authenticated = false)))
        assertFalse(allowed(u = ui.copy(setupWizard = true)))
        assertFalse(allowed(u = ui.copy(tab = "Beacon")))
        assertFalse(allowed(u = ui.copy(assistantSessionId = chat.sessionId)))
        assertFalse(allowed(u = ui.copy(showSessions = true)))
        assertFalse(allowed(c = chat.copy(messages = emptyList())))
        assertFalse(allowed(c = chat.copy(privateChat = true)))
        assertFalse(allowed(c = chat.copy(confirmedDeleted = true)))
        assertFalse(allowed(s = null))
        assertFalse(allowed(u = ui.copy(owner = ""), s = scope.copy(owner = "")))
        assertFalse(allowed(locked = true))
        assertFalse(allowed(secure = true))
        assertFalse(allowed(call = true))
    }
}
