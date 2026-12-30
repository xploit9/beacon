package dev.hermes.android.assist

import android.app.Activity
import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Bundle
import android.view.KeyEvent
import android.view.MotionEvent
import androidx.core.content.IntentCompat
import androidx.core.view.doOnPreDraw
import dev.hermes.android.BeaconApplication

/** Gives Android the screen and input for the system credential prompt. */
class AssistUnlockActivity : Activity() {
    private val keyguard by lazy { getSystemService(KeyguardManager::class.java) }
    private var drawn = false
    private var attempts = 0
    private var inFlight = false
    private var yieldedFocus = false
    private var succeeded = false
    private val pages = mutableListOf<Intent>()
    private val lockEvents = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == Intent.ACTION_SCREEN_OFF) finish()
            // SystemUI can ignore a dismissal request while a biometric unlock is already finishing.
            if (intent.action == Intent.ACTION_USER_PRESENT && !isFinishing && keyguard?.isKeyguardLocked == false) proceed()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= 34) {
            overrideActivityTransition(OVERRIDE_TRANSITION_OPEN, 0, 0)
            overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, 0, 0)
        } else { @Suppress("DEPRECATION") overridePendingTransition(0, 0) }
        val page = IntentCompat.getParcelableExtra(intent, EXTRA_OPEN, Intent::class.java)
        owner?.takeUnless { it.isFinishing }?.let { running ->
            page?.let(running.pages::add)
            super.finish()
            return
        }
        val manager = keyguard
        if (savedInstanceState != null && manager?.isKeyguardLocked == true) { super.finish(); return }
        page?.let(pages::add)
        if (manager == null) { finish(); return }
        if (!manager.isKeyguardLocked) { proceed(); return }
        val actions = IntentFilter(Intent.ACTION_SCREEN_OFF).apply { addAction(Intent.ACTION_USER_PRESENT) }
        registerReceiver(lockEvents, actions)
        owner = this
        BeaconAssistSession.current?.get()?.yieldUnlockUi()
        // SystemUI can withdraw the prompt while this translucent activity is still occluding keyguard.
        window.decorView.doOnPreDraw { it.post { drawn = true; requestIfFocused() } }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) requestIfFocused() else if (inFlight) yieldedFocus = true
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean =
        event.actionMasked == MotionEvent.ACTION_DOWN && finishFromReturnedInput() || super.dispatchTouchEvent(event)

    override fun dispatchKeyEvent(event: KeyEvent): Boolean =
        !event.isSystem && event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0 && finishFromReturnedInput() || super.dispatchKeyEvent(event)

    private fun finishFromReturnedInput(): Boolean {
        // Input can arrive here before SystemUI takes focus for its prompt.
        if (owner !== this || !inFlight || !yieldedFocus || !hasWindowFocus() || isFinishing || isDestroyed) return false
        if (keyguard?.isKeyguardLocked == false) proceed() else finish()
        return true
    }

    private fun requestIfFocused() {
        if (owner !== this || !drawn || !hasWindowFocus() || isFinishing || isDestroyed || inFlight) return
        val manager = requireNotNull(keyguard)
        if (!manager.isKeyguardLocked) { proceed(); return }
        attempts++
        inFlight = true
        manager.requestDismissKeyguard(this, object : KeyguardManager.KeyguardDismissCallback() {
            override fun onDismissSucceeded() = completed(UnlockResult.Succeeded)
            override fun onDismissCancelled() = completed(UnlockResult.Cancelled)
            override fun onDismissError() = completed(UnlockResult.Error)
        })
    }

    private fun completed(result: UnlockResult) {
        if (isFinishing || isDestroyed) return
        when (unlockDecision(result, attempts, yieldedFocus)) {
            UnlockDecision.Proceed -> proceed()
            UnlockDecision.Restore -> finish()
            UnlockDecision.Retry -> {
                inFlight = false
                window.decorView.postOnAnimation { requestIfFocused() }
            }
        }
    }

    override fun onStop() {
        super.onStop()
        if (owner === this && !isChangingConfigurations) finish()
    }

    /** Another app's page opens as this one goes: in front after the unlock, else behind the lock screen. */
    override fun finish() {
        if (!isFinishing) pages.forEach { runCatching { startActivity(it) } }
        super.finish()
    }

    override fun onDestroy() {
        if (owner === this) {
            unregisterReceiver(lockEvents)
            owner = null
            BeaconAssistSession.current?.get()?.restoreUnlockUi(succeeded)
        }
        super.onDestroy()
    }

    private fun proceed() {
        succeeded = true
        val controller = BeaconAssistSession.current?.get()?.controller
        if (owner !== this) controller?.unlockSeen()
        val showing = controller != null && controller.state.phase != OverlayPhase.Hidden
        val then = intent.getStringExtra(EXTRA_THEN)
        when (then) {
            THEN_REVEAL, THEN_CARRY_ON -> if (!showing && !BeaconVoiceInteractionService.reshow() && then == THEN_CARRY_ON) {
                openBeacon(this, AssistTarget(AssistPurpose.ShowCall))
            }
            THEN_NOTHING -> Unit
            THEN_PERMISSIONS -> {
                openBeaconPermissions(this)
                controller?.openPageAfterUnlock()
            }
            THEN_RESUME -> (application as BeaconApplication).calls.resume()
            else -> assistTargetOf(then, intent.getStringExtra(EXTRA_ASSIST_SESSION), intent.getStringExtra(EXTRA_ASSIST_PROFILE))?.let {
                openBeacon(this, it)
                controller?.openPageAfterUnlock()
            }
        }
        finish()
    }

    companion object {
        @Volatile private var owner: AssistUnlockActivity? = null
        internal val awaitingUnlock get() = owner != null

        private const val EXTRA_OPEN = "dev.hermes.android.extra.ASSIST_OPEN"
        private const val EXTRA_THEN = "dev.hermes.android.extra.ASSIST_THEN"
        private const val THEN_REVEAL = "reveal"
        private const val THEN_CARRY_ON = "carry_on"
        private const val THEN_NOTHING = "nothing"
        private const val THEN_PERMISSIONS = "permissions"
        private const val THEN_RESUME = "resume"

        /**
         * The activity's own intent for [target], for a caller that has to hand it to Android in a PendingIntent: a notification or a
         * tile that named a service instead would have the activity blocked on Android 12+ (a trampoline).
         */
        internal fun intent(context: Context, target: AssistTarget): Intent = intentOf(context, target.purpose.name) {
            putExtra(EXTRA_ASSIST_SESSION, target.session).putExtra(EXTRA_ASSIST_PROFILE, target.profile)
        }

        /** Unlock, then open the app for [target]; the token is issued only after the unlock, so a slow PIN never expires it. */
        internal fun open(context: Context, target: AssistTarget) = start(context, intent(context, target))

        /** Unlock, then bring the overlay back with the answer it held. */
        internal fun reveal(context: Context) = start(context, intentOf(context, THEN_REVEAL))

        /** Unlock, then bring the overlay back with its conversation, which goes on trusted. */
        internal fun carryOn(context: Context) = start(context, intentOf(context, THEN_CARRY_ON))

        /** A running credential request owns its pages until Android answers it. */
        internal fun unlock(context: Context, page: Intent?) {
            val request = intentOf(context, THEN_NOTHING) { putExtra(EXTRA_OPEN, page) }
            if (page == null || owner == null) start(context, request)
            else context.mainExecutor.execute {
                val running = owner?.takeUnless { it.isFinishing }
                if (running == null) start(context, request) else running.pages += page
            }
        }

        /** Unlock, then open Beacon's permissions. */
        internal fun permissions(context: Context) = start(context, intentOf(context, THEN_PERMISSIONS))

        /** Unlock, then take the held talk up again: the call notice's Resume. */
        internal fun resume(context: Context): Intent = intentOf(context, THEN_RESUME)

        internal fun resumeFromOverlay(context: Context) = start(context, resume(context))

        private fun start(context: Context, request: Intent) {
            BeaconAssistSession.current?.get()?.releaseKeys()
            context.startActivity(request)
        }

        private fun intentOf(context: Context, then: String, extras: Intent.() -> Unit = {}): Intent =
            Intent(context, AssistUnlockActivity::class.java).putExtra(EXTRA_THEN, then).apply(extras)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
    }
}

internal enum class UnlockResult { Succeeded, Cancelled, Error }
internal enum class UnlockDecision { Proceed, Retry, Restore }

internal fun unlockDecision(result: UnlockResult, attempts: Int, yieldedFocus: Boolean): UnlockDecision = when {
    result == UnlockResult.Succeeded -> UnlockDecision.Proceed
    attempts == 1 && !yieldedFocus -> UnlockDecision.Retry
    else -> UnlockDecision.Restore
}
