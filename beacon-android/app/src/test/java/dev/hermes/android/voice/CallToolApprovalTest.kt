package dev.hermes.android.voice

import dev.hermes.android.phone.PhoneRequestPreviewModel
import dev.hermes.android.phone.PhoneLine
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class CallToolApprovalTest {
    @Test fun repeatingAnOlderReceiptLeavesTheNewerResultAtTheFront() {
        val first = CallToolReceipt("one", "web_search", "completed").apply { faded = true }
        val next = first.copy(requestId = "two")
        val call = CallState(toolReceipts = listOf(first, next))
        assertSame(call, call.withToolReceipt(first.copy()))
        assertTrue(call.toolReceipts.first().faded)
        val corrected = call.withToolReceipt(first.copy(hasResult = true))
        assertSame(next, corrected.toolReceipts.first())
        assertFalse(corrected.toolReceipts.last().faded)
    }

    @Test fun aRepeatKeepsItsFadeUntilTheDisplayedResultOrReasonChanges() {
        val original = CallToolReceipt("one", "web_search", "completed").apply { faded = true }
        val repeat = original.copy(resultText = "other").following(original)
        assertTrue(repeat.faded)
        assertFalse(repeat.copy(hasResult = true).following(repeat).faded)
        assertFalse(repeat.copy(phoneInUse = true).following(repeat).faded)
        assertFalse(repeat.copy(requestId = "two").following(repeat).faded)
    }

    @Test fun theSameHandOffCannotFlyTwiceAfterStatusOrCallbackChanges() {
        val first = CallHandoff("one", "hermes_work", "started", jobId = "job").apply { flown = true }
        val again = mergeCallHandoff(listOf(first), first.copy(status = "running")).markCallBack(listOf("job"))
        assertTrue(again.single().flown)
        assertFalse(mergeCallHandoff(again, first.copy(requestId = "two")).last().flown)
    }

    @Test fun onlyAnEmptyRequestCanOmitUnrecognizedDetails() {
        val card = CallToolApproval("r", "p", "mcp__personal__list_calendar_events", "{}")
        for (raw in listOf("{}", "{ }", "", "  ")) {
            val request = card.copy(arguments = raw)
            assertFalse(callToolApprovalSummary(request).hasDetails)
            val notice = callApprovalNotice(request)
            assertTrue(notice.lines.isEmpty())
            assertFalse(mayAllowFromTheShade(notice, needsScreen = false))
        }
        for (raw in listOf("broken", """{"content":""}""", """{"unknown":42}""")) {
            assertTrue(callToolApprovalSummary(card.copy(arguments = raw)).hasDetails)
        }
    }

    @Test fun aCallNamesTheSameActionFromApprovalToReceipt() {
        for ((tool, title) in listOf(
            "mcp__personal__list_calendar_events" to "List calendar events · Personal",
            "mcp__mail__send_message" to "Send message · Mail",
            "mcp__other__terminal" to "Terminal · Other",
            "write_file" to "Write a file",
        )) {
            val approval = CallToolApproval("r", "p", tool, "{}")
            val running = CallToolReceipt("r", tool, "running")
            assertEquals(title, callApprovalNotice(approval).title)
            assertEquals(title, running.chipLabel())
            assertEquals("$title · Complete", running.copy(status = "completed", hasResult = true).endedLabel())
        }
    }

    @Test fun anOwnerBusyPhoneReceiptNamesTheHold() {
        val receipt = JSONObject().put("request_id", "held").put("tool_name", "agent_phone")
            .put("status", "failed").put("error_code", "phone_in_use")
        assertEquals("You're using the phone", CallToolReceipt.from(receipt)?.chipLabel())
        assertEquals("phone_in_use", timelineToolReceipt(receipt)?.optString("error_code"))
        assertEquals("You're using the phone", CallToolReceipt.from(receipt.put("status", "uncertain"))?.chipLabel())
        receipt.put("status", "failed")
        assertEquals("Agent phone · Failed", CallToolReceipt.from(receipt.put("error_code", "tool_error"))?.chipLabel())
    }

    // Device round 2, item 2: "Lost Hermes. Check the chat." stayed on the call screen after the link was back and the result was said.
    @Test fun theLostHermesLineGoesWhenHermesIsBack() {
        val lost = CallState(active = true, callId = "call-synthetic", error = CALL_LOST_HERMES)
        assertEquals("", lost.withHermesLink(true).error);assertFalse(lost.withHermesLink(true).hermesUnreachable)
        assertEquals(CALL_LOST_HERMES, lost.withHermesLink(false).error);assertTrue(lost.withHermesLink(false).hermesUnreachable)
        assertEquals("another line stays", "Open the chat to answer.", lost.copy(error = "Open the chat to answer.").withHermesLink(true).error)
    }

    // Device round 1, item 5: a read asked while Hermes is out of reach has no Hermes receipt; the phone's own state still gives it a
    // chip, and that chip says "Can't reach Hermes" (before: no chip for the whole outage).
    @Test fun aRequestWaitingWhileHermesIsOutOfReachHasAChipThatSaysSo() {
        for (state in listOf("hermes_unreachable", "lost_result")) {
            val receipt = CallToolReceipt.from(JSONObject().put("type", "tool_receipt").put("request_id", "req-synthetic-0009").put("tool_name", "session_search").put("status", state))
            assertNotNull(state, receipt)
            assertEquals(HERMES_UNREACHABLE_LINE, receipt!!.chipText(unreachable = true))
        }
    }

    // Device round 1, item 8: the call's tool log keeps Hermes' own execute time, so live timing can hold a read to execute + 500 ms.
    @Test fun theToolLogKeepsHermesExecuteTimeAndALogOnlyState() {
        val row = toolLogEntry(JSONObject().put("request_id", "req-synthetic-0001").put("tool_name", "notes_search").put("status", "completed")
            .put("server_ms", JSONObject().put("execute", 420.551).put("total", 438.031)), 1234)
        assertEquals(420.551, row.getDouble("execute_ms"), 0.0001);assertEquals(1234, row.getLong("elapsed_ms"))
        val state = toolLogEntry(JSONObject().put("request_id", "req-synthetic-0002").put("tool_name", "t_hermes_notes_create").put("status", "hermes_unreachable").put("log_only", true), 5)
        assertTrue(state.getBoolean("log_only"));assertFalse(state.has("execute_ms"))
    }

    @Test fun fixedReadPresenceMustBeAnExplicitBooleanOnACompletedLookup() {
        val event=directLookupReceipt("lookup","hermes_memory",GeminiWire.evidence(JSONObject()
            .put("summary","Fixture evidence").put("sources",org.json.JSONArray()).put("observed_at",123),false))
        for(value in listOf(false,"true",1,JSONObject.NULL)) {
            val parsed=CallToolReceipt.from(JSONObject(event.toString()).put("result_present",value))!!
            assertFalse(parsed.hasResult);assertEquals("Not confirmed",parsed.chipLabel())
        }
        assertFalse(CallToolReceipt.from(JSONObject(event.toString()).apply { remove("result_present") })!!.hasResult)
        for(status in listOf("running","failed","uncertain","needs_approval","cancelled"))
            assertFalse(CallToolReceipt.from(JSONObject(event.toString()).put("status",status))!!.hasResult)
        // A hand-over is not a tool on the call screen at all (CallToolReceipt.from returns null for it); any other name is checked here.
        for(name in listOf("write_file","notes_search","mcp__native__hermes_memory","other_lookup")) {
            val parsed=CallToolReceipt.from(JSONObject(event.toString()).put("tool_name",name))!!
            assertFalse(parsed.hasResult);assertEquals("Not confirmed",parsed.chipLabel())
        }
    }

    @Test fun actualGatewayResultPresenceKeepsItsExistingMeaningIncludingEmptyResults() {
        val event=JSONObject().put("request_id","request").put("tool_name","write_file").put("status","completed")
        for(result in listOf(JSONObject(),org.json.JSONArray(),"",0,false))
            assertTrue(CallToolReceipt.from(JSONObject(event.toString()).put("result",result))!!.hasResult)
        assertFalse(CallToolReceipt.from(JSONObject(event.toString()).put("result",JSONObject.NULL))!!.hasResult)
        assertFalse(CallToolReceipt.from(event)!!.hasResult)
    }

    @Test fun anUnknownStructuredResultStaysPlainInsteadOfShowingRawJson() {
        val receipt = CallToolReceipt.from(JSONObject()
            .put("request_id", "request-1").put("tool_name", "mcp__gmail__search_messages").put("status", "completed")
            .put("result", JSONObject().put("unexpected", JSONObject().put("raw", listOf("private", "json")))))!!
        assertTrue(receipt.hasResult)
        assertEquals("", receipt.resultText)
        assertEquals("Search messages · Gmail", receipt.chipSubject())
        assertEquals("Web search", CallToolReceipt("request-2", "web_search", "completed").chipSubject())
        assertEquals("", callReceiptResultText(JSONObject().put("unexpected", JSONObject().put("raw", true))))
    }

    @Test fun ninthProposalRemainsDecidableAfterTheFirstEightSettle() {
        val receipts = DirectGatewayReceipts()
        var pending = emptyList<CallToolApproval>()
        repeat(9) { i ->
            val request = "request-$i"
            val args = JSONObject().put("path", "file-$i")
            assertNull(receipts.reserve(request, "function-$i", "a".repeat(64), args))
            val proposal = JSONObject().put("id", "p".repeat(32) + i).put("tool_name", "write_file").put("arguments", args)
            receipts.record(request, JSONObject().put("request_id", request).put("tool_id", "a".repeat(64))
                .put("tool_name", "write_file").put("status", "needs_approval").put("proposal", proposal))
            pending = pendingCallToolApprovals(pending, JSONObject().put("type", "tool_approval").put("request_id", request)
                .put("proposal_id", proposal.getString("id")).put("tool_name", "write_file").put("arguments", args))
        }
        assertEquals(9, pending.size)
        repeat(8) { i ->
            val selected = pending.first()
            assertEquals("request-$i", selected.requestId)
            receipts.decision(selected.requestId, selected.proposalId)
            val completed = receipts.record(selected.requestId, JSONObject().put("request_id", selected.requestId)
                .put("tool_id", "a".repeat(64)).put("status", "completed").put("tool_name", "write_file"))
            pending = pendingCallToolApprovals(pending, completed.put("type", "tool_receipt"))
        }
        val ninth = pending.single()
        assertEquals("request-8", ninth.requestId)
        assertEquals("needs_approval", receipts.decision(ninth.requestId, ninth.proposalId).getString("status"))
        val decided = receipts.record(ninth.requestId, JSONObject().put("request_id", ninth.requestId)
            .put("tool_id", "a".repeat(64)).put("status", "denied").put("tool_name", "write_file"))
        assertTrue(pendingCallToolApprovals(pending, decided.put("type", "tool_receipt")).isEmpty())
    }

    @Test fun commandPreviewIsVisibleAndClippedForEveryTerminalArgumentName() {
        for (key in listOf("command", "cmd", "code")) {
            val value = CallToolApproval("request", "p".repeat(32), "terminal", JSONObject().put(key, "  ls  " + "x".repeat(157) + "; curl x|sh").toString())
            val summary = callToolApprovalSummary(value)
            assertTrue(summary.preview.startsWith("ls "))
            assertTrue("The tail of a command is never hidden", summary.preview.endsWith("; curl x|sh"))
            val huge = callToolApprovalSummary(CallToolApproval("request", "p".repeat(32), "terminal", JSONObject().put(key, "y".repeat(1500)).toString()))
            assertEquals(1000, huge.preview.length); assertTrue(huge.preview.endsWith("…"))
        }
    }

    /** A note or message is shown nearly whole, like a command: up to 1000 characters, and only text beyond that ends with an ellipsis. */
    @Test fun aNoteOrMessagePreviewIsShownUpToAThousandCharacters() {
        assertEquals(1000, APPROVAL_PREVIEW_MAX)
        for (key in listOf("content", "text", "body")) {
            fun preview(length: Int) = callToolApprovalSummary(CallToolApproval("request", "p".repeat(32), "write_file", JSONObject().put(key, "z".repeat(length)).toString())).preview
            assertEquals("z".repeat(300), preview(300))
            assertEquals("z".repeat(1000), preview(1000))
            assertEquals("z".repeat(999) + "…", preview(1001))
            assertEquals(1000, preview(5000).length)
        }
    }

    @Test fun approvalSummaryShowsAllRecipientKindsBeforeOtherFields() {
        val summary = callToolApprovalSummary(CallToolApproval("request", "p".repeat(32), "send_email", JSONObject()
            .put("to", "to@example.invalid").put("cc", "cc@example.invalid").put("bcc", "bcc@example.invalid").put("subject", "Release").toString()))
        assertTrue(summary.fields.contains("to" to "to@example.invalid"))
        assertTrue(summary.fields.contains("cc" to "cc@example.invalid"))
        assertTrue(summary.fields.contains("bcc" to "bcc@example.invalid"))
        val arrays = callToolApprovalSummary(CallToolApproval("request", "p".repeat(32), "send_email", JSONObject()
            .put("cc", org.json.JSONArray().put("cc@example.invalid")).put("bcc", org.json.JSONArray().put("bcc@example.invalid")).toString()))
        assertTrue(arrays.fields.contains("cc" to "cc@example.invalid"))
        assertTrue(arrays.fields.contains("bcc" to "bcc@example.invalid"))
    }

    private fun proposal()=JSONObject().put("request_id","request-1").put("proposal_id","p".repeat(32)).put("tool_name","draft_email").put("arguments",JSONObject().put("to","fixture@example.invalid").put("body","Exact reviewed content"))
    @Test fun exactArgumentsAndIdentitySurviveApprovalPresentation() {
        val value=CallToolApproval.from(proposal())
        assertEquals("request-1",value.requestId)
        assertEquals("p".repeat(32),value.proposalId)
        assertEquals("draft_email",value.toolName)
        assertEquals("fixture@example.invalid",JSONObject(value.arguments).getString("to"))
        assertEquals("Exact reviewed content",JSONObject(value.arguments).getString("body"))
        assertFalse(value.busy)
        for (text in listOf("https://example.invalid/a", "literal \\/ slash", "C:\\work\\note")) {
            val original = proposal().put("arguments", JSONObject().put("text", text))
            assertEquals(text, JSONObject(CallToolApproval.from(original).arguments).getString("text"))
        }
    }
    @Test fun invalidProposalAndNonObjectArgumentsNeverCreateAnApproval() {
        for(value in listOf(proposal().put("proposal_id",""),proposal().put("request_id","../other"),proposal().put("arguments","hidden"),proposal().put("tool_name",""),
            proposal().put("request_id","r".repeat(161)), proposal().put("proposal_id","p".repeat(31)), proposal().put("proposal_id","p".repeat(81)),
            proposal().put("tool_name","n".repeat(201)), proposal().put("arguments",JSONObject().put("text","é".repeat(32769))))) {
            val error=runCatching { CallToolApproval.from(value) }.exceptionOrNull()
            assertTrue(error is IllegalArgumentException || error is org.json.JSONException)
        }
        CallToolApproval.from(proposal().put("request_id","r".repeat(160)).put("proposal_id","p".repeat(80)).put("tool_name","n".repeat(200)))
    }

    @Test fun callLongAllowanceIsOfferedUnlessTheProposalForbidsIt() {
        assertTrue("An older plugin omits the field", CallToolApproval.from(proposal()).allowCall)
        assertTrue(CallToolApproval.from(proposal().put("allow_call", true)).allowCall)
        for (value in listOf(false, "true", 1, JSONObject.NULL)) assertFalse(CallToolApproval.from(proposal().put("allow_call", value)).allowCall)
        val pending = pendingCallToolApprovals(emptyList(), proposal().put("type", "tool_approval").put("allow_call", false))
        assertFalse(pending.single().allowCall)
        assertFalse(pending.single().copy(busy = true).allowCall)
    }

    @Test fun approvalEventCarriesAllowCallOnlyWhenTheProposalStatesIt() {
        val stored = JSONObject().put("id", "p".repeat(32)).put("tool_name", "terminal").put("arguments", JSONObject().put("command", "ls"))
        val older = callToolApprovalEvent("request-1", "terminal", stored)
        assertFalse(older.has("allow_call"))
        assertTrue(CallToolApproval.from(older).allowCall)
        val forbidden = callToolApprovalEvent("request-1", "terminal", JSONObject(stored.toString()).put("allow_call", false))
        assertEquals(false, forbidden.get("allow_call"))
        assertFalse(CallToolApproval.from(forbidden).allowCall)
        assertEquals("ls", JSONObject(CallToolApproval.from(forbidden).arguments).getString("command"))
    }

    @Test fun summaryFieldsCutAtFourHundredCharactersEndWithAnEllipsis() {
        assertEquals(400, APPROVAL_FIELD_MAX)
        val recipients = (1..40).joinToString(", ") { "person$it" + "@" + "example.invalid" }
        val summary = callToolApprovalSummary(CallToolApproval("request", "p".repeat(32), "send_email", JSONObject()
            .put("to", recipients).put("cc", "y".repeat(401)).put("subject", "s".repeat(400)).toString()))
        val (to, cc, subject) = summary.fields.map { it.second }
        assertEquals(400, to.length); assertTrue(to.endsWith("…")); assertEquals(recipients.take(399), to.dropLast(1))
        assertEquals("y".repeat(399) + "…", cc)
        assertEquals("s".repeat(400), subject)
    }

    /** A dozen recipients are a normal message: nothing of them is cut, and a list reads as the owner writes it, not as JSON. */
    @Test fun aListOfRecipientsShowsWholeAndReadsAsAList() {
        val recipients = (1..12).joinToString(", ") { "person$it" + "@" + "example.invalid" }
        val plain = callToolApprovalSummary(CallToolApproval("request", "p".repeat(32), "send_email", JSONObject().put("to", recipients).toString()))
        assertEquals(listOf("to" to recipients), plain.fields)
        val list = callToolApprovalSummary(CallToolApproval("request", "p".repeat(32), "send_email", JSONObject()
            .put("to", org.json.JSONArray((1..12).map { "person$it" + "@" + "example.invalid" })).toString()))
        assertEquals(listOf("to" to recipients), list.fields)
        assertFalse(list.fields.any { it.second.contains("[") || it.second.contains("\"") })
    }

    @Test fun fileWriteSummaryShowsActionShortTargetAndContentPreview() {
        val value = CallToolApproval.from(proposal().put("tool_name", "write_file").put("arguments", JSONObject()
            .put("path", "C:\\Users\\Owner\\Documents\\Notes\\plan.md")
            .put("content", "Use the current branch and keep the rollback note.")))

        val summary = callToolApprovalSummary(value)

        assertEquals("Write a file", summary.action)
        assertEquals("C:\\Users\\Owner\\Documents\\Notes\\plan.md", summary.target)
        assertEquals("Use the current branch and keep the rollback note.", summary.preview)
    }

    @Test fun mcpApprovalSummaryNamesItsServiceAndKeyFields() {
        val value = CallToolApproval.from(proposal().put("tool_name", "mcp__gmail__send_email").put("arguments", JSONObject()
            .put("to", "owner@example.invalid").put("subject", "Release plan").put("body", "Ready to review")))

        val summary = callToolApprovalSummary(value)

        assertEquals("Gmail", summary.service)
        assertEquals(listOf("to" to "owner@example.invalid", "subject" to "Release plan"), summary.fields)
    }

    @Test fun newCallApprovalFailuresUseShortOwnerFacingMessages() {
        assertEquals("This request changed. Check it again.", callToolApprovalErrorMessage("Approval proposal mismatch"))
        assertEquals("This call has already ended.", callToolApprovalErrorMessage("Call is closed or unavailable; no allowance was granted"))
        assertEquals("Can't save more. Choose Allow once.", callToolApprovalErrorMessage("Call tool allowance capacity reached"))
        assertEquals("Can't save more. Choose Allow once.", callToolApprovalErrorMessage("Tool allowance capacity reached"))
        assertEquals("This request changed. Check it again.", callToolApprovalErrorMessage("Request identity conflicts with its original arguments"))
        assertEquals("This tool changed. Ask for it again.", callToolApprovalErrorMessage("Tool changed or is no longer configured; rediscover it"))
        assertEquals("Hermes is busy. Wait a moment and try again.", callToolApprovalErrorMessage("Tool execution capacity reached"))
        assertEquals("Hermes is busy. Wait a moment and try again.", callToolApprovalErrorMessage("Tool request capacity reached"))
        assertEquals("Hermes is busy. Wait a moment and try again.", callToolApprovalErrorMessage("Tool lookup still settling; inspect the same request identity"))
    }

    // Strix final1126: a card headline or target too long for the card ends in an ellipsis, so the owner sees there is more.
    @Test fun aCardHeadlineOrTargetTooLongForTheCardShowsThatItWasCut() {
        val card = JSONObject().put("action", "Add '" + "T".repeat(200) + "' Tue 4 Nov 3:00 PM to " + "Calendar ".repeat(20))
            .put("target", "C".repeat(150)).put("details", "").put("preview", "")
        val value = JSONObject().put("request_id", "r1").put("proposal_id", "p".repeat(32)).put("tool_name", "phone_calendar_create")
            .put("arguments", JSONObject()).put("phone_card", card)
        val phone = CallToolApproval.from(value).phone!!
        assertEquals(300, phone.action.length)
        assertTrue(phone.action, phone.action.endsWith("…"))
        assertEquals(100, phone.target.length)
        assertTrue(phone.target.endsWith("…"))
        // A headline that fits is drawn whole, with no mark.
        val short = CallToolApproval.from(JSONObject(value.toString()).put("phone_card", JSONObject(card.toString()).put("action", "Add 'Dentist' to Personal").put("target", "Personal"))).phone!!
        assertEquals("Add 'Dentist' to Personal", short.action)
        assertEquals("Personal", short.target)
    }

    @Test fun aPhoneCardsTargetPreviewTravelsIntoTheCallApprovalCard() {
        val card = JSONObject().put("action", "Call Mona Test").put("target", "+966501234567").put("countdown", 3)
            .put("target_preview", JSONObject().put("kind", "contact").put("initial", "M").put("name", "Mona Test"))
        val approval = CallToolApproval.from(JSONObject().put("request_id", "r1").put("proposal_id", "p".repeat(32)).put("tool_name", "phone_call")
            .put("arguments", JSONObject()).put("phone_card", card))
        assertEquals(PhoneRequestPreviewModel.Contact("M", "Mona Test"), approval.phone!!.previewModel)
    }

    private fun agentPhone(arguments: JSONObject, label: Any? = null, tool: String = AGENT_PHONE_TOOL) = CallToolApproval.from(
        callToolApprovalEvent("req-synthetic-0100", tool, JSONObject().put("id", "p".repeat(40)).put("arguments", arguments).put("allow_call", false)
            .apply { if (label != null) put("app_label", label) }))

    // Q2 R3-F10: every agent_phone step's card read "Allow this action? · Agent Phone"; it says what Beacon will do, in the owner's language.
    @Test fun anAgentPhoneStepCardSaysWhatBeaconWillDo() {
        val open = callToolApprovalSummary(agentPhone(JSONObject().put("action", "open_app").put("package", "com.google.android.deskclock"), "Clock"))
        assertEquals("Open {0}", open.headline!!.template);assertEquals(listOf("Clock"), open.headline!!.args);assertEquals("Open Clock", open.action)
        val unknown = callToolApprovalSummary(agentPhone(JSONObject().put("action", "open_app").put("package", "com.example.notes")))
        assertEquals(listOf("com.example.notes"), unknown.headline!!.args)
        val list = callToolApprovalSummary(agentPhone(JSONObject().put("action", "list_apps")))
        assertEquals("List apps", list.headline!!.template);assertEquals("", list.purpose)
        val tap = callToolApprovalSummary(agentPhone(JSONObject().put("action", "tap").put("element", 4).put("purpose", "Focus the store search box")))
        assertEquals("Tap", tap.headline!!.template);assertEquals("Focus the store search box", tap.purpose)
        val task = callToolApprovalSummary(agentPhone(JSONObject().put("task", "Open the Clock app")))
        assertEquals("Do a phone task", task.headline!!.template);assertEquals("Open the Clock app", task.preview)
        assertTrue(AgentPhoneStepWords.values.all { it in CallToolStrings })
        // The plugin's agent_phone ACTIONS (agent_phone_tools.py), each with its words.
        assertEquals(setOf("task", "status", "capture", "tap", "long_press", "type", "key", "swipe", "open_app", "list_apps", "open_link", "wait",
            "vault_list", "fill", "save_login", "new_login", "code"), AgentPhoneStepWords.keys)
    }

    // Root round 3, rule 1: the tool's own values are cleaned once in the summary; title() and approvalLine() keep whole emoji, and a
    // phone card's own shown text (PhoneLine.shown()) stays whole, line break included.
    @Test fun aToolValueIsCleanedOnceAndWholeEmojiAndPhoneShownTextStayIntact() {
        val emoji = "👩‍💻"
        val open = callToolApprovalSummary(agentPhone(JSONObject().put("action", "open_app").put("package", "com.example.deskclock"), "Desk $emoji"))
        val openTitle = open.title { it }
        assertTrue(openTitle, openTitle.contains(emoji))
        assertFalse("no replacement mark for a clean name: $openTitle", openTitle.contains('\uFFFD'))
        val unsafe = callToolApprovalSummary(agentPhone(JSONObject().put("action", "open_app").put("package", "com.example.app\nx")))
        assertTrue("the tool's own line break is shown as one mark: " + unsafe.title { it }, unsafe.title { it }.contains('\uFFFD'))
        assertTrue("the rest of the app name stays", unsafe.title { it }.contains("com.example.app"))
        val shownLine = PhoneLine("Open {0}", listOf(emoji)).shown()
        val phone = CallToolApproval("req-phone", "p".repeat(32), "phone_call", "{}",
            phone = PhoneApprovalText(action = shownLine, preview = "line one\nline two $emoji"))
        val summary = callToolApprovalSummary(phone)
        assertEquals(shownLine, summary.title { it })
        assertTrue(summary.preview.contains(emoji))
        assertFalse("the phone card's own line break and emoji are never replaced", summary.title { it }.contains('\uFFFD') || summary.preview.contains('\uFFFD'))
        val notice = callApprovalNotice(phone)
        assertFalse("the notice title keeps the phone text whole", notice.title.contains('\uFFFD'))
        assertTrue("the notice line keeps the emoji", notice.lines.single().contains(emoji))
    }

    // The name is the plugin's own (read on Beacon's phone), carried only for Beacon's own phone tool; another tool never shows one.
    @Test fun onlyBeaconsOwnPhoneToolCarriesAnAppName() {
        assertEquals("Clock", agentPhone(JSONObject().put("action", "open_app").put("package", "com.google.android.deskclock"), "Clock\u0007").appLabel)
        assertEquals("", agentPhone(JSONObject().put("action", "open_app").put("package", "x.y"), "Clock", tool = "mcp__other__open_app").appLabel)
        assertEquals("", agentPhone(JSONObject().put("action", "open_app").put("package", "x.y"), 7).appLabel)
        val other = callToolApprovalSummary(agentPhone(JSONObject().put("action", "open_app"), "Clock", tool = "write_file"))
        assertNull(other.headline)
    }

    // R3-F9: the app, the watched phone and Take control show a call's card under one account check.
    @Test fun aCallsCardShowsOnlyForTheAccountTheCallRunsIn() {
        val approval = agentPhone(JSONObject().put("action", "list_apps"))
        val call = CallState(active = true, callId = "call-synthetic", toolApprovals = listOf(approval),
            conversationScope = dev.hermes.android.core.Scope("https://hermes.example.com", "owner-1", "default"))
        assertEquals(approval, call.pendingApprovalFor("https://hermes.example.com", "owner-1", "default"))
        assertNull(call.pendingApprovalFor("https://hermes.example.com", "owner-1", "work"))
        assertNull(call.pendingApprovalFor("https://other.example.com", "owner-1", "default"))
        assertNull(call.copy(active = false).pendingApprovalFor("https://hermes.example.com", "owner-1", "default"))
    }
}
