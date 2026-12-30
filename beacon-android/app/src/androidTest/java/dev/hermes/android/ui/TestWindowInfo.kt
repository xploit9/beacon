package dev.hermes.android.ui

import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.WindowInfo
import androidx.compose.ui.unit.IntSize

@Composable internal fun testWindowInfo(width: Float, height: Float, density: Float = LocalDensity.current.density): WindowInfo {
    val prior = LocalWindowInfo.current
    return object : WindowInfo by prior {
        override val containerSize = IntSize((width * density).toInt(), (height * density).toInt())
    }
}
