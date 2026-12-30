package dev.hermes.android.ui

import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GlassMotionTest {
    @Test fun stillTierHasNoSpring() {
        assertNull(glassSpringFor(MotionTier.Still))
    }

    @Test fun fullAndCalmTiersHavePositiveSpringSpecs() {
        val full = glassSpringFor(MotionTier.Full)
        val calm = glassSpringFor(MotionTier.Calm)
        assertNotNull("full motion uses a glass spring", full)
        assertNotNull("calm motion uses a softer glass spring", calm)
        full!!
        calm!!
        assertTrue("full spring damping is positive", full.dampingRatio > 0f)
        assertTrue("full spring stiffness is positive", full.stiffness > 0f)
        assertTrue("full spring keeps a restrained overshoot", full.dampingRatio < 1f)
        assertEquals("calm motion removes overshoot", 1f, calm.dampingRatio, 0.0001f)
        assertTrue("calm motion settles more softly", calm.stiffness < full.stiffness)
    }

    @Test fun glassSurfaceProgressMapsFromRestToSettledWithoutOverflow() {
        assertEquals(0.92f, glassSurfaceScale(0f), 0.0001f)
        assertEquals(1f, glassSurfaceScale(1f), 0.0001f)
        assertEquals(0.35f, glassSurfaceAlpha(0f), 0.0001f)
        assertEquals(1f, glassSurfaceAlpha(1f), 0.0001f)
        assertTrue(glassSurfaceScale(0.5f) > glassSurfaceScale(0f))
        assertTrue(glassSurfaceAlpha(0.5f) > glassSurfaceAlpha(0f))
    }

    @Test fun tallGlassDropdownCentersInsteadOfClampingToMargin() {
        val position = GlassDropdownMenuPositionProvider(Density(1f)).calculatePosition(
            anchorBounds = IntRect(100, 20, 120, 40),
            windowSize = IntSize(360, 640),
            layoutDirection = LayoutDirection.Ltr,
            popupContentSize = IntSize(200, 600),
        )
        assertEquals("a tall menu starts at the centered window position", 20, position.y)
    }

    @Test fun aMenuKeepsAGapToTheScreenEdge() {
        fun x(left: Int, right: Int) = GlassDropdownMenuPositionProvider(Density(1f)).calculatePosition(
            anchorBounds = IntRect(left, 560, right, 610), windowSize = IntSize(411, 914), layoutDirection = LayoutDirection.Ltr, popupContentSize = IntSize(141, 110),
        ).x
        assertEquals("the create button's menu ends with its button", 254, x(269, 395))
        assertEquals("a button at the edge", 262, x(363, 411))
        assertEquals("room on both sides: it starts with its button", 100, x(100, 148))
    }

    @Test fun closedGlassPresenceAtRestNeedsNoAnimationWork() {
        assertFalse(glassPresenceNeedsAnimation(shown = false, progress = 0f, present = false))
        assertTrue(glassPresenceNeedsAnimation(shown = true, progress = 0f, present = false))
        assertTrue(glassPresenceNeedsAnimation(shown = false, progress = 0.1f, present = false))
        assertTrue(glassPresenceNeedsAnimation(shown = false, progress = 0f, present = true))
    }
}
