package dev.hermes.android.ui

import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import kotlin.math.abs

/** Row 391: colour-style swatches are mini phones, and a second visit paints them from the process cache on its first frame. */
class SettingsTrustBatch1UiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @After fun clearPaletteCache() {
        AppearancePalettes.clear()
    }

    @Test fun theSecondVisitDrawsCachedMiniPhonesOnItsFirstFrame() {
        AppearancePalettes.clear()
        val visit = mutableIntStateOf(0)
        val firstFrame = mutableMapOf<Int, List<SettingsSwatch>>()
        compose.setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                key(visit.intValue) {
                    val swatches = rememberAppearanceSwatches()
                    SideEffect { if (visit.intValue !in firstFrame) firstFrame[visit.intValue] = swatches }
                    SettingsSwatchPicker(swatches, "default", {})
                }
            }
        }
        compose.waitUntil(20_000) { AppearancePalettes.cached(darkTheme = true).size == NativeSkins.size - 1 }
        val opening = checkNotNull(firstFrame[0])
        assertTrue("the first visit must exercise the empty read", opening.any { it.accent == null || it.background == null })

        compose.runOnUiThread { visit.intValue = 1 }
        compose.waitForIdle()

        val secondVisit = checkNotNull(firstFrame[1])
        assertTrue("the second visit must have colours on its first frame", secondVisit.all { it.accent != null && it.background != null })
        for (swatch in secondVisit) {
            val phone = compose.onNodeWithTag("settings-swatch-phone:${swatch.id}", useUnmergedTree = true)
            phone.assertExists()
            val pixels = phone.captureToImage().toPixelMap()
            val background = checkNotNull(swatch.background)
            val accent = checkNotNull(swatch.accent)
            var backgroundHits = 0
            var accentHits = 0
            for (x in 0 until pixels.width) for (y in 0 until pixels.height) {
                val pixel = pixels[x, y]
                if (near(pixel, background)) backgroundHits++
                if (near(pixel, accent)) accentHits++
            }
            val area = pixels.width * pixels.height
            assertTrue("${swatch.id} mini phone does not paint enough of its background", backgroundHits > area * .15f)
            assertTrue("${swatch.id} mini phone does not paint its accent", accentHits > area * .01f)
        }
        compose.onAllNodesWithTag("settings-swatch-placeholder", useUnmergedTree = true).assertCountEquals(0)
        compose.onAllNodesWithTag("settings-swatch-colors", useUnmergedTree = true).assertCountEquals(NativeSkins.size)
        compose.onNodeWithTag("skin-option:default", useUnmergedTree = true).assertIsSelected()
    }

    @Test fun cachedSwatchesFollowThemeChangesInOneComposition() {
        AppearancePalettes.clear()
        val darkColors = NativeSkins.filter { it != "wallpaper" }.associateWith { Color.Red to Color.Black }
        val lightColors = NativeSkins.filter { it != "wallpaper" }.associateWith { Color.Blue to Color.White }
        AppearancePalettes.fill(true, darkColors)
        AppearancePalettes.fill(false, lightColors)
        val dark = mutableStateOf(true)
        val visit = mutableIntStateOf(0)
        val frames = mutableMapOf<Pair<Int, Boolean>, List<SettingsSwatch>>()
        val firstFrames = mutableMapOf<Int, List<SettingsSwatch>>()
        compose.setContent {
            MaterialTheme(colorScheme = if (dark.value) darkColorScheme() else lightColorScheme()) {
                key(visit.intValue) {
                    val swatches = rememberAppearanceSwatches()
                    SideEffect {
                        frames[visit.intValue to dark.value] = swatches
                        firstFrames.putIfAbsent(visit.intValue, swatches)
                    }
                }
            }
        }
        fun assertPalette(theme: Boolean, expected: Pair<Color, Color>) {
            compose.waitForIdle()
            val swatches = checkNotNull(frames[visit.intValue to theme])
            assertTrue(swatches.filter { it.id != "wallpaper" }.all { it.accent == expected.first && it.background == expected.second })
        }
        assertPalette(true, Color.Red to Color.Black)
        compose.runOnIdle { dark.value = false }
        assertPalette(false, Color.Blue to Color.White)
        compose.runOnIdle { dark.value = true }
        assertPalette(true, Color.Red to Color.Black)
        compose.runOnIdle { visit.intValue = 1 }
        assertPalette(true, Color.Red to Color.Black)
        assertTrue(checkNotNull(firstFrames[1]).filter { it.id != "wallpaper" }.all { it.accent == Color.Red && it.background == Color.Black })
    }

    private fun near(left: Color, right: Color): Boolean =
        abs(left.red - right.red) < .03f && abs(left.green - right.green) < .03f && abs(left.blue - right.blue) < .03f
}
