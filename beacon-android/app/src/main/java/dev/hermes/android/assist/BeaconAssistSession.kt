package dev.hermes.android.assist

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Build
import android.os.Bundle
import android.service.voice.VisibleActivityInfo
import android.service.voice.VoiceInteractionSession
import android.view.View
import android.view.WindowManager
import androidx.annotation.RequiresApi
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.lifecycle.setViewTreeViewModelStoreOwner
import androidx.savedstate.SavedStateRegistry
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import dev.hermes.android.BeaconApplication
import dev.hermes.android.data.AppPreferences
import dev.hermes.android.preferences
import dev.hermes.android.ui.nativeLanguageFor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import java.lang.ref.WeakReference

/**
 * One assistant overlay window. It is the window Android puts over the current app or the lock screen for the assist gesture; it
 * never opens the app unless the owner asks. The window owns a lifecycle, saved state and view models like an activity would, so
 * Compose and the app's own view model run inside it. Android keeps the session while it is hidden, so later gestures open warm.
 */
class BeaconAssistSession(context: Context) : VoiceInteractionSession(context), LifecycleOwner, SavedStateRegistryOwner, ViewModelStoreOwner {
    private val registry = LifecycleRegistry(this)
    private val saved = SavedStateRegistryController.create(this)
    override val lifecycle: Lifecycle get() = registry
    override val savedStateRegistry: SavedStateRegistry get() = saved.savedStateRegistry
    override val viewModelStore = ViewModelStore()
    internal val app = context.applicationContext as BeaconApplication
    internal val controller = AssistOverlayController(this)
    private var view: View? = null
    private val pages = if (Build.VERSION.SDK_INT >= 33) PageWatch(controller::pageCame) else null

    override fun onCreate() {
        super.onCreate()
        saved.performAttach()
        saved.performRestore(null)
        registry.currentState = Lifecycle.State.CREATED
        AssistPreferences.warm(app)
        current = WeakReference(this)
    }

    override fun onCreateContentView(): View {
        window.window?.let { w ->
            // Beacon draws its own dim, glass and dust edge to edge; the window itself is clear, still and unanimated, so the
            // first frame is the dust, not a system fade.
            w.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            // Should 7 of the S3 review: this window shows chats over any app, so it takes 271's "Block screenshots" like the rest.
            dev.hermes.android.agentphone.applyBlockScreenshots(w)
            w.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            w.setWindowAnimations(0)
            WindowCompat.setDecorFitsSystemWindows(w, false)
            @Suppress("DEPRECATION") w.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE or WindowManager.LayoutParams.SOFT_INPUT_STATE_HIDDEN)
            // The window paints its own bars, clear, so the dust and the deepened ground run behind the navigation bar instead of
            // under the system's grey band.
            w.addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS)
            @Suppress("DEPRECATION") w.clearFlags(WindowManager.LayoutParams.FLAG_TRANSLUCENT_STATUS or WindowManager.LayoutParams.FLAG_TRANSLUCENT_NAVIGATION)
            @Suppress("DEPRECATION") run { w.statusBarColor = Color.TRANSPARENT; w.navigationBarColor = Color.TRANSPARENT }
            w.isNavigationBarContrastEnforced = false
            w.attributes = w.attributes.apply {
                layoutInDisplayCutoutMode = if (Build.VERSION.SDK_INT >= 30) WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                    else WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        return ComposeView(context).apply {
            // Android adds this window before the mode above is set and works it out afresh at every show: only over a scroll container does it resize.
            isScrollContainer = true
            setViewTreeLifecycleOwner(this@BeaconAssistSession)
            setViewTreeSavedStateRegistryOwner(this@BeaconAssistSession)
            setViewTreeViewModelStoreOwner(this@BeaconAssistSession)
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
            setContent { AssistOverlayRoot(controller) }
            view = this
        }
    }

    override fun onPrepareShow(args: Bundle?, showFlags: Int) {
        super.onPrepareShow(args, showFlags)
        setUiEnabled(!AssistUnlockActivity.awaitingUnlock)
    }

    override fun onShow(args: Bundle?, showFlags: Int) {
        if (!AssistUnlockActivity.awaitingUnlock) window.window?.let { dev.hermes.android.agentphone.applyBlockScreenshots(it) }
        super.onShow(args, showFlags)
        if (AssistUnlockActivity.awaitingUnlock && controller.state.phase != OverlayPhase.Hidden) return
        // Android forgets the watch each time the overlay hides, and takes no second one before the first is given back.
        if (Build.VERSION.SDK_INT >= 33) pages?.let { it.shown.clear(); unregisterVisibleActivityCallback(it); registerVisibleActivityCallback({ told -> told.run() }, it) }
        controller.shown(args)
        registry.currentState = Lifecycle.State.RESUMED
    }

    override fun onHandleScreenshot(screenshot: Bitmap?) { controller.screenshot(screenshot) }

    override fun onHide() {
        controller.hidden()
        if (registry.currentState.isAtLeast(Lifecycle.State.STARTED)) registry.currentState = Lifecycle.State.CREATED
        super.onHide()
    }

    override fun onBackPressed() { controller.dismiss() }

    /** Android draws a banner, of a call that rings say, under this window: in a conversation on an unlocked phone it takes its own taps. */
    override fun onComputeInsets(outInsets: VoiceInteractionSession.Insets) {
        super.onComputeInsets(outInsets)
        val decor = window.window?.decorView ?: return
        val top = controller.openTop()
        if (top <= 0) return
        outInsets.touchableInsets = VoiceInteractionSession.Insets.TOUCHABLE_INSETS_REGION
        outInsets.touchableRegion.set(0, top, decor.width, decor.height)
    }

    override fun onCloseSystemDialogs() {
        if (!AssistUnlockActivity.awaitingUnlock) super.onCloseSystemDialogs()
    }

    override fun onLockscreenShown() {
        if (!AssistUnlockActivity.awaitingUnlock && !controller.talkOnFrame && controller.state.surface != OverlaySurface.Live) {
            super.onLockscreenShown()
        }
    }

    /** What he types from the Unlock tap on is his PIN, also before Android's page stands. A phone tool asks for the unlock from its own thread. */
    internal fun releaseKeys() {
        if (android.os.Looper.myLooper() != android.os.Looper.getMainLooper()) { view?.post(::releaseKeys); return }
        if (view != null) window.window?.let {
            WindowCompat.getInsetsController(it, it.decorView).hide(WindowInsetsCompat.Type.ime())
            it.decorView.clearFocus()
        }
    }

    internal fun yieldUnlockUi() {
        releaseKeys()
        // Disabling only the window preserves the composition and never calls onHide().
        setUiEnabled(false)
    }

    internal fun restoreUnlockUi(succeeded: Boolean) {
        controller.unlockSeen()
        if (controller.takeDeferredLockedClose(succeeded)) {
            hide()
            return
        }
        if (controller.state.phase != OverlayPhase.Hidden) controller.touched()
        setUiEnabled(true)
    }

    override fun onDestroy() {
        controller.destroyed()
        registry.currentState = Lifecycle.State.DESTROYED
        viewModelStore.clear()
        if (current?.get() === this) current = null
        super.onDestroy()
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        controller.refreshLocale()
    }

    /** Holds the screen on, over the lock screen too, while the overlay is working (see keepsScreenOn). */
    internal fun keepScreenOn(on: Boolean) {
        val w = window?.window ?: return
        val flag = WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
        // A flag change lays the window out again; one that changes nothing would only cost a show its first frame.
        if (((w.attributes.flags and flag) != 0) == on) return
        if (on) w.addFlags(flag) else w.clearFlags(flag)
    }

    /** A short tick for summon, listen and send. */
    internal fun tick() { view?.performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK) }

    internal companion object {
        /** The open session, for the device test that drives and measures it. */
        @Volatile var current: WeakReference<BeaconAssistSession>? = null
    }
}

/** Android 13's word that a page has come up under the overlay, and whether that one still shows; it needs no permission. */
@RequiresApi(33) private class PageWatch(private val came: (shows: () -> Boolean) -> Unit) : VoiceInteractionSession.VisibleActivityCallback {
    /** What Android has named since the last show; it names every page anew there. */
    val shown = mutableSetOf<VoiceInteractionSession.ActivityId>()
    override fun onVisible(activityInfo: VisibleActivityInfo) { shown += activityInfo.activityId; came { activityInfo.activityId in shown } }
    override fun onInvisible(activityId: VoiceInteractionSession.ActivityId) { shown -= activityId }
}

/** The owner's theme, skin, assistant name and language, read when Beacon becomes the assistant so the overlay opens in them. */
internal object AssistPreferences {
    @Volatile var latest: AppPreferences? = null
    private var job: Job? = null

    @Synchronized fun warm(context: Context) {
        if (job?.isActive == true) return
        val app = context.applicationContext as BeaconApplication
        job = CoroutineScope(SupervisorJob() + Dispatchers.IO + dev.hermes.android.storageFailures).launch {
            launch { val language = nativeLanguageFor(overlayLocale(context)); if (language != "en") runCatching { app.readTranslations(language) } }
            app.preferences.data.map(AppPreferences::read).collect { latest = it }
        }
    }
}
