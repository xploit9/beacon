package dev.hermes.android.ui

import android.view.KeyEvent
import android.view.Window
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.background
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogWindowProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.window.layout.FoldingFeature
import androidx.window.layout.WindowInfoTracker
import androidx.window.layout.WindowLayoutInfo
import kotlinx.coroutines.flow.map

/** The tag of the box the app draws in; the fold tests compare its bounds with the window's. */
internal const val NATIVE_WINDOW_CONTENT = "native-window-content"

/** Shortcut handlers registered by the active pane on the current window. */
internal class WindowShortcutRegistry {
    private data class Entry(val owner: Any, val priority: Int, val order: Long, val handler: (KeyEvent) -> Boolean)

    private val entries = mutableListOf<Entry>()
    private var nextOrder = 0L

    fun register(owner: Any, priority: Int, handler: (KeyEvent) -> Boolean) {
        entries.removeAll { it.owner === owner }
        entries += Entry(owner, priority, nextOrder++, handler)
    }

    fun unregister(owner: Any) { entries.removeAll { it.owner === owner } }

    fun dispatch(event: KeyEvent): Boolean =
        entries.sortedWith(compareByDescending<Entry> { it.priority }.thenByDescending { it.order }).any { it.handler(event) }
}

internal val LocalWindowShortcuts = staticCompositionLocalOf<WindowShortcutRegistry?> { null }
internal val LocalTabletopPosture = staticCompositionLocalOf { false }

/** Escape in a dialog or sheet window: that window has its own callback, outside the activity's shortcut host. */
@Composable internal fun DialogEscapeHandler(onDismiss: () -> Unit) {
    val view = LocalView.current
    val dismissNow by rememberUpdatedState(onDismiss)
    DisposableEffect(view) {
        val window = (view.parent as? DialogWindowProvider)?.window
            ?: return@DisposableEffect onDispose {}
        val previous = window.callback
        val callback = object : Window.Callback by previous {
            override fun dispatchKeyEvent(event: KeyEvent): Boolean {
                if (keyboardShortcut(event) == KeyboardShortcut.Dismiss) {
                    dismissNow()
                    return true
                }
                return previous.dispatchKeyEvent(event)
            }
        }
        window.callback = callback
        onDispose { if (window.callback === callback) window.callback = previous }
    }
}

/** Posture only changes placement. Drafts, streams, calls and editor state remain in the ViewModel. */
@Composable fun NativeWindowLayout(activity: ComponentActivity, content: @Composable () -> Unit) {
    val shortcuts = remember(activity) { WindowShortcutRegistry() }
    DisposableEffect(activity, shortcuts) {
        val window = activity.window
        val previous = window.callback
        val callback = object : Window.Callback by previous {
            override fun dispatchKeyEvent(event: KeyEvent): Boolean {
                if (keyboardShortcut(event) != null && shortcuts.dispatch(event)) return true
                return previous.dispatchKeyEvent(event)
            }
        }
        window.callback = callback
        onDispose { if (window.callback === callback) window.callback = previous }
    }
    val flow = remember(activity) { WindowInfoTracker.getOrCreate(activity).windowLayoutInfo(activity).map<WindowLayoutInfo, WindowLayoutInfo?> { it } }
    val layout by flow.collectAsStateWithLifecycle(initialValue = null)
    val density = LocalDensity.current
    val folds = layout?.displayFeatures.orEmpty().filterIsInstance<FoldingFeature>()
    // Only a fold that hides pixels (a gap between two screens) moves content. A half-open posture keeps the whole app: every unfold
    // passes through it, and a phone that never reports FLAT afterwards (the owner's Honor) left Beacon on one page until reopened.
    val feature = folds.firstOrNull { it.occlusionType == FoldingFeature.OcclusionType.FULL }
    val glass = LocalGlassEnabled.current
    val tabletop = remember(folds) { isTabletopPosture(folds) }
    val backdrop = lerp(MaterialTheme.colorScheme.background, Color.Black, .72f)
    CompositionLocalProvider(LocalWindowShortcuts provides shortcuts, LocalTabletopPosture provides tabletop) {
    BoxWithConstraints(Modifier.fillMaxSize().then(if (glass) Modifier else Modifier.background(MaterialTheme.colorScheme.background))) {
        // A screen pair with a real gap keeps its one-screen placement and no book.
        val book = rememberFoldBook(activity, layout != null, if (feature == null) folds.firstOrNull() else null, minOf(maxWidth, maxHeight).value, backdrop)
        var leftInset = 0.dp; var rightInset = 0.dp; var topInset = 0.dp; var bottomInset = 0.dp
        feature?.let { fold ->
            val bounds = fold.bounds
            if (fold.orientation == FoldingFeature.Orientation.VERTICAL) {
                val left = with(density) { bounds.left.toDp() }.coerceIn(0.dp, maxWidth)
                val right = with(density) { bounds.right.toDp() }.coerceIn(left, maxWidth)
                val limit = (maxWidth - 1.dp).coerceAtLeast(0.dp)
                if (maxWidth - right > left) leftInset = (right + 6.dp).coerceAtMost(limit)
                else rightInset = (maxWidth - left + 6.dp).coerceAtMost(limit)
            } else {
                val top = with(density) { bounds.top.toDp() }.coerceIn(0.dp, maxHeight)
                val bottom = with(density) { bounds.bottom.toDp() }.coerceIn(top, maxHeight)
                val limit = (maxHeight - 1.dp).coerceAtLeast(0.dp)
                if (maxHeight - bottom > top) topInset = (bottom + 6.dp).coerceAtMost(limit)
                else bottomInset = (maxHeight - top + 6.dp).coerceAtMost(limit)
            }
        }
        // One content position preserves saveable state across both posture and Activity restoration.
        Box(Modifier.fillMaxSize().absolutePadding(leftInset, topInset, rightInset, bottomInset).testTag(NATIVE_WINDOW_CONTENT).foldBook(book)) {
            CompositionLocalProvider(LocalFoldHold provides book.hold) { content() }
        }
    }
    }
}
