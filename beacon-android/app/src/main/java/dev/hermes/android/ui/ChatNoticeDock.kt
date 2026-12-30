package dev.hermes.android.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Language
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.hermes.android.ChatDockNotice
import dev.hermes.android.ChatNoticeStore
import dev.hermes.android.core.Scope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

@Composable
internal fun ChatNoticeDock(store: ChatNoticeStore, scope: Scope?, modifier: Modifier = Modifier) {
    val notices by key(store, scope) {
        remember(store, scope) { store.visible.map { rows -> rows.filter { it.scope == scope } }.distinctUntilChanged() }
            .collectAsStateWithLifecycle(emptyList())
    }
    var now by remember(scope, notices) { mutableLongStateOf(System.currentTimeMillis()) }
    // Only a notice that stood here turns grey; one Hermes cleared while this chat was away does not come up for it.
    val stood = remember(scope) { HashSet<String>() }
    val visible = notices.filter { it.visibleAt(now) && (!it.settled || it.key in stood) }
    SideEffect { visible.mapTo(stood) { it.key } }
    val expiry = visible.mapNotNull(ChatDockNotice::expiresAt).minOrNull()
    LaunchedEffect(expiry) {
        if (expiry != null) {
            delay((expiry - System.currentTimeMillis()).coerceAtLeast(1L))
            now = maxOf(expiry, System.currentTimeMillis())
        }
    }
    if (visible.isEmpty()) return
    Column(modifier.verticalScroll(rememberScrollState()).testTag("chat-notice-dock"),
        verticalArrangement = Arrangement.spacedBy(4.dp)) {
        visible.asReversed().forEach { notice -> key(notice.scope, notice.key) {
            val id = notice.scope to notice.key
            DockedNotice(notice, expanded = id in store.opened,
                toggle = { if (!store.opened.remove(id)) store.opened.add(id) }, dismiss = { store.dismiss(notice) })
        } }
    }
}

/** Hermes' level as the notice tile's state: a warning asks for attention, an error reads failed, success done. */
internal fun noticeLevelState(level: String): BeaconEventState = when (level.lowercase()) {
    "warning", "warn" -> BeaconEventState.NeedsYou
    "error", "danger" -> BeaconEventState.Failed
    "success" -> BeaconEventState.Done
    else -> BeaconEventState.None
}

/** Hermes' notice text may carry a link; the dock opens its first one. */
internal fun noticeLink(text: String): String? = Regex("https?://[^\\s)]+").find(text)?.value

@Composable
private fun DockedNotice(notice: ChatDockNotice, expanded: Boolean, toggle: () -> Unit, dismiss: () -> Unit) {
    // Measured while closed: only a notice with more to show takes a tap.
    var cut by remember(notice.text) { mutableStateOf(false) }
    val uri = androidx.compose.ui.platform.LocalUriHandler.current
    val link = remember(notice.text) { noticeLink(notice.text) }
    val shape = RoundedCornerShape(BeaconCorners.Card)
    val levelState = if (notice.settled) BeaconEventState.Done else noticeLevelState(notice.level)
    if (notice.settled) LaunchedEffect(notice) {
        delay(2_000)
        dismiss()
    }
    val frame = Modifier.fillMaxWidth().testTag("chat-notice:${notice.key}").needsYouOutline(waiting = levelState == BeaconEventState.NeedsYou, corner = 14.dp)
    val content: @Composable () -> Unit = {
        val ink = if (notice.settled) MaterialTheme.colorScheme.onSurfaceVariant else LocalContentColor.current
        Row(Modifier.padding(start = 12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            EventTile(BeaconEventKind.Notice, levelState, Modifier.testTag("notice-level:${notice.key}"))
            val detailToggle = if (notice.detail.isNotBlank() || cut || expanded) {
                val state = uiText(if (expanded) "Expanded" else "Collapsed")
                Modifier.clickable(onClickLabel = uiText(if (expanded) "Collapse" else "Expand"), onClick = toggle)
                    .semantics { stateDescription = state }
                    .testTag("notice-details:${notice.key}")
            } else Modifier
            Column(Modifier.weight(1f).then(detailToggle).padding(vertical = 8.dp)) {
                Text(notice.text, color = ink, style = MaterialTheme.typography.labelLarge, maxLines = if (expanded) Int.MAX_VALUE else 2,
                    overflow = TextOverflow.Ellipsis, onTextLayout = { if (!expanded) cut = it.hasVisualOverflow })
                if (expanded && notice.detail.isNotBlank()) Text(notice.detail, color = ink, style = MaterialTheme.typography.bodySmall)
                if (link != null) TextButton(onClick = { uri.openUri(link) },
                    modifier = Modifier.heightIn(min = 48.dp).testTag("notice-link:${notice.key}")) {
                    Icon(Icons.Rounded.Language, null, Modifier.size(16.dp)); Spacer(Modifier.width(6.dp)); Text(uiText("Open link"))
                }
            }
            // An open notice can be taller than the dock: its X stays at the top, in view.
            IconButton(onClick = dismiss, modifier = Modifier.then(if (expanded) Modifier.align(Alignment.Top) else Modifier).size(48.dp).testTag("dismiss-chat-notice:${notice.key}")) {
                Icon(Icons.Rounded.Close, uiText("Dismiss"), Modifier.size(18.dp))
            }
        }
    }
    if (LocalGlassEnabled.current) GlassPanel(frame, GlassMaterial.Regular, shape) { content() }
    else Surface(frame, shape = shape, color = MaterialTheme.colorScheme.surfaceContainerHigh, content = content)
}
