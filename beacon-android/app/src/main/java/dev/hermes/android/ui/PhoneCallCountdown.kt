package dev.hermes.android.ui

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.PowerManager
import android.os.SystemClock
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Call
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.hermes.android.BeaconApplication
import dev.hermes.android.CallToolApprovalDialog
import dev.hermes.android.agentphone.WindowOverlayGuard
import dev.hermes.android.agentphone.rememberInSmallWindow
import dev.hermes.android.phone.PhoneCountdown
import dev.hermes.android.phone.PhoneLine
import dev.hermes.android.phone.PhoneTools
import dev.hermes.android.phone.deviceLockedNow
import dev.hermes.android.voice.CallToolApproval
import dev.hermes.android.voice.PhoneApprovalText
import dev.hermes.android.voice.callToolApprovalErrorMessage
import dev.hermes.android.voice.hapticsEnabled
import kotlinx.coroutines.delay
import java.util.concurrent.atomic.AtomicBoolean

/**
 * One running countdown for a call the owner asked for in a live call or the assistant overlay: [left] whole seconds to go, [elapsed]
 * milliseconds so far, and the two ways to answer early. The call is placed when the countdown ends; [cancel], [dismiss] (Back) or the
 * call ending first is a no: nothing is dialled. [dismiss] and the countdown answer once.
 */
internal class CountdownRun(val seconds: Int, val elapsed: Long, val left: Int, val cancel: () -> Unit, val callNow: () -> Unit, val dismiss: () -> Unit)

/** The contact's avatar letter for the countdown ring: the name's first letter, or the action's when only a number is known. */
internal fun phoneCountdownLetter(card: PhoneApprovalText): String {
    card.target.trim().firstOrNull { it.isLetter() }?.let { return it.uppercase() }
    // Only a number is known: the name is the action's second word ("Call Mona Test" -> M), else there is no letter.
    val words = card.action.trim().split(Regex("\\s+")).filter { word -> word.any(Char::isLetter) }
    return words.drop(1).firstOrNull()?.firstOrNull { it.isLetter() }?.uppercase() ?: "#"
}

/** The ring's remaining share: real time with motion on, whole-second steps under reduced motion (idea 405). */
internal fun countdownRingFraction(run: CountdownRun, motionEnabled: Boolean): Float =
    if (!motionEnabled) run.left.coerceAtLeast(0) / run.seconds.coerceAtLeast(1).toFloat()
    else 1f - (run.elapsed / (run.seconds * 1000f)).coerceIn(0f, 1f)

/** Nobody can press Cancel now: the phone is locked, its screen is off, or Beacon is the small window over other apps. No call is placed by itself then. */
@Composable
internal fun rememberCancelOutOfReach(): () -> Boolean {
    val context = LocalContext.current
    val activity = LocalActivity.current
    return remember(context, activity) { {
        deviceLockedNow(context) || activity?.isInPictureInPictureMode == true || context.getSystemService(PowerManager::class.java)?.isInteractive == false
    } }
}

/** Stops a live call's countdown where the request is kept ([dev.hermes.android.voice.CallController.stopCountdown]), so no redraw, fold or unlock starts it again. */
@Composable
internal fun rememberCountdownStop(requestId: String): () -> Unit {
    val app = LocalContext.current.applicationContext as BeaconApplication
    return remember(app, requestId) { { app.calls.stopCountdown(requestId) } }
}

/** How often (in 40 ms steps) a running countdown looks whether Cancel is in reach. */
private const val LOCK_CHECK_EVERY = 6

/**
 * Runs [approval]'s countdown while the composable that remembers it is on screen, and null for an approval that has none. Leaving is
 * never an answer: once Beacon is not on screen (the lifecycle stops), the screen goes off, the phone locks, folds or turns, or Beacon
 * becomes the small window, [onStop] ends the countdown for good and the call waits for the tap. So does a card first drawn like that,
 * and a countdown that ends under another window. [locked] says that Cancel is out of reach (the phone's own state unless a test gives another).
 */
@Composable
internal fun rememberCountdownRun(
    approval: CallToolApproval,
    onDecision: (String) -> Unit,
    now: () -> Long = SystemClock::elapsedRealtime,
    locked: () -> Boolean = rememberCancelOutOfReach(),
    onStop: () -> Unit = rememberCountdownStop(approval.requestId),
): CountdownRun? {
    val card = approval.phone ?: return null
    if (card.countdown <= 0) return null
    // A card that waited before it was drawn (the screen was off) is old news: no countdown, the caller shows the plain Allow / Deny.
    val seconds = remember(approval.requestId) { if (locked()) 0 else PhoneCountdown.secondsAt(card.countdown, card.askedAt, now()) }
    if (seconds == 0) {
        LaunchedEffect(approval.requestId) { onStop() }
        return null
    }
    var elapsed by remember(approval.requestId) { mutableLongStateOf(0L) }
    // The first choice wins, once: the countdown ending or stopping, or a button.
    val answered = remember(approval.requestId) { AtomicBoolean(false) }
    fun answer(choice: String) { if (answered.compareAndSet(false, true)) onDecision(choice) }
    fun stop() { if (answered.compareAndSet(false, true)) onStop() }
    val owner = LocalLifecycleOwner.current
    val context = LocalContext.current
    val lockedNow by rememberUpdatedState(locked)
    DisposableEffect(owner, approval.requestId) {
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_STOP) stop() }
        owner.lifecycle.addObserver(observer)
        onDispose { owner.lifecycle.removeObserver(observer) }
    }
    // The overlay is no activity, so nothing stops it when the screen goes off: the broadcast does.
    DisposableEffect(context, approval.requestId) {
        val screenOff = object : BroadcastReceiver() { override fun onReceive(context: Context, intent: Intent) { stop() } }
        val registered = runCatching { ContextCompat.registerReceiver(context, screenOff, IntentFilter(Intent.ACTION_SCREEN_OFF), ContextCompat.RECEIVER_NOT_EXPORTED) }.isSuccess
        onDispose { if (registered) runCatching { context.unregisterReceiver(screenOff) } }
    }
    LaunchedEffect(approval.requestId) {
        val started = now()
        var steps = 0
        while (!answered.get()) {
            if (steps++ % LOCK_CHECK_EVERY == 0 && lockedNow()) { stop(); break }
            elapsed = now() - started
            if (PhoneCountdown.finished(seconds, elapsed)) {
                // Not in front: something lies over the card, such as Android's question for a permission.
                if (lockedNow() || !owner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) stop() else answer("approve")
                break
            }
            delay(40)
        }
    }
    return CountdownRun(seconds, elapsed, PhoneCountdown.remaining(seconds, elapsed),
        cancel = { answered.set(true); onDecision("deny") }, callNow = { answered.set(true); onDecision("approve") }, dismiss = { answer("deny") })
}

/**
 * Says the card of [requestId] is really on screen: drawn while [shown] and its screen is started. It takes that back when the card
 * leaves, [shown] ends or the screen stops, so [report] always matches what the owner can answer: in the small window over other apps
 * nothing takes a tap. The call posts a notification for each approval whose card is not reported. A locked overlay draws no card, so
 * it passes `shown = false`.
 */
@Composable
internal fun ApprovalCardOnScreen(requestId: String, report: (String, Boolean) -> Unit, shown: Boolean = true) {
    val owner = LocalLifecycleOwner.current
    val answerable = shown && !rememberInSmallWindow(LocalActivity.current)
    DisposableEffect(owner, requestId, answerable) {
        var reported = false
        fun sync() {
            val want = answerable && owner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
            if (want != reported) { reported = want; report(requestId, want) }
        }
        val observer = LifecycleEventObserver { _, _ -> sync() }
        owner.lifecycle.addObserver(observer)
        sync()
        onDispose {
            owner.lifecycle.removeObserver(observer)
            if (reported) { reported = false; report(requestId, false) }
        }
    }
}

/** "Calling in 3": announced as it changes. */
@Composable
internal fun PhoneCountdownTitle(run: CountdownRun) {
    Text(PhoneLine(uiText("Calling in {0} s"), listOf(run.left.toString())).text(),
        Modifier.semantics { liveRegion = LiveRegionMode.Polite }.testTag("phone-countdown-title"))
}

/** Who is called and the number in full, any detail, the countdown's draining ring and seconds, and a failed answer's reason. */
@Composable
internal fun PhoneCountdownDetails(approval: CallToolApproval, card: PhoneApprovalText, run: CountdownRun) {
    val accent = MaterialTheme.colorScheme.primary
    val motionEnabled = rememberNativeMotionEnabled()
    val title = PhoneLine(uiText("Calling in {0} s"), listOf(run.left.toString())).text()
    // Row 91: the quiet accent wash for a change, as on the other phone cards; only phone_call ever reaches this countdown (every countdown source zeroes other tools), and the isWrite check keeps the wash honest if that ever changes.
    Column(Modifier.then(if (PhoneTools.isWrite(approval.toolName)) Modifier.background(accent.copy(alpha = .06f)).testTag("phone-countdown-tint") else Modifier),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(card.action, style = MaterialTheme.typography.titleLarge, modifier = Modifier.testTag("phone-countdown-who"))
        PhoneRequestPreviewView(card.previewModel)
        if (card.target.isNotBlank()) Text(card.target, style = MaterialTheme.typography.headlineSmall, modifier = Modifier.testTag("phone-countdown-number"))
        if (card.details.isNotBlank()) Text(card.details, style = MaterialTheme.typography.bodyMedium)
        BeaconRing(value = countdownRingFraction(run, motionEnabled), modifier = Modifier.size(104.dp).testTag("phone-countdown-ring"),
            size = 104.dp, stroke = 5.dp, ink = accent, label = title) {
            Box(Modifier.size(80.dp).clip(RoundedCornerShape(22.dp)).background(accent.copy(alpha = .14f)).testTag("phone-countdown-avatar"), contentAlignment = Alignment.Center) {
                Text(phoneCountdownLetter(card), style = MaterialTheme.typography.headlineMedium, color = accent)
            }
        }
        Text("${run.left}", modifier = Modifier.testTag("phone-countdown-seconds").semantics { contentDescription = title },
            style = MaterialTheme.typography.displayMedium.copy(fontFeatureSettings = "tnum"), color = accent)
        if (approval.error.isNotBlank()) Text(uiText(callToolApprovalErrorMessage(approval.error)), color = MaterialTheme.colorScheme.error)
    }
}

/** The large Cancel, then Call now. */
@Composable
internal fun PhoneCountdownButtons(approval: CallToolApproval, run: CountdownRun) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Button(onClick = run.cancel, enabled = !approval.busy, modifier = Modifier.fillMaxWidth().heightIn(min = 64.dp).testTag("phone-countdown-cancel")) {
            Text(uiText("Cancel"), style = MaterialTheme.typography.titleMedium)
        }
        OutlinedButton(onClick = run.callNow, enabled = !dev.hermes.android.voice.rememberCallCardGuard(approval.requestId) && !approval.busy, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("phone-countdown-now")) { Text(uiText("Call now")) }
    }
}

/**
 * The card for a call the owner asked for in a live call or the assistant overlay: who and which number, a visible "Calling in 3, 2, 1",
 * a large Cancel and Call now. The call is placed when the countdown ends. Cancel, Back or the call ending first is a no: nothing is
 * dialled. The countdown only runs while this card is on screen, and only for a card still fresh when it is drawn; an older one, and one
 * stopped because the owner left or Cancel was out of reach ([onStop]), shows the ordinary Allow / Deny card.
 */
@Composable
internal fun PhoneCallCountdownDialog(approval: CallToolApproval, onDecision: (String) -> Unit, now: () -> Long = SystemClock::elapsedRealtime,
    locked: () -> Boolean = rememberCancelOutOfReach(), onStop: () -> Unit = rememberCountdownStop(approval.requestId),
    onCountingShown: ((String, Boolean) -> Unit)? = null) {
    val card = approval.phone ?: return
    val run = rememberCountdownRun(approval, onDecision, now, locked, onStop)
        ?: kotlin.run { CallToolApprovalDialog(approval.copy(phone = card.copy(countdown = 0)), onDecision = onDecision); return }
    if (onCountingShown != null) ApprovalCardOnScreen(approval.requestId, onCountingShown)
    // 269: another app's overlay stays off the screen and off this countdown for as long as the card is up.
    WindowOverlayGuard()
    // One light tap at one second (idea 405); the run's left count changes once per second, so this fires once.
    val haptic = LocalHapticFeedback.current
    val context = LocalContext.current
    val buzzed = remember(approval.requestId) { AtomicBoolean(false) }
    LaunchedEffect(run.left) {
        if (run.left == 1 && !buzzed.getAndSet(true) && hapticsEnabled(context)) haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
    }
    AlertDialog(
        onDismissRequest = run.dismiss,
        icon = { Icon(Icons.Rounded.Call, null) },
        // 269: the window guard hides overlays on Android 12+, but the countdown keeps Cancel tappable on Android 10 and 11.
        title = { PhoneCountdownTitle(run) },
        text = { PhoneCountdownDetails(approval, card, run) },
        confirmButton = { PhoneCountdownButtons(approval, run) },
        modifier = Modifier.testTag("phone-countdown"),
        // A stray tap beside the card is no answer.
        properties = DialogProperties(dismissOnClickOutside = false),
    )
}
