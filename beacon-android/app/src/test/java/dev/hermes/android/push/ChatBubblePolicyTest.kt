package dev.hermes.android.push

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

class ChatBubblePolicyTest {
    private fun manifest(): Element {
        val file = listOf(".", "app", "beacon-android/app").map { File(it, "src/main/AndroidManifest.xml") }.first { it.isFile }
        return DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }.newDocumentBuilder().parse(file).documentElement
    }

    private val androidNs = "http://schemas.android.com/apk/res/android"
    private val source = File(listOf(".", "app", "beacon-android/app").first { File(it, "src/main/assets/native-locales.json").isFile }, "src/main/java/dev/hermes/android")
    private fun Element.android(name: String) = getAttributeNS(androidNs, name)
    private fun Element.children(tag: String) = (0 until childNodes.length).mapNotNull { childNodes.item(it) as? Element }.filter { it.tagName == tag }

    @Test fun theBubbleActivityIsEmbeddableAndOwnsItsDocumentTask() {
        val activity = manifest().children("application").single().children("activity")
            .single { it.android("name") == ".push.ChatBubbleActivity" }
        assertEquals("false", activity.android("exported"))
        assertEquals("true", activity.android("resizeableActivity"))
        assertEquals("true", activity.android("allowEmbedded"))
        assertEquals("always", activity.android("documentLaunchMode"))
    }

    @Test fun theBubbleUsesTheAppsLockPrivacyLiveChatWriteAndBubbleMetadataCarryOver() {
        val bubble = File(source, "push/ChatBubbleActivity.kt").readText().replace("\r\n", "\n")
        assertTrue("the bubble uses the app's secure-window rule", bubble.contains("applyBeaconWindowPrivacy(this)"))
        assertTrue("the bubble decides the lock through the shared gate", bubble.contains("private val lock = LockGate(this)") &&
            bubble.contains("lock.onCreate(savedInstanceState)"))
        assertTrue("a locked bubble shows only the app's unlock cover", bubble.contains("LockBeaconScreen("))
        assertTrue("the bubble follows saved chat copies", bubble.contains("app.cache.sessionWrites.collect"))
        assertTrue("the bubble reloads on resume", bubble.contains("if (!locked) reload()"))
        assertTrue("saving a chat emits its scope", File(source, "data/ProjectionDb.kt").readText().contains("sessionWrites.tryEmit(scope)"))
        val service = File(source, "push/BeaconMessagingService.kt").readText().replace("\r\n", "\n")
        assertTrue("a new reply keeps the conversation shortcut", service.contains("posted.shortcutId?.let(alert::setShortcutId)"))
    }
}
