package dev.hermes.android.ui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import dev.hermes.android.core.Draft
import dev.hermes.android.core.json
import dev.hermes.android.core.string
import dev.hermes.android.destinationProjects
import java.io.File

/**
 * R10F-A round 4: on a retained page (the chat stays that chat because Hermes does not serve Beacon for the profile, or because opening it was refused) Send is off. The page's own
 * line already says why; a tap that did nothing would look like a lost message. Typing stays allowed and saved (the field's own rule is separate); only Send follows this rule.
 */
class ComposerSendRuleTest {
    @Test fun commandRowsKeepNativePrefixMatchesFirstAndExposeGoalThroughPlus() {
        val rows = listOf(json("name" to "help", "description" to "Find goal commands"),
            json("name" to "goal", "description" to "Set an objective"), json("name" to "history", "description" to "Show history"))
        assertEquals(listOf("goal", "help"), composerCommandMatches(rows, "/goa").map { it.string("name") })
        assertEquals(listOf("goal", "help", "history"), composerCommandMatches(rows, "").map { it.string("name") })
    }

    @Test fun newlyArmedGoalPreservesDifferentClearBehaviorThroughDraftStorage() {
        val fresh = Draft("Current goal", goalEdit = Draft.GoalEdit("", 0, 0, restoreOnClear = false))
        val edit = Draft("Current goal", goalEdit = Draft.GoalEdit("Older draft", 1, 5))
        assertEquals(fresh.goalEdit, Draft.decodeStored(fresh.encode()).goalEdit)
        assertEquals(edit.goalEdit, Draft.decodeStored(edit.encode()).goalEdit)
    }

    @Test fun matchingNativeDefaultProjectLeadsTheActiveChoices() {
        val rows = listOf(json("id" to "p_second"), json("id" to "p_default"), json("id" to "p_old", "archived" to true))
        assertEquals(listOf("p_default", "p_second"), destinationProjects(rows, "p_default").map { it.string("id") })
    }

    private fun enabled(editable: Boolean = true, preparing: Boolean = false, readOnly: Boolean = false, retainedPage: Boolean = false) =
        composerSendEnabled(editable, preparing, readOnly, retainedPage)

    @Test fun sendIsOffOnARetainedPageAndOnOtherwise() {
        assertTrue(enabled())
        assertFalse(enabled(retainedPage = true))
    }

    /** R11 Nice 4: Attach opens a menu whose picks end in a notice, because a retained page has no scope to send in; it is off there like Send. */
    @Test fun attachIsOffOnARetainedPageAndOnOtherwise() {
        assertTrue(composerAttachEnabled(canonical = true, editable = true, callActive = false, readOnly = false, retainedPage = false))
        assertFalse(composerAttachEnabled(canonical = true, editable = true, callActive = false, readOnly = false, retainedPage = true))
        assertFalse("also when only the chat id is there", composerAttachEnabled(canonical = true, editable = false, callActive = false, readOnly = false, retainedPage = true))
    }

    /** R11 Nice 4: the "Send as text" / "Queue as text" row of the menu stops at the same place Send does, so it is off on a retained page. */
    @Test fun sendAsTextIsOffOnARetainedPageAndFollowsItsOwnRulesOtherwise() {
        assertTrue(sendAsTextEnabled(canonical = true, activeHere = false, unconfirmedSend = false, retainedPage = false))
        assertFalse(sendAsTextEnabled(canonical = true, activeHere = false, unconfirmedSend = false, retainedPage = true))
        assertFalse(sendAsTextEnabled(canonical = false, activeHere = false, unconfirmedSend = false, retainedPage = false))
        assertFalse(sendAsTextEnabled(canonical = true, activeHere = true, unconfirmedSend = false, retainedPage = false))
        assertFalse(sendAsTextEnabled(canonical = true, activeHere = false, unconfirmedSend = true, retainedPage = false))
    }

    @Test fun everyOtherReasonStillTurnsSendOff() {
        assertFalse(enabled(editable = false))
        assertFalse(enabled(preparing = true))
        assertFalse(enabled(readOnly = true))
        assertFalse(enabled(retainedPage = true))
    }

    @Test fun aLiveCallComposerShowsMessageBeaconAndIgnoresAnEmptyEnter() {
        val root = listOf(File("src/main/java/dev/hermes/android/ui"), File("app/src/main/java/dev/hermes/android/ui"),
            File("beacon-android/app/src/main/java/dev/hermes/android/ui")).first { it.isDirectory }
        val chat = File(root, "ChatScreen.kt").readText().replace("\r\n", "\n")
        assertTrue(chat.contains("if (readOnly) uiText(\"Branch this chat to reply\") else if (callActive) assistantText(\"Message Beacon\") else if (goalArmed)"))
        assertTrue(chat.contains("if (callActive) {\n            if (draft.text.isBlank()) return@submit\n            val current = vm.app.calls.state.value"))
    }
}
