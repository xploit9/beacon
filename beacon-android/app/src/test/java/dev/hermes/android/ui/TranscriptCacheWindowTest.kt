package dev.hermes.android.ui

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.lazy.layout.LazyLayoutCacheWindow
import androidx.compose.ui.unit.Density
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalFoundationApi::class)
class TranscriptCacheWindowTest {
    private fun LazyLayoutCacheWindow.ahead(viewport: Int): Int = with(Density(1f)) { calculateAheadWindow(viewport) }
    private fun LazyLayoutCacheWindow.behind(viewport: Int): Int = with(Density(1f)) { calculateBehindWindow(viewport) }

    @Test fun splitsOneViewportAcrossBothDirections() {
        val window = transcriptCacheWindow()
        assertEquals(540, window.ahead(1080))
        assertEquals(540, window.behind(1080))
        assertEquals(1080, window.ahead(1080) + window.behind(1080))
    }

    @Test fun staysBoundedAcrossCompactAndLargeViewports() {
        val window = transcriptCacheWindow()
        for (viewport in listOf(0, 1, 320, 1080, 1440, 2400, 4096)) {
            val ahead = window.ahead(viewport)
            val behind = window.behind(viewport)
            assertTrue(ahead >= 0 && behind >= 0)
            assertTrue(ahead <= (viewport + 1) / 2)
            assertTrue(behind <= (viewport + 1) / 2)
            assertTrue(ahead + behind <= viewport + 1)
        }
    }
}
