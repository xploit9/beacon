package dev.hermes.android.agentphone

import android.view.Window
import androidx.compose.ui.window.SecureFlagPolicy
import java.util.WeakHashMap

/**
 * 315, owner 14 Dec 2026: screenshots work while the phone shows. The phone's accounts and codes were kept out of every
 * recording by four windows that set FLAG_SECURE. Only one of those reasons still holds: while the call shares the
 * screen, the phone would otherwise be streamed to the call's model. The payment-approval and password dialogs are
 * their own windows and keep their own flag; 271's "Block screenshots" switch applies to this one decision as well.
 */
internal fun phoneSecure(sharingScreen: Boolean): Boolean = sharingScreen || blockScreenshots

/**
 * 271: the owner's own "Block screenshots" switch, in Settings › Privacy. It is a process-wide value for the same reason the
 * assistant's name is: every window that asks decides while it is being created, before any screen can read a setting, and a
 * window that asked once is never asked again. Settings writes it here and to the store the next start reads.
 */
@Volatile
internal var blockScreenshots: Boolean = false
    private set

internal fun setBlockScreenshots(on: Boolean) {
    blockScreenshots = on
}

// Activities and their Compose pages update their window holds on the main thread.
private val secretPages = WeakHashMap<Window, Int>()

internal fun setSecretPageVisible(window: Window, visible: Boolean) {
    val holds = (secretPages[window] ?: 0) + if (visible) 1 else -1
    if (holds > 0) secretPages[window] = holds else secretPages.remove(window)
    applyBlockScreenshots(window)
}

internal fun screenshotBlocked(window: Window, blocked: Boolean): Boolean =
    blocked || secretPages.containsKey(window)

/** The same decision for a Compose dialog, which takes a policy rather than a window flag. */
internal fun phoneSecurePolicy(sharingScreen: Boolean): SecureFlagPolicy =
    if (phoneSecure(sharingScreen)) SecureFlagPolicy.SecureOn else SecureFlagPolicy.SecureOff

/**
 * 271 (Should 7 of the S3 review): the one place the switch becomes a window flag. [BeaconApplication] asks it for every Beacon
 * window as it resumes, so a window added later is covered without its own copy of this code; the two windows that must stay secure
 * for their own reason ([dev.hermes.android.agentphone.AgentApprovalActivity], and the agent phone while a call shares its screen)
 * keep deciding for themselves and are left alone.
 */
internal fun applyBlockScreenshots(window: Window, secure: Boolean = blockScreenshots) {
    if (screenshotBlocked(window, secure)) window.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
    else window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
}
