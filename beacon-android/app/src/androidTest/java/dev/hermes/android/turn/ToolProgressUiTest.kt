package dev.hermes.android.turn

import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.foundation.layout.Column
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import dev.hermes.android.BeaconTheme
import dev.hermes.android.ui.MessageActivity
import dev.hermes.android.ui.ToolCard
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class ToolProgressUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun runningToolShowsPercentAndMessageAndCompletionHidesThem() {
        val tool = mutableStateOf(JSONObject().put("tool_id", "tool-a").put("name", "terminal")
            .put("percent", 40).put("message", "Synthetic half"))
        compose.setContent { MaterialTheme { ToolCard(tool.value, streaming = true) } }
        compose.onNodeWithTag("tool-card-progress-message").assertTextEquals("Synthetic half")
        val bar = compose.onNodeWithTag("tool-card-progress", useUnmergedTree = true).fetchSemanticsNode()
        assertEquals(ProgressBarRangeInfo(0.4f, 0f..1f), bar.config[SemanticsProperties.ProgressBarRangeInfo])
        compose.runOnIdle { tool.value = JSONObject(tool.value.toString()).put("result", "done") }
        compose.onNodeWithTag("tool-card-progress").assertDoesNotExist()
        compose.onNodeWithTag("tool-card-progress-message").assertDoesNotExist()
    }

    /** 334: the steps header stacks the turn's last three glyphs and runs the gold thread while the turn works. */
    @Test fun theStepsHeaderKeepsTheLastThreeGlyphsAndTheGoldThread() {
        val names = listOf("terminal", "web_search", "read_file", "memory", "skill_manage")
        val tools = names.mapIndexed { index, name -> JSONObject().put("tool_id", "tool-${index + 1}").put("name", name).put("status", "running") }
        compose.setContent { MaterialTheme { MessageActivity(tools = tools, streaming = true) } }
        compose.onNodeWithTag("tool-steps", useUnmergedTree = true).assertExists()
        compose.onNodeWithTag("gold-thread", useUnmergedTree = true).assertExists()
        assertEquals("The header stacks the last three tools only", 3,
            compose.onAllNodesWithTag("tool-steps-glyph", useUnmergedTree = true).fetchSemanticsNodes().size)
    }

    /** 334: done wears sage, failed wears rose and running wears the gold, so the three states never share one ink. */
    @Test fun doneFailedAndRunningStepsEachWearTheirOwnInk() {
        val done = JSONObject().put("tool_id", "done-1").put("name", "terminal").put("result", "ok")
        val failed = JSONObject().put("tool_id", "failed-1").put("name", "terminal").put("is_error", true).put("result", "Synthetic failure")
        val running = JSONObject().put("tool_id", "running-1").put("name", "terminal")
        compose.setContent { BeaconTheme(dark = true) { Column { ToolCard(done, streaming = false); ToolCard(failed, streaming = false); ToolCard(running, streaming = true) } } }
        fun ink(index: Int): androidx.compose.ui.graphics.Color {
            val pixels = compose.onAllNodesWithTag("tool-card-status", useUnmergedTree = true)[index].captureToImage().toPixelMap()
            var red = 0f; var green = 0f; var blue = 0f; var count = 0
            for (x in pixels.width / 4 until pixels.width * 3 / 4) for (y in pixels.height / 4 until pixels.height * 3 / 4) {
                val pixel = pixels[x, y]; red += pixel.red; green += pixel.green; blue += pixel.blue; count++
            }
            return androidx.compose.ui.graphics.Color(red / count, green / count, blue / count)
        }
        val ok = ink(0); val bad = ink(1); val busy = ink(2)
        assertTrue("A done step's ink leans green: $ok", ok.green > ok.red)
        assertTrue("A failed step's ink leans red: $bad", bad.red > bad.green)
        assertTrue("A running step's ink leans gold, past the card's own blue: $busy", busy.red > busy.blue && busy.green > busy.blue)
    }
}
