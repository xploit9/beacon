package dev.hermes.android.slash

import dev.hermes.android.data.restoreUnsent
import dev.hermes.android.core.Draft
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The wiring a command's message depends on, which no pure rule can show: `runSlashCommand` hands Hermes' `send` / `skill` body to the chat's
 * own Send (with the composer's files, queued behind a running reply) instead of showing it as a notice, and the composer stops offering
 * "Run command" for a command that is really a message. Proven end to end on the device by
 * `BusyTurnSendUiTest.aPlanCommandGoesOutWhenIdleAndKeepsItsPhotoWhenBusy`; this pins the lines in between, as
 * `S1SendNeverSilentTest` does for the box's Send.
 */
class CommandSendSourceTest {
    private val module: File = requireNotNull(listOf(".", "app", "beacon-android/app").map(::File).firstOrNull { File(it, "src/main/assets/native-locales.json").isFile })
    private val viewModel: String = File(module, "src/main/java/dev/hermes/android/BeaconViewModel.kt").readText().replace("\r\n", "\n")
    private val chatScreen: String = File(module, "src/main/java/dev/hermes/android/ui/ChatScreen.kt").readText().replace("\r\n", "\n")
    private val presentation: String = File(module, "src/main/java/dev/hermes/android/ui/UsabilityPresentation.kt").readText()

    private fun body(source: String, signature: String, next: String): String {
        val start = source.indexOf(signature)
        assertTrue("$signature is in the source", start >= 0)
        val end = source.indexOf(next, start + signature.length)
        assertTrue("$signature ends before $next", end > start)
        return source.substring(start, end)
    }

    private val run = body(viewModel, "\n    fun runSlashCommand(", "\n    fun storeData(")
    private val send = body(viewModel, "\n    fun send(queued: QueuedMessage? = null", "\n    private suspend fun queueOffline(")

    /** The owner's 8 Dec screenshot: `/plan Check these documents …` was answered "Check the command, then run it" and never reached the agent. */
    @Test fun aSendOrSkillAnswerIsNeverJustANotice() {
        assertTrue("Send takes the command before the remote call", run.indexOf("send(queued = null") in 0 until run.indexOf("action("))
        assertFalse("Hermes' message is sent, not printed", run.contains("notice(result.string(\"display\", result.string(\"notice\""))
        assertTrue("the built message takes the chat's own Send with the captured files and goal token",
            run.contains("input.words = input.words.copy(text = shown, wire = dispatch.message,") &&
                run.contains("attachments = if (keepGoalExtras) emptyList() else words.attachments,") &&
                run.contains("sentAsGoal = newGoal, goalResume = dispatch.goalResume") &&
                send.contains("val command = buildCommand(scope, words)") && send.contains("openingRecord?.copy(draft = d) ?: PendingSend.create(scope, d, queued)"))
        assertTrue("ordinary commands keep Hermes' display text and notice, and a goal is told by its bar alone",
            run.contains("if (goalEdit) input.typed else dispatch.display") &&
                run.contains("if (!goalEdit && commandName !in CONTROL_COMMANDS && dispatch.notice.isNotBlank()) notice(dispatch.notice)"))
        assertTrue("a prefill fills the unchanged composer", run.contains("if (!buildsMessage && input.current() && dispatch.text.isNotBlank()) composer(TextFieldValue(dispatch.text))"))
        val action = body(viewModel, "\n    fun action(", "\n    private fun pickerAdmission(")
        val resolve = action.indexOf("result = c.call(path, method = method, data = body.copy().put(\"name\", effectiveCommand).put(\"argument\", argument))")
        assertTrue("an alias runs its resolved target before publishing the single final result",
            resolve in 0 until action.indexOf("onSuccess?.invoke(c, result)") && action.contains("visited.add(effectiveCommand)"))
    }

    @Test fun theCommandsHermesRefusesDuringAReplyNeverReachDispatch() {
        val execution = run.substringAfter("private suspend fun executeSlash(")
        assertTrue("the known busy refusal happens before dispatch",
            execution.indexOf("commandRefusedWhileBusy(commandName, argument)") in 0 until execution.indexOf("action("))
        assertTrue("the message path asks Send's own refusal instead", run.contains("sendRefusal() ?: if (readOnly)"))
        assertTrue("only the no-turn branch rejects attachments; ordinary slash turns keep their files",
            run.indexOf("if (buildsMessage || commandName in CONTROL_COMMANDS)") in 0 until
                run.indexOf("} else if (_attachments.value.isNotEmpty()) { notice(\"Finish or remove attachments before sending\")"))
        assertTrue("the early wait still checks loading, read-only and unresolved sends",
            run.contains("} else if ((_chat.value.raw.length() == 0 && !resumeGlobalPause) || readOnly || !resumeGlobalPause &&") &&
                run.contains("_chat.value.streamId.isNotBlank() || _chat.value.uncertain.isNotBlank()"))
    }

    @Test fun goalControlRunsBesideTheReplyWithoutAnOpeningBubble() {
        assertTrue(run.contains("commandBuildsMessage(commandName, rows, argument)"))
        assertTrue(run.contains("if (buildsMessage || commandName in CONTROL_COMMANDS)"))
    }

    @Test fun anUnknownSlashNameWaitsWhenTheCatalogueDidNotAnswerForThisChat() {
        val submit = body(chatScreen, "val submit: () -> Unit = submit@", "var attachMenuScope")
        assertTrue("Keep the typed invocation until the right list arrives",
            submit.indexOf("!catalogAnswersChat") in 0 until submit.indexOf("else vm.send()"))
    }

    @Test fun aGoalControlKeepsTheQuotedTextAndDoesNotQueueItsPhoto() {
        assertTrue("The directive uses only the control's own words", run.contains("is SlashDispatch.Send -> if (keepGoalExtras) resolved else resolved.copy"))
        assertTrue("The next turn owns no attachments on this path", run.contains("attachments = if (keepGoalExtras) emptyList() else words.attachments"))
        val handoff = body(viewModel, "private fun SlashInput.afterHandoff(", "private fun releaseSlashFiles(")
        assertTrue("Goal controls keep the original attachments and quote",
            handoff.contains("text = keepQuote ?:") && handoff.contains("attachments = if (keepQuote == null) emptyList() else draft.attachments"))
        assertTrue("An edited goal control stays while an appended suffix stays beside its quote",
            handoff.contains("!draft.text.startsWith(typed)) return draft") &&
                handoff.contains("text = quote + draft.text.substring(typed.length)"))
        assertTrue("Direct and queued sends use the same draft handoff",
            send.contains("slash.afterSend(input, closed || open && slash.current()") &&
                viewModel.contains("slash.afterSend(box, closed || shown && slash.current()"))
    }

    @Test fun anEditedDraftIsNoLongerOwnedByTheCommandWhenItLeavesThePage() {
        val checkpoint = body(viewModel, "\n    private fun checkpoint()", "\n    suspend fun checkpointNow()")
        val settlement = body(viewModel, "\n    private suspend fun settleSlashReport(", "\n    fun storeData(")
        assertTrue("An edit revokes the active receipt's draft ownership", checkpoint.contains("rememberSlashDraftEdits(scope)"))
        assertTrue("The command passes its edit and account guards to shared settlement",
            settlement.contains("settleAcceptedDraft(scope, quote, currentAccount, { !input.edited })"))
        assertTrue("A late receipt rechecks ownership after reading the draft",
            settlement.indexOf("if (!allowed() || !matches(current))") in 0 until settlement.indexOf("composer(value)"))
    }

    @Test fun pauseMayEngageDuringAReplyWithoutRelaxingTheOtherWaits() {
        assertTrue("Engage Pause can pass the streaming-only block", run.contains("commandName != \"pause\" && _chat.value.streamId.isNotBlank()"))
    }

    @Test fun commandFallbackUsesTheNamesAndSharesTheWhitespacePattern() {
        assertFalse("The description regex had no matching name", presentation.contains("terminalOnlyCommand"))
        assertTrue("Command descriptions and History share the normalization pattern", presentation.contains("HistoryWhitespace.replace(text, \" \")"))
    }

    @Test fun aSkillReportRestoresTheDraftAndAnOrdinaryReportSettlesIt() {
        val report = run.substringAfter("is SlashDispatch.Report ->").substringBefore("execution.join()")
        assertTrue(report.contains("val unsent = buildsMessage\n"))
        assertTrue(report.indexOf("restoreOpeningSlashDraft(") in 0 until report.indexOf("if (unsent || result.optBoolean(\"error\")) return@action"))
        assertTrue(run.contains("settleSlashReport(scope, input, quotePrefix)"))
    }

    @Test fun aCommandsMessageWaitsInTheBoxAndNeverSteers() {
        assertTrue("the queued row keeps the message and its captured input", send.contains("submitBusy(null, d.wire, steer = false, slash = slash, sendIfHeld = true)"))
        assertTrue("a command's words are never a steer", send.contains("d.wire.isNotBlank() || action == \"queue\""))
        assertTrue("the row it waits as carries the wire words and goal intent",
            viewModel.contains("wire = wire, sentAsGoal = before.sentAsGoal, goalResume = before.goalResume)"))
    }

    /** A command that is really a message must read as one: no "Run command" chip and no "Check the command, then run it" under it. */
    @Test fun aMessageCommandDoesNotReadAsARunCommand() {
        assertTrue("the composer asks whether the command is a message", chatScreen.contains("commandBuildsMessage(commandName.orEmpty()"))
        assertTrue("and its command list, chip and hint follow that", chatScreen.contains("startsWith(\"/\") && !(buildsMessage && visibleText.any(Char::isWhitespace))"))
        assertTrue(chatScreen.contains("explicitQueue || commandQueues -> \"Queue\""))
    }

    @Test fun theTranscriptObservesGoalCompletionOutsideTheRowLambda() {
        val rows = body(chatScreen, "items(drawnRows,", "if (message.displayKind == \"learning\")")
        assertFalse("each assistant row must not inspect the entire streaming chat", rows.contains("observed.value.plan"))
        assertTrue("rows still place completion on the matching message", rows.contains("val goalCompletion") && rows.contains("message.id"))
    }

    @Test fun goalRequestsReleaseTheirScopeEvenAfterNavigation() {
        val control = body(viewModel, "\n    internal fun controlGoal(", "\n    private fun SlashInput.current(")
        assertFalse("control cleanup must not require the old selection", control.substringAfter("finally {").contains("request.current()"))
        val completion = run.substringAfter("currentCoroutineContext()[Job]?.invokeOnCompletion {")
        assertTrue("edit cleanup always releases its request scope",
            completion.substringBefore("sentFromPrivate()").contains("if (goalEdit) finishGoalRequest(scope)"))
    }

    @Test fun beaconOffRestoresTheGoalEditAlongWithItsWords() {
        val returnWords = body(viewModel, "\n    private suspend fun returnUnsentWords(", "\n    private suspend fun queueOffline(")
        assertTrue("a Goal Edit captures the draft it displaced before handing off its words",
            run.contains("goalEdit = words.goalEdit.takeIf { goalEdit }"))
        assertTrue("Beacon-off restores the Goal chip next to the returned words", returnWords.contains("if (back) current.restoreUnsent(words)") &&
            Draft().restoreUnsent(Draft("words", goalEdit = Draft.GoalEdit("before", 0, 6))).goalEdit?.text == "before")
    }
}
