package dev.hermes.android.widget

import android.appwidget.AppWidgetProviderInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class BeaconWidgetProviderTest {
    @Test fun aLockedWidgetHidesItsLastAnswerAndAnUnlockedWidgetShowsIt() {
        assertEquals("Unlock to see the last answer", widgetAnswerText("Private answer", locked = true,
            empty = "Ask Beacon", hidden = "Unlock to see the last answer"))
        assertEquals("Private answer", widgetAnswerText("Private answer", locked = false,
            empty = "Ask Beacon", hidden = "Unlock to see the last answer"))
    }

    @Test fun noStoredAnswerShowsTheEmptyStateEvenWhileLocked() {
        assertEquals("Ask Beacon", widgetAnswerText("", locked = true, empty = "Ask Beacon", hidden = "Unlock to see the last answer"))
    }

    @Test fun eachWidgetHostDecidesWhetherItsAnswerIsHidden() {
        assertTrue(widgetLocked(AppWidgetProviderInfo.WIDGET_CATEGORY_KEYGUARD))
        assertFalse(widgetLocked(AppWidgetProviderInfo.WIDGET_CATEGORY_HOME_SCREEN))
        assertFalse(widgetLocked(0))
    }

    @Test fun theWidgetAnswerIsOneCompactWhitespaceNormalizedLine() {
        assertEquals("one two", widgetAnswerLine("  one\n\n two  "))
        assertEquals("A complete reply stays whole.", widgetAnswerLine("A complete\treply stays whole."))
    }

    @Test fun signOutRefreshesPlacedWidgetsAfterClearingSetupAndForgettingGlances() {
        val root = requireNotNull(listOf(".", "app", "beacon-android/app").map { File(it) }.firstOrNull { File(it, "src/main/assets/native-locales.json").isFile })
        val viewModel = File(root, "src/main/java/dev/hermes/android/BeaconViewModel.kt").readText().replace("\r\n", "\n")
        assertTrue(viewModel.contains("if (complete == false) dev.hermes.android.widget.BeaconWidgetProvider.refresh(app)"))
        val ended = viewModel.substringAfter("private fun fail(").substringAfter("if (error is NativeAuthExpiredException) {").substringBefore("if (endsSignIn(error)) {")
        assertTrue("Hermes ended the sign-in", ended.contains("dev.hermes.android.widget.BeaconWidgetProvider.refresh(app)"))
        val forget = viewModel.substringAfter("private suspend fun forgetGlances").substringBefore("internal fun glanceAccountKey()")
        assertTrue(forget.substringAfterLast("glanceRecorded.clear()", "").contains("dev.hermes.android.widget.BeaconWidgetProvider.refresh(app)"))
        val removed = viewModel.substringAfter("internal suspend fun forgetRemovedAccountData").substringBefore("The lines a followed stream")
        assertTrue(removed.substringAfter("finally {").substringBefore("\n    }").contains("dev.hermes.android.widget.BeaconWidgetProvider.refresh(app)"))
        val manifest = File(root, "src/main/AndroidManifest.xml").readText()
        val widget = manifest.substringAfter("<receiver android:name=\".widget.BeaconWidgetProvider\"").substringBefore("</receiver>")
        assertTrue(widget.contains("android.appwidget.action.APPWIDGET_UPDATE"))
        assertFalse(widget.contains("USER_PRESENT"))
        assertFalse(widget.contains("SCREEN_OFF"))
    }
}
