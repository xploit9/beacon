package dev.hermes.android.ui

import android.os.Build
import androidx.activity.ComponentActivity
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class WallpaperSkinUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun wallpaperUsesThePhoneColorsOrGlassFallback() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        var primary = Color.Unspecified
        compose.setContent { NativeSkinTheme(dark = true, skin = "wallpaper") { primary = MaterialTheme.colorScheme.primary } }
        compose.waitForIdle()
        val expected = if (Build.VERSION.SDK_INT >= 31) dynamicDarkColorScheme(context).primary else glassColorScheme(DarkGlassTokens).primary
        assertEquals(expected, primary)
    }

    @Test fun wallpaperKeepsTheAppTypographyAndShapes() {
        var typography: Typography? = null
        var shapes: Shapes? = null
        compose.setContent {
            NativeSkinTheme(dark = true, skin = "wallpaper") {
                typography = MaterialTheme.typography
                shapes = MaterialTheme.shapes
            }
        }
        compose.waitForIdle()
        val type = requireNotNull(typography)
        assertEquals(0.sp, type.bodyLarge.letterSpacing)
        assertEquals(23.sp, type.bodyLarge.lineHeight)
        assertEquals(RoundedCornerShape(16.dp), requireNotNull(shapes).medium)
    }
}
