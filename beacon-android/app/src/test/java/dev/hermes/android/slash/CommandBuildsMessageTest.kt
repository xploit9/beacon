package dev.hermes.android.slash

import dev.hermes.android.core.json
import dev.hermes.android.ui.commandBuildsMessage
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Which typed commands Hermes only builds a message for, so a phone may run them while a reply runs and carry the composer's files into
 * the turn they become (tui_gateway/methods_tools.py: `_prompt_builtin` for /learn, /plan, /init; `_cmd_queue`; `_cmd_goal`) and which of
 * them are a skill or bundle (its catalog row carries `skill`). Everything else changes the running chat — /undo rewinds history before it
 * answers `prefill` (methods_tools.py:842-874), /retry rewinds (methods_tools.py:734-759), /compress rewrites the context — so it keeps
 * today's wait.
 */
class CommandBuildsMessageTest {
    private fun builtIn(name: String) = json("name" to name, "description" to "a built-in")
    private fun own(name: String, skill: Boolean = false) = json("name" to name, "description" to "the owner's", "own" to true).apply { if (skill) put("skill", true) }
    private val catalog = listOf(builtIn("help"), builtIn("plan"), builtIn("learn"), builtIn("init"), builtIn("goal"), builtIn("queue"),
        builtIn("undo"), builtIn("compress"), builtIn("retry"), own("standup"), own("work", skill = true))

    @Test fun hermesPromptBuildersAndTheQueueAndGoalAreMessages() {
        for (name in listOf("plan", "learn", "init", "queue", "goal", "/plan", "PLAN")) assertTrue(name, commandBuildsMessage(name, catalog))
    }

    @Test fun skillsAndBundlesAreMessages() {
        assertTrue(commandBuildsMessage("work", catalog))
        assertTrue(commandBuildsMessage("/work", catalog))
    }

    @Test fun aCommandThatChangesTheRunningChatKeepsItsWait() {
        for (name in listOf("undo", "compress", "retry", "help", "model")) assertFalse(name, commandBuildsMessage(name, catalog))
    }

    /** A quick command is the owner's too, but Hermes runs it as a shell command or an alias, not as a message: never let it past the wait. */
    @Test fun theOwnersQuickCommandIsNotAMessage() {
        assertFalse(commandBuildsMessage("standup", catalog))
    }

    /** Nothing is guessed from an unknown name or a catalog that has not loaded: the command keeps today's wait. */
    @Test fun anUnknownCommandIsNotAMessage() {
        assertFalse(commandBuildsMessage("", catalog))
        assertFalse(commandBuildsMessage("plan", emptyList()))
        assertFalse(commandBuildsMessage("plan", listOf(json("name" to "plans", "description" to "not it"))))
    }
}
