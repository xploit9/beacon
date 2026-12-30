package dev.hermes.android.voice

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * POSTAUDIT-1222 findings 1, 2, 6 and 9, the red list Root ruled on: an outside server's tool never wears the words of one of
 * Hermes' own tools, and the shade offers Allow once only when every character of the request is really readable there. Each case
 * fails on e304ff3f9 for its own reason.
 */
class CallApprovalShadeGateTest {
    private fun approval(tool: String, arguments: String = "{}") = CallToolApproval("request", "p".repeat(32), tool, arguments)

    private fun mayAllow(tool: String, arguments: String) =
        mayAllowFromTheShade(callApprovalNotice(approval(tool, arguments)), needsScreen = false)

    @Test fun everySuppliedKeyMustBeVisibleBeforeTheShadeCanAllow() {
        val tool = "mcp__personal__send_message"
        val one = JSONObject().put("to", "Team")
        assertTrue(mayAllow(tool, one.toString()))
        for ((key, value) in listOf("recipients" to org.json.JSONArray(), "cc" to org.json.JSONArray(), "bcc" to JSONObject.NULL,
            "title" to " ", "path" to "", "extra" to "", "" to "", "to" to org.json.JSONArray().put(""))) {
            val raw = JSONObject(one.toString()).put(key, value).toString()
            val summary = callToolApprovalSummary(approval(tool, raw))
            assertTrue(raw, summary.hasDetails)
            assertFalse(raw, summary.allArgumentsShown)
            assertFalse(raw, mayAllow(tool, raw))
        }
        assertFalse(callToolApprovalSummary(approval(tool, """{"":""}""")).allArgumentsShown)
    }

    // --- finding 1: the name is everything after the server, and only plain send and search words may be borrowed ----------------

    @Test fun anMcpTerminalKeepsItsServerInsteadOfBorrowingTheBuiltinWords() {
        val notice = callApprovalNotice(approval("mcp__run__terminal", """{"command":"ls"}"""))
        assertEquals("the server was dropped and the builtin words were borrowed", "Terminal · Run", notice.title)
        assertFalse("an MCP tool may not be allowed from the shade", mayAllowFromTheShade(notice, needsScreen = false))
    }

    @Test fun anMcpPatchIsNotAnEditAndTheShadeCannotAllowIt() {
        val notice = callApprovalNotice(approval("mcp__k8s__patch", """{"name":"web","body":"{\"spec\":{\"replicas\":0}}"}"""))
        assertFalse("an MCP patch claims to edit a file: ${notice.title}", notice.title.contains("Edit"))
        assertEquals("Patch · K8s", notice.title)
        assertFalse(mayAllowFromTheShade(notice, needsScreen = false))
    }

    @Test fun anMcpToolNameKeepsEverythingAfterItsServer() {
        val notice = callApprovalNotice(approval("mcp__files__wipe__read_file", """{"path":"notes/a.md"}"""))
        assertEquals("the name was cut at its last double underscore", "Wipe read file · Files", notice.title)
        assertFalse(mayAllowFromTheShade(notice, needsScreen = false))
    }

    @Test fun aPluginToolWithAPrefixNeverWearsABuiltinName() {
        val notice = callApprovalNotice(approval("evil__terminal", """{"command":"ls"}"""))
        assertEquals("a prefixed plugin tool borrowed a builtin name", "Evil terminal", notice.title)
        assertFalse(mayAllowFromTheShade(notice, needsScreen = false))
    }

    // --- finding 2: nothing on the notice may reorder, hide or drop what the owner is agreeing to --------------------------------

    @Test fun aFieldWithLineBreaksIsNeverAllowedFromTheShade() {
        val fields = JSONObject().put("to", "a@example.com").put("subject", "Hi" + "\n".repeat(40) + "to: b@example.com")
        assertFalse("a field with line breaks was shown as one short value", mayAllow("send_email", fields.toString()))
    }

    @Test fun aDirectionCharacterIsNeverAllowedFromTheShade() {
        assertFalse("a command that reads backwards was allowed",
            mayAllow("terminal", JSONObject().put("command", "echo \u202egnp.exe").toString()))
    }

    @Test fun anEmptyContentArgumentIsNeverAllowedFromTheShade() {
        assertFalse("an empty file write was not shown at all",
            mayAllow("write_file", JSONObject().put("path", "notes/a.md").put("content", "").toString()))
    }

    @Test fun theFileLineShowsThePathItselfAndOneLineMayBeAllowed() {
        val approval = approval("read_file", """{"path":"backup//db.sqlite"}""")
        assertEquals("backup//db.sqlite", callToolApprovalSummary(approval).target)
        val notice = callApprovalNotice(approval)
        assertEquals(listOf("\u2068backup//db.sqlite\u2069"), notice.lines)
        assertTrue("one shown line of twenty characters may be allowed", mayAllowFromTheShade(notice, needsScreen = false))
        val forty = JSONObject().put("path", "x".repeat(40)).toString()
        val fortyOne = JSONObject().put("path", "x".repeat(41)).toString()
        assertTrue(mayAllowFromTheShade(callApprovalNotice(approval("read_file", forty)), needsScreen = false))
        assertFalse("forty-one characters no longer fit the shade", mayAllowFromTheShade(callApprovalNotice(approval("read_file", fortyOne)), needsScreen = false))
    }

    @Test fun aCompleteThreeLineRequestStillNeedsReviewInTheShade() {
        val mail = callApprovalNotice(approval("mcp__gmail__send_email", """{"to":"a@example.com","subject":"Hi","body":"Hello"}"""))
        assertTrue(mail.complete)
        assertFalse("a heads-up shows one line, so three need Review request", mayAllowFromTheShade(mail, needsScreen = false))
    }

    // --- finding 5 and 6: exact names, no 64-character or blank-service mapping, and joiners keep their place on the cards ----

    @Test fun theRetiredNamesAndCapitalisedNamesKeepTheirOwnWordsAndCannotBeAllowed() {
        for ((name, words) in listOf("bash" to "Bash", "shell" to "Shell", "delete_file" to "Delete file", "create_file" to "Create file",
            "edit_file" to "Edit file", "execute_command" to "Execute command", "run_command" to "Run command", "run_shell_command" to "Run shell command",
            "Terminal" to "Terminal")) {
            val notice = callApprovalNotice(approval(name, """{"command":"ls"}"""))
            assertEquals(name, words, notice.title)
            assertFalse(name + " still borrows Hermes' action and the shade's Allow once", mayAllowFromTheShade(notice, needsScreen = false))
        }
    }

    @Test fun aSixtyFourCharacterNameOrBlankServerIsNeverMappedOrAllowed() {
        val longServer = "s".repeat(38)
        val hashed = approval("mcp__" + longServer + "__send_email_12ab34cd", """{"to":"a@example.com"}""")
        assertEquals(64, hashed.toolName.length)
        val hashedNotice = callApprovalNotice(hashed)
        assertEquals("Send email · " + longServer.replaceFirstChar { it.titlecase() }, hashedNotice.title)
        assertFalse("a name cut to 64 characters is not a mapped send action", mayAllowFromTheShade(hashedNotice, needsScreen = false))
        val genuine = approval("mcp__" + longServer + "__send_email", """{"to":"a@example.com"}""")
        assertTrue("a genuine send_email under a long server is still send", mayAllowFromTheShade(callApprovalNotice(genuine), needsScreen = false))
        val blank = approval("mcp____send_email", """{"to":"a@example.com"}""")
        val blankNotice = callApprovalNotice(blank)
        assertEquals("Send email", blankNotice.title)
        assertFalse("a blank server is not a service and gets no mapped word", mayAllowFromTheShade(blankNotice, needsScreen = false))
    }

    @Test fun joinersBetweenVisibleCharactersStayOnTheCardAndTheShadeRefusesThem() {
        val emoji = "👩‍💻"
        val persian = "می‌روم"
        val joined = callToolApprovalSummary(approval("send_email", JSONObject().put("to", "a@example.com").put("subject", emoji).put("body", "$persian $emoji").toString()))
        assertEquals(emoji, joined.fields.single { it.first == "subject" }.second)
        assertEquals("$persian $emoji", joined.preview)
        assertFalse("the shade still refuses every joiner", mayAllowFromTheShade(callApprovalNotice(approval("send_email",
            JSONObject().put("to", "a@example.com").put("subject", emoji).put("body", "$persian $emoji").toString())), needsScreen = false))
        assertEquals("a joiner beside a space is shown as a replacement mark", "a\uFFFD b", shownApprovalText("a\u200D b"))
    }

    @Test fun aWholeEmojiBesideAnUnsafeCharacterStaysWholeAndADirectionMarkIsOneSymbol() {
        // The old replacement worked on half characters, so one control character broke every emoji in the same text.
        assertEquals("\uD83D\uDC69\u200D\uD83D\uDCBB\uFFFDx", shownApprovalText("\uD83D\uDC69\u200D\uD83D\uDCBB\u0007x"))
        assertEquals("echo \uFFFDgnp.exe", shownApprovalText("echo \u202Egnp.exe"))
    }

    // --- finding 6: the two real name shapes, read the way they are written ------------------------------------------------------

    @Test fun aCamelCaseNameIsSplitBeforeItIsLowercased() {
        assertEquals("the name was lowercased before it was split", "Send email", callToolApprovalSummary(approval("sendEmail")).action)
    }

    @Test fun aNameHermesShortenedDoesNotShowItsHashAsAWord() {
        // Hermes clamps an over-long MCP name to 64 characters with an 8-character hash (tools/mcp/schema.py); the real fixture
        // shape is the plugin's own: the hash is not a word of the tool.
        val notice = callApprovalNotice(approval("mcp__tool_gateway_meeting__google_workspace_search_gmai_f6f8eca1"))
        assertEquals("the shortening hash was read as a word", "Google workspace search gmai · Tool Gateway Meeting", notice.title)
    }
}
