package dev.hermes.android.ui

import androidx.compose.ui.graphics.toArgb
import android.app.UiModeManager
import dev.hermes.android.applicationNightModeForTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

class PlatformThemeTest {
    private val app: File = run {
        var dir = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (true) {
            listOf(File(dir, "app"), File(dir, "beacon-android/app"))
                .firstOrNull { File(it, "src/main/res/values/styles.xml").isFile }
                ?.let { return@run it }
            dir = dir.parentFile ?: error("Run this check from the repository, Android project or app root.")
        }
        @Suppress("UNREACHABLE_CODE")
        error("unreachable")
    }

    private fun themedStyle(path: String, name: String): Element {
        val document = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(File(app, path))
        val styles = document.getElementsByTagName("style")
        for (index in 0 until styles.length) {
            val style = styles.item(index) as Element
            if (style.getAttribute("name") == name) return style
        }
        error("Missing style $name in $path")
    }

    private fun item(style: Element, name: String): String? {
        val items = style.getElementsByTagName("item")
        for (index in 0 until items.length) {
            val value = items.item(index) as Element
            if (value.getAttribute("name") == "android:$name") return value.textContent.trim()
        }
        return null
    }

    @Test fun dayAndNightSplashBackgroundsFollowTheirThemeBackgrounds() {
        val day = themedStyle("src/main/res/values/styles.xml", "Theme.Beacon")
        val night = themedStyle("src/main/res/values-night/styles.xml", "Theme.Beacon")
        val dayWindow = item(day, "windowBackground")
        val daySplash = item(day, "windowSplashScreenBackground")
        val nightWindow = item(night, "windowBackground")
        val nightSplash = item(night, "windowSplashScreenBackground")
        assertEquals("Day splash follows the day window background", dayWindow, daySplash)
        assertEquals("Night splash follows the night window background", nightWindow, nightSplash)
        assertNotEquals("Day and night splash colors differ", daySplash, nightSplash)
    }

    /** 56: the start picture is the colour the light app draws first, not a cream it then leaves. */
    @Test fun theLightStartPictureIsTheAppsOwnPeach() {
        val mid = String.format("#%06X", LightGlassTokens.backgroundMid.toArgb() and 0xFFFFFF)
        assertEquals(mid, item(themedStyle("src/main/res/values/styles.xml", "Theme.Beacon"), "windowSplashScreenBackground"))
    }

    @Test fun beaconThemePreferenceMapsToAndroidApplicationNightMode() {
        assertEquals(UiModeManager.MODE_NIGHT_YES, applicationNightModeForTheme("dark"))
        assertEquals(UiModeManager.MODE_NIGHT_NO, applicationNightModeForTheme("light"))
        assertEquals(UiModeManager.MODE_NIGHT_AUTO, applicationNightModeForTheme("system"))
        assertEquals(UiModeManager.MODE_NIGHT_AUTO, applicationNightModeForTheme("unknown"))
    }
}
