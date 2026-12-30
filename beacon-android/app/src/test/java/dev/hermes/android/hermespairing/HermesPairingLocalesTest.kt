package dev.hermes.android.hermespairing

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class HermesPairingLocalesTest {
    private val app = requireNotNull(listOf(".", "app", "beacon-android/app").map(::File)
        .firstOrNull { File(it, "src/main/assets/native-locales.json").isFile })
    private val catalog = JSONObject(File(app, "src/main/assets/native-locales.json").readText())
    private val keys = listOf("approved", "{0} approved", "no one is waiting", "deny all",
        "pairing changed. nothing was denied.", "approve or deny it in beacon.", "remove", "removed",
        "they can't message your hermes until you approve them again.")

    @Test fun everyPairingStringReadsInAllSixteenCatalogues() {
        assertEquals(16, catalog.length())
        for (index in 0 until catalog.names().length()) {
            val language = catalog.names().getString(index)
            val strings = catalog.getJSONObject(language)
            keys.forEach { key ->
                val value = strings.optString(key)
                assertTrue("$language is missing $key", value.isNotBlank())
                if (language != "en") assertNotEquals("$language left $key in English", key, value.lowercase())
            }
        }
    }
}
