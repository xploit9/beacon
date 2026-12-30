package dev.hermes.android.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WallpaperSkinTest {
    @Test fun wallpaperJoinsAllExistingSkins() {
        val existing = listOf("default", "ares", "mono", "graphite", "github", "codex", "terracotta", "slate", "poseidon", "sisyphus", "charizard", "sienna", "catppuccin", "hepburn", "nous", "neon", "neon-soft", "neon-paint", "geist-contrast", "zeus", "verdigris")
        assertTrue(NativeSkins.containsAll(existing))
        assertEquals(existing.size + 1, NativeSkins.size)
        assertTrue(NativeSkins.contains("wallpaper"))
    }

}
