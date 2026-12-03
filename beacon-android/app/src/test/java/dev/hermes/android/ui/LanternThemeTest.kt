package dev.hermes.android.ui

import androidx.compose.ui.graphics.Color
import androidx.compose.material3.ColorScheme
import androidx.compose.ui.graphics.toArgb
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * design-129 Phase C (owner: Lantern + gold own bubbles): every skin in both themes gets a real tonal ladder, the assistant's reply is
 * a visible surface, the owner's gold bubble keeps its ink, quiet ink and ticks readable, and the icon and avatar tones carry white.
 */
class LanternThemeTest {
    private val palettes = JSONObject(requireNotNull(listOf("src/main/assets/native-skins.json", "app/src/main/assets/native-skins.json", "beacon-android/app/src/main/assets/native-skins.json")
        .map(::File).firstOrNull { it.isFile }) { "Run from the app, the Android project or the repository root." }.readText(Charsets.UTF_8))
    private fun scheme(skin: String, dark: Boolean): ColorScheme = nativeSkinColorScheme(palettes.getJSONObject(skin).getJSONObject(if (dark) "dark" else "light"), dark)
    private fun argb(color: Color): Long = color.toArgb().toLong() and 0xFFFFFFFFL
    private fun ratio(a: Color, b: Color): Double = contrastRatio(argb(a), argb(b))
    private val looks = NativeSkins.flatMap { skin -> listOf(skin to false, skin to true) }

    @Test fun everySkinHasALadderThatRisesFromThePageByRole() {
        assertEquals(21, NativeSkins.size)
        for ((skin, dark) in looks) {
            val s = scheme(skin, dark)
            val steps = listOf(s.surfaceContainerLow, s.surfaceContainer, s.surfaceContainerHigh, s.surfaceContainerHighest).map { ratio(it, s.background) }
            assertTrue("$skin dark=$dark steps $steps do not rise", steps.zipWithNext().all { (a, b) -> b >= a - 1e-6 })
            assertTrue("$skin dark=$dark the card step ${steps[1]} is not off the page", steps[1] >= 1.05)
            // contentColorFor checks surfaceVariant before the containers: equal to a fill, it would turn that fill's text to the quiet ink.
            listOf(s.surfaceContainerLow, s.surfaceContainer, s.surfaceContainerHigh, s.surfaceContainerHighest)
                .forEach { assertTrue("$skin dark=$dark surfaceVariant equals a container", s.surfaceVariant != it) }
        }
    }

    @Test fun theDefaultSkinsReplyBubbleMeetsTheFigureGroundTargets() {
        val dark = scheme("default", true); val light = scheme("default", false)
        val darkReply = ratio(dark.surfaceContainer, dark.background); val lightReply = ratio(light.surfaceContainer, light.background)
        // Root's design pass: 1.15-1.25 in dark, 1.08-1.12 in light (today 1.04 and 1.01); a hair over in light is the white-ward step.
        assertTrue("dark reply $darkReply", darkReply in 1.15..1.30)
        assertTrue("light reply $lightReply", lightReply in 1.08..1.14)
    }

    @Test fun theGoldOwnBubbleKeepsItsInkQuietInkAndBlueTicksReadableOnEverySkin() {
        for ((skin, dark) in looks) {
            val outer = scheme(skin, dark)
            val inner = ownBubbleScheme(outer)
            val gold = outer.primary
            assertTrue("$skin dark=$dark ink ${ratio(inner.onSurface, gold)}", ratio(inner.onSurface, gold) >= 4.5)
            assertTrue("$skin dark=$dark quiet ink ${ratio(inner.onSurfaceVariant, gold)}", ratio(inner.onSurfaceVariant, gold) >= 4.5)
            assertTrue("$skin dark=$dark links ${ratio(inner.primary, gold)}", ratio(inner.primary, gold) >= 4.5)
            assertTrue("$skin dark=$dark inner surfaces ${ratio(inner.onSurface, inner.surfaceContainer)}", ratio(inner.onSurface, inner.surfaceContainer) >= 4.5)
            // The ticks read primaryContainer as "the bubble"; inside the gold bubble that is the gold.
            assertEquals(gold, inner.primaryContainer)
            val blue = answeredTickBlueArgb(argb(gold))
            assertTrue("$skin dark=$dark blue ticks ${contrastRatio(blue, argb(gold))}", contrastRatio(blue, argb(gold)) >= 3.0)
        }
    }

    @Test fun iconTonesAndAvatarTonesCarryWhite() {
        LanternTones.forEach { assertTrue("tone $it", ratio(Color.White, it) >= 3.5) }
        assertEquals(LanternTones.size.toLong(), LanternTones.map { argb(it) }.distinct().size.toLong())
        avatarPalette.forEach { assertTrue("avatar ${it.toString(16)}", contrastRatio(0xFFFFFFFFL, it) >= 4.0) }
        assertEquals(lanternTone("Kanban"), lanternTone("Kanban"))
    }
}
