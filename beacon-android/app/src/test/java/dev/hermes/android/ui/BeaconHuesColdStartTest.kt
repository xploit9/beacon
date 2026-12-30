package dev.hermes.android.ui

import androidx.compose.material3.ColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.colorspace.ColorSpaces
import androidx.core.graphics.ColorUtils
import androidx.compose.ui.graphics.toArgb
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class BeaconHuesColdStartTest {
    @Test fun huesMatchTheOldSearchForEverySkinAndLook() {
        val palettes = JSONObject(listOf(File("src/main/assets/native-skins.json"), File("app/src/main/assets/native-skins.json"), File("beacon-android/app/src/main/assets/native-skins.json")).first { it.isFile }.readText(Charsets.UTF_8))
        var oldNanos = 0L
        var newNanos = 0L
        var oldCardNanos = 0L
        var newCardNanos = 0L
        for (skin in NativeSkins.filter { it != "wallpaper" }) for (dark in listOf(false, true)) {
            val scheme = nativeSkinColorScheme(palettes.getJSONObject(skin).getJSONObject(if (dark) "dark" else "light"), dark)
            for (glass in listOf(false, true)) {
                val tokens = if (glass) { if (dark) DarkGlassTokens else LightGlassTokens } else null
                val before = System.nanoTime()
                val expected = oldBeaconStateHues(scheme, tokens)
                oldNanos += System.nanoTime() - before
                val after = System.nanoTime()
                val hues = beaconStateHues(scheme, tokens)
                val inks = BeaconState.entries.map(hues::ink)
                val words = BeaconState.entries.map(hues::word)
                newNanos += System.nanoTime() - after
                for (state in BeaconState.entries) {
                    assertEquals("$skin dark=$dark glass=$glass ink=$state", expected.inks[state.ordinal], inks[state.ordinal])
                    assertEquals("$skin dark=$dark glass=$glass word=$state", expected.words[state.ordinal], words[state.ordinal])
                }
                val oldCard = System.nanoTime()
                oldBeaconStateHues(scheme, tokens)
                oldCardNanos += System.nanoTime() - oldCard
                val newCard = System.nanoTime()
                val card = beaconStateHues(scheme, tokens)
                card.ink(BeaconState.Ok)
                card.word(BeaconState.Error)
                newCardNanos += System.nanoTime() - newCard
            }
        }
        println("HUES_SPEED 84-look old=${oldNanos / 1_000_000}ms new=${newNanos / 1_000_000}ms ratio=${oldNanos.toDouble() / newNanos}")
        println("HUES_SPEED 2-ink-card old=${oldCardNanos / 1_000_000}ms new=${newCardNanos / 1_000_000}ms ratio=${oldCardNanos.toDouble() / newCardNanos}")
    }

    @Test fun huesMatchTheOldSearchForWideGamutAndTranslucentColors() {
        val p3 = Color(1f, .9f, .8f, 1f, ColorSpaces.DisplayP3)
        val schemes = listOf(
            lightColorScheme(background = p3, surface = p3, primary = Color(1f, 0f, 0f, 1f, ColorSpaces.DisplayP3), tertiary = Color(0f, 1f, 0f, 1f, ColorSpaces.DisplayP3), error = Color(0f, 0f, 1f, 1f, ColorSpaces.DisplayP3), onSurfaceVariant = Color(.5f, .5f, .5f, 1f, ColorSpaces.DisplayP3)),
            lightColorScheme(primary = Color(1f, .2f, .1f, .5f), tertiary = Color(.2f, .8f, .4f, .25f), error = Color(.9f, .1f, .1f, .7f), onSurfaceVariant = Color(.4f, .4f, .4f, .2f)),
        )
        schemes.forEach { scheme ->
            val expected = oldBeaconStateHues(scheme, null)
            val hues = beaconStateHues(scheme)
            for (state in BeaconState.entries) {
                assertEquals("wide/alpha ink=$state", expected.inks[state.ordinal], hues.ink(state))
                assertEquals("wide/alpha word=$state", expected.words[state.ordinal], hues.word(state))
            }
        }
    }

    @Test fun contrastMatchesTheOldLuminanceForWideGamutAndTranslucentColors() {
        val colors = listOf(Color.Black, Color.White, Color(0x80123456), Color(1f, .2f, .4f, .5f), Color(1f, .2f, .4f, 1f, ColorSpaces.DisplayP3), Color(.2f, .9f, .1f, .6f, ColorSpaces.DisplayP3))
        for (a in colors) for (b in colors) {
            val expected = oldContrast(a, b)
            val actual = nativeContrast(a, b)
            assertEquals("contrast $a on $b", java.lang.Float.floatToRawIntBits(expected), java.lang.Float.floatToRawIntBits(actual))
        }
        for (value in 0..255) for (channel in listOf(Color(value / 255f, 0f, 0f), Color(0f, value / 255f, 0f), Color(0f, 0f, value / 255f))) {
            assertEquals("channel $value of $channel", java.lang.Float.floatToRawIntBits(channel.luminance()), java.lang.Float.floatToRawIntBits(nativeLuminance(channel)))
        }
    }

    @Test fun equalThemesShareValueEquality() {
        val scheme = lightColorScheme()
        val first = beaconStateHues(scheme)
        val second = beaconStateHues(scheme.copy())
        assertEquals(first, second)
        assertEquals(first.hashCode(), second.hashCode())
        assertTrue("lazy values stay identical on reread", first.ink(BeaconState.Ok).equals(first.ink(BeaconState.Ok)))
    }

    @Test fun readingTwoInksComputesOnlyThoseTwo() {
        val hues = beaconStateHues(lightColorScheme())
        val field = BeaconStateHues::class.java.getDeclaredField("values").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST") val values = field.get(hues) as Array<Lazy<Color>>
        assertEquals(0, values.count { it.isInitialized() })
        val ok = hues.ink(BeaconState.Ok)
        val errorWord = hues.word(BeaconState.Error)
        assertEquals(2, values.count { it.isInitialized() })
        assertEquals(ok, hues.ink(BeaconState.Ok))
        assertEquals(errorWord, hues.word(BeaconState.Error))
        assertEquals(2, values.count { it.isInitialized() })
    }

    private class OldHues(val inks: List<Color>, val words: List<Color>)

    private fun oldBeaconStateHues(scheme: ColorScheme, glass: GlassTokens?): OldHues {
        val seeds = beaconStateSeeds(scheme, glass)
        val base = nativeRoleBackgrounds(scheme)
        val baseLuminance = base.map { it.luminance() }
        fun oldContrast(a: Float, b: Float) = (maxOf(a, b) + .05f) / (minOf(a, b) + .05f)
        fun score(ink: Color): Float {
            val luminance = ink.luminance()
            val tint = ink.copy(alpha = BeaconStateFill)
            var minimum = Float.POSITIVE_INFINITY
            for (background in baseLuminance) minimum = minOf(minimum, oldContrast(luminance, background))
            for (background in base) minimum = minOf(minimum, oldContrast(luminance, tint.compositeOver(background).luminance()))
            return minimum
        }
        fun passes(ink: Color, min: Float): Boolean {
            val luminance = ink.luminance()
            for (background in baseLuminance) if (!(oldContrast(luminance, background) >= min)) return false
            val tint = ink.copy(alpha = BeaconStateFill)
            for (background in base) if (!(oldContrast(luminance, tint.compositeOver(background).luminance()) >= min)) return false
            return true
        }
        fun graphic(seed: Color) = oldReadableHueInkMatching(seed) { passes(it, BeaconGraphicsContrast) }
        fun word(seed: Color) = oldReadableInkScored(seed, BeaconWordContrast, ::score) { passes(it, BeaconWordContrast) }
        val seedsInOrder = BeaconState.entries.map(seeds::seed)
        return OldHues(seedsInOrder.map(::graphic), seedsInOrder.map(::word))
    }

    private fun oldReadableInkScored(color: Color, min: Float, score: (Color) -> Float, passes: (Color) -> Boolean): Color {
        if (passes(color)) return color
        val targets = listOf(Color.Black, Color.White).sortedByDescending(score)
        for (step in 1..100) for (target in targets) {
            val candidate = lerp(color, target, step / 100f)
            if (passes(candidate)) return candidate
        }
        val hsl = FloatArray(3)
        ColorUtils.colorToHSL(color.toArgb(), hsl)
        var best = color
        var bestScore = score(color)
        for (step in 1..100) {
            val span = step / 100f
            for (lightness in listOf(hsl[2] + (1f - hsl[2]) * span, hsl[2] * (1f - span))) {
                if (lightness == hsl[2]) continue
                val candidate = Color(ColorUtils.HSLToColor(floatArrayOf(hsl[0], hsl[1], lightness.coerceIn(.06f, .94f))))
                val candidateScore = score(candidate)
                if (candidateScore >= min) return candidate
                if (candidateScore > bestScore) { best = candidate; bestScore = candidateScore }
            }
        }
        return best
    }

    private fun oldReadableHueInkMatching(seed: Color, passes: (Color) -> Boolean): Color {
        if (passes(seed)) return seed
        val hsl = hslOf(seed)
        for (step in 1..200) {
            val span = step / 200f
            for (lightness in listOf(hsl[2] * (1f - span), hsl[2] + (1f - hsl[2]) * span)) {
                val candidate = colorOfHsl(hsl[0], hsl[1], lightness.coerceIn(.04f, .96f))
                if (passes(candidate)) return candidate
            }
        }
        return seed
    }

    private fun oldContrast(a: Color, b: Color): Float = (maxOf(a.luminance(), b.luminance()) + .05f) / (minOf(a.luminance(), b.luminance()) + .05f)
}
