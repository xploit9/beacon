package dev.hermes.android.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import dev.hermes.android.ChatState

/** The shared History presence, kept live by this chat's own frame and the History inventory. */
internal fun chatHeaderPresence(chat: ChatState, onCall: Boolean, connected: Boolean, history: BeaconPresence): BeaconPresence {
    val live = chatPresenceOf(chat, onCall = onCall, connected = true)
    return when {
        live != BeaconPresence.Idle -> live
        history != BeaconPresence.Idle -> history
        !connected -> BeaconPresence.Offline
        else -> BeaconPresence.Idle
    }
}

@Composable
internal fun ChatHeaderAvatar(
    title: String,
    sessionId: String,
    presence: BeaconPresence,
    beacon: Boolean,
    modifier: Modifier = Modifier,
) {
    Box(modifier.size(48.dp).testTag("chat-header-avatar"), contentAlignment = Alignment.Center) {
        ChatAvatar(title, sessionId, size = 40.dp, beacon = beacon, known = sessionId.isNotBlank())
        BeaconPresenceRing(presence, 48.dp, Modifier.matchParentSize(), chat = sessionId)
    }
}
