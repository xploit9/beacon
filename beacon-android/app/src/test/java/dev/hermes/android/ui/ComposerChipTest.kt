package dev.hermes.android.ui

import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import dev.hermes.android.Message
import dev.hermes.android.core.Scope
import dev.hermes.android.core.json
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Rows 446 and 312: a picked command is a chip over its own words, the + panel filters as they type, and a one-turn mode says so. */
class ComposerChipTest {
    private val commands = listOf(json("name" to "usage", "description" to "Show usage"), json("name" to "model", "description" to "Change model"))

    @Test fun aPickedCommandShowsOnlyItsWordsAndKeepsThemInTheDraft() {
        val draft = TextFieldValue("/model fast", TextRange(11), TextRange(7, 11))
        val shown = withoutCommand(draft, "/model")
        assertEquals(TextFieldValue("fast", TextRange(4), TextRange(0, 4)), shown)
        assertEquals(draft, withCommand(shown, "/model"))
        assertEquals("a typed command stays as typed", draft, withoutCommand(draft, null))
    }

    @Test fun aCommandBeingTypedStaysItsWordsUntilTheBoxIsLeftOrItWasPicked() {
        assertEquals("a picked command is a chip while its words are typed", "/model", composerChipCommand("model", "/model fast", "/model", typing = true))
        assertNull("a typed command keeps its words", composerChipCommand("model", "/model fast", null, typing = true))
        assertNull("another command's chip does not stand over it", composerChipCommand("model", "/model fast", "/usage", typing = true))
        assertEquals("the box left alone reads its chip from the draft", "/model", composerChipCommand("model", "/model fast", null, typing = false))
        assertNull("no space yet, no command", composerChipCommand(null, "/mode", null, typing = false))
        assertNull("a word that only starts like the command", composerChipCommand(null, "/modelled", null, typing = false))
    }

    @Test fun theBoxIsOpenedFreshByAnotherChatsDraftAndNotByANewChatsId() {
        val chatA = Scope("https://beacon.example", "owner", "default", "chat-a")
        val chatB = chatA.session("chat-b")
        assertTrue("another chat's draft hands the box over", boxReopened(chatA, chatB))
        assertTrue("a page New chat leaves is a box of its own", boxReopened(chatA, null))
        assertFalse("the id this page's own create brings changes nothing", boxReopened(null, chatB))
        assertFalse("the same chat, drawn again, keeps the words it holds", boxReopened(chatA, chatA))
        assertFalse("a page with no chat yet is not re-opened", boxReopened(null, null))
    }

    @Test fun wordsTypedUnderThePlusPanelFilterItUntilTheyNameNothing() {
        assertEquals("", plusPanelQuery(commands, "Book a table", "Book a table"))
        assertEquals("usa", plusPanelQuery(commands, "Book a table", "Book a table usa"))
        assertNull("ordinary words close the panel", plusPanelQuery(commands, "Book a table", "Book a table for two"))
        assertNull("a slash hands over to the slash list", plusPanelQuery(commands, "", "/"))
        assertNull("editing the earlier words closes it", plusPanelQuery(commands, "Book a table", "Book a"))
        assertNull("typing over a picked command is its own words", plusPanelQuery(commands, "/model ", "/model usa"))
    }

    @Test fun thePlusPanelOnlyNeedsTheFirstMatchToStayOpen() {
        var reads = 0
        val catalog = object : AbstractList<JSONObject>() {
            override val size = commands.size
            override fun get(index: Int) = commands[index].also { reads++ }
        }
        assertEquals("sho", plusPanelQuery(catalog, "", "sho"))
        assertEquals(1, reads)
    }

    @Test fun aPickOnTheCommandsPageReplacesOnlyAKnownCommandAtTheStart() {
        fun kept(text: String) = wordsKeptForPick(commands, text, "usage")
        assertEquals("/home/me is full, clean it", kept("/home/me is full, clean it"))
        assertEquals("a text without a space", "/etc/hosts", kept("/etc/hosts"))
        assertEquals("/etc/hosts\nclean it", kept("/etc/hosts\nclean it"))
        assertEquals("a slash word that did not search for this command", "/mod", kept("/mod"))
        assertEquals("Make a list", kept("Make a list"))
        assertEquals("fast", kept("/model fast"))
        assertEquals("", kept("/Model"))
        assertEquals("the search for the picked command", "", kept("/us"))
        assertEquals("", kept("/"))
    }

    @Test fun aOneTurnModeIsNamedFromTheCommand() {
        assertEquals("Planning · changes nothing", oneTurnMode("/plan check these"))
        assertEquals("Asking several models", oneTurnMode("/moa which is better"))
        assertNull(oneTurnMode("Plan the week"))
        assertNull(oneTurnMode("/planner"))
        assertNull(oneTurnMode(""))
        inEveryLanguage("planning · changes nothing", "asking several models", "plan", "several models")
    }

    @Test fun onlyAOneTurnModesOwnReplyIsHeadedByItsName() {
        val step = Message("step", "assistant", "Reading.", tools = listOf(json("id" to "call")))
        val messages = listOf(
            Message("u1", "user", "> the list\n\n/plan tidy the notes"), step, Message("alert:1", "assistant", "Battery low"), Message("plan", "assistant", "The plan."),
            // A helper finishes and Hermes speaks again with nothing new asked.
            Message("done", "assistant", "Helper finished", displayKind = "async_delegation_complete"), Message("later", "assistant", "The helper is done."),
            Message("u2", "user", "Continue"), Message("a2", "assistant", "Done."),
            Message("u3", "user", "/moa which is better"), Message("s", "user", "shorter", displayKind = "steer"), step, Message("moa", "assistant", "The second."),
            Message("u4", "user", "/plan the trip"), Message("stopped", "assistant", "", interrupted = true), Message("after", "assistant", "A reminder."),
        )
        assertEquals(mapOf("plan" to "Plan", "moa" to "Several models"), oneTurnReplies(messages))
    }

    @Test fun onlyThePlanTurnItselfSaysPlanning() {
        val plan = Message("u", "user", "/plan tidy the notes")
        fun mode(vararg later: Message) = runningTurnMode(listOf(plan) + later, null)
        val planning = "Planning · changes nothing"
        assertEquals(planning, mode())
        assertEquals("its own tool step", planning, mode(Message("a", "assistant", "Reading.", tools = listOf(json("id" to "call")))))
        assertEquals("a steer joins it", planning, mode(Message("s", "user", "shorter", displayKind = "steer")))
        assertNull("a later turn with no new message", mode(Message("a", "assistant", "The plan.")))
        assertNull("after it was stopped", mode(Message("a", "assistant", "Half", tools = listOf(json("id" to "call")), interrupted = true)))
        assertNull("a scheduled turn", mode(Message("c", "user", "Daily news", displayKind = "cron_delivery")))
        assertNull("Continue", mode(Message("n", "user", "Continue")))
        assertEquals("on its way", planning, runningTurnMode(emptyList(), "/plan tidy the notes"))
        assertNull("waiting behind another turn", runningTurnMode(listOf(plan), ""))
    }

    @Test fun theAttachWordIsInEveryLanguage() = inEveryLanguage("contact")

    private fun inEveryLanguage(vararg words: String) {
        val file = listOf(".", "app", "beacon-android/app").map { File(it, "src/main/assets/native-locales.json") }.first { it.isFile }
        val catalog = JSONObject(file.readText())
        for (language in catalog.keys()) for (word in words) assertTrue("$language: $word", catalog.getJSONObject(language).optString(word).isNotBlank())
    }
}
