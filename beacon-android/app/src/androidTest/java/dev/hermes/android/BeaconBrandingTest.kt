package dev.hermes.android

import androidx.activity.ComponentActivity
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.core.app.ApplicationProvider
import dev.hermes.android.ui.NativeLocalization
import dev.hermes.android.ui.NativeSkinTheme
import dev.hermes.android.ui.LocalAssistantName
import dev.hermes.android.ui.assistantText
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class BeaconBrandingTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    @Test fun assistantCopyStartsFromBeaconAndUsesTheChosenName() {
        compose.setContent {
            CompositionLocalProvider(LocalAssistantName provides "Nova") {
                Text(assistantText("Beacon chat"))
            }
        }
        compose.onNodeWithText("Nova chat").assertExists()
    }

    @Test fun englishShowsTheAppsOwnWordsWhereTheCatalogCasesThemDifferently() {
        // The catalog's English has "off", "no key" and "Schedule"; the app's words must not change case under it.
        compose.setContent { NativeLocalization("en") { Text(dev.hermes.android.ui.uiText("Off")); Text(dev.hermes.android.ui.uiText("No key")); Text("1 " + dev.hermes.android.ui.uiText("schedule")) } }
        compose.onNodeWithText("Off").assertExists()
        compose.onNodeWithText("No key").assertExists()
        compose.onNodeWithText("1 schedule").assertExists()
    }

    @Test fun darkSkinGivesPlainTextTheBackgroundForegroundColor() {
        var observed = Color.Unspecified
        var expected = Color.Unspecified
        compose.setContent {
            NativeSkinTheme(dark = true, skin = "default") {
                observed = LocalContentColor.current
                expected = MaterialTheme.colorScheme.onBackground
                Text("Plain text")
            }
        }
        compose.waitForIdle()
        assertEquals(expected, observed)
    }

    @Test fun launcherUsesBeaconAndArabicAssistantUsesChosenNameWithStablePackageAndPrivateFilesAuthority() {
        val app = ApplicationProvider.getApplicationContext<BeaconApplication>()
        assertTrue(app.packageName == "dev.hermes.android" || app.packageName == "dev.hermes.android.debug")
        assertEquals(if (app.packageName.endsWith(".debug")) "Beacon Preview" else "Beacon", app.packageManager.getApplicationLabel(app.applicationInfo).toString())
        assertNotNull(app.packageManager.resolveContentProvider("${app.packageName}.files", 0))
        compose.setContent { NativeLocalization("ar") { CompositionLocalProvider(LocalAssistantName provides "Nova") { Text(assistantText("Call Beacon")); Text(dev.hermes.android.ui.uiText("Beacon")) } } }
        compose.onNode(hasText("Nova", substring = true)).assertIsDisplayed()
        compose.onNodeWithText("Beacon").assertIsDisplayed()
        compose.onNode(hasText("Hermes", substring = true)).assertDoesNotExist()
        compose.onNode(hasText("Xara", substring = true)).assertDoesNotExist()
        val catalogs = allCatalogs(app)
        assertEquals("Beacon", catalogs.getJSONObject("ar").getString("beacon"))
        assertTrue(catalogs.getJSONObject("ar").getString("beacon password").contains("Beacon"))
        // Hermes is the server's name: a translation may say it only where the English text does, not inside a path or variable.
        val namesHermes = Regex("""(?<![./_])\bhermes\b""")
        for (language in catalogs.keys()) {
            val values = catalogs.getJSONObject(language)
            for (key in values.keys()) {
                val translated = values.getString(key)
                // Xara never appears.
                val retired = if (namesHermes.containsMatchIn(key)) """(?<![./_])\bXara\b""" else """(?<![./_])\b(?:Hermes|Xara)\b"""
                assertFalse("Retired visible brand in $language/$key", Regex(retired, RegexOption.IGNORE_CASE).containsMatchIn(translated))
            }
        }
    }
/**
 * 199: the build writes one catalog file per language under `native-locales/`, so the 5.4 MB master is no longer an asset.
 * Every language is read here, which is what this check needs; the app itself reads only the phone's own.
 */
private fun allCatalogs(context: android.content.Context): JSONObject =
    JSONObject().also { all ->
        context.assets.list("native-locales").orEmpty().sorted().forEach { name ->
            val strings = context.assets.open("native-locales/$name").bufferedReader().use { JSONObject(it.readText()) }
            all.put(name.removeSuffix(".json"), strings)
        }
    }
}
