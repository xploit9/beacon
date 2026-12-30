package dev.hermes.android.ui

import androidx.compose.ui.graphics.compositeOver
import org.junit.Assert.assertTrue
import org.junit.Test

/** 496 as the app draws it: Glass lends its own seeds to both the pill and its word. */
class SettingsPillGlassTest {
    @Test fun everyPillWordReadsOnItsPillWithTheGlassColours() {
        val weak = listOf(DarkGlassTokens, LightGlassTokens).flatMap { tokens ->
            val scheme = glassColorScheme(tokens)
            val words = settingsStatusWords(settingsPillHues(scheme, tokens))
            val palette = settingsStatusPalette(beaconStateHues(scheme, tokens))
            val surfaces = listOf(scheme.background, scheme.surface, scheme.surfaceContainerLow, scheme.surfaceContainer,
                scheme.surfaceContainerHigh, scheme.surfaceContainerHighest)
            SettingsStatus.entries.flatMap { status -> surfaces.mapNotNull { surface ->
                val pill = palette.ink(status).copy(alpha = SettingsStatusTint).compositeOver(surface.compositeOver(scheme.background))
                val ratio = nativeContrast(words.word(status), pill)
                if (ratio >= 4.5f) null else "dark=${tokens === DarkGlassTokens} $status on $surface: $ratio"
            } }
        }
        assertTrue(weak.joinToString("\n"), weak.isEmpty())
    }
}
