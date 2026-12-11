package dev.hermes.android.ui

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.background
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.window.layout.FoldingFeature
import androidx.window.layout.WindowInfoTracker
import androidx.window.layout.WindowLayoutInfo
import kotlinx.coroutines.flow.map

/** The tag of the box the app draws in; the fold tests compare its bounds with the window's. */
internal const val NATIVE_WINDOW_CONTENT = "native-window-content"

/** Posture only changes placement. Drafts, streams, calls and editor state remain in the ViewModel. */
@Composable fun NativeWindowLayout(activity: ComponentActivity, content: @Composable () -> Unit) {
    val flow = remember(activity) { WindowInfoTracker.getOrCreate(activity).windowLayoutInfo(activity).map<WindowLayoutInfo, WindowLayoutInfo?> { it } }
    val layout by flow.collectAsStateWithLifecycle(initialValue = null)
    val density = LocalDensity.current
    val folds = layout?.displayFeatures.orEmpty().filterIsInstance<FoldingFeature>()
    // Only a fold that hides pixels (a gap between two screens) moves content. A half-open posture keeps the whole app: every unfold
    // passes through it, and a phone that never reports FLAT afterwards (the owner's Honor) left Beacon on one page until reopened.
    val feature = folds.firstOrNull { it.occlusionType == FoldingFeature.OcclusionType.FULL }
    val glass = LocalGlassEnabled.current
    val backdrop = lerp(MaterialTheme.colorScheme.background, Color.Black, .72f)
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
        Box(Modifier.fillMaxSize().absolutePadding(leftInset, topInset, rightInset, bottomInset).testTag(NATIVE_WINDOW_CONTENT).foldBook(book)) { content() }
    }
}
