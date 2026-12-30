package dev.hermes.android.ui

import dev.hermes.android.data.localizedTurnLine
import dev.hermes.android.voice.CallToolApproval
import dev.hermes.android.voice.CallToolReceipt
import dev.hermes.android.voice.callToolApprovalSummary
import dev.hermes.android.voice.chipLabel
import dev.hermes.android.voice.statusLabel
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * A tool has one plain name wherever the app names it: the card, the steps row, the status line, the approval card and the call.
 * Hermes' own ids read as machine words ("Cronjob manage", "Tool describe") and are named in the words a person uses; a tool of a
 * server or a plugin keeps its own readable id.
 */
class ToolPlainNamesTest {
    private fun tool(name: String, server: String = "") = JSONObject().put("name", name).apply { if (server.isNotBlank()) put("server", server) }
    private fun card(name: String) = toolCardName(tool(name))
    private fun line(name: String) = toolStatusLine(tool(name))
    private fun approval(name: String) = callToolApprovalSummary(CallToolApproval("request", "p".repeat(32), name, "{}"))

    @Test fun oneToolHasOnePlainNameOnTheCardInTheStatusLineAndOnTheApprovalCard() {
        for ((name, words) in listOf(
            "cronjob_manage" to "Manage schedules", "cronjob" to "Manage schedules",
            "tool_search" to "Find a tool", "tool_describe" to "Describe a tool",
            "search_files" to "Search files", "execute_code" to "Run code", "terminal" to "Run command",
            "write_file" to "Write a file", "read_file" to "Read file", "memory" to "Memory",
            "browser_exec" to "Use the browser", "browser_vault" to "Fill from the vault",
        )) {
            assertEquals("the card says $name in plain words", words, card(name))
            assertEquals("the status line says $name in the same words", words, line(name))
            assertEquals("the approval card says $name in the same words", words, approval(name).action)
            assertEquals("the call says $name in the same words", words, CallToolReceipt("request", name, "running").statusLabel())
        }
    }

    @Test fun theBatchCountUsesTheExistingLocalizedSuffix() {
        val translate: (String) -> String = { key -> when (key) {
            "and {0} more" -> "e altri {0}"
            "Read web page" -> "Leggi pagina web"
            else -> key
        } }
        assertEquals("Leggi pagina web e altri 1",
            localizedTurnLine("Read web page and 1 more", translate, { "" }, english = false))
    }

    @Test fun completedCallStepsKeepTheirPlainToolName() {
        assertEquals("Manage schedules · Complete", CallToolReceipt("request", "cronjob_manage", "completed", hasResult = true).chipLabel())
        assertEquals("Run command · Complete", CallToolReceipt("request", "terminal", "completed", hasResult = true).chipLabel())
    }

    @Test fun helperAndPhoneActionsUseTheirSharedNames() {
        assertEquals("Manage connections", backgroundHelperAction("manage_connections"))
        assertEquals("Manage connections", card("manage_connections"))
        assertEquals("Agent phone", card("agent_phone"))
        assertEquals("Agent phone", line("agent_phone"))
    }

    @Test fun toolNamesAreTranslatedOnlyWhenUsed() {
        val file = listOf(".", "app", "beacon-android/app").map {
            File(it, "src/main/java/dev/hermes/android/ui/ChatScreen.kt")
        }.first { it.isFile }.readText()
        assertFalse(file.contains("rememberToolNameTranslation"))
        assertTrue(file.contains("chat.status in toolPlainNameSet"))
    }

    @Test fun theNewToolNamesHaveWordsInEveryLanguage() {
        assertEquals("Describe a tool", card("tool_describe"))
        assertEquals("View task", card("kanban_show"))
        assertEquals("Create video", card("video_generate"))
        assertEquals("Block task", approval("kanban_block").action)
        assertFalse("a new label does not change the approval detail policy",
            callToolApprovalSummary(CallToolApproval("request", "p".repeat(32), "kanban_block", """{"name":"Synthetic"}""")).allArgumentsShown)
        val languages = catalog()
        assertTrue(languages.getJSONObject("fr").getString("search past chats").length <= 25)
        assertTrue(languages.getJSONObject("vi").getString("search past chats").length <= 25)
        for (key in languages.keys()) {
            val words = languages.getJSONObject(key)
            for (tool in toolPlainNames.keys.filter { it.startsWith("kanban_") } +
                listOf("video_analyze", "video_generate", "setup_beat", "manage_catalog", "gui_tour", "annotate_preview", "tool_describe", "manage_connections", "agent_phone")) {
                assertTrue("$key must translate $tool", words.optString(card(tool).lowercase()).isNotBlank())
            }
        }
    }

    @Test fun theStatusLineNamesAPlainToolAloneAndKeepsUsingForTheRest() {
        assertEquals("a plain name reads as itself, not as a sentence about the app", "Search files", line("search_files"))
        assertEquals("Run code", line("execute_code"))
        // A tool with no plain name keeps "Using" and its readable id, which localizedTurnLine turns into the app's words.
        assertEquals("Using Sync notes", line("sync_notes"))
        assertEquals("Using Search Gmail · Google Workspace", line("mcp__google_workspace__search_gmai_f6f8eca1"))
        assertEquals("a step of Hermes' own tool_call names the tool it ran", "Read file",
            toolStatusLine(JSONObject().put("name", "tool_call").put("arguments", JSONObject().put("name", "read_file").toString())))
    }

    @Test fun aServersToolKeepsItsOwnWordsAndNeverBorrowsHermesOwn() {
        // A server's send or search is the plain name Hermes' own tool of that kind has.
        assertEquals("Send message", approval("mcp__gmail__send_message").action)
        assertEquals("Web search", approval("mcp__brave__search_web").action)
        // A server's own tool of another kind keeps its own words: its terminal is not Hermes' terminal.
        assertEquals("List calendar events", approval("mcp__personal__list_calendar_events").action)
        val foreignTerminal = approval("mcp__playground__terminal")
        assertEquals("Terminal", foreignTerminal.action)
        assertFalse("a server's arguments are not all shown as Hermes' own are", foreignTerminal.allArgumentsShown)
        assertEquals("Terminal · Playground", card("mcp__playground__terminal"))
    }

    @Test fun aToolHermesDoesNotRegisterKeepsItsReadableId() {
        assertEquals("Sync notes", card("sync_notes"))
        assertEquals("Sync notes", approval("sync_notes").action)
        assertEquals("Sync notes", CallToolReceipt("request", "sync_notes", "running").statusLabel())
        val highlighted = JSONObject().put("name", "mcp__personal__list_calendar_events").put("server", "personal")
        assertEquals("a server given as a field still names the card", "List calendar events · Personal", toolCardName(highlighted))
    }

    @Test fun anOlderUsingLineStillReadsInEveryLanguage() {
        // A line saved before the plain names, and one this phone still holds from an older plugin, reads as before: in the language.
        val catalog = catalog()
        val languages = catalog.keys().asSequence().filter { it != "en" }.toList()
        assertTrue("the catalog reads in ${languages.size} languages only, so this scan is broken", languages.size >= 15)
        for (language in languages) {
            val strings = catalog.getJSONObject(language)
            assertTrue("$language has no words for \"Using {0}\" or \"Run code\"", strings.has("using {0}") && strings.has("run code"))
            val translatedTool = strings.getString("run code")
            val shown = localizedTurnLine("Using Run code", { strings.optString(it.lowercase()).ifBlank { it } }, clock = { "" }, english = false)
            assertFalse("$language left the older line in English", shown == "Using Run code")
            assertTrue("$language says the tool's own words, not English: $shown", shown.contains(translatedTool))
            // The plain name itself is translated whole, so a plain line reads in the same words as the older one.
            val plain = localizedTurnLine(translatedTool, { strings.optString(it.lowercase()).ifBlank { it } }, clock = { "" }, english = false)
            assertEquals("$language reads the plain name as its own words", translatedTool, plain)
        }
    }

    /** The real catalogue, read from whichever of these is the app's root: the app project, Android's project or the repository. */
    private fun catalog(): JSONObject {
        val root = listOf(".", "app", "beacon-android/app").map { File(it) }.firstOrNull { File(it, "src/main/assets/native-locales.json").isFile }
            ?: error("Run this check from the Beacon app, Android project or repository root.")
        return JSONObject(File(root, "src/main/assets/native-locales.json").readText())
    }
}
