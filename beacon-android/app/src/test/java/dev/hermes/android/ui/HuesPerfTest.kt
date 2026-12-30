package dev.hermes.android.ui

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test
import java.io.File
import androidx.compose.material3.lightColorScheme
import androidx.compose.ui.graphics.Color

class HuesPerfTest {
    @Test fun everySkinHasAColdHueBudget() {
        val file = listOf(File("src/main/assets/native-skins.json"), File("app/src/main/assets/native-skins.json"), File("beacon-android/app/src/main/assets/native-skins.json")).first { it.isFile }
        val palettes = JSONObject(file.readText(Charsets.UTF_8))
        val baseline = requireNotNull(javaClass.getResourceAsStream("/hues-baseline.txt")).bufferedReader().useLines { lines ->
            lines.associate { line -> val parts = line.split(" ", limit = 4); parts.take(3).joinToString(" ") to parts[3] }
        }
        assertEquals(84, baseline.size)
        for (skin in NativeSkins.filter { it != "wallpaper" }) for (dark in listOf(false, true)) {
            val scheme = nativeSkinColorScheme(palettes.getJSONObject(skin).getJSONObject(if (dark) "dark" else "light"), dark)
            for (glass in listOf(false, true)) {
                val hues = beaconStateHues(scheme, if (glass) { if (dark) DarkGlassTokens else LightGlassTokens } else null)
                val values = BeaconState.entries.flatMap { listOf(hues.ink(it).value.toString(16), hues.word(it).value.toString(16)) }.joinToString(",")
                assertEquals("$skin dark=$dark glass=$glass", baseline["$skin $dark $glass"], values)
            }
        }
    }

    @Test fun equivalentThemeColorsShareOneBoundedCacheEntry() {
        val scheme = lightColorScheme()
        var computations = 0
        val cache = BeaconHuesCache(2) { s, glass -> computations++; beaconStateHues(s, glass) }
        val first = cache.get(scheme, null)
        repeat(22) { assertSame(first, cache.get(scheme.copy(primary = scheme.primary, onPrimary = Color.Magenta), null)) }
        assertEquals(1, computations)
        cache.get(scheme.copy(primary = Color.Red), null)
        assertEquals(2, computations)
        cache.get(scheme, LightGlassTokens)
        assertEquals(3, computations)
        cache.get(scheme, null)
        assertEquals("least recently used entry was evicted", 4, computations)
    }
}
