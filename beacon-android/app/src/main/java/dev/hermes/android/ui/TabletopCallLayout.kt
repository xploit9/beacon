package dev.hermes.android.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.window.layout.FoldingFeature

/** Only a horizontal, separating, half-open fold is the tabletop posture the call window follows. */
internal fun isTabletopPosture(features: List<FoldingFeature>): Boolean = features.any {
    it.orientation == FoldingFeature.Orientation.HORIZONTAL &&
        it.state == FoldingFeature.State.HALF_OPENED && it.isSeparating
}

/** Half-open fold: the dust takes the top half, while notices, captions and bottom-pinned controls share the lower half. */
@Composable
internal fun TabletopCallLayout(
    modifier: Modifier = Modifier,
    header: @Composable () -> Unit,
    presence: @Composable () -> Unit,
    notices: @Composable () -> Unit,
    captions: @Composable () -> Unit,
    controls: @Composable () -> Unit,
) {
    BoxWithConstraints(modifier) {
        val topHeight = minOf(maxHeight / 2, maxHeight - CallDockFloor).coerceAtLeast(0.dp)
        Column(Modifier.fillMaxSize()) {
            Box(Modifier.fillMaxWidth().height(topHeight)) {
                presence()
                Box(Modifier.align(Alignment.TopCenter).fillMaxWidth()) { header() }
            }
            CallFit(
                Modifier.fillMaxWidth().weight(1f),
                minCaptions = 0.dp,
                notices = notices,
                captions = captions,
                controls = controls,
            )
        }
    }
}
