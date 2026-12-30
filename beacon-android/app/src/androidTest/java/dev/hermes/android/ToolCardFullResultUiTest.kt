package dev.hermes.android

import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.test.platform.app.InstrumentationRegistry
import dev.hermes.android.data.FullToolResults
import dev.hermes.android.data.historyRowId
import dev.hermes.android.ui.FoldedToolResult
import dev.hermes.android.ui.ToolCard
import dev.hermes.android.ui.uiText
import kotlinx.coroutines.awaitCancellation
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import java.util.Locale

/**
 * Row 185: a tool card whose stored result came back as a bounded preview says so, never offers the preview as if it were
 * the whole result, shows the whole text once it is read, and keeps showing and copying it after the row is rebuilt. The text
 * lives in the one map the view model keeps, so the card holds none of it. Synthetic rows only; needs `-e native_ui_probe 1`.
 */
class ToolCardFullResultUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val preview = "line one\n" + "z".repeat(2039)
    private val whole = "line one\n" + "z".repeat(2039) + "\nthe end of the result"
    private val scope = "acct:default:chat-b"
    private val texts = FullToolResults()
    private var reads = 0

    private fun requireProbe() {
        check(InstrumentationRegistry.getArguments().getString("native_ui_probe") == "1") { "Explicit synthetic UI probe flag required" }
    }

    private fun card(toolCallId: String = "call-1") = JSONObject()
        .put("tid", "t-terminal").put("name", "terminal").put("tool_call_id", toolCallId)

    private fun truncatedRow(toolCallId: String = "call-1") = JSONObject()
        .put("row_id", 41L).put("role", "tool").put("tool_call_id", toolCallId).put("tool_name", "terminal")
        .put("profile", "default").put("content", preview).put("content_truncated", true)
        .put("content_bytes", whole.toByteArray().size).put("content_chars", whole.codePointCount(0, whole.length))

    private fun folded(row: JSONObject = truncatedRow()) = FoldedToolResult("row-41", preview, false, row)

    /** What the chat passes: the card reads and writes the one map the view model keeps, by chat scope and stored row. */
    private val readText: (JSONObject?) -> String? = { row -> row?.let(::historyRowId)?.let { texts.get(scope, it) } }

    /** [text] stands in for the single-row read; null is a read that could not prove the whole row. */
    private fun loadText(text: String?): suspend (JSONObject) -> String? = { row ->
        reads++
        val id = historyRowId(row)
        if (text != null && id != null) texts.put(scope, id, text)
        text
    }

    @Test fun aTruncatedResultSaysItIsOnlyPartOfTheResultWhileTheReadRuns() {
        requireProbe()
        compose.setContent {
            MaterialTheme {
                ToolCard(card(), foldedResult = folded(), fullResultText = readText, loadFullResult = { awaitCancellation() })
            }
        }
        compose.onNodeWithTag("tool-card-toggle").performClick()
        val marker = compose.onNodeWithTag("tool-card-truncated", useUnmergedTree = true).assertIsDisplayed()
        if (Locale.getDefault().language == "en") marker.assertTextEquals("Showing part of the result.")
        compose.onNodeWithTag("tool-card-result-copy", useUnmergedTree = true).assertDoesNotExist()
    }

    @Test fun aWholeResultReplacesThePreviewAndCopyCarriesEveryCharacter() {
        requireProbe()
        var copied: String? = null
        compose.setContent {
            MaterialTheme {
                ToolCard(card(), foldedResult = folded(), onCopyResult = { copied = it }, fullResultText = readText, loadFullResult = loadText(whole))
            }
        }
        compose.onNodeWithTag("tool-card-toggle").performClick()
        compose.onNodeWithTag("tool-card-truncated", useUnmergedTree = true).assertDoesNotExist()
        compose.onNodeWithTag("tool-card-result", useUnmergedTree = true).assertTextContains("the end of the result", substring = true)
        compose.onNodeWithTag("tool-card-result-copy", useUnmergedTree = true).performClick()
        assertEquals(whole, copied)
        assertEquals("the row is read once", 1, reads)
    }

    @Test fun aResultThatCannotBeReadWholeSaysSoAndStillShowsWhatItHas() {
        requireProbe()
        var copied: String? = null
        compose.setContent {
            MaterialTheme {
                ToolCard(card(), foldedResult = folded(), onCopyResult = { copied = it }, fullResultText = readText, loadFullResult = loadText(null))
            }
        }
        compose.onNodeWithTag("tool-card-toggle").performClick()
        val marker = compose.onNodeWithTag("tool-card-truncated", useUnmergedTree = true).assertIsDisplayed()
        if (Locale.getDefault().language == "en") marker.assertTextEquals("Couldn't load the full result.")
        compose.onNodeWithTag("tool-card-result-copy", useUnmergedTree = true).assertDoesNotExist()
        compose.onNodeWithTag("tool-card-result", useUnmergedTree = true).assertTextContains("line one", substring = true)
        assertNull(copied)
    }

    @Test fun aRebuiltRowKeepsTheTextItAlreadyReadAndReadsNothingAgain() {
        requireProbe()
        var copied: String? = null
        var row by mutableStateOf(truncatedRow())
        var shown by mutableStateOf(true)
        compose.setContent {
            MaterialTheme {
                if (shown) ToolCard(card(), foldedResult = folded(row), onCopyResult = { copied = it }, fullResultText = readText, loadFullResult = loadText(whole))
            }
        }
        compose.onNodeWithTag("tool-card-toggle").performClick()
        compose.onNodeWithTag("tool-card-result", useUnmergedTree = true).assertTextContains("the end of the result", substring = true)
        assertEquals(1, reads)
        // The same stored row, rebuilt as a new object: a send, a refresh or a scroll away hands the card a new instance.
        compose.runOnIdle { row = JSONObject(row.toString()) }
        compose.waitForIdle()
        compose.onNodeWithTag("tool-card-truncated", useUnmergedTree = true).assertDoesNotExist()
        compose.onNodeWithTag("tool-card-result", useUnmergedTree = true).assertTextContains("the end of the result", substring = true)
        assertEquals("a rebuilt row reads nothing again", 1, reads)
        // Scrolling the row out of the lazy list disposes the card; the view model's map keeps the whole text.
        compose.runOnIdle { shown = false }
        compose.waitForIdle()
        compose.runOnIdle { shown = true }
        compose.waitForIdle()
        compose.onNodeWithTag("tool-card-toggle").performClick()
        compose.onNodeWithTag("tool-card-result", useUnmergedTree = true).assertTextContains("the end of the result", substring = true)
        assertEquals("scrolling away and back reads nothing again", 1, reads)
        compose.onNodeWithTag("tool-card-result-copy", useUnmergedTree = true).performClick()
        assertEquals(whole, copied)
    }

    @Test fun aStoppedCutResultReadsStoppedAndTheWholeResultCorrectsIt() {
        requireProbe()
        val cut = """{"output":"line one","exit_code":130,"error":null}"""
        // The whole answer keeps exit_code 130 but has no interrupt marker, so only the whole-text rule may decide.
        val restored = """{"output":"line one\nthe end of the result","exit_code":130}"""
        val cutRow = truncatedRow().put("content", cut).put("content_bytes", cut.length).put("content_chars", cut.length)
        var copied: String? = null
        var stoppedLabel = ""
        var completedLabel = ""
        compose.setContent {
            stoppedLabel = uiText("Stopped")
            completedLabel = uiText("Completed")
            MaterialTheme {
                ToolCard(card(), foldedResult = FoldedToolResult("row-41", cut, false, cutRow), fullResultText = readText,
                    onCopyResult = { copied = it }, loadFullResult = loadText(restored))
            }
        }
        compose.onNodeWithTag("tool-card-status", useUnmergedTree = true).assertContentDescriptionEquals(stoppedLabel)
        compose.onNodeWithTag("tool-card-toggle").performClick()
        compose.waitUntil(5_000) {
            compose.onAllNodes(hasTestTag("tool-card-status") and hasContentDescription(completedLabel), useUnmergedTree = true)
                .fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNode(hasText("the end of the result", substring = true), useUnmergedTree = true).assertExists()
        compose.onNodeWithTag("tool-card-result-copy", useUnmergedTree = true).performClick()
        assertEquals(restored, copied)
    }

    @Test fun aCompleteStoredResultIsCopiedAsBeforeAndSaysNothingAboutBeingPartial() {
        requireProbe()
        var copied: String? = null
        val complete = truncatedRow().put("content_truncated", false)
        compose.setContent {
            MaterialTheme {
                ToolCard(card(), foldedResult = folded(complete), onCopyResult = { copied = it }, fullResultText = readText,
                    loadFullResult = { error("must not read a complete row") })
            }
        }
        compose.onNodeWithTag("tool-card-toggle").performClick()
        compose.onNodeWithTag("tool-card-truncated", useUnmergedTree = true).assertDoesNotExist()
        compose.onNodeWithTag("tool-card-result-copy", useUnmergedTree = true).performClick()
        assertEquals(preview, copied)
    }
}
