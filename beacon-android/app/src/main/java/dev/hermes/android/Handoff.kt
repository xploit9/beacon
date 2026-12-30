package dev.hermes.android

import dev.hermes.android.core.Scope
import dev.hermes.android.core.trustedOrigin
import dev.hermes.android.data.validChatSession
import dev.hermes.android.data.validNativeProfile
import dev.hermes.android.ui.NavigationLayout
import dev.hermes.android.ui.chatOnScreen

internal const val HANDOFF_ORIGIN = "dev.hermes.android.handoff.origin"
internal const val HANDOFF_PROFILE = "dev.hermes.android.handoff.profile"
internal const val HANDOFF_CHAT = "dev.hermes.android.handoff.chat"

internal data class HandoffTarget(val origin: String, val profile: String, val chat: String)
internal enum class HandoffRoute { SignIn, Refuse, Open }

internal fun handoffFields(origin: String, profile: String, chat: String): Map<String, String> =
    mapOf(HANDOFF_ORIGIN to origin, HANDOFF_PROFILE to profile, HANDOFF_CHAT to chat)

internal fun handoffTarget(origin: String, profile: String, chat: String): HandoffTarget? {
    if (origin.length > 4096 || !validNativeProfile(profile) || !validChatSession(chat)) return null
    val address = runCatching { trustedOrigin(origin) }.getOrNull() ?: return null
    return HandoffTarget(address, profile, chat)
}

internal fun handoffRoute(target: HandoffTarget, signedIn: Boolean, origin: String, profiles: Collection<String>, privateChat: Boolean?): HandoffRoute = when {
    !signedIn -> HandoffRoute.SignIn
    target.origin != origin -> HandoffRoute.Refuse
    (profiles.isNotEmpty() && target.profile !in profiles) || privateChat != false -> HandoffRoute.Refuse
    else -> HandoffRoute.Open
}

internal fun handoffAllowed(ui: AppState, chat: ChatState, scope: Scope?, layout: NavigationLayout, locked: Boolean, secure: Boolean, call: Boolean): Boolean =
    ui.authenticated && !ui.restoringSession && !ui.setupWizard && !ui.botModeEnabled && ui.tab == "Chat" &&
        chatOnScreen(ui.tab, ui.morePage, ui.showSessions, layout) && !locked && !secure && !call &&
        !chat.privateChat && !chat.confirmedDeleted && chat.projectionReady && chat.messages.isNotEmpty() &&
        ui.assistantSessionId != chat.sessionId && scope != null &&
        scope.origin == ui.origin && scope.owner.isNotBlank() && scope.owner == ui.owner && scope.profile == ui.profile &&
        scope.session.isNotBlank() && scope.session == chat.sessionId
