package dev.hermes.android.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import org.json.JSONObject

/**
 * 316, owner 14 Dec 2026: after the host crashed, Hermes ran about 20 hours as a sessions-only gateway (no scheduled
 * jobs, no phone platform) and nothing on the phone said so. The plugin reports the mode on its status route; this is
 * the one line, its own English keys and how it clears.
 */
class DeliveryBannerTest {
    @Test fun aReducedGatewaySaysWhatIsOffAndWhatToDo() {
        assertEquals(DELIVERY_OFF_BOTH, deliveryOffLine("off", "off"))
        assertEquals(DELIVERY_OFF_JOBS, deliveryOffLine("on", "off"))
        assertEquals(DELIVERY_OFF_PHONE, deliveryOffLine("off", "on"))
    }

    /** The line clears the moment both are back, and an unobserved mode is never reported as a fault. */
    @Test fun nothingOffOrNothingKnownShowsNoLine() {
        assertEquals("", deliveryOffLine("on", "on"))
        assertEquals("", deliveryOffLine("unknown", "unknown"))
        assertEquals("", deliveryOffLine("", ""))
        assertEquals(DELIVERY_OFF_JOBS, deliveryOffLine("unknown", "off"))
    }

    @Test fun theLinesStayShort() {
        for (line in DeliveryBannerStrings) assertTrue("$line (${line.length})", line.length <= 70)
    }

    /** Every line exists in all 16 catalogs, in that language: no English copy anywhere but English. */
    @Test fun everyLanguageCarriesTheLine() {
        val module = listOf(".", "app", "beacon-android/app").map { File(it) }.first { File(it, "src/main/assets/native-locales.json").isFile }
        val locales = JSONObject(File(module, "src/main/assets/native-locales.json").readText())
        val languages = listOf("en", "it", "ja", "ru", "es", "de", "zh", "zh-Hant", "pt", "ko", "fr", "cs", "tr", "pl", "vi", "ar")
        for (language in languages) {
            val catalog = locales.getJSONObject(language)
            for (line in DeliveryBannerStrings) {
                val shown = catalog.optString(normalized(line))
                assertTrue("$language: $line", shown.isNotBlank() && "Hermes" in shown)
                if (language != "en") assertTrue("English copy in $language: $line", shown != line)
            }
        }
    }

    /** It sits beside the reach banner in the app shell, in the same quiet shape, and reads the plugin's own status route once per connection. */
    @Test fun theLineSitsUnderTheReachBannerInTheShell() {
        val module = listOf(".", "app", "beacon-android/app").map { File(it) }.first { File(it, "src/main/assets/native-locales.json").isFile }
        val root = File(module, "src/main/java/dev/hermes/android")
        val shell = File(root, "BeaconActivity.kt").readText()
        assertTrue("the shell draws the line", "DeliveryBanner(deliveryLine)" in shell)
        assertTrue("the shell reads it from the account's state", "vm.deliveryOff.collectAsStateWithLifecycle()" in shell)
        assertTrue("it sits after the reach banner, not in its place", shell.indexOf("label = \"offline-banner\"") < shell.indexOf("label = \"delivery-banner\""))
        val model = File(root, "BeaconViewModel.kt").readText()
        assertTrue("the status route is the plugin's health", "PLUGIN_HEALTH_PATH" in model && "optJSONObject(\"delivery\")" in model)
        assertTrue("one read per connection, none on a timer", "map { it.connected }.distinctUntilChanged()" in model)
    }
}
