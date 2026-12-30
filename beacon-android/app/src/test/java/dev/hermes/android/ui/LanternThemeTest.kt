package dev.hermes.android.ui

import androidx.compose.material3.ColorScheme
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.toArgb
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class LanternThemeTest {
    private val palettes = JSONObject(requireNotNull(listOf("src/main/assets/native-skins.json", "app/src/main/assets/native-skins.json", "beacon-android/app/src/main/assets/native-skins.json")
        .map(::File).firstOrNull { it.isFile }) { "Run from the app, the Android project or the repository root." }.readText(Charsets.UTF_8))
    private fun scheme(skin: String, dark: Boolean): ColorScheme = nativeSkinColorScheme(palettes.getJSONObject(skin).getJSONObject(if (dark) "dark" else "light"), dark)
    private fun argb(color: Color): Long = color.toArgb().toLong() and 0xFFFFFFFFL
    private fun ratio(a: Color, b: Color): Double = contrastRatio(argb(a), argb(b))
    private val looks = NativeSkins.filter { it != "wallpaper" }.flatMap { skin -> listOf(skin to false, skin to true) }

    @Test fun surfacesAndBubblesUseTheirOriginalSkinRoles() {
        assertEquals(21, NativeSkins.count { it != "wallpaper" })
        for ((skin, dark) in looks) {
            val s = scheme(skin, dark)
            val label = "$skin dark=$dark"
            assertEquals(label, s.background, s.surface)
            assertEquals(label, s.background, s.surfaceContainerLowest)
            assertEquals(label, s.surfaceVariant, s.surfaceContainer)
            assertEquals(label, lerp(s.background, s.surfaceContainer, .5f), s.surfaceContainerLow)
            assertEquals(label, s.surfaceContainer, s.surfaceDim)
            assertEquals(label, s.surfaceContainerHigh, s.surfaceContainerHighest)
            assertEquals(label, s.surfaceContainerHigh, s.surfaceBright)
            val tint = lerp(s.surfaceContainer, s.primary, .13f)
            assertEquals(label, tint, s.primaryContainer)
            assertEquals(label, tint, s.secondaryContainer)
        }
    }

    @Test fun theTintedOwnBubbleKeepsItsInkLinksAndTicksReadableOnEverySkin() {
        for ((skin, dark) in looks) {
            val s = scheme(skin, dark)
            val label = "$skin dark=$dark"
            val bubble = s.primaryContainer
            assertTrue("$label ink ${ratio(s.onPrimaryContainer, bubble)}", ratio(s.onPrimaryContainer, bubble) >= 4.5)
            assertTrue("$label quiet ink ${ratio(s.onSurfaceVariant, bubble)}", ratio(s.onSurfaceVariant, bubble) >= 4.5)
            assertTrue("$label links ${ratio(s.primary, bubble)}", ratio(s.primary, bubble) >= 4.5)
            assertTrue("$label inner surfaces ${ratio(s.onSurface, s.surfaceContainer)}", ratio(s.onSurface, s.surfaceContainer) >= 4.5)
            val blue = answeredTickBlueArgb(argb(bubble))
            assertTrue("$label blue ticks ${contrastRatio(blue, argb(bubble))}", contrastRatio(blue, argb(bubble)) >= 3.0)
            val quietTick = s.onPrimaryContainer.copy(alpha = .72f).compositeOver(bubble)
            assertTrue("$label quiet ticks ${ratio(quietTick, bubble)}", ratio(quietTick, bubble) >= 3.0)
        }
    }

    @Test fun queueAccentsHaveReadableGlyphsAndChipInkOnEverySkin() {
        for ((skin, dark) in looks) {
            val s = scheme(skin, dark)
            val label = "$skin dark=$dark"
            val chip = lerp(s.surfaceContainerHigh, s.tertiary, .2f)
            val ink = readableInk(s.tertiary) { listOf(chip) }
            assertTrue("$label chip ink ${ratio(ink, chip)}", ratio(ink, chip) >= 4.5)
            assertTrue("$label Queue glyph ${ratio(s.onTertiary, s.tertiary)}", ratio(s.onTertiary, s.tertiary) >= 3.0)
            assertTrue("$label Queue focus ${ratio(s.tertiary, s.surfaceContainerHigh)}", ratio(s.tertiary, s.surfaceContainerHigh) >= 3.0)
        }
    }

    @Test fun historyAvatarsHaveDistinctColoursAndReadableWhiteInitials() {
        assertEquals(7, avatarPalette.distinct().size)
        avatarPalette.forEach { assertTrue("avatar ${it.toString(16)}", contrastRatio(0xFFFFFFFFL, it) >= 4.5) }
    }
}
