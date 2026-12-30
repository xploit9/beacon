package dev.hermes.android.ui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class HermesPhoneApprovalCardTest {
    private val root = listOf(File("src/main/java/dev/hermes/android"), File("app/src/main/java/dev/hermes/android"),
        File("beacon-android/app/src/main/java/dev/hermes/android")).first { it.isDirectory }
    private fun source(path: String) = File(root, path).readText().replace("\r\n", "\n")

    @Test fun theHermesPhoneCardDrawsItsCapabilityGlyphAndQuietTintForWritesOnly() {
        val card = source("ui/HermesPhoneApproval.kt")
        assertTrue(card.contains("Icon(capabilityIcon(cap), null)"))
        assertTrue(card.contains("PhoneTools.isWrite(tool)"))
        assertTrue(card.contains(".copy(alpha = .06f)"))
        assertTrue(card.contains("tool = card.request.tool"))
        assertTrue(source("ui/PhoneAccessSettings.kt").contains("internal fun capabilityIcon("))
    }

    @Test fun aNewCallApprovalStartsAllThreeScrollAreasAtTheTop() {
        val card = source("voice/CallApprovalCard.kt")
        val requestScroll = "key(approval.requestId) { rememberScrollState() }"
        assertTrue("Body, short title and action block each key their own scroll", card.split(requestScroll).size - 1 == 3)
    }

    @Test fun theTargetPreviewIsDrawnOnEveryLiveCardAndStaysOnAStaleCountdown() {
        val countdown = source("ui/PhoneCallCountdown.kt")
        assertTrue(countdown.contains("PhoneRequestPreviewView(card.previewModel)"))
        assertFalse(countdown.contains("preview: PhoneRequestPreviewModel"))
        val host = source("ui/HermesPhoneApproval.kt")
        assertTrue(host.contains("previewModel = targetPreview"))
        assertFalse(host.contains("preview = targetPreview"))
        assertTrue(source("voice/CallApprovalCard.kt").contains("approval.phone?.let { PhoneRequestPreviewView(it.previewModel) }"))
    }
}
