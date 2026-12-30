package dev.hermes.android

import androidx.activity.ComponentActivity
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import androidx.compose.foundation.layout.Column
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.Clipboard
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import dev.hermes.android.ui.PrivacyClipboard
import dev.hermes.android.ui.writeClipboardText
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class ClipboardSensitivityDeviceTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val agePattern = Regex("time=\\+((?:(?:\\d+)h)?(?:(?:\\d+)m)?(?:(?:\\d+)s)?(?:(?:\\d+)ms)?) ago")
    private val agePart = Regex("(\\d+)(ms|h|m|s)")

    private fun sensitive(manager: ClipboardManager): Boolean =
        manager.primaryClipDescription?.extras?.getBoolean(ClipDescription.EXTRA_IS_SENSITIVE, false) == true

    private fun readAge(context: android.content.Context): Long? {
        val fd = InstrumentationRegistry.getInstrumentation().uiAutomation
            .executeShellCommand("cmd appops get ${context.packageName} READ_CLIPBOARD")
        val raw = ParcelFileDescriptor.AutoCloseInputStream(fd).bufferedReader().use { it.readText() }
        val match = agePattern.find(raw) ?: return null
        return agePart.findAll(match.groupValues[1]).sumOf {
            val scale = when (it.groupValues[2]) {
                "h" -> 3_600_000L
                "m" -> 60_000L
                "s" -> 1_000L
                else -> 1L
            }
            it.groupValues[1].toLong() * scale
        }
    }

    private fun accessed(before: Long?, after: Long?, beforeAt: Long, afterAt: Long): Boolean = when {
        after == null -> false
        before == null -> true
        else -> after + 500 < before + (afterAt - beforeAt)
    }

    @Test fun beaconThemeProvidesPrivacyClipboardForGlassAndPaletteSkins() {
        val clipboards = mutableMapOf<String, Clipboard>()
        val skins = listOf("default", "slate")
        compose.setContent {
            Column {
                skins.forEach { skin ->
                    BeaconTheme(dark = true, skin = skin) {
                        clipboards[skin] = LocalClipboard.current
                    }
                }
            }
        }
        compose.runOnIdle {
            val missing = skins.filter { clipboards[it] !is PrivacyClipboard }
            assertTrue("PrivacyClipboard missing for skins: $missing", missing.isEmpty())
        }
    }

    @Test fun secretCopiesAreSensitiveAndPlainTextStaysNormal(): Unit = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val manager = requireNotNull(context.getSystemService(ClipboardManager::class.java))
        try {
            writeClipboardText(context, "test", "sk-proj-fixture-452-not-a-real-key")
            assertTrue(sensitive(manager))
            writeClipboardText(context, "test", "This is an ordinary synthetic message.")
            assertFalse(sensitive(manager))
            writeClipboardText(context, "test", "Your verification code is 483920")
            assertTrue("a one-time code is kept out of the clipboard preview", sensitive(manager))
            writeClipboardText(context, "test", "Order 123456 shipped")
            assertFalse(sensitive(manager))
            writeClipboardText(context, "test", "483920")
            assertTrue(sensitive(manager))
            writeClipboardText(context, "Conversation ID", "chat-fixture-452", alwaysSensitive = true)
            assertTrue(sensitive(manager))
            writeClipboardText(context, "Hermes update command", "hermes update --token=fixture-token-452")
            assertTrue(sensitive(manager))
            val privacy = PrivacyClipboard(context)
            privacy.setClipEntry(ClipEntry(ClipData.newPlainText("test", "xai-fixture-452-not-a-real-key")))
            assertTrue(sensitive(manager))
            privacy.setClipEntry(ClipEntry(ClipData.newPlainText("test", "This is an ordinary synthetic message.")))
            assertFalse(sensitive(manager))
            privacy.setClipEntry(ClipEntry(ClipData.newHtmlText("test", "Set PORT to 8000", "<p>Set <code>PORT</code> to 8000</p>")))
            assertFalse("the tag <code> is not a code word", sensitive(manager))
        } finally {
            manager.clearPrimaryClip()
        }
    }

    @Test fun selectedCodeIsCopiedWithoutTheMarksThatKeepItInOrder(): Unit = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val manager = requireNotNull(context.getSystemService(ClipboardManager::class.java))
        try {
            val privacy = PrivacyClipboard(context)
            privacy.setClipEntry(ClipEntry(ClipData.newPlainText("test", "\u0634\u063A\u0644 \u2066-v\u2069")))
            assertEquals("\u0634\u063A\u0644 -v", requireNotNull(privacy.getClipEntry()).clipData.getItemAt(0).text.toString())
        } finally {
            manager.clearPrimaryClip()
        }
    }

    @Test fun descriptionQueriesDoNotReadClipboardUntilTheEntryIsConsumed(): Unit = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val manager = requireNotNull(context.getSystemService(ClipboardManager::class.java))
        val marker = "clipboard-452-synthetic-device-marker"
        try {
            writeClipboardText(context, "test", marker)
            val privacy = PrivacyClipboard(context)
            val beforeAt = System.currentTimeMillis()
            val before = readAge(context)
            repeat(20) { requireNotNull(privacy.getClipEntry()) }
            SystemClock.sleep(700)
            val afterAt = System.currentTimeMillis()
            val after = readAge(context)
            assertFalse(accessed(before, after, beforeAt, afterAt))

            val entry = requireNotNull(privacy.getClipEntry())
            assertEquals(marker, entry.clipData.getItemAt(0).text.toString())
            SystemClock.sleep(700)
            val consumedAt = System.currentTimeMillis()
            val consumed = readAge(context)
            assertTrue(accessed(after, consumed, afterAt, consumedAt))
        } finally {
            manager.clearPrimaryClip()
        }
    }
}
