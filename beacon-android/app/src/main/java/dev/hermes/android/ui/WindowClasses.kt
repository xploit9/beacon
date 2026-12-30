package dev.hermes.android.ui

import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo

internal enum class WindowWidth { Compact, Medium, Expanded }
internal enum class WindowHeight { Short, Regular }
internal data class WindowClasses(val width: WindowWidth, val height: WindowHeight)

internal const val PANE_MIN_WIDTH_DP = 360f
internal const val FILES_LIST_WIDTH_DP = 300f
/** Files splits into a list and editor only when the width it is given fits both panes. */
internal const val FILES_SPLIT_MIN_WIDTH_DP = FILES_LIST_WIDTH_DP + PANE_MIN_WIDTH_DP
internal const val CHAT_MIN_WIDTH_DP = 600f

internal fun windowClasses(widthDp: Float, heightDp: Float) = WindowClasses(
    when {
        widthDp < 600f -> WindowWidth.Compact
        widthDp < 720f -> WindowWidth.Medium
        else -> WindowWidth.Expanded
    },
    if (heightDp < 700f) WindowHeight.Short else WindowHeight.Regular,
)

@Composable internal fun currentWindowWidthDp(): Float = LocalWindowInfo.current.containerSize.width / LocalDensity.current.density
@Composable internal fun currentWindowHeightDp(): Float = LocalWindowInfo.current.containerSize.height / LocalDensity.current.density
@Composable internal fun currentWindowClasses(): WindowClasses = windowClasses(currentWindowWidthDp(), currentWindowHeightDp())

/**
 * Where the chat list stands. [Page]: a home page of its own on a folded phone, however it is turned; [Beside]: next to the chat; [Drawer]: over it.
 */
internal enum class NavigationLayout { Page, Beside, Drawer }

/** The smallest side decides what is a folded phone: turned sideways it is wider than an unfolded one has to be. */
internal fun navigationLayout(widthDp: Float, heightDp: Float, fontScale: Float, inCall: Boolean, listWidthDp: Float?): NavigationLayout = when {
    persistentNavigationFits(widthDp, fontScale, inCall, listWidthDp) -> NavigationLayout.Beside
    minOf(widthDp, heightDp) < 600f -> NavigationLayout.Page
    else -> NavigationLayout.Drawer
}

/** A chat is on screen: a chat page, and the chat list not over it. */
internal fun chatOnScreen(tab: String, morePage: String, showSessions: Boolean, layout: NavigationLayout): Boolean =
    tab in setOf("Chat", "Beacon") && morePage.isBlank() && (!showSessions || layout == NavigationLayout.Beside)

internal fun persistentNavigationFits(widthDp: Float, fontScale: Float, inCall: Boolean, listWidthDp: Float?): Boolean =
    windowClasses(widthDp, 0f).width == WindowWidth.Expanded &&
        (inCall || listWidthDp != null || widthDp >= dev.hermes.android.voice.persistentCallNavigationWidthDp + CHAT_MIN_WIDTH_DP) &&
        (!inCall || dev.hermes.android.voice.persistentCallNavigation(widthDp, fontScale)) &&
        (listWidthDp == null || widthDp >= dev.hermes.android.voice.persistentCallNavigationWidthDp + listWidthDp + PANE_MIN_WIDTH_DP)
