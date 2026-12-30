package dev.hermes.android.ui

import dev.hermes.android.core.copy
import dev.hermes.android.core.json
import dev.hermes.android.updatedHistoryRows
import dev.hermes.android.Message
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test

class NativeExperiencePresentationTest {
    @Test fun preparedMessagesKeepReferencesAndTranslatedFailures() {
        val user = Message("user", "user", "Read @file:notes.md then explain it")
        val preparedUser = prepareMessage(user, user.text, "")
        assertEquals("Read  then explain it", preparedUser.displayText)
        assertEquals(listOf("notes.md"), preparedUser.references.map { it.name })

        val failure = Message("failure", "assistant", "original", displayKind = "failed_turn")
        val preparedFailure = prepareMessage(failure, "translated", "")
        assertEquals("translated", preparedFailure.displayText)
        assertEquals("translated", preparedFailure.outsideText)
    }
    @Test fun outcomeChipsExcludeFailedAndUnconfirmedTools() {
        val success = json("id" to "ok", "name" to "write_file", "result" to "saved")
        val failed = json("id" to "bad", "name" to "send_message", "is_error" to true)
        val unknown = json("id" to "unknown", "name" to "cronjob")
        assertEquals(listOf(success), completedOutcomeTools(listOf(success, failed, unknown), emptyMap()))
    }
    @Test fun helperProgressNamesOnlyKnownTools() {
        assertEquals("Searching the web", backgroundHelperAction("web_search"))
        assertEquals("Reading files...", backgroundHelperAction("read_file"))
        assertEquals("Searching...", backgroundHelperAction("search_files"))
        assertEquals("Run command", backgroundHelperAction("terminal"))
        assertEquals("Edit file", backgroundHelperAction("patch"))
        assertEquals("Write a file", backgroundHelperAction("write_file"))
        assertEquals("Read web page", backgroundHelperAction("web_extract"))
        assertEquals("Using the browser", backgroundHelperAction("browser_exec"))
        assertEquals("View task", backgroundHelperAction("kanban_show"))
        assertEquals("Kanban", backgroundHelperAction("kanban_of_a_newer_hermes"))
        assertEquals("Manage connections", backgroundHelperAction("manage_connections"))
        assertEquals("Working...", backgroundHelperAction("private_tool_id"))
        assertEquals("Working...", backgroundHelperAction(""))
    }
    @Test fun attachmentExamplesFromTheAssistantAndToolsStayVerbatim() {
        val source = "Type @file:notes.md to attach it"
        for (role in listOf("assistant", "tool", "system")) {
            val shown = safeHistoryMessagePresentation(role, source)
            assertEquals(source, shown.text)
            assertTrue(shown.attachments.isEmpty())
        }
    }

    @Test fun inlineUserReferencesNeverConsumeTheRemainingProse() {
        val shown = safeHistoryMessagePresentation("user", "Read @file:notes.md then explain it")
        assertEquals("Read  then explain it", shown.text)
        assertEquals(listOf("notes.md"), shown.attachments.map { it.name })
        // Native Hermes quotes a path that has spaces.
        val whole = safeHistoryMessagePresentation("user", "@file:\"/workspace/plan notes.md\"")
        assertEquals("", whole.text)
        assertEquals(listOf("plan notes.md"), whole.attachments.map { it.name })
        val leading = safeHistoryMessagePresentation("user", "@file:notes.md summarize this")
        assertEquals("summarize this", leading.text)
        assertEquals(listOf("notes.md"), leading.attachments.map { it.name })
        assertEquals(listOf("a.md", "b.md"), historyAttachmentPresentation("@file:a.md @file:b.md").attachments.map { it.name })
    }

    @Test fun oversizedClipboardFailsBeforeParsingOrBinderSubmission() {
        assertTrue(runCatching { formattedClipboard("a".repeat(200_001)) }.exceptionOrNull() is IllegalArgumentException)
        assertTrue(runCatching { ensureClipboardFits("a".repeat(150_000), "b".repeat(100_000)) }.exceptionOrNull() is IllegalArgumentException)
    }
    @Test fun nativeMenuNeverAdmitsRetiredMutations() {
        listOf("Duplicate", "Retry last turn", "Approval mode", "Move to project", "Share snapshot", "Import", "Export").forEach { assertFalse(it, nativeConversationAction(it)) }
        listOf("Rename", "Pin", "Archive", "Branch", "Undo last turn", "Usage").forEach { assertTrue(it, nativeConversationAction(it)) }
    }
    @Test fun sharedColumnsIncludeLongBodyCellsAndRaggedRows() {
        assertEquals(listOf(280, 100), tableColumnWidths(listOf(listOf("Name", "Value"), listOf("Long body ".repeat(50), "1"), listOf("Only one"))))
        assertTrue(tableColumnWidths(emptyList()).isEmpty())
        // A measured amount sets its column's width, so it never wraps mid-number.
        assertEquals(listOf(134), tableColumnWidths(listOf(listOf("Total"), listOf("€484,968.26"))) { it.length * 10 })
    }
    /** UX-121 P3-17: Plan | Duration (280 + 100) in a 330 dp bubble wraps Plan to 230 so "3 day" is not cut; a table that still would not fit scrolls. */
    @Test fun aTableALittleTooWideWrapsItsWidestColumn() {
        assertEquals(listOf(230, 100), tableFitWidths(listOf(280, 100), 330))
        assertEquals("fits already", listOf(120, 100), tableFitWidths(listOf(120, 100), 330))
        assertEquals("the widest would drop under 100 dp: it scrolls", listOf(280, 280, 280), tableFitWidths(listOf(280, 280, 280), 330))
        assertTrue(tableFitWidths(emptyList(), 330).isEmpty())
    }
    @Test fun slashDiscoveryFiltersWithoutTreatingArgumentsAsCommands() {
        assertTrue(slashMatches("/help", "Commands", "/he"))
        assertFalse(slashMatches("/save", "Export the current conversation", "/he"))
        assertTrue(slashMatches("/lookup", "Search mailbox messages", "/mail"))
        assertFalse(slashMatches("/help", "Commands", "/help argument"))
        assertFalse(slashMatches("/help", "Commands", "literal /help"))
        assertNull(nativeSlashName("/path/to/file", listOf("help")))
        assertEquals("help", nativeSlashName("/help argument", listOf("help")))
        assertEquals("help", nativeSlashName("/HELP\targument", listOf("help")))
        assertEquals("argument", nativeSlashArgument("/help\nargument"))
    }
    /** F5: a catalog read that failed still names the phone's commands, so a typed one goes to Hermes instead of being held back as unknown. */
    @Test fun aFailedCatalogReadStillNamesTheCommandsThePhoneKnows() {
        val names = knownSlashCommandNames()
        assertTrue("known: $names", "/goal" in names)
        assertTrue("known: $names", "/retry" in names)
        assertFalse("a computer-only command stays out: $names", "/prompt" in names)
        assertFalse("nor its neighbour: $names", "/copy" in names)
        assertEquals("goal", nativeSlashName("/goal ship the release", names))
    }
    /** H2 (25 Dec): a failed list must not open in a private chat what a read list takes away there - the four that keep what was said stay out of it. */
    @Test fun aFailedListInAPrivateChatNamesNoCommandThatKeepsWhatWasSaid() {
        val open = knownSlashCommandNames()
        val private = knownSlashCommandNames(privateChat = true)
        for (name in listOf("/bg", "/background", "/learn", "/refine")) {
            assertTrue("offered outside a private chat: $name", name in open)
            assertFalse("and out of a private chat's failed list: $name", name in private)
        }
        assertTrue("what a private chat offers stays named: $private", "/goal" in private && "/help" in private)
        assertEquals("a command it offers is named as one", "goal", nativeSlashName("/goal ship the release", private))
        assertNull("and one it leaves out is no command there", nativeSlashName("/learn the release", private))
    }
    @Test fun chatModelAndEffortLabelsPreferConversationValuesThenProfileDefaultsWithoutPlaceholders() {
        assertEquals("profile-model", chatModelLabel("", "profile-model"))
        assertEquals("conversation-model", chatModelLabel("conversation-model", "profile-model"))
        assertEquals("", chatModelLabel("", ""))
        assertEquals("low", chatReasoningLabel("low", "max", "max"))
        assertEquals("max", chatReasoningLabel("", "max", "low"))
        assertEquals("", chatReasoningLabel("", "", ""))
    }
    @Test fun historyAttachmentReferencesBecomeFilenameChipsWithoutPaths() {
        val content = historyAttachmentPresentation(
            "Look at these\n" +
                "@image:C:\\SyntheticOwner\\Documents\\.beacon-attachments\\123e4567-e89b-12d3-a456-426614174000-sunrise.jpg\n" +
                "@file:'C:\\SyntheticOwner\\Documents\\.beacon-attachments\\123e4567-e89b-12d3-a456-426614174000-plan notes.md'\n" +
                "Thanks"
        )
        assertEquals("Look at these\n\nThanks", content.text)
        assertEquals(listOf("sunrise.jpg", "plan notes.md"), content.attachments.map { it.name })
        assertEquals(listOf("image", "file"), content.attachments.map { it.kind })
        assertFalse(content.text.contains("C:\\SyntheticOwner"))
        assertFalse(safeHistoryMessageText("user", "@file:C:\\SyntheticOwner\\Documents\\.beacon-attachments\\123e4567-e89b-12d3-a456-426614174000-plan.md").contains("C:\\SyntheticOwner"))
    }
    /**
     * CHAT-121 follow-up 3: a sent document comes back from Hermes with its @-reference expanded below the typed words (agent/context_references.py):
     * an "Attached Context" block naming each file's type, size and host path. The bubble shows the words and one chip per file, never that block.
     */
    @Test fun hermesAttachedContextBelowTheWordsIsNotShown() {
        val stored = "Synthetic document check\n" +
            "@file:`Synthetic/attachments/Synthetic report 2026.pdf`\n" +
            "@file:`Synthetic/attachments/ملف تجريبي.docx`\n\n" +
            "--- Context Warnings ---\n- @ context injection warning: 9000 tokens exceeds the 25% soft limit (8000).\n\n" +
            "--- Attached Context ---\n\n" +
            "\uD83D\uDCCE @file:`Synthetic/attachments/Synthetic report 2026.pdf` (application/pdf, 6.2 MB) — binary file, not inlined as text. It is available on disk at `C:\\SyntheticOwner\\attachments\\Synthetic report 2026.pdf`.\n\n" +
            "\uD83D\uDCCE @file:`Synthetic/attachments/ملف تجريبي.docx` (application/vnd.openxmlformats-officedocument.wordprocessingml.document, 26 B) — binary file, not inlined as text."
        val shown = safeHistoryMessagePresentation("user", stored)
        assertEquals("Synthetic document check", shown.text)
        assertEquals(listOf("Synthetic report 2026.pdf", "ملف تجريبي.docx"), shown.attachments.map { it.name })
        // Only Hermes' own footer: the same words inside a line the owner typed stay.
        assertEquals("Notes --- Attached Context --- here", safeHistoryMessageText("user", "Notes --- Attached Context --- here"))
        assertEquals("Keep this", withoutHermesContextFooter("Keep this\r\n--- Attached Context ---\r\nprivate path"))
        assertEquals("Keep this\n--- unrelated ---\nmore", withoutHermesContextFooter("Keep this\n--- unrelated ---\nmore"))
    }
    /**
     * CHAT-121 follow-up 4: Hermes' chat-list preview is the first message on one line, cut at 60 characters (hermes_state_common._shape_preview),
     * so a sent file's "Attached Context" footer arrives flattened or cut short; the list line never shows it, or the path in it.
     */
    @Test fun aChatListPreviewNeverShowsHermesContextFooter() {
        assertEquals("Read these", chatPreviewText("Read these @file:`Synthetic/attachments/a.pdf`  --- Attached Context ---  📎 @file:`Synthetic/at..."))
        assertEquals("Read these", chatPreviewText("Read these @file:`Synthetic/attachments/a.pdf`  --- Attached Co..."))
        assertEquals("Read these", chatPreviewText("Read these @file:`Synthetic/attachments/a.pdf`  --- Context Warnings ---  - @ context injection..."))
        assertEquals("a.pdf", chatPreviewText("@file:`Synthetic/attachments/a.pdf`  --- Attached Context ---  📎 @file:`Synthetic/attachments/a..."))
        // The stored row itself (with its line breaks), as the glance line reads it.
        assertEquals("Read these", chatPreviewText("Read these\n@file:`Synthetic/attachments/a.pdf`\n\n--- Attached Context ---\n\n📎 @file:`Synthetic/attachments/a.pdf` (application/pdf, 6 MB)"))
        // Words the owner typed with the same marks stay.
        assertEquals("Agenda --- tomorrow at 9", chatPreviewText("Agenda --- tomorrow at 9"))
    }
    @Test fun stoppedAssistantErrorsUseAQuietMarkerAndKeepOtherMessages() {
        assertEquals("Stopped", stoppedMessageMarker("assistant", "Operation interrupted: waiting for model response (6.8s elapsed).", false))
        assertEquals("Stopped", stoppedMessageMarker("assistant", "Partial answer", true))
        assertNull(stoppedMessageMarker("user", "Operation interrupted: private detail", false))
        assertNull(stoppedMessageMarker("assistant", "The task is complete.", false))
        assertEquals("", safeHistoryMessageText("assistant", "Operation interrupted: private server detail"))
    }
    @Test fun imagePasteAcceptsImageMimeTypesOnly() {
        assertTrue(imageMimeType("image/png"))
        assertTrue(imageMimeType("IMAGE/JPEG"))
        assertFalse(imageMimeType("text/plain"))
        assertFalse(imageMimeType("application/image"))
    }
    @Test fun backgroundActivitySummaryShowsCategoriesAndStaysEmptyWhenIdle() {
        val activity = BackgroundActivitySummary(agents = 2, processes = 1)
        assertTrue(activity.active)
        assertEquals("3 running", backgroundActivityStatus(activity))
        assertFalse(BackgroundActivitySummary().active)
        assertEquals("", backgroundActivityStatus(BackgroundActivitySummary()))
        assertEquals("Can't check now", backgroundActivityStatus(BackgroundActivitySummary(available = false)))
        assertEquals("Can't check now", backgroundActivityStatus(BackgroundActivitySummary(processes = 1, available = false)))
    }
    @Test fun activeSubagentCountUsesTheCanonicalConversationRoster() {
        val session = json("subagents" to JSONArray()
            .put(json("subagent_id" to "sa-current", "status" to "running"))
            .put(json("subagent_id" to "sa-stale", "status" to "completed")))
        assertEquals(1, sessionScopedSubagentCount(session))
    }
    @Test fun mobileCommandSuggestionsOmitTerminalOnlyCommands() {
        val commands = listOf(
            json("name" to "help", "description" to "Show available commands"),
            json("name" to "redraw", "description" to "Force a full UI repaint (recovers from terminal drift)"),
            json("name" to "debug", "description" to "CLI-only command", "runs" to false),
        )
        assertEquals(listOf("help"), mobileSlashCommands(commands).map { it.getString("name") })
    }
    @Test fun branchResponseFindsNestedSessionIdentityAndMenuLabelsStayCapitalized() {
        assertEquals("branch-2", branchSessionId(json("session" to json("session_id" to "branch-2"))))
        assertEquals("", branchSessionId(json("ok" to true)))
        assertEquals("Archive", conversationMenuTitle("archive"))
    }
    @Test fun branchActionsCarryTheSelectedDurableRowIdentity() {
        val rows = listOf(json("id" to 19, "row_id" to 19, "role" to "user", "content" to "Synthetic"),
            json("id" to 20, "row_id" to 20, "role" to "assistant", "content" to "Synthetic reply"))
        val selected = Message.from(rows[0], 0, "synthetic-session")
        val through = branchMessageRequest(selected, 0, rows)
        assertEquals(19L, through.getLong("through_message_id"))
        assertEquals(1, through.getInt("keep_count"))
        assertFalse(branchMessageRequest(selected, 1, rows).has("through_message_id"))
        assertEquals(listOf("19", "20"), branchRowIds(rows).let { ids -> (0 until ids.length()).map { ids.opt(it).toString() } })
    }
    @Test fun branchProducerResultsCarryTheirResultCardAndRawDurableRole() {
        for (kind in listOf("async_delegation_complete", "process_complete")) {
            val rows = listOf(json("id" to 19, "row_id" to 19, "role" to "user", "content" to "Synthetic prompt"),
                json("id" to 20, "row_id" to 20, "role" to "user", "content" to "Internal completion envelope", "display_kind" to kind,
                    "display_metadata" to json("display_text" to "Synthetic producer result")),
                json("id" to 21, "row_id" to 21, "role" to "assistant", "content" to "Synthetic reply"))
            val selected = Message.from(rows[1], 1, "synthetic-session")
            assertEquals("assistant", selected.role)
            assertEquals("Synthetic producer result", selected.text)
            val through = branchMessageRequest(selected, 1, rows)
            assertEquals(20L, through.getLong("through_message_id"))
            assertEquals("user", through.getString("selected_role"))
            assertEquals(2, through.getInt("keep_count"))
            assertFalse(branchMessageRequest(selected, 0, rows).has("through_message_id"))
            assertFalse(branchMessageRequest(selected.copy(id = "foreign"), 1, rows).has("through_message_id"))
            assertFalse(branchMessageRequest(selected.copy(role = "user"), 1, rows).has("through_message_id"))
        }
    }
    @Test fun twoProfilesWithOneTitleAreToldApartByTheirIds() {
        val rows = listOf(json("name" to "default"), json("name" to "cypher"), json("name" to "coder"))
        assertEquals("Cypher (default)", distinctProfileTitle("default", rows, "Cypher", "default"))
        assertEquals("Cypher (cypher)", distinctProfileTitle("cypher", rows, "Cypher", "default"))
        assertEquals("Coder", distinctProfileTitle("coder", rows, "Cypher", "default"))
    }

    @Test fun profileDisplayNamesFallBackToTheUnchangedProfileId() {
        val profiles = listOf(json("name" to "default", "display_name" to "Personal"))
        assertEquals("Personal", profileDisplayName("default", profiles))
        assertEquals("Personal", profileDisplayLabel("default", profiles, loading = false))
        assertEquals("coder", profileDisplayName("coder", listOf(json("name" to "coder", "display_name" to " "))))
        assertEquals("default", profileDisplayName("default", emptyList()))
        assertEquals("Loading profile…", profileDisplayLabel("default", emptyList(), loading = true))
    }
    @Test fun successfulHistoryActionsUpdateOrRemoveTheirRowsImmediately() {
        val row = json("id" to "chat-a", "title" to "Old title", "pinned" to false, "archived" to false)
        assertEquals("New title", updatedHistoryRows(listOf(row), "chat-a", "/api/session/rename", json("title" to "New title"), json(), false, "New", profile = "default").single().getString("title"))
        assertEquals("Old title", updatedHistoryRows(listOf(row.copy().put("profile", "coder")), "chat-a", "/api/session/rename", json("title" to "New title"), json(), false, "New", profile = "default").single().getString("title"))
        assertTrue(updatedHistoryRows(listOf(row), "chat-a", "/api/session/pin", json("pinned" to true), json("pinned" to true), false, "").single().getBoolean("pinned"))
        assertTrue(updatedHistoryRows(listOf(row), "chat-a", "/api/session/archive", json("archived" to true), json("hidden" to true), false, "").isEmpty())
        assertTrue(updatedHistoryRows(listOf(row), "chat-a", "/api/session/delete", json(), json("deleted" to "chat-a"), false, "").isEmpty())
    }
    @Test fun downloadErrorsAreShortAndDoNotExposeServerDetails() {
        assertEquals("This file is larger than the 256 MB download limit.", fileDownloadError(IllegalArgumentException("This file is too large to download here.")))
        assertEquals("This file is no longer available.", fileDownloadError(dev.hermes.android.data.ApiFailure(404, "private path", plugin = false)))
        assertEquals("Couldn’t download this file. Check your connection and try again.", fileDownloadError(IllegalStateException("private path")))
    }
    @Test fun formattedCopyEscapesHtmlAndUnsafeLinksPreservingSourceSeparately() {
        val source = "<script>alert(1)</script>\n\n[click](javascript:alert(1))\n\n| A | B |\n|---|---|\n| 1 | 2 |"
        val (_, html) = formattedClipboard(source)
        assertFalse(html.contains("<script>"))
        assertFalse(html.contains("href=\"javascript:"))
        assertTrue(html.contains("<table>"))
        assertTrue(source.startsWith("<script>"))
        assertFalse(formattedClipboard("literal a | b").second.contains("<table>"))
    }

    @Test fun anUnpreparedMessageIsReadyOnItsFirstFrame() {
        val message = Message("m1", "assistant", "Immediate answer")
        val ready = preparedForDisplay(null, message, message.text, "")
        assertEquals("Immediate answer", ready.displayText)
        assertSame(ready, preparedForDisplay(ready, message, message.text, ""))
        val failure = Message("f1", "assistant", "Original", displayKind = "failed_turn")
        assertEquals("Translated", preparedForDisplay(null, failure, "Translated", "").displayText)
    }
}
