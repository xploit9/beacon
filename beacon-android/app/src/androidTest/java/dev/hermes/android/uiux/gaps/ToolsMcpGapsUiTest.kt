package dev.hermes.android.uiux.gaps

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import dev.hermes.android.BeaconViewModel
import dev.hermes.android.core.json
import dev.hermes.android.ui.NativeCatalog
import dev.hermes.android.ui.NativeToolSettings
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Rule
import org.junit.Test

/**
 * The Tools and MCP servers pages on a device: first load, failed read with Retry, a saved copy under a failed refresh, empty lists, search with
 * Clear search, and Refresh. The page's own read ends at once with the offline message, since the ViewModel has no client.
 */
class ToolsMcpGapsUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val offline = "Reconnect to refresh this page."
    private fun key(mcp: Boolean) = if (mcp) "native-mcp" else "native-tools"
    private fun list(mcp: Boolean) = if (mcp) "servers" else "items"
    private fun tag(mcp: Boolean) = if (mcp) "mcp-settings" else "tool-settings"
    private fun rows(mcp: Boolean, vararg names: String) = json(list(mcp) to JSONArray(names.map { name ->
        if (mcp) json("name" to name, "enabled" to true, "transport" to "stdio", "source" to "config")
        else json("name" to name, "label" to "Tool $name", "description" to "Does $name", "enabled" to true, "configured" to true, "tools" to JSONArray(listOf("${name}_run")))
    }))
    private fun empty(mcp: Boolean) = json(list(mcp) to JSONArray())

    private fun show(vm: BeaconViewModel, mcp: Boolean) {
        compose.showPage { NativeToolSettings(vm, mcp = mcp) }
        compose.waitForIdle()
    }
    private fun capture(name: String) {
        if (androidx.test.platform.app.InstrumentationRegistry.getArguments().getString("shots") != "1") return
        compose.waitForIdle()
        val instrumentation = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation()
        instrumentation.uiAutomation.waitForIdle(300, 3_000)
        val bitmap = requireNotNull(instrumentation.uiAutomation.takeScreenshot()) { "No screenshot for $name" }
        val directory = java.io.File(requireNotNull(compose.activity.getExternalFilesDir(null)), "platform-b1-shots").apply { mkdirs() }
        val saved = java.io.File(directory, "$name.png").outputStream().use {
            bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
        }
        bitmap.recycle()
        check(saved) { "Could not save $name" }
    }
    private fun serve(vm: BeaconViewModel, mcp: Boolean, payload: JSONObject) = compose.runOnIdle { vm.storeData(key(mcp), payload) }
    // The field is found by its tag: its placeholder is gone once something is typed.
    @Suppress("UNUSED_PARAMETER") private fun search(mcp: Boolean) = compose.onNode(hasSetTextAction() and hasTestTag("tools-search"))

    // The same behaviour on both pages

    private fun firstRead(mcp: Boolean) = withClientlessVm(compose) { vm ->
        show(vm, mcp)
        compose.runOnIdle { vm.forget(key(mcp)) }
        compose.onNodeWithTag("settings-skeleton").assertIsDisplayed()
        compose.onNodeWithText(offline).assertDoesNotExist()
        compose.onNodeWithText(if (mcp) "No MCP servers" else "No tools yet").assertDoesNotExist()
    }
    @Test fun toolsFirstReadShowsPlaceholderRows() = firstRead(false)
    @Test fun mcpFirstReadShowsPlaceholderRows() = firstRead(true)

    private fun failedRead(mcp: Boolean) = withClientlessVm(compose) { vm ->
        show(vm, mcp)
        compose.onNodeWithTag(tag(mcp)).assertIsDisplayed()
        compose.onNodeWithText(offline).assertIsDisplayed()
        compose.onNodeWithTag("tools-retry").assertIsDisplayed()
        compose.onNodeWithText(if (mcp) "No MCP servers" else "No tools yet").assertDoesNotExist()
        serve(vm, mcp, json("_error" to "Synthetic read failure"))
        compose.onNodeWithText("Synthetic read failure").assertIsDisplayed()
        compose.onNodeWithTag("tools-retry").performClick()
        compose.onNodeWithText("Synthetic read failure").assertDoesNotExist()
        compose.onNodeWithText(offline).assertIsDisplayed()
    }
    @Test fun toolsFailedReadSaysWhyAndRetryReadsAgain() = failedRead(false)
    @Test fun mcpFailedReadSaysWhyAndRetryReadsAgain() = failedRead(true)

    private fun savedCopyUnderFailure(mcp: Boolean) = withClientlessVm(compose) { vm ->
        show(vm, mcp)
        serve(vm, mcp, rows(mcp, "alpha").put("_error", "Synthetic refresh failure"))
        compose.onNodeWithText("Couldn't refresh").assertIsDisplayed()
        compose.onNodeWithText("Synthetic refresh failure").assertDoesNotExist()
        compose.onNodeWithTag("tool-row:alpha").assertIsDisplayed()
        compose.onNodeWithTag("tools-retry").assertIsDisplayed()
    }
    @Test fun toolsKeepTheirRowsUnderAFailedRefresh() = savedCopyUnderFailure(false)
    @Test fun mcpKeepsItsRowsUnderAFailedRefresh() = savedCopyUnderFailure(true)

    private fun emptyPage(mcp: Boolean) = withClientlessVm(compose) { vm ->
        show(vm, mcp)
        serve(vm, mcp, empty(mcp))
        compose.onNodeWithText(if (mcp) "No MCP servers" else "No tools yet").assertIsDisplayed()
        if (mcp) compose.onNodeWithTag("mcp-add").assertIsDisplayed() else compose.onNodeWithText("Add servers on your computer").assertDoesNotExist()
        compose.onNodeWithText(offline).assertDoesNotExist()
        // Refresh in the empty row reads again: offline, that reads as the failure message.
        compose.onNodeWithText("Refresh").performClick()
        compose.onNodeWithText(offline).assertIsDisplayed()
        compose.onNodeWithText(if (mcp) "No MCP servers" else "No tools yet").assertDoesNotExist()
    }
    @Test fun toolsEmptyListOffersRefresh() = emptyPage(false)
    @Test fun mcpEmptyListOffersRefreshAndShowsAddServer() = emptyPage(true)

    private fun searching(mcp: Boolean) = withClientlessVm(compose) { vm ->
        show(vm, mcp)
        serve(vm, mcp, rows(mcp, "alpha", "beta"))
        compose.onNodeWithTag("tool-row:alpha").assertIsDisplayed()
        compose.onNodeWithTag("tool-row:beta").assertIsDisplayed()
        search(mcp).performTextReplacement("beta")
        compose.onNodeWithTag("tool-row:beta").assertIsDisplayed()
        compose.onNodeWithTag("tool-row:alpha").assertDoesNotExist()
        compose.onNode(hasSetTextAction() and hasText("beta")).performTextReplacement("zzz")
        compose.onNodeWithText("No matches").assertIsDisplayed()
        compose.onNodeWithText("Add servers on your computer").assertDoesNotExist()
        compose.onNodeWithText("Clear search").performClick()
        compose.onNodeWithText("No matches").assertDoesNotExist()
        compose.onNodeWithTag("tool-row:alpha").assertIsDisplayed()
        compose.onNodeWithTag("tool-row:beta").assertIsDisplayed()
    }
    @Test fun toolsSearchNarrowsAndClearSearchRestores() = searching(false)
    @Test fun mcpSearchNarrowsAndClearSearchRestores() = searching(true)

    private fun refreshing(mcp: Boolean) = withClientlessVm(compose) { vm ->
        show(vm, mcp)
        serve(vm, mcp, json("_error" to "Synthetic read failure"))
        compose.onNodeWithTag("tools-refresh").assertIsEnabled().performClick()
        compose.onNodeWithText("Synthetic read failure").assertDoesNotExist()
        serve(vm, mcp, rows(mcp, "alpha"))
        compose.runOnIdle { vm.refreshingFlow.value = setOf(key(mcp)) }
        compose.onNodeWithTag("tools-refresh").assertIsNotEnabled()
        compose.onNodeWithTag("settings-refreshing").assertExists()
        compose.onNodeWithTag("tool-row:alpha").assertIsDisplayed()
        compose.onNodeWithTag("tool-row:alpha").assertIsEnabled()
        compose.runOnIdle { vm.refreshingFlow.value = emptySet() }
        compose.onNodeWithTag("tools-refresh").assertIsEnabled()
        compose.onNodeWithTag("settings-refreshing").assertDoesNotExist()
    }
    @Test fun toolsRefreshReadsAgainAndWaitsWhileAReadRuns() = refreshing(false)
    @Test fun mcpRefreshReadsAgainAndWaitsWhileAReadRuns() = refreshing(true)

    // An MCP server's test result sits next to Test, from the result already loaded

    @Test fun anMcpServerSaysNotTestedUntilItIsTestedThenCountsItsToolsNextToTest() = withClientlessVm(compose) { vm ->
        show(vm, true)
        serve(vm, true, rows(true, "alpha"))
        compose.onNodeWithTag("tool-test-result:alpha").assertIsDisplayed().assertTextContains("Not tested")
        compose.runOnIdle { vm.storeData("mcp-test:alpha", json("ok" to true, "tools" to JSONArray().put(json("name" to "one")).put(json("name" to "two")))) }
        compose.onNodeWithTag("tool-test-result:alpha").assertTextContains("2 tools")
        compose.onNodeWithTag("tool-row:alpha").assert(hasText("2 tools", substring = true).not())
        compose.onNodeWithTag("tool-test:alpha").assertIsDisplayed()
    }

    @Test fun aToolGroupHasNoTestResultChipAndNoIdentifierSubtitle() = withClientlessVm(compose) { vm ->
        show(vm, false)
        serve(vm, false, json("items" to JSONArray()
            .put(json("name" to "web", "label" to "Web research", "description" to "web_search, web_extract", "enabled" to true, "configured" to true, "tools" to JSONArray(listOf("web_search", "web_extract"))))
            .put(json("name" to "files", "label" to "File operations", "description" to "Read and change files", "enabled" to true, "configured" to true, "tools" to JSONArray(listOf("read_file"))))))
        compose.onNodeWithTag("tool-test-result:web").assertDoesNotExist()
        compose.onNodeWithText("web_search", substring = true).assertDoesNotExist()
        // The row's one line joins its description with what the group did and how many tools it holds (387), so the words are a part.
        compose.onNodeWithText("Read and change files", substring = true).assertIsDisplayed()
        // Idea 81 replaced the second-row button: the chevron carries the count in its label for TalkBack (Should 1 of the S3 review).
        compose.onNodeWithTag("tool-expand:web").assertContentDescriptionEquals("View tools Web research")
    }

    @Test fun aOneToolGroupSaysOneTool() = withClientlessVm(compose) { vm ->
        show(vm, false)
        serve(vm, false, json("items" to JSONArray().put(json("name" to "single", "label" to "Single tool group", "description" to "Read and change files",
            "enabled" to true, "configured" to true, "tools" to JSONArray(listOf("read_file"))))))
        compose.onNodeWithTag("tool-row:single").assert(hasText("1 tool", substring = true))
        compose.onNodeWithTag("tool-row:single").assert(hasText("1 tools", substring = true).not())
        capture("one-tool")
    }

    // The chat's Tools sheet hosts the same two pages

    @Test fun theChatsToolsSheetSwitchesBetweenToolsAndMcpServers() = withClientlessVm(compose) { vm ->
        compose.runOnIdle { vm.catalogFlow.value = "Toolsets" }
        compose.showPage { NativeCatalog(vm) }
        compose.waitForIdle()
        compose.onNodeWithTag("chat-toolsets").assertIsDisplayed()
        compose.onNodeWithTag("chat-toolsets-tools").assertIsSelected()
        compose.onNodeWithTag("tool-settings").assertIsDisplayed()
        compose.onNodeWithText("Changes apply to this profile's new chats.").assertDoesNotExist()
        compose.onNodeWithTag("chat-toolsets-mcp").performClick()
        compose.onNodeWithTag("chat-toolsets-mcp").assertIsSelected()
        compose.onNodeWithTag("mcp-settings").assertIsDisplayed()
        compose.onNodeWithText("Changes apply to this profile's new chats.").assertIsDisplayed()
        compose.onNodeWithTag("tool-settings").assertDoesNotExist()
        compose.onNodeWithContentDescription("Close picker").performClick()
        compose.waitForIdle()
        compose.onNodeWithTag("chat-toolsets").assertDoesNotExist()
    }
}
