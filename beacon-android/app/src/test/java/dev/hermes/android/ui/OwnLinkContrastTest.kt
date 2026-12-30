package dev.hermes.android.ui

import androidx.compose.material3.ColorScheme
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.style.TextDecoration
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Item 431 (owner, 14 Dec 2026): a link in the owner's own message was Beacon's gold on the bronze bubble, all but invisible.
 * The owner's bubble draws links in its own text ink, and that pair plus the reply's link on its surface must hold 4.5:1 in
 * the light and dark glass schemes and in every palette skin.
 */
class OwnLinkContrastTest {
    private fun assets(): JSONObject {
        val file = listOf(File("src/main/assets/native-skins.json"), File("app/src/main/assets/native-skins.json"),
            File("beacon-android/app/src/main/assets/native-skins.json")).firstOrNull { it.isFile }
            ?: error("Run this palette check from the Beacon app, Android project or repository root.")
        return JSONObject(file.readText(Charsets.UTF_8))
    }

    private fun clickable(source: String, ink: Color): LinkAnnotation.Clickable {
        val node = parseNativeMarkdown(source).children().first()
        val annotated = inlineAnnotations(node, Color(0xFF74450D), onLink = {}, link = ink)
        return annotated.getLinkAnnotations(0, annotated.length).single().item as LinkAnnotation.Clickable
    }

    @Test fun aLinkInTheOwnersMessageTakesTheInkItIsGivenAndStaysUnderlined() {
        val ink = Color(0xFF1A1208)
        val link = clickable("[example.com](https://example.com)", ink)
        assertEquals(ink, link.styles?.style?.color)
        assertEquals(TextDecoration.Underline, link.styles?.style?.textDecoration)
    }

    @Test fun ownBubbleLinksAndReplyLinksHoldFourPointFiveInGlassLightAndDark() {
        listOf(false, true).forEach { dark ->
            val scheme = glassColorScheme(if (dark) DarkGlassTokens else LightGlassTokens)
            val label = "glass dark=" + dark
            assertTrue("$label own link ink", nativeContrast(scheme.onPrimaryContainer, scheme.primaryContainer) >= 4.5f)
            assertTrue("$label reply link", nativeContrast(scheme.primary, scheme.surfaceContainerLow) >= 4.5f)
        }
    }

    @Test fun ownBubbleLinksAndReplyLinksHoldFourPointFiveInEveryPaletteSkin() {
        val palettes = assets()
        NativeSkins.filter { it != "wallpaper" }.forEach { skin ->
            listOf(false, true).forEach { dark ->
                val scheme: ColorScheme = nativeSkinColorScheme(palettes.getJSONObject(skin).getJSONObject(if (dark) "dark" else "light"), dark)
                val label = skin + " dark=" + dark
                assertTrue("$label own link ink", nativeContrast(scheme.onPrimaryContainer, scheme.primaryContainer) >= 4.5f)
                assertTrue("$label reply link", nativeContrast(scheme.primary, scheme.surfaceContainerLow) >= 4.5f)
            }
        }
    }

    @Test fun theOwnersBubbleProvidesItsInkToTheMarkdownRenderer() {
        val file = listOf(File("src/main/java/dev/hermes/android/ui/ChatScreen.kt"), File("app/src/main/java/dev/hermes/android/ui/ChatScreen.kt"),
            File("beacon-android/app/src/main/java/dev/hermes/android/ui/ChatScreen.kt")).first { it.isFile }
        val source = file.readText()
        assertTrue("the owner's bubble hands its own ink to the Markdown renderer",
            "LocalMarkdownLinkInk provides MaterialTheme.colorScheme.onPrimaryContainer" in source)
        val rich = listOf(File("src/main/java/dev/hermes/android/ui/RichContent.kt"), File("app/src/main/java/dev/hermes/android/ui/RichContent.kt"),
            File("beacon-android/app/src/main/java/dev/hermes/android/ui/RichContent.kt")).first { it.isFile }.readText()
        assertTrue("and the paragraph renderer reads it", "link = LocalMarkdownLinkInk.current ?: primary" in rich)
    }
}
