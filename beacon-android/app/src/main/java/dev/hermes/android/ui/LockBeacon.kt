package dev.hermes.android.ui

import android.app.Activity
import android.app.KeyguardManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState

/** The window shows a private chat, or a video of one: Android's app switcher gets no picture of it. */
private fun showsPrivateChat(activity: Activity): Boolean = when (activity) {
    is dev.hermes.android.BeaconActivity -> activity.showsPrivateChat
    is ChatVideoActivity -> ChatVideoPlayback.current?.let { it.app.privateChats.isPrivate(it.origin) } == true
    else -> false
}

internal fun applyBeaconWindowPrivacy(activity: Activity, blocked: Boolean = LockLeaveStore.blockScreenshots(activity)) {
    val allowRecents = recentsScreenshotAllowed(LockLeaveStore.choice(activity), LockLeaveStore.privateScreen(activity)) && !showsPrivateChat(activity)
    val blockWindow = blocked || recentsNeedsSecureWindow(allowRecents, activity is ChatVideoActivity, Build.VERSION.SDK_INT)
    dev.hermes.android.agentphone.applyBlockScreenshots(activity.window, blockWindow)
    if (Build.VERSION.SDK_INT >= 33) {
        val secure = dev.hermes.android.agentphone.screenshotBlocked(activity.window, blockWindow)
        activity.setRecentsScreenshotEnabled(!secure && allowRecents)
    }
}

/**
 * 270, owner 14 Dec 2026: anyone holding the unlocked phone could open every chat, the vault list, memory and the agent phone,
 * even offline from the cache. Settings › Privacy › Lock Beacon asks the phone's own unlock (fingerprint, face or screen lock)
 * after the app has been away for as long as the owner chose. Off by default. The dialer and the call bubble are windows of
 * their own and are never covered; inside Beacon only a live call's own controls draw above the cover (see [LiveCallDock]).
 */
internal val lockChoices = listOf("off", "now", "1m", "5m", "1h")

/** How long Beacon may be away before it asks again; null for "off", which never asks. */
internal fun lockAfterMillis(choice: String): Long? = when (choice) {
    "now" -> 0L
    "1m" -> 60_000L
    "5m" -> 5 * 60_000L
    "1h" -> 60 * 60_000L
    else -> null
}

/** Whether coming back after [awayMillis] asks for the unlock. "At once" asks as soon as the app was left at all. */
internal fun lockDue(choice: String, awayMillis: Long): Boolean {
    val after = lockAfterMillis(choice) ?: return false
    return awayMillis.coerceAtLeast(0) >= after
}

/**
 * 270, Root review 15 Dec 2026: when Beacon was last left, and the boot it was left in. `elapsedRealtime` restarts at every
 * boot, so a record without its boot count would read as an age from a phone that has just been switched on.
 */
internal data class LockLeave(val elapsedMillis: Long, val bootCount: Int)

/**
 * Whether coming back asks for the unlock, measured from the [leave] this phone recorded rather than this process's memory —
 * the killed-process case. A record from another boot, or none at all, is older than any interval the owner can pick, so it
 * counts as away; "off" still never asks. An unknown stored choice reads as off, as everywhere else in this file.
 */
internal fun lockDueAfterLeave(choice: String, leave: LockLeave?, nowElapsedMillis: Long, bootCount: Int): Boolean {
    if (lockAfterMillis(choice) == null) return false
    // Nice 1: a boot count the platform cannot read is -1 on both sides, so two unknowns used to look like the same boot.
    if (leave == null || leave.bootCount < 0 || bootCount < 0 || leave.bootCount != bootCount) return true
    return lockDue(choice, nowElapsedMillis - leave.elapsedMillis)
}

internal fun lockDueNow(locked: Boolean, foregroundActivities: Int, choice: String, leave: LockLeave?, now: Long, boot: Int): Boolean =
    locked || (foregroundActivities == 0 && lockDueAfterLeave(choice, leave, now, boot))

/**
 * 270 Should 7, Root 22 Dec 2026: Beacon opened a screen of its own (camera, a file picker, the browser sign-in, Android
 * settings) and this stop is that screen covering the app, when it follows the open within a few seconds.
 */
internal fun lockLeavesForOwnScreen(openedAt: Long, stoppedAt: Long): Boolean =
    openedAt > 0 && stoppedAt - openedAt in 0..5_000

/**
 * 270 Should 7: under "At once" one return from a screen Beacon opened itself does not ask again when the owner is back
 * within a minute. Every other return asks.
 */
internal fun freeReturnFromOwnScreen(choice: String, expected: Boolean, awayMillis: Long): Boolean =
    expected && choice == "now" && awayMillis in 0..60_000

internal fun lockOnCreate(locked: Boolean, started: Int, recreatingForeground: Boolean, due: Boolean): Boolean =
    locked || (started == 0 && !recreatingForeground && due)

internal fun lockForegroundActivities(started: Int, beaconInPip: Boolean): Int = (started - if (beaconInPip) 1 else 0).coerceAtLeast(0)

/** The boot the phone is in (`Settings.Global.BOOT_COUNT`), for [LockLeave]. -1 when the platform cannot say. */
internal fun bootCount(context: android.content.Context): Int =
    android.provider.Settings.Global.getInt(context.contentResolver, android.provider.Settings.Global.BOOT_COUNT, -1)

/**
 * The stored half of [lockDueAfterLeave]: a file of its own, so the record survives the process that wrote it. [write] commits
 * instead of applying, because a phone that is switched off, killed or out of memory between `onStop` and the next launch must
 * still find the leave it is deciding from.
 *
 * The owner's choice is kept here beside the leave (Root review, pass 3, item 6): this file reads synchronously, so the cover is
 * decided in `onCreate` before the first frame, where the settings store answers only after an asynchronous read. Settings › Privacy
 * writes it here and in the store its own row reads.
 */
internal object LockLeaveStore {
    var locked by androidx.compose.runtime.mutableStateOf(false)
    @Volatile var startedActivities = 0
    @Volatile var configurationChanging = false
    @Volatile var pipActivity: java.lang.ref.WeakReference<Activity>? = null
    /** 270 Should 7: when Beacon itself opened a screen that covers it, so the stop that follows is not a leave to lock on. */
    @Volatile var openedOwnScreenAt = 0L
    /** Grows each time Beacon stands open in front: unlocked, or come back without a lock. */
    var opened by androidx.compose.runtime.mutableIntStateOf(0)
    val foregroundActivities get() = lockForegroundActivities(startedActivities, pipActivity?.get() != null)
    private const val FILE = "beacon-lock"
    private const val ELAPSED = "left_at"
    private const val BOOT = "left_boot"
    private const val CHOICE = "lock_after"
    private const val PRIVATE_SCREEN = "private_screen"
    private const val BLOCK_SCREENSHOTS = "block_screenshots"
    private const val INCOGNITO_KEYBOARD = "incognito_keyboard"

    private fun prefs(context: android.content.Context) = context.getSharedPreferences(FILE, android.content.Context.MODE_PRIVATE)

    fun read(context: android.content.Context): LockLeave? {
        val values = prefs(context)
        if (!values.contains(ELAPSED)) return null
        return LockLeave(values.getLong(ELAPSED, 0L), values.getInt(BOOT, -1))
    }

    fun write(context: android.content.Context, leave: LockLeave) {
        prefs(context).edit().putLong(ELAPSED, leave.elapsedMillis).putInt(BOOT, leave.bootCount).commit()
    }

    fun recordLeave(context: android.content.Context): Long =
        if (locked) read(context)?.elapsedMillis ?: android.os.SystemClock.elapsedRealtime()
        else android.os.SystemClock.elapsedRealtime().also { write(context, LockLeave(it, bootCount(context))) }

    fun dueNow(context: android.content.Context): Boolean {
        val covered = locked
        val foreground = foregroundActivities
        val choice = choice(context)
        val leave = if (choice == "off") null else read(context)
        return lockDueNow(covered, foreground, choice, leave, android.os.SystemClock.elapsedRealtime(), if (leave == null) -1 else bootCount(context))
    }

    /** The choice this build can act on; anything else (a downgrade, a hand edit) reads as off, as [lockAfterMillis] does. */
    fun choice(context: android.content.Context): String =
        prefs(context).getString(CHOICE, null)?.takeIf { it in lockChoices } ?: "off"

    fun writeChoice(context: android.content.Context, choice: String) {
        if (choice !in lockChoices) return
        if (choice == "off") locked = false
        if (choice != "off") {
            val pip = pipActivity?.get()
            if (pip is ChatVideoActivity || pip is dev.hermes.android.agentphone.AgentPhoneActivity) {
                pip.runOnUiThread { pip.finish() }
            }
        }
        prefs(context).edit().putString(CHOICE, choice).apply()
    }

    /**
     * 271: the "Private screen" switch. It lives in this file for the same reason the lock does: the task thumbnail is taken in
     * `onStop`, where an asynchronous settings read would answer too late, so a switch there would leak the thumbnail it hides.
     * Off by default, and a Lock Beacon choice that is not "off" hides the thumbnail anyway.
     */
    fun privateScreen(context: android.content.Context): Boolean = prefs(context).getBoolean(PRIVATE_SCREEN, false)

    fun writePrivateScreen(context: android.content.Context, on: Boolean) {
        prefs(context).edit().putBoolean(PRIVATE_SCREEN, on).apply()
    }

    /**
     * 271's second switch: FLAG_SECURE on this app's own windows, so no screenshot, recording or screen share holds a chat.
     * Kept here for the same reason, and read once by [dev.hermes.android.BeaconApplication] into the process-wide value the
     * windows ask while they are created.
     */
    fun blockScreenshots(context: android.content.Context): Boolean = prefs(context).getBoolean(BLOCK_SCREENSHOTS, false)

    fun writeBlockScreenshots(context: android.content.Context, on: Boolean) {
        prefs(context).edit().putBoolean(BLOCK_SCREENSHOTS, on).apply()
    }

    /** 276: the composer asks the keyboard not to learn what is typed while this switch is on. */
    fun incognitoKeyboard(context: android.content.Context): Boolean = prefs(context).getBoolean(INCOGNITO_KEYBOARD, false)

    fun writeIncognitoKeyboard(context: android.content.Context, on: Boolean) {
        prefs(context).edit().putBoolean(INCOGNITO_KEYBOARD, on).apply()
    }
}

/**
 * Whether Lock Beacon was due as this began, a talk or the overlay over another app. Looked at once: due only later, it hides nothing of what runs. What began
 * due is [held] until Beacon has stood open in front; the lock screen going, by a swipe say, does not open it.
 */
internal class BeaconDue(dueNow: () -> Boolean) {
    // Before the look: an unlock between the two then counts.
    private val opened = LockLeaveStore.opened
    private val due = dueNow()
    val held get() = due && LockLeaveStore.opened == opened
}

/** One lifecycle for every app-locked activity: decide before the first frame, settle a return, record a real leave and save only the leave. */
internal class LockGate(private val activity: ComponentActivity, private val pip: Boolean = false) {
    private var leftAt = 0L
    private var awaySince = false
    private var freeReturn = false
    val locked get() = LockLeaveStore.locked
    val away get() = awaySince

    fun onCreate(savedInstanceState: Bundle?) {
        val leave = LockLeaveStore.read(activity)
        val boot = if (leave == null) -1 else bootCount(activity)
        leftAt = savedInstanceState?.getLong("left_at") ?: leave?.takeIf { it.bootCount == boot }?.elapsedMillis ?: 0L
        val recreatingForeground = savedInstanceState != null && LockLeaveStore.configurationChanging
        // Should 2: a saved away flag is this screen's own leave only when the app is recreated in front. A fold from Home
        // left an old leave behind, so the return asked although little time had passed. A small call window Android rebuilt
        // with the screen off is still away: its first leave stands, or the time would start again (audit, 22 Dec 2026).
        awaySince = savedInstanceState?.getBoolean("away_since") == true &&
            (recreatingForeground || pip && activity.isInPictureInPictureMode)
        freeReturn = savedInstanceState?.getBoolean("free_return") == true
        val now = android.os.SystemClock.elapsedRealtime()
        // Should 4: recreated behind the camera or the picker, the saved free return still covers the return it was saved for.
        val choice = LockLeaveStore.choice(activity)
        val free = freeReturnFromOwnScreen(choice, freeReturn, now - leftAt)
        LockLeaveStore.locked = lockOnCreate(LockLeaveStore.locked, LockLeaveStore.foregroundActivities, recreatingForeground,
            lockDueAfterLeave(choice, leave, now, boot) && !free)
    }

    fun onStart(): Boolean {
        // 270 M4: the small window coming back, or starting anew, is not a return. The first leave stands until it grows back.
        if (pip && activity.isInPictureInPictureMode) { pictureInPicture(true); return false }
        return settle().also { if (!LockLeaveStore.locked) LockLeaveStore.opened++ }
    }

    private fun settle(): Boolean {
        // Should 1: this is a real return, so a repost the leave scheduled is not wanted any more.
        dev.hermes.android.push.LockDueNotices.cancel(activity)
        var newerLeave = false
        LockLeaveStore.read(activity)?.takeIf { it.elapsedMillis > leftAt && it.bootCount == bootCount(activity) }?.let {
            leftAt = it.elapsedMillis
            awaySince = true
            newerLeave = true
        }
        val free = freeReturn
        freeReturn = false
        if (!awaySince) return false
        awaySince = false
        if (LockLeaveStore.foregroundActivities <= 1) {
            val away = android.os.SystemClock.elapsedRealtime() - leftAt
            // Should 7: the one return from a screen Beacon opened itself is free, and it starts the grace again.
            if (free && !newerLeave && freeReturnFromOwnScreen(LockLeaveStore.choice(activity), true, away))
                leftAt = LockLeaveStore.recordLeave(activity)
            else LockLeaveStore.locked = LockLeaveStore.locked || lockDue(LockLeaveStore.choice(activity), away)
        }
        return true
    }

    fun leave(): Boolean {
        if (!activity.isChangingConfigurations && !LockLeaveStore.locked && LockLeaveStore.foregroundActivities <= 1) {
            // M4, Nice 2: the screen going off in a small call window stops and starts that window again; the first leave stands.
            if (awaySince) return true
            leftAt = LockLeaveStore.recordLeave(activity)
            awaySince = true
            freeReturn = lockLeavesForOwnScreen(LockLeaveStore.openedOwnScreenAt, android.os.SystemClock.elapsedRealtime())
            LockLeaveStore.openedOwnScreenAt = 0
            // Should 5: a notice posted while Beacon was open keeps its private words; the app posts it again once no screen
            // is open (BeaconApplication) and the timer here does the same for a choice that is not due yet.
            dev.hermes.android.push.LockDueNotices.schedule(activity)
            return true
        }
        LockLeaveStore.openedOwnScreenAt = 0
        return false
    }

    fun onStop(leave: Boolean = true): Boolean {
        clearPipOwner()
        return leave && this.leave()
    }

    fun save(outState: Bundle) {
        outState.putLong("left_at", leftAt)
        outState.putBoolean("away_since", awaySince)
        outState.putBoolean("free_return", freeReturn)
    }

    fun unlocked() {
        LockLeaveStore.locked = false
        LockLeaveStore.opened++
        awaySince = false
        leftAt = LockLeaveStore.recordLeave(activity)
        // Should 1: the owner is inside, so nothing left behind by the leave is posted again.
        dev.hermes.android.push.LockDueNotices.cancel(activity)
    }

    /** Should 7: a screen Beacon opens itself, such as the camera or the sign-in, is not a leave to lock on. */
    fun opensItsOwnScreen() {
        LockLeaveStore.openedOwnScreenAt = android.os.SystemClock.elapsedRealtime()
    }

    fun pictureInPicture(inPip: Boolean) {
        if (inPip) {
            LockLeaveStore.pipActivity = java.lang.ref.WeakReference(activity)
            if (!awaySince && !LockLeaveStore.locked) {
                leftAt = LockLeaveStore.recordLeave(activity)
                awaySince = true
            }
            // Should 1: the small window is the app no longer in front, so what it left behind is posted again now.
            dev.hermes.android.push.LockDueNotices.schedule(activity)
            dev.hermes.android.push.LockDueNotices.due(activity)
        } else {
            if (LockLeaveStore.pipActivity?.get() === activity) LockLeaveStore.pipActivity = null
            if (awaySince && activity.lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)) {
                awaySince = false
                // Should 3: an unlock in another window left a newer leave than this window's own; the newer one decides.
                LockLeaveStore.read(activity)?.takeIf { it.bootCount == bootCount(activity) && it.elapsedMillis > leftAt }?.let { leftAt = it.elapsedMillis }
                LockLeaveStore.locked = LockLeaveStore.locked ||
                    lockDue(LockLeaveStore.choice(activity), android.os.SystemClock.elapsedRealtime() - leftAt)
            }
        }
    }

    private fun clearPipOwner() {
        if (LockLeaveStore.pipActivity?.get() === activity) LockLeaveStore.pipActivity = null
    }
}

/**
 * 271: whether the task switcher may keep this app's thumbnail. A Lock Beacon choice other than "off" already hides it (270: the
 * thumbnail is taken as the app stops, and the app is behind the lock by then); the owner's own switch hides it on any choice.
 */
internal fun recentsScreenshotAllowed(lockChoice: String, privateScreen: Boolean): Boolean =
    lockChoice == "off" && !privateScreen

/** Recents can mirror a live video before it takes the thumbnail, and before Android 13 only a secure window leaves no thumbnail. */
internal fun recentsNeedsSecureWindow(allowRecents: Boolean, video: Boolean, sdk: Int): Boolean = !allowRecents && (video || sdk < 33)

/** The words one choice reads as, before translation. */
internal fun lockChoiceLabel(choice: String): String = when (choice) {
    "now" -> "At once"
    "1m" -> "After 1 minute"
    "5m" -> "After 5 minutes"
    "1h" -> "After 1 hour"
    else -> "Off"
}

/** Main-thread ownership shared by all of Beacon's windows. A question's own credential screen is not a leave. */
internal class UnlockRequests {
    private var pending by androidx.compose.runtime.mutableStateOf(false)
    private var asked = false
    val mayAskExplicitly get() = !pending
    val mayAsk get() = !pending && !asked
    fun begin(): Boolean {
        if (pending) return false
        pending = true; asked = true
        return true
    }
    fun finish() { pending = false }
    fun left() { if (!pending) asked = false }
}
internal val unlockRequests = UnlockRequests()

/** The prompt retains its signal across a fold. */
private var pendingUnlock: android.os.CancellationSignal? = null

/** Android 10 delivers the result to the rebuilt Activity. */
internal class CredentialAnswer : androidx.lifecycle.ViewModel() {
    var done: ((Boolean) -> Unit)? = null
    fun finish(ok: Boolean) { val answer = done; done = null; answer?.invoke(ok) }
    override fun onCleared() { finish(false) }
}

/** What one unlock asks the phone for: Android 11+ BiometricPrompt authenticators, Android 10's legacy switch, or the platform credential confirmation. */
internal enum class UnlockKind { Authenticators, LegacyDeviceCredentialAllowed, PlatformCredential }
internal data class UnlockPrompt(val kind: UnlockKind, val authenticators: Int = 0)

/**
 * Android 10's BiometricPrompt cannot choose a biometric class: its device-credential switch means BIOMETRIC_WEAK or
 * DEVICE_CREDENTIAL (AndroidX Authenticators API rules), so a payment there uses the platform's own credential confirmation and never
 * accepts a weaker biometric class. Android 11+ payments take BIOMETRIC_STRONG or DEVICE_CREDENTIAL; the app lock keeps the weak class.
 */
@android.annotation.SuppressLint("InlinedApi")
internal fun unlockPrompt(api: Int, failClosed: Boolean): UnlockPrompt =
    if (api < 30) UnlockPrompt(if (failClosed) UnlockKind.PlatformCredential else UnlockKind.LegacyDeviceCredentialAllowed)
    else UnlockPrompt(UnlockKind.Authenticators,
        (if (failClosed) android.hardware.biometrics.BiometricManager.Authenticators.BIOMETRIC_STRONG
            else android.hardware.biometrics.BiometricManager.Authenticators.BIOMETRIC_WEAK) or
            android.hardware.biometrics.BiometricManager.Authenticators.DEVICE_CREDENTIAL)

/**
 * Android 10's own device-credential confirmation (272 S1). Its BiometricPrompt cannot be strong-only, so a payment yes uses the
 * platform's confirmation instead, and every window that can show one implements this.
 */
internal interface DeviceCredentialHost {
    fun askDeviceCredential(title: String, done: (Boolean) -> Unit)
}

/** The request code [DeviceCredentialHost] starts its confirmation with; a request code is per activity. */
internal const val PAYMENT_CREDENTIAL_REQUEST = 7349

/** The app lock opens when there is no phone lock to ask with; the fail-closed variant is for payments. */
internal fun askForUnlock(activity: ComponentActivity, title: String, onUnlocked: () -> Unit) {
    tryAskForUnlock(activity, title, onUnlocked)
}

internal fun tryAskForUnlock(activity: ComponentActivity, title: String, onUnlocked: () -> Unit): Boolean =
    tryAskForUnlock(activity, title, failClosed = false) { unlocked -> if (unlocked) onUnlocked() }

/**
 * Asks the phone's own lock and reports whether it succeeded. With no lock set on the phone, asking would strand the owner
 * for good, so the app lock opens: Android has nothing to ask with, and the setting says "fingerprint, face or screen lock".
 * A payment passes [failClosed] so a missing lock or a prompt Android refuses to build reports failure.
 */
internal fun askForUnlock(activity: ComponentActivity, title: String, failClosed: Boolean, onResult: (Boolean) -> Unit) {
    tryAskForUnlock(activity, title, failClosed, onResult)
}

private fun tryAskForUnlock(activity: ComponentActivity, title: String, failClosed: Boolean, onResult: (Boolean) -> Unit): Boolean {
    // The app runs on Android 10 and newer (minSdk 29), so the platform's own BiometricPrompt is always there.
    val guard = activity.getSystemService(KeyguardManager::class.java)
    if (guard == null || !guard.isDeviceSecure) { onResult(!failClosed); return true }
    if (!unlockRequests.begin()) { if (failClosed) onResult(false); return false }
    var answered = false
    fun finish(unlocked: Boolean) {
        if (answered) return
        answered = true
        pendingUnlock = null
        unlockRequests.finish()
        onResult(unlocked)
    }
    val prompt = unlockPrompt(Build.VERSION.SDK_INT, failClosed)
    if (prompt.kind == UnlockKind.PlatformCredential) {
        (activity as? DeviceCredentialHost)?.askDeviceCredential(title, ::finish) ?: finish(false)
        return true
    }
    val cancel = android.os.CancellationSignal()
    pendingUnlock = cancel
    val builder = android.hardware.biometrics.BiometricPrompt.Builder(activity).setTitle(title)
    if (Build.VERSION.SDK_INT >= 30) builder.setAllowedAuthenticators(prompt.authenticators)
    else @Suppress("DEPRECATION") builder.setDeviceCredentialAllowed(true)
    val callback = object : android.hardware.biometrics.BiometricPrompt.AuthenticationCallback() {
        override fun onAuthenticationSucceeded(result: android.hardware.biometrics.BiometricPrompt.AuthenticationResult?) { finish(true) }
        override fun onAuthenticationError(errorCode: Int, errString: CharSequence?) { finish(false) }
    }
    // shortcut: a prompt Android refuses to build follows the caller's rule (the app lock opens; a payment fails closed) rather
    // than stranding the owner behind a lock nothing can dismiss. The limit: on such a phone this prompt never asks; only Android's
    // own screen lock stands in front of it.
    runCatching { builder.build().authenticate(cancel, activity.mainExecutor, callback) }.onFailure { finish(!failClosed) }
    return true
}

/**
 * The screen that covers everything while the app is locked: the owner's own unlock, and nothing else. The cover also takes the
 * touches it does not use: Compose still delivers a tap to the buttons drawn behind a sibling that has no pointer input, so a
 * blank box under the content consumes every event before the screens behind it see one. While it [asks], the phone's own question
 * comes up with the cover and on each return to it.
 */
@Composable
internal fun LockBeaconScreen(line: String, unlock: String, asks: Boolean = true, explicit: Boolean = false, onUnlock: () -> Unit) {
    val context = LocalContext.current
    val resumed = LocalLifecycleOwner.current.lifecycle.currentStateAsState().value.isAtLeast(Lifecycle.State.RESUMED)
    val focused = androidx.compose.ui.platform.LocalWindowInfo.current.isWindowFocused
    val explicitReady = explicit && unlockRequests.mayAskExplicitly
    LaunchedEffect(resumed, focused, asks, explicit, explicitReady) {
        if (!resumed || !focused) return@LaunchedEffect
        val app = context.applicationContext as? dev.hermes.android.BeaconApplication
        val guard = context.getSystemService(KeyguardManager::class.java)
        if (explicitReady || !explicit && asks && unlockRequests.mayAsk && guard?.isDeviceSecure == true && !guard.isDeviceLocked &&
            app?.calls?.state?.value?.active != true && app?.push?.incoming?.value == null) onUnlock()
    }
    Surface(Modifier.fillMaxSize().testTag("beacon-locked"), color = MaterialTheme.colorScheme.background) {
        Box(Modifier.fillMaxSize()) {
            Box(Modifier.fillMaxSize().pointerInput(Unit) {
                awaitPointerEventScope { while (true) awaitPointerEvent(PointerEventPass.Initial).changes.forEach { it.consume() } }
            })
            Column(Modifier.fillMaxSize().safeDrawingPadding().padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically)) {
                Icon(Icons.Rounded.Lock, null, Modifier.background(MaterialTheme.colorScheme.surfaceVariant, MaterialTheme.shapes.large).padding(16.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(line, style = MaterialTheme.typography.bodyLarge, textAlign = TextAlign.Center, modifier = Modifier.widthIn(max = 420.dp))
                Button(onClick = onUnlock, modifier = Modifier.widthIn(max = 420.dp).testTag("beacon-unlock")) { Text(unlock) }
            }
        }
    }
}
