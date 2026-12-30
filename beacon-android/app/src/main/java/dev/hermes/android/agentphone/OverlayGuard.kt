package dev.hermes.android.agentphone

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.os.Build
import android.view.MotionEvent
import android.view.View
import android.view.Window
import androidx.activity.ComponentActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.core.app.PictureInPictureModeChangedInfo
import androidx.core.util.Consumer

/**
 * 269: what a private answer does about other apps' overlays. Android calls a window that draws over Beacon an overlay; an app
 * allowed to "display over other apps" could cover the amount or the command and leave Allow showing.
 */
internal fun Window.guardAgainstOverlays() {
    hideOtherAppsOverlays(true)
    runCatching { decorView.filterTouchesWhenObscured = true }
}

/**
 * 269: hides other apps' overlays over this activity's window while at least one card that asks for an answer is on screen, and
 * lets them back after the last one leaves. Chat cards share one window, so the window stays hidden while any of them is up;
 * a call shrunk to its picture-in-picture window keeps other apps' overlays available.
 */
@Composable
internal fun WindowOverlayGuard() {
    val activity = LocalContext.current.findActivity()
    if (activity == null) {
        android.util.Log.w("Beacon", "An answer card found no screen to hide other apps' overlays on")
        return
    }
    val inPictureInPicture = rememberInSmallWindow(activity)
    val window = activity.window
    DisposableEffect(window, inPictureInPicture) {
        if (inPictureInPicture) return@DisposableEffect onDispose {}
        val showing = (cardsOnScreen[window] ?: 0) + 1
        cardsOnScreen[window] = showing
        if (showing == 1) window.hideOtherAppsOverlays(true)
        onDispose {
            val left = (cardsOnScreen[window] ?: 1) - 1
            cardsOnScreen[window] = left
            if (left == 0) window.hideOtherAppsOverlays(false)
        }
    }
}

/** True while Android shows this activity as the small picture-in-picture window over other apps. */
@Composable
internal fun rememberInSmallWindow(activity: Activity?): Boolean {
    var small by remember(activity) { mutableStateOf(activity?.isInPictureInPictureMode == true) }
    DisposableEffect(activity) {
        val host = activity as? ComponentActivity
        val listener = Consumer<PictureInPictureModeChangedInfo> { info -> small = info.isInPictureInPictureMode }
        host?.addOnPictureInPictureModeChangedListener(listener)
        onDispose { host?.removeOnPictureInPictureModeChangedListener(listener) }
    }
    return small
}

/** The cards each activity window is showing: the window stays hidden until the last one leaves. */
private val cardsOnScreen = java.util.WeakHashMap<Window, Int>()

/** 269: the window-wide hide flag is Android 12 and later; before it, each guarded window refuses the obscured tap itself. */
private fun Window.hideOtherAppsOverlays(on: Boolean) {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
    runCatching { setHideOverlayWindows(on) }.onFailure {
        android.util.Log.w("Beacon", "Couldn't " + (if (on) "hide" else "show") + " other apps' overlays: " + dev.hermes.android.data.releaseLogCause(it))
    }
}

/** 269: puts the guard on a Compose dialog's own window, which the dialog does not expose by any other route. */
@Composable
internal fun DialogOverlayGuard() {
    val view = LocalView.current
    DisposableEffect(view) {
        view.dialogWindow()?.guardAgainstOverlays()
        onDispose { }
    }
}

/** The window this view is drawn in, found by walking up to the dialog's own wrapper. */
private fun View.dialogWindow(): Window? {
    var parent: android.view.ViewParent? = this.parent
    while (parent != null) {
        if (parent is androidx.compose.ui.window.DialogWindowProvider) return parent.window
        parent = (parent as? View)?.parent
    }
    return null
}

/**
 * 269: a Compose popup is a window of its own with no Window to name, so its root view refuses an obscured tap itself. The
 * window-wide hide comes from the activity it sits over ([WindowOverlayGuard]).
 */
@Composable
internal fun PopupOverlayGuard() {
    val view = LocalView.current
    DisposableEffect(view) {
        view.rootView.filterTouchesWhenObscured = true
        onDispose { }
    }
}

/**
 * 269: Android 10 and 11 cannot hide another app's overlay, so a chat answer refuses a tap that came through one and says why.
 * Only the answers do: a chat card shares the screen with the rest of the chat, and filtering its window would refuse every
 * touch on it. A phone that hides overlays never reports an obscured touch, so there the card stays quiet.
 */
internal object ObscuredTouch {
    /** Whether another app's overlay was over the screen for the last touch this activity handed on. */
    @Volatile private var obscured = false

    /** Taken from every touch before any view sees it: the flag Android sets on a tap that came through an overlay. */
    fun note(event: MotionEvent) { obscured = isObscured(event) }

    fun isObscured(event: MotionEvent) = event.flags and MotionEvent.FLAG_WINDOW_IS_OBSCURED != 0

    /** Runs [answer] only for a tap that did not come through another app's overlay; tells [refused] when it did. */
    fun answer(answer: () -> Unit, refused: () -> Unit): () -> Unit = { if (obscured) refused() else answer() }
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}
