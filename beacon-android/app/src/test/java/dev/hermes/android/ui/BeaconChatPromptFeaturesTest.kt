package dev.hermes.android.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Row 470: every feature the Beacon plugin tells Hermes this chat renders is pinned to a test that renders it on Android. */
class BeaconChatPromptFeaturesTest {
    private val module = requireNotNull(listOf(".", "app", "beacon-android/app").map(::File).firstOrNull { File(it, "src/main/assets/native-locales.json").isFile }) {
        "the app module is above this test"
    }
    private val repository = requireNotNull(generateSequence(module.absoluteFile) { it.parentFile }.firstOrNull { File(it, "hermes-plugin/beacon/__init__.py").isFile }) {
        "the repository is above the app module"
    }

    private data class Pin(val layer: String, val className: String, val method: String)

    private val pins = mapOf(
        "tables" to listOf(Pin("androidTest", "dev.hermes.android.ui.TableRenderUiTest", "theSameTableWithPipesKeepsEveryCellInItsColumnAtPhoneWidth")),
        "mermaid" to listOf(Pin("androidTest", "dev.hermes.android.NativeExperienceUiTest", "richDocumentHasRealDiagramsAndSafeHtml")),
        "math" to listOf(
            Pin("androidTest", "dev.hermes.android.NativeFlowTest", "dollarInlineMathRendersInAMarkdownMessage"),
            Pin("test", "dev.hermes.android.core.ProtocolTest", "dollarAmountsStayTextWhileRealInlineMathStillRenders"),
        ),
        "code" to listOf(
            Pin("androidTest", "dev.hermes.android.NativeFlowTest", "nativeMarkdownCodeTablesAndUnsupportedMathRemainReadable"),
            Pin("androidTest", "dev.hermes.android.NativeExperienceUiTest", "structuredSourceChoiceSurvivesIncomingText"),
        ),
        "images" to listOf(
            Pin("androidTest", "dev.hermes.android.ui.MediaBackgroundDeviceTest", "inlineMarkdownImageShowsItsPreview"),
            Pin("test", "dev.hermes.android.core.ReceivedFilesTest", "aReplyStillArrivingShowsNamesAndNoCards"),
        ),
        "files" to listOf(
            Pin("androidTest", "dev.hermes.android.NativeExperienceUiTest", "sentPhotoHistoryChipAndReceivedCardOpenTheViewer"),
            Pin("test", "dev.hermes.android.core.ReceivedFilesTest", "nameTypeSizeAndMimeAreWhatAPersonAndOtherAppsExpect"),
        ),
    )

    @Test fun everyAdvertisedBeaconChatFeatureHasARendererTest() {
        val plugin = File(repository, "hermes-plugin/beacon/__init__.py").readText().replace("\r\n", "\n")
        val block = Regex("""(?ms)^BEACON_CHAT_FEATURES=\(\n(.*?)\n\)$""").find(plugin)?.groupValues?.get(1)
        assertTrue("BEACON_CHAT_FEATURES is declared in the plugin", block != null)
        val features = Regex("""\(\s*"([a-z_]+)"\s*,\s*"((?:[^"\\]|\\.)*)"\s*\)\s*,""").findAll(block!!).map { it.groupValues[1] to it.groupValues[2] }.toList()
        assertEquals("every advertised feature is pinned", pins.keys, features.map { it.first }.toSet())
        features.forEach { (key, phrase) ->
            val matched = pins.getValue(key)
            assertTrue("$key: $phrase needs an Android renderer test", matched.any { it.layer == "androidTest" })
            matched.forEach { pin ->
                val source = rendererSource(pin)
                assertTrue("${pin.className}#${pin.method} is the $key renderer", Regex("""\bfun\s+${Regex.escape(pin.method)}\s*\(""").containsMatchIn(source))
            }
        }
    }

    private fun rendererSource(pin: Pin): String {
        val path = "src/${pin.layer}/java/" + pin.className.replace('.', '/') + ".kt"
        val file = File(module, path)
        assertTrue("renderer ${pin.className} exists at $path", file.isFile)
        val text = file.readText().replace("\r\n", "\n")
        if (pin.layer == "androidTest") assertTrue("${pin.className} renders with a Compose rule", text.contains("createAndroidComposeRule<") || text.contains("createComposeRule(") || text.contains("createEmptyComposeRule("))
        return text
    }
}
