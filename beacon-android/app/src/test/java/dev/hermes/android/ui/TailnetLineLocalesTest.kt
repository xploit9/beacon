package dev.hermes.android.ui

import org.json.JSONObject
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * tailnet-129: the Tailscale line and its button are drawn in all 16 shipped locales. Fails when a locale lacks a key, holds
 * a blank, keeps the English line in another language, or holds mojibake (the editor sometimes writes the catalog through a
 * non-UTF-8 pipe).
 * 219: the line names both causes, because a connect that times out fits a sleeping PC and a stuck tunnel alike (a cached
 * MagicDNS answer looks the same, data/HermesStall.kt).
 */
class TailnetLineLocalesTest {
    private val app = requireNotNull(listOf(".", "app", "beacon-android/app").map { File(it) }.firstOrNull { File(it, "src/main/assets/native-locales.json").isFile }) {
        "Run this check from the Beacon app, Android project or repository root."
    }
    private val locales = listOf("en", "it", "ja", "ru", "es", "de", "zh", "zh-Hant", "pt", "ko", "fr", "cs", "tr", "pl", "vi", "ar")
    private val english = mapOf("your computer may be asleep, or tailscale is stuck." to "Your computer may be asleep, or Tailscale is stuck.", "open {0}" to "Open {0}")
    private val mangled = Regex("""\?\?|ï¿½|Ã|Â|â€|\p{L}\?\p{L}""")

    @Test fun everyLocaleDrawsTheTailscaleLineAndItsButton() {
        val catalog = JSONObject(File(app, "src/main/assets/native-locales.json").readText(Charsets.UTF_8))
        val broken = locales.flatMap { language ->
            val row = catalog.optJSONObject(language) ?: return@flatMap listOf("locale $language is not in the catalog")
            english.mapNotNull { (key, line) ->
                val value = row.optString(key)
                when {
                    value.isBlank() -> "$language is missing \"$key\""
                    language != "en" && value == line -> "$language \"$key\" is still English"
                    mangled.containsMatchIn(value) -> "$language \"$key\" is mojibake: \"$value\""
                    key == "open {0}" && "{0}" !in value -> "$language \"$key\" lost its {0}"
                    key.startsWith("your computer") && "Tailscale" !in value -> "$language \"$key\" lost the name Tailscale"
                    else -> null
                }
            }
        }
        assertTrue("The Tailscale line cannot be drawn in:\n" + broken.joinToString("\n"), broken.isEmpty())
    }
}
