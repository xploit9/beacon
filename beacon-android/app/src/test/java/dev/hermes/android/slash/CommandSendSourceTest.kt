package dev.hermes.android.slash

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The wiring a command's message depends on, which no pure rule can show: `runSlashCommand` hands Hermes' `send` / `skill` body to the chat's
 * own Send (with the composer's files, queued behind a running reply) instead of showing it as a notice, and the composer stops offering
 * "Run command" for a command that is really a message. Proven end to end on the device by
 * `BusyTurnSendUiTest.aPlanCommandGoesOutAsItsOwnTurnOrWaitsInTheBoxWithItsPhoto`; this pins the lines in between, as
 * `S1SendNeverSilentTest` does for the box's Send.
 */
class CommandSendSourceTest {
    private val module: File = requireNotNull(listOf(".", "app", "beacon-android/app").map(::File).firstOrNull { File(it, "src/main/assets/native-locales.json").isFile })
    private val viewModel: String = File(module, "src/main/java/dev/hermes/android/BeaconViewModel.kt").readText().replace("\r\n", "\n")
    private val chatScreen: String = File(module, "src/main/java/dev/hermes/android/ui/ChatScreen.kt").readText().replace("\r\n", "\n")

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
        assertFalse("Hermes' message is sent, not printed", run.contains("notice(result.string(\"display\", result.string(\"notice\""))
        assertTrue("the built message takes the chat's own Send with the captured files",
            run.contains("send(queued = null, wire = \"\", slash = input.copy(words = input.words.copy(text = dispatch.display, wire = dispatch.message)))"))
        assertTrue("Hermes' own line shows beside it", run.contains("if (dispatch.notice.isNotBlank()) notice(dispatch.notice)"))
        assertTrue("a prefill fills the unchanged composer", run.contains("if (input.current() && dispatch.text.isNotBlank()) composer(TextFieldValue(dispatch.text))"))
        val action = body(viewModel, "\n    fun action(", "\n    private fun pickerAdmission(")
        val resolve = action.indexOf("result = c.call(path, method = method, data = body.copy().put(\"name\", effectiveCommand).put(\"argument\", argument))")
        assertTrue("an alias runs its resolved target before publishing the single final result",
            resolve in 0 until action.indexOf("onSuccess?.invoke(c, result)") && action.contains("visited.add(effectiveCommand)"))
    }

    /** A command that only builds a message never refuses on files or on a running reply; one that changes this chat still does. */
    @Test fun onlyACommandThatChangesThisChatWaitsForTheReply() {
        assertTrue("the wait is asked of the command itself", run.contains("val buildsMessage = commandBuildsMessage("))
        assertTrue("the message path asks Send's own refusal instead", run.contains("sendRefusal() ?: if (readOnly)"))
        assertTrue("and leaves the files for the turn", run.indexOf("val buildsMessage") < run.indexOf("_attachments.value.isNotEmpty()"))
        assertTrue("files on a command that sends no turn say so plainly, in Send's own words",
            run.contains("} else if (_attachments.value.isNotEmpty()) { notice(\"Finish or remove attachments before sending\")"))
        assertTrue("the old early wait is behind that branch", run.contains("} else if (_chat.value.raw.length() == 0 || _chat.value.streamId.isNotBlank()"))
    }

    /** With files staged and a reply running, a command's message waits in the box like a typed one, and never becomes a text-only steer. */
    @Test fun aCommandsMessageWaitsInTheBoxAndNeverSteers() {
        assertTrue("the queued row keeps the message and its captured input", send.contains("submitBusy(null, d.wire, steer = false, slash = slash)"))
        assertTrue("a command's words are never a steer", send.contains("d.wire.isNotBlank() || action == \"queue\""))
        assertTrue("the row it waits as carries it too", viewModel.contains("wire = wire)"))
    }

    /** A command that is really a message must read as one: no "Run command" chip and no "Check the command, then run it" under it. */
    @Test fun aMessageCommandDoesNotReadAsARunCommand() {
        assertTrue("the composer asks whether the command is a message", chatScreen.contains("commandBuildsMessage(commandName.orEmpty()"))
        assertTrue("and its command list, chip and hint follow that", chatScreen.contains("startsWith(\"/\") && !(buildsMessage && draft.text.contains(' '))"))
        assertTrue(chatScreen.contains("else if (showCommands) \"Run command\""))
    }
}
