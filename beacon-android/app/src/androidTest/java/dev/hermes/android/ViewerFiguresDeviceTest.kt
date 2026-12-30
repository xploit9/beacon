package dev.hermes.android

import android.os.Bundle
import android.os.Debug
import android.os.Looper
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.hermes.android.ui.FullScreenContentButton
import dev.hermes.android.ui.FullScreenContentKind
import java.util.concurrent.atomic.AtomicLong
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Row 104: what the full-screen view costs for a big file. It runs on the old app and the new one and reports S0_VIEWER lines; it
 * judges nothing. "Longest block" is the longest single message on the main thread, the stand-in for the slowest frame.
 */
@RunWith(AndroidJUnit4::class)
class ViewerFiguresDeviceTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun oneMegabyte() = measure("1mb", (1..5_200).joinToString("\n") { "synthetic $it ".padEnd(201, 'x') })

    @Test fun tenThousandLines() = measure("10000_lines", (1..10_000).joinToString("\n") { "synthetic line $it" })

    @Test fun oneLineOverTwentyThousandCharacters() =
        measure("long_line", (1..100).joinToString("\n") { if (it == 2) "y".repeat(25_000) else "synthetic line $it" })

    private fun measure(case: String, source: String) {
        compose.setContent { MaterialTheme { FullScreenContentButton(FullScreenContentKind.CODE, source = source) } }
        compose.waitForIdle()
        System.gc()
        val before = Debug.getPss()
        val longest = AtomicLong()
        var since = 0L
        Looper.getMainLooper().setMessageLogging { line ->
            val now = SystemClock.uptimeMillis()
            if (line.startsWith(">")) since = now else if (since > 0) longest.set(maxOf(longest.get(), now - since))
        }
        try {
            val opened = SystemClock.elapsedRealtime()
            compose.onNodeWithTag("full-screen-open:code").performClick()
            compose.waitUntil(120_000) { compose.onAllNodesWithTag("viewer-line:0").fetchSemanticsNodes().isNotEmpty() }
            compose.waitForIdle()
            val openMs = SystemClock.elapsedRealtime() - opened
            val openBlock = longest.getAndSet(0)
            repeat(5) {
                compose.onNodeWithTag("full-screen-viewer").performTouchInput { swipeUp() }
                compose.waitForIdle()
            }
            val scrollBlock = longest.get()
            val built = compose.onAllNodes(SemanticsMatcher("a viewer line") {
                it.config.getOrNull(SemanticsProperties.TestTag)?.startsWith("viewer-line:") == true
            }).fetchSemanticsNodes().size
            System.gc()
            InstrumentationRegistry.getInstrumentation().sendStatus(2, Bundle().apply {
                putString("stream", "S0_VIEWER case=$case chars=${source.length} open_ms=$openMs longest_block_open_ms=$openBlock " +
                    "longest_block_scroll_ms=$scrollBlock memory_added_kb=${Debug.getPss() - before} rows_built=$built\n")
            })
        } finally {
            Looper.getMainLooper().setMessageLogging(null)
        }
    }
}
