package dev.hermes.android.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 433, owner 15 Dec 2026: "Remove this and other useless ui ux". A tap is the decision — a confirmation of a reversible,
 * already-chosen action or a line that only repeats what the screen now shows goes, and every real confirmation, Undo notice,
 * error and refusal stays.
 *
 * One test per removed dialog or notice, showing the action still applies, plus the scan that no code waits on words nothing
 * says any more. The screens are Compose; what a tap calls is read from the source, which is where the click handler lives.
 */
class TapIsTheDecisionTest {
    private val module = requireNotNull(listOf(".", "app", "beacon-android/app").map { File(it) }.firstOrNull {
        File(it, "src/main/assets/native-locales.json").isFile
    }) { "Run this check from the Beacon app, Android project or repository root." }
    private val source = File(module, "src/main/java/dev/hermes/android")
    private fun file(path: String) = File(source, path).readText().replace("\r\n", "\n")
    private val everything = source.walkTopDown().filter { it.isFile && it.extension == "kt" }.associate { it.name to it.readText().replace("\r\n", "\n") }

    @Test fun theCheckInSwitchActsAtTheTap() {
        val settings = file("ui/BeaconSettings.kt")
        val switch = settings.substringAfter("fun setCheckups(on: Boolean)").substringBefore("\n    }")
        assertTrue("turning it on runs the plugin's own install", "CHECKUP_ACTIONS_PATH" in switch && CHECKUP_ACTIONS_PATH == "/api/plugins/beacon/mobile/tasks/checkups")
        assertTrue("a paused task is resumed", "/api/crons/resume" in switch)
        assertTrue("and off deletes the task", "/api/crons/delete" in switch)
        assertFalse("no question stands between the switch and the action", "openForm" in switch)
        assertFalse("and no words are left for a dialog that is gone", "Turn off check-in calls?" in settings)
    }

    @Test fun aChatLeavesAProjectAndAFolderUnlinksAtTheTap() {
        val projects = file("ui/NativeProjects.kt")
        val detach = projects.substringAfter("fun detach(row: JSONObject)").substringBefore("\n    }")
        assertTrue("the chat is removed through the same action the Undo needs", "removeChatFromProject(vm, id, from, removedFrom)" in detach)
        assertFalse("no question in front of it", "openForm" in detach)
        val unlink = projects.substringAfter("onUnlink = {").substringBefore("})")
        assertTrue("an unlinked folder is not a deleted one", "/api/projects/folders/remove" in unlink)
        assertFalse("so nothing is asked first", "ActionForm" in unlink)
        assertFalse("and the questions are gone from the file", "Unlink folder?" in projects)
    }

    @Test fun readyMovesAtTheTapAndDoneKeepsItsResult() {
        val kanban = file("ui/KanbanScreen.kt")
        assertTrue("Ready is an ordinary move now", "target == \"running\" || from == \"running\" -> KanbanDropOutcome.RefuseRunning" in kanban)
        assertTrue("Done is the only move that asks first", "target == \"done\" -> KanbanDropOutcome.Confirm" in kanban)
        assertTrue("Done still asks for the result", "kanban-completion-result" in kanban)
        assertTrue("and a refusal stays on the card", "kanban-move-error:\${card.id}" in kanban)
        assertFalse("the old Ready/Running confirmation is gone", "A bot is working on this task. Change it anyway?" in kanban)
        assertTrue("deleting a task keeps its confirmation", "\"delete\" -> {}" in kanban)
    }

    @Test fun addingThePluginInstallsItAtTheTap() {
        val components = file("ui/Components.kt")
        assertTrue("the card's button installs", "else install.install()" in components)
        assertFalse("with no question in between", "missing-plugin-confirm" in components)
        assertFalse("and no state is left waiting for one", "confirming" in components)
        assertTrue("the card still says what it does", "uiText(\"Add Beacon to Hermes\")" in components)
    }

    @Test fun theVersionCheckRunsWithoutItsOwnQuestion() {
        val preferences = file("ui/NativePhonePreferences.kt")
        assertTrue("tapping the check checks", "onReviewUnknown = { vm.phoneSettings.clearReviewedUpdate() }" in preferences)
        assertFalse("no dialog repeats the tap", "Check Hermes before retrying" in preferences)
        assertTrue("and the real update question stays", "Update Hermes on your computer?" in preferences)
    }

    @Test fun aRowChangesWithoutSayingSavedAndArchiveKeepsItsUndo() {
        val model = file("BeaconViewModel.kt")
        assertTrue("a row action says nothing by default", "done: String = \"\"," in model)
        assertTrue("and only words a caller passes reach the screen", "if (done.isNotBlank()) notice(done)" in model)
        assertTrue("Archive and unarchive name themselves for Undo", "if (body.optBoolean(\"archived\")) \"Archived\" else \"Unarchived\"" in model)
        assertFalse("no pending line is said before a row action", "notice(conversationPendingLabel(path))" in model)
        val menu = file("ui/ConversationMenu.kt")
        assertFalse("the pin no longer narrates itself", "Unpinned" in menu)
        assertFalse("nor a rename", "\"Renamed\"" in menu)
        assertTrue("archiving and unarchiving still do", "if (archived) \"Unarchived\" else \"Archived\"" in menu)
    }

    @Test fun aFormSubmitNoLongerSaysSaved() {
        val model = file("BeaconViewModel.kt")
        assertTrue("the default notice is nothing", "successNotice: String = \"\"," in model)
        assertFalse("and no form path picks a word", "\"/api/projects/create\" -> \"Project created\"" in model)
        assertFalse("nothing says a file was created", "File created" in model)
    }

    @Test fun theCopyLineIsOnlyForAndroidBefore13() {
        assertTrue("one gate decides it", "internal fun copyNoticeNeeded(): Boolean = android.os.Build.VERSION.SDK_INT < 33" in file("ui/MessageActions.kt"))
        assertTrue("the message copy obeys it", "if (copyNoticeNeeded()) vm.notice" in file("ui/MessageActions.kt"))
        assertEquals("both rich copies obey it", 2, Regex("if \\(copyNoticeNeeded\\(\\)\\) vm\\?\\.notice\\(copied\\)").findAll(file("ui/RichContent.kt")).count())
    }

    @Test fun noCheckWaitsForWordsNothingSaysAnyMore() {
        // The scan the item asks for: a comparison against a line this change removed can never be true again.
        val removed = listOf("Project created", "Project updated", "Project removed", "Chat moved to project", "Folder unlinked",
            "File created", "Branching…", "Updating archive…", "Renaming…", "Saved for new chats", "File uploaded", "File saved",
            "Secure input sent. Waiting for Hermes.", "Profile created", "Profile deleted", "Role saved", "Saving skill…",
            "Approvals skipped for this chat", "Approvals back on for this chat", "Profile approvals updated", "Rule added.",
            "Check Hermes before retrying", "Check current version", "Renamed", "Deleted", "Task added",
            "Task deleted", "Moved to {0}", "Keep waiting", "Unlink folder?", "Remove chat from project?")
        val waiting = everything.flatMap { (name, text) ->
            removed.filter { word -> Regex("""(?:==|!=|contains|startsWith|endsWith|equals)\(\s*"${Regex.escape(word)}"""").containsMatchIn(text) }
                .map { word -> "$name waits for \"$word\"" }
        }
        assertTrue("These still compare against a line that is gone:\n" + waiting.joinToString("\n"), waiting.isEmpty())
    }

    @Test fun theWordsAreGoneFromEveryCatalog() {
        val catalog = File(module, "src/main/assets/native-locales.json").readText()
        val gone = listOf("Project created", "Folder unlinked", "Saved for new chats", "Rule added.", "Check current version",
            "Unlink folder?", "Task deleted", "Task added", "Approvals skipped for this chat",
            "Branched into a new chat", "Switch voice?", "Camera and screen need another voice.")
        val leftovers = gone.filter { catalog.contains("\"${it.lowercase()}\"") }
        assertTrue("These removed lines are still in a locale catalog: $leftovers", leftovers.isEmpty())
    }

    // Row 433 (batch 3): the remaining redundant dialogs and notices in the worker's owned files.

    @Test fun branchingAndPinActAtTheTapWithoutNotices() {
        val screen = file("ui/ChatScreen.kt")
        assertFalse("no Branched notice after branching", "Branched into a new chat" in screen)
        val pin = screen.substringAfter("\"Pin\" ->").substringBefore("\n")
        assertTrue("pin still acts", "/api/session/pin" in pin)
        assertFalse("pin no longer narrates Pinned/Unpinned", "\"Pinned\"" in pin || "\"Unpinned\"" in pin)
    }

    @Test fun tryAgainReplacesAtTheTapAndEditKeepsItsField() {
        val screen = file("ui/ChatScreen.kt")
        // Try again (another chat's reply) calls replaceSavedTurn directly; only the owner's own Edit opens the dialog.
        val tryAgain = screen.substringAfter("\"message-try-again:")
        assertTrue("try again replaces at the tap", "replaceSavedTurn" in tryAgain.substringBefore("message-edit:"))
        assertTrue("edit still opens the text field", "message-replacement-text" in screen)
        assertTrue("the replace dialog remains for editing", "ReplaceSavedTurnDialog" in screen)
    }

    @Test fun switchingVoiceForVisionActsAtTheTap() {
        val screen = file("ui/ChatScreen.kt") + file("BeaconActivity.kt")
        assertFalse("no Switch voice? dialog", "Switch voice?" in screen)
        assertFalse("no confirm-vision state", "confirmVision" in screen)
        assertTrue("the switch still happens", "switchCallForVision" in screen)
    }

    @Test fun stoppingIsNotNarrated() {
        val model = file("BeaconViewModel.kt")
        assertFalse("cancel no longer says Stopping", "notice(\"Stopping…\")" in model)
        assertFalse("the stopping-notice clearer is gone", "stoppingNoticeAfterEvent" in model)
        val screen = file("ui/ChatScreen.kt")
        assertFalse("no LaunchedEffect clears a Stopping notice", "ui.notice == \"Stopping…\"" in screen)
        // The scheduled-stop words stay: they name a real future event, not a narration of the tap.
        assertTrue("scheduled stop keeps its countdown", "Stopping in {0}" in screen)
    }

    @Test fun conversationIdCopySharesTheMessageCopyGate() {
        val screen = file("ui/ChatScreen.kt")
        val copyId = screen.substringAfter("Copy conversation ID")
        // The gate must appear in the same DropdownMenuItem block, before the next menu entry.
        val block = copyId.substringBefore("leadingIcon")
        assertTrue("the debug copy obeys the same SDK gate", "copyNoticeNeeded()" in block)
    }
}
