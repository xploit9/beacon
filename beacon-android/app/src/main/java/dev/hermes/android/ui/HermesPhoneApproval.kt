package dev.hermes.android.ui

import android.os.SystemClock
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import dev.hermes.android.agentphone.PopupOverlayGuard
import dev.hermes.android.agentphone.WindowOverlayGuard
import dev.hermes.android.assist.ContentDirection
import dev.hermes.android.core.awaitForegroundTurn
import dev.hermes.android.data.BeaconClient
import dev.hermes.android.phone.HermesPhoneCard
import dev.hermes.android.phone.HermesPhoneRequests
import dev.hermes.android.phone.PhoneCountdown
import dev.hermes.android.phone.PhoneOutcome
import dev.hermes.android.phone.PhoneRequestPreviewModel
import dev.hermes.android.phone.PhoneSpecs
import dev.hermes.android.phone.PhoneTools
import dev.hermes.android.phone.firstForAccount
import dev.hermes.android.phone.phoneRequestHasEnded
import dev.hermes.android.phone.phoneRequestPreview
import dev.hermes.android.push.KeepConnectedService
import dev.hermes.android.voice.CallToolApproval
import dev.hermes.android.voice.PhoneApprovalText
import dev.hermes.android.voice.callCardAnsweredAt
import dev.hermes.android.voice.rememberCallCardGuard
import kotlinx.coroutines.delay

/** How often an open Beacon looks for new phone requests and for a change in what this phone allows. */
internal const val PHONE_REQUEST_POLL_MILLIS = 5_000L
/** With Keep connected's link up, its own long poll carries a new request at once, so this read is the safety net only (196). */
internal const val PHONE_REQUEST_POLL_WITH_LINK_MILLIS = 30_000L

/** The foreground poll's wait: 30 s while Keep connected holds the link, 5 s otherwise (a release build has no Firebase to ring one in). */
internal fun phoneRequestPollMillis(linkUp: Boolean): Long = if (linkUp) PHONE_REQUEST_POLL_WITH_LINK_MILLIS else PHONE_REQUEST_POLL_MILLIS

/**
 * Shows the card for the oldest phone request Hermes is waiting on, and keeps Hermes told what this phone allows while Beacon is open.
 * Pushes bring requests when Beacon is closed; this is the way in when the owner taps that notification. While it is in front, a
 * request that opens another app's screen may run without a card once "Ask before Hermes acts" is off; a call to a saved contact then
 * shows the call countdown (Cancel, Call now) instead of Allow and Deny.
 */
@Composable
internal fun HermesPhoneApprovalHost(client: BeaconClient?) {
    val context = LocalContext.current
    val cards by HermesPhoneRequests.cards.collectAsStateWithLifecycle()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(client, lifecycle) {
        if (client == null) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            HermesPhoneRequests.setFront(true)
            try {
                while (true) {
                    HermesPhoneRequests.keepCurrent(context, client)
                    // Keep connected's own link brings a new request at once, so while it is up this poll is only the safety net (196).
                    // 189: the wait runs on the clock every screen poll shares, so this read leaves with the list and the chat watch.
                    awaitForegroundTurn(phoneRequestPollMillis(KeepConnectedService.status(context) == KeepConnectedService.STATUS_CONNECTED))
                }
            } finally { HermesPhoneRequests.setFront(false) }
        }
    }
    // Only the signed-in account's requests are shown; another account's wait for its own sign-in.
    val card = cards.firstForAccount(client?.scope ?: return) ?: return
    HermesPhoneApproval(card)
}

@Composable
internal fun HermesPhoneApproval(card: HermesPhoneCard, elapsed: () -> Long = SystemClock::elapsedRealtime) {
    val context = LocalContext.current
    // Outside the card's own key: a card that takes another's place waits, so a second tap never allows it unread.
    val guarded = rememberCallCardGuard(card.request.id)
    var later by remember { mutableStateOf(emptySet<String>()) }
    if (card.request.id in later) return
    key(card) { ApprovalCardOnScreen(card.request.id, { _, visible -> card.onScreen = visible }) }
    val blocked = rememberCancelOutOfReach()
    var busy by remember(card.request.id) { mutableStateOf(false) }
    var ended by remember(card.request.id) { mutableStateOf(false) }
    var retry by remember(card.request.id) { mutableStateOf(false) }
    var locked by remember(card.request.id) { mutableStateOf(HermesPhoneRequests.locked(context)) }
    var now by remember(card.request.id) { mutableLongStateOf(elapsed()) }
    LaunchedEffect(card.request.id) {
        while (true) {
            now = elapsed()
            locked = HermesPhoneRequests.locked(context)
            delay(1_000)
        }
    }
    // A call counts down once, only while fresh and with Cancel in reach; every other card uses Allow and Deny, also after the unlock.
    var countdownOver by remember(card.request.id) { mutableStateOf(false) }
    val counting = remember(card) {
        !card.countdownAnswered &&
            PhoneCountdown.startsAtFirstDraw(card.held.countdown, card.held.askedAt, elapsed(), blocked()).also { if (!it) card.answerCountdown() }
    } && !countdownOver
    val voiceDeny by card.voiceDeny.collectAsStateWithLifecycle()
    val voiceOutcome = voiceDeny?.outcome
    LaunchedEffect(voiceOutcome) {
        if (voiceOutcome == PhoneOutcome.Retry) retry = true
    }
    // The card a live call shows for the same request: the headline, who or where, the details and the notes or message, whole.
    val shown = card.card
    val locale = uiLocale()
    val targetPreview = phoneRequestPreview(card.request.tool, card.request.args, shown, locale = locale)
    val headline = phoneLineText(shown.headline)
    val details = shown.details().map { phoneLineText(it) }
    val onAllow = {
        // The next card waits a moment for this, also a countdown and one that comes when this card has gone.
        callCardAnsweredAt = SystemClock.elapsedRealtime()
        busy = true
        retry = false
        // On the app's own scope: a rotation or a fold cannot take a tapped Allow with the card.
        HermesPhoneRequests.launchDecision {
            val outcome = HermesPhoneRequests.approve(context, card)
            busy = false
            if (outcome == PhoneOutcome.Locked) locked = true
            if (outcome == PhoneOutcome.Retry) retry = true
            if (outcome == PhoneOutcome.Expired || outcome == PhoneOutcome.Gone) ended = true
            if (outcome in setOf(PhoneOutcome.Locked, PhoneOutcome.Retry, PhoneOutcome.Expired, PhoneOutcome.Gone)) countdownOver = true
        }
        Unit
    }
    val onDeny = {
        callCardAnsweredAt = SystemClock.elapsedRealtime()
        busy = true
        retry = false
        HermesPhoneRequests.launchDecision {
            val outcome = HermesPhoneRequests.deny(context, card)
            busy = false
            if (outcome == PhoneOutcome.Retry) retry = true
            if (outcome == PhoneOutcome.Expired || outcome == PhoneOutcome.Gone) ended = true
            if (outcome in setOf(PhoneOutcome.Retry, PhoneOutcome.Expired, PhoneOutcome.Gone)) countdownOver = true
        }
        Unit
    }
    if (counting && voiceDeny == null && !ended && card.request.deadline > now) {
        key(card) {
            PhoneCallCountdownDialog(
                CallToolApproval(card.request.id, card.request.id, card.request.tool, "", busy = busy,
                    phone = PhoneApprovalText(headline, shown.target, details.joinToString("\n"), shown.preview, card.held.countdown, card.held.askedAt, previewModel = targetPreview)),
                onDecision = { choice ->
                    if (card.answerCountdown()) {
                        if (choice == "deny") onDeny() else onAllow()
                    } else if (!busy) countdownOver = true // refused in the shade: the plain card, not a dead "Calling in 0"
                },
                now = elapsed,
                locked = blocked,
                onStop = { card.answerCountdown(); countdownOver = true },
                onCountingShown = { _, visible -> card.showCountdown(visible) },
            )
        }
        return
    }
    key(card.request.id) { PhoneApprovalCard(
        headline = headline,
        expired = ended || phoneRequestHasEnded(voiceOutcome) || card.request.deadline <= now,
        locked = locked,
        busy = busy || guarded || (voiceDeny != null && voiceOutcome == null),
        onAllow = onAllow,
        onDeny = onDeny,
        onClose = { HermesPhoneRequests.dismiss(context, card) },
        onLater = { later = later + card.request.id },
        target = shown.target,
        details = details,
        preview = shown.preview,
        targetPreview = targetPreview,
        retry = retry,
        tool = card.request.tool,
    ) }
}

/**
 * The card the owner sees before Hermes uses their phone: exactly what it will do, with Allow and Deny. Allow waits for an unlocked
 * phone; an expired request can only be closed. [retry] says the answer did not get through and the owner can tap again.
 */
@Composable
internal fun PhoneApprovalCard(
    headline: String,
    expired: Boolean,
    locked: Boolean,
    busy: Boolean,
    onAllow: () -> Unit,
    onDeny: () -> Unit,
    onClose: () -> Unit,
    onLater: () -> Unit = {},
    target: String = "",
    details: List<String> = emptyList(),
    preview: String = "",
    targetPreview: PhoneRequestPreviewModel = PhoneRequestPreviewModel.None,
    retry: Boolean = false,
    tool: String = "",
) {
    // The answer is shown the moment the finger lands; busy keeps the card from taking another one until Hermes answers.
    var chosen by remember { mutableStateOf<String?>(null) }
    val haptics = rememberBeaconHaptics()
    LaunchedEffect(busy, expired, locked, retry) { if (!busy && (expired || locked || retry)) chosen = null }
    val capability = PhoneSpecs.get(tool)?.capability
    if (!expired) WindowOverlayGuard()
    AlertDialog(
        onDismissRequest = if (expired) onClose else onLater,
        properties = DialogProperties(dismissOnClickOutside = false),
        icon = capability?.let { cap -> @Composable { Icon(capabilityIcon(cap), null) } },
        title = { PopupOverlayGuard(); Text(uiText("Hermes wants to use your phone")) },
        text = {
            val scroll = rememberScrollState()
            // A fade at the bottom shows while there is more to read; Deny and Allow stay in the dialog's own button row.
            Column(Modifier.then(if (PhoneTools.isWrite(tool)) Modifier.background(MaterialTheme.colorScheme.primary.copy(alpha = .06f)).testTag("phone-request-tint") else Modifier)
                .heightIn(max = 420.dp).verticalScrollFade(scroll).verticalScroll(scroll), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(headline, style = MaterialTheme.typography.titleMedium, modifier = Modifier.testTag("phone-request-line"))
                PhoneRequestPreviewView(targetPreview)
                if (target.isNotBlank()) Text(target, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.testTag("phone-request-target"))
                details.forEach { Text(it, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.testTag("phone-request-detail")) }
                if (preview.isNotBlank()) {
                    // The notes or message read in their own direction, whatever the interface language.
                    Surface(shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.surfaceContainerLow) {
                        Text(preview, Modifier.fillMaxWidth().padding(12.dp).testTag("phone-request-preview"), style = MaterialTheme.typography.bodyMedium.merge(ContentDirection))
                    }
                }
                if (chosen != null && !expired && !locked && !retry) Text(uiText(if (chosen == "allow") "Allowing…" else "Denying…"), Modifier.testTag("phone-request-choice"), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.primary)
                if (expired) Text(uiText("This request expired."), modifier = Modifier.testTag("phone-request-note"))
                else if (locked) Text(uiText("Unlock your phone to allow this."), modifier = Modifier.testTag("phone-request-note"))
                else if (retry) Text(uiText("Hermes didn't answer. Try again."), modifier = Modifier.testTag("phone-request-note"))
            }
        },
        confirmButton = {
            if (expired) TextButton(onClick = onClose, modifier = Modifier.heightIn(min = 48.dp).testTag("phone-request-close")) { Text(uiText("Done")) }
            else Button(onClick = { chosen = "allow"; haptics.allow(); onAllow() }, enabled = !locked && !busy, modifier = Modifier.heightIn(min = 48.dp).testTag("phone-request-allow")) { Text(uiText(if (chosen == "allow") "Allowing…" else "Allow once")) }
        },
        dismissButton = {
            if (!expired) OutlinedButton(onClick = { chosen = "deny"; haptics.deny(); onDeny() }, enabled = !busy, modifier = Modifier.heightIn(min = 48.dp).testTag("phone-request-deny")) { Text(uiText(if (chosen == "deny") "Denying…" else "Deny")) }
        },
    )
}
