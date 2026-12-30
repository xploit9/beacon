package dev.hermes.android

import dev.hermes.android.core.json
import dev.hermes.android.core.withPromptLines
import dev.hermes.android.push.replyNotificationTitle
import dev.hermes.android.ui.chatPreviewLine
import dev.hermes.android.ui.historySearchPreview
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class Repairs120Test {
    private val module = listOf(File("."), File("app"), File("beacon-android/app"))
        .first { File(it, "src/main/assets/native-locales.json").isFile }
    private fun source(path: String) = File(module, "src/main/java/dev/hermes/android/$path.kt").readText()

    @Test fun confirmedPromptsCanReachTheBoxAfterLeaving() {
        val vm = source("BeaconViewModel")
        val control = vm.substringAfter("internal fun controlGoal(").substringBefore("private fun SlashInput.ownsComposer")
        val command = vm.substringAfter("private suspend fun executeSlash(").substringBefore("private fun restoreOpeningSlashDraft")
        assertTrue("The resume response needs a departure handoff before the visible-chat fence",
            control.substringAfter("val result = active.nativeTurnRpc").substringBefore("val control =").contains("queueSlashAfterLeaving("))
        assertTrue("The committed command can put a prompt in the box without its page",
            command.substringAfter("onCommitted =").substringBefore("onFailure =").contains("queueSlashAfterLeaving("))
    }

    @Test fun onlyTheKickoffCarriesTheGoalBadge() {
        val vm = source("BeaconViewModel")
        val control = vm.substringAfter("internal fun controlGoal(").substringBefore("private fun SlashInput.ownsComposer")
        val typed = vm.substringAfter("private suspend fun executeSlash(").substringBefore("private fun restoreOpeningSlashDraft")
        assertFalse("The goal bar resumes a standing goal", control.contains("sentAsGoal = true"))
        assertTrue("Typed goal controls keep the continuation unmarked", typed.contains("sentAsGoal = newGoal"))
        assertTrue(typed.contains("val newGoal = commandName == \"goal\" && !keepGoalExtras"))
    }

    @Test fun confirmedGoalChangesRetireEarlierKickoffsInTheOwningBox() {
        val vm = source("BeaconViewModel")
        val control = vm.substringAfter("internal fun controlGoal(").substringBefore("private fun SlashInput.ownsComposer")
        val typed = vm.substringAfter("private suspend fun executeSlash(").substringBefore("private fun restoreOpeningSlashDraft")
        assertTrue("Clear from the bar is handled before checking the visible chat",
            control.substringAfter("val result = active.nativeTurnRpc").substringBefore("if (!request.current())").contains("retireGoalKickoffs("))
        assertTrue("Typed clear and replacement retire before dispatching the command's next turn",
            typed.substringAfter("onCommitted =").substringBefore("onFailure =").contains("retireGoalKickoffs("))
    }

    @Test fun serverCommandUsesTheTypedAlias() {
        val command = source("BeaconViewModel").substringAfter("private suspend fun executeSlash(").substringBefore("private fun restoreOpeningSlashDraft")
        assertFalse("The command payload must preserve ctx as typed", command.contains("\"name\" to commandName"))
        assertTrue(command.contains("val wireName = if (commandName == \"fast\") commandName else typedName"))
    }

    @Test fun clearUsesTheTapAndAFenceBeforeAnyKickoffHandoff() {
        val vm = source("BeaconViewModel")
        val retire = vm.substringAfter("private suspend fun retireGoalKickoffs(").substringBefore("private fun SlashInput.ownsComposer")
        assertFalse("Receipt wall time cannot bound retirement", retire.contains("System.currentTimeMillis()"))
        assertTrue("Confirming a mutation records its tap before the box write",
            retire.indexOf("confirmedGoalTaps[scope] = tappedAt") in 0 until retire.indexOf("draftWriteLock.withLock"))
        val typed = vm.substringAfter("private suspend fun executeSlash(").substringBefore("private fun restoreOpeningSlashDraft")
        assertTrue("An older command is checked before the resolved prompt is handed off",
            typed.indexOf("goalTapSuperseded(scope, tappedAt)") in 0 until typed.indexOf("queueSlashAfterLeaving("))
    }

    @Test fun projectedAutomaticPreviewsUseTheLanguageOfTheHistoryRow() {
        val translate: (String) -> String = {
            when (it) {
                "Goal continued" -> "Objectif repris"
                "Loop · run {0}" -> "Boucle · passage {0}"
                "Heartbeat" -> "Battement"
                else -> it
            }
        }
        for ((wire, translated, literal) in listOf(
            Triple("[Continuing toward your standing goal]", "Objectif repris", "Goal continued"),
            Triple("[/loop wakeup #3, every 5m]", "Boucle · passage 3", "Loop · run 3"),
            Triple("[Heartbeat — recurring instruction, fires every 1h] water", "Battement", "Heartbeat"),
        )) {
            val row = json("title" to "Notes", "preview" to wire).withPromptLines()
            assertEquals(translated, chatPreviewLine(row, null, translate = translate))
            assertEquals(translated, historySearchPreview(row.put("snippet", wire), "goal", "", translate))
            assertEquals(translated, replyNotificationTitle(json(), wire, "", translate = translate))
            val human = json("title" to "Notes", "preview" to literal).withPromptLines()
            assertEquals(literal, chatPreviewLine(human, null, translate = translate))
            assertEquals(literal, replyNotificationTitle(json(), literal, "", translate = translate))
        }
    }

    @Test fun keptAnswerExplainsTheAccountMismatchBeforeReadingWords() {
        val tap = source("BeaconActivity").substringAfter("pendingAnswer?.let { (source, event) ->")
            .substringBefore("words?.let { answer")
        assertTrue("The wrong account should see the existing notification line",
            tap.substringBefore("keptClarificationText").contains("Sign in to the account this notification is for."))
    }

    @Test fun noUnusedBubbleIntentLocals() {
        val create = source("push/ChatBubbleActivity").substringAfter("override fun onCreate(").substringBefore("override fun on")
        assertFalse(create.contains("val source = intent.getStringExtra(\"push_source\")"))
        assertFalse(create.contains("val event = intent.getStringExtra(\"push_event\")"))
    }

    @Test fun rollbackSectionDoesNotKeepASecondRenameFlag() {
        val section = source("ui/RollbackDiff").substringAfter("data class RollbackSection(").substringBefore(")")
        assertFalse(section.contains("val renamed: Boolean"))
    }

    @Test fun profileSwitchKeepsOnlyTheSettlementItUses() {
        assertFalse(source("BeaconViewModel").contains("provisionalSwitchGeneration"))
    }

    @Test fun aFailedAlignmentChecksTheChatAfterOpeningTheCache() {
        val failure = source("BeaconViewModel").substringAfter("private suspend fun failReasoningAlignment(")
            .substringBefore("private suspend fun publishUnknownReasoning(")
        assertTrue("Cache opening can suspend before the failure is rendered",
            failure.substringAfter("screens.open(active.scope)").substringBefore("screens.set(").contains("!current()"))
    }
}
