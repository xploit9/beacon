package dev.hermes.android.ui

import android.graphics.Bitmap
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.test.platform.app.InstrumentationRegistry
import dev.hermes.android.BeaconTheme
import java.io.File

internal data class FixUx3bLook(val dark: Boolean, val language: String, val fontScale: Float)

internal fun fixUx3bLook(): FixUx3bLook {
    val args = InstrumentationRegistry.getArguments()
    return FixUx3bLook(args.getString("native_ui_theme") != "light", args.getString("native_ui_language", "en"),
        args.getString("native_ui_font", "1.0").toFloat())
}

@Composable internal fun FixUx3bTheme(look: FixUx3bLook, content: @Composable () -> Unit) {
    val density = LocalDensity.current
    CompositionLocalProvider(LocalDensity provides Density(density.density, look.fontScale),
        LocalLayoutDirection provides if (look.language == "ar") LayoutDirection.Rtl else LocalLayoutDirection.current) {
        NativeLocalization(look.language) { BeaconTheme(dark = look.dark) { Surface(Modifier.fillMaxSize(), content = content) } }
    }
}

/** fix-ux before/after pictures: the whole screen, saved under the app's files/fix-ux-shots for the lane's runner to pull. Taken before a case asserts. */
internal fun fixUxShot(name: String) {
    require(Regex("[a-z0-9-]{1,80}").matches(name)) { name }
    val instrumentation = InstrumentationRegistry.getInstrumentation()
    instrumentation.waitForIdleSync()
    Thread.sleep(600)
    val dir = File(instrumentation.targetContext.filesDir, "fix-ux-shots").apply { mkdirs() }
    val image = requireNotNull(instrumentation.uiAutomation.takeScreenshot())
    File(dir, "$name.png").outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
    image.recycle()
}
