package dev.hermes.android.ui

import dev.hermes.android.core.json
import org.json.JSONArray
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Item 434 (owner, 15 Dec 2026; Images #8/#9): the assistant's own chat, opened after a call ended, was an ordinary chat headed
 * "hi" (Hermes' auto title) with a red "H" avatar; the drawer card opens the same session as Beacon, headed with the assistant's
 * name and mark. This checks which chat counts as the assistant's ([opensAssistantChat]), and — where only the code can say it —
 * that opening one lands on the Beacon tab and that the plain header, if it ever draws one, names it after the assistant.
 */
class AssistantChatRoutingTest {
    private val module = requireNotNull(listOf(".", "app", "beacon-android/app").map { File(it) }.firstOrNull {
        File(it, "src/main/assets/native-locales.json").isFile
    }) { "Run this check from the Beacon app, Android project or repository root." }
    private val source = File(module, "src/main/java/dev/hermes/android")
    private val viewModel = File(source, "BeaconViewModel.kt").readText().replace("\r\n", "\n")
    private val chatScreen = File(source, "ui/ChatScreen.kt").readText().replace("\r\n", "\n")

    /** A listed session as Hermes gives it: its own id, and the ids it was compressed from. */
    private fun row(id: String, title: String = "hi", root: String? = null, lineage: List<String> = emptyList()) = json(
        "id" to id, "title" to title, "_lineage_root_id" to root,
        "_lineage_ids" to JSONArray(lineage).takeIf { it.length() > 0 },
    )

    @Test fun theHandlesOwnIdIsTheAssistantChat() {
        assertTrue("the id the app keeps for it", opensAssistantChat("s-assistant", "s-assistant", emptyList()))
    }

    @Test fun aCompressionContinuationIsTheSameChat() {
        // Hermes lists a compressed chat under its newest session id and names the first one in `_lineage_root_id`.
        val rows = listOf(row("s-new", root = "s-old", lineage = listOf("s-old", "s-mid")))
        assertTrue("the id it started as still opens it", opensAssistantChat("s-old", "s-new", rows))
        assertTrue("and an id in its middle", opensAssistantChat("s-mid", "s-new", rows))
        assertTrue("whichever side the handle is on", opensAssistantChat("s-new", "s-old", rows))
    }

    @Test fun anotherChatIsNotTheAssistantChat() {
        val rows = listOf(row("s-assistant"), row("s-other", title = "Weekend in Lisbon"))
        assertFalse("a chat of its own keeps its own header", opensAssistantChat("s-other", "s-assistant", rows))
        assertFalse("a chat Hermes never listed is not it either", opensAssistantChat("s-unlisted", "s-assistant", rows))
    }

    @Test fun noHandleAndNoIdNeverMatch() {
        // Before Hermes lists the assistant's chat there is nothing to match, so no chat opens as Beacon.
        assertFalse(opensAssistantChat("s-assistant", "", listOf(row("s-assistant"))))
        assertFalse(opensAssistantChat("", "s-assistant", listOf(row("s-assistant"))))
        assertFalse(opensAssistantChat("", "", emptyList()))
    }

    @Test fun openingTheAssistantChatLandsOnTheBeaconTab() {
        val selection = viewModel.substringAfter("internal fun selectSession(")
        val route = selection.indexOf("if (_ui.value.tab != \"Beacon\" && isAssistantChat(id))")
        assertTrue("every way of opening a session routes the assistant's chat", route > 0)
        assertTrue("after the admission check the call was made under", route > selection.indexOf("if (!admitted()) return"))
        assertTrue("to the tab the drawer card opens", "tab(\"Beacon\"" in selection.substring(route).take(200))
        assertTrue("and stops there", "return" in selection.substring(route).substringBefore("\n        }"))
        // The handle is the one the settings row and the drawer card keep for the profile.
        val handle = viewModel.substringAfter("internal fun isAssistantChat(id: String): Boolean {")
        assertTrue("the profile's own handle decides",
            handle.startsWith("\n        val owner = client?.scope ?: cachedOwnerScope ?: return false") &&
                "_ui.value.assistantSessionId.ifBlank { readBeaconSessionHandle(assistantScope(owner)).orEmpty() }" in handle)
    }

    @Test fun anApprovalPushForTheAssistantChatStillFocusesItsPrompt() {
        // Root review, pass 4, Should 2: the route used to return before anything of the call was read, so a push's prompt was
        // dropped, its readiness never came, and the chat opened for a call that no longer held the sign-in. Now every one of them
        // travels with the tab switch into Beacon's own open, which is the selection that reads the chat.
        val route = viewModel.substringAfter("internal fun selectSession(").substringAfter("isAssistantChat(id))").substringBefore("\n        }")
        assertTrue("the prompt the caller named travels with the open", "focusPromptKind = focusPromptKind" in route && "focusPromptId = focusPromptId" in route)
        assertTrue("so does the readiness it waits on", "onCachedReady = onCachedReady" in route)
        assertTrue("and the admission it was made under", "admission = requireAdmission" in route)
        val open = viewModel.substringAfter("private fun openBeacon(beaconOpen: BeaconOpen?): Job {").substringBefore("    /** [whileOpening]")
        assertTrue("Beacon's own open hands the prompt to the selection it makes",
            "focusPromptKind = beaconOpen?.focusPromptKind.orEmpty()" in open && "focusPromptId = beaconOpen?.focusPromptId" in open)
        assertTrue("keeps the admission that selection is checked against", "requireAdmission = beaconOpen?.admission" in open)
        assertTrue("and still reports the readiness the caller waited on", "onCachedReady = beaconOpen?.onCachedReady" in open)
        // A plain tab switch, the drawer card's own, carries none of it and keeps the menu behaviour it always had.
        val blank = dev.hermes.android.BeaconOpen()
        assertTrue("nothing is asked for by default", blank.focusPromptKind.isEmpty() && blank.focusPromptId == null && blank.onCachedReady == null)
    }

    @Test fun thePlainHeaderNamesItWithTheAssistantNameAndMark() {
        // The fallback the plan asks for: should it ever be drawn in the plain tab, its header is the assistant's.
        assertTrue("the chat is recognised where the header is built",
            "val assistantHere = !beacon && !activeHere && opensAssistantChat(chat.sessionId, ui.assistantSessionId, ui.sessions, preferences.assistantProfile, ui.profile)" in chatScreen)
        assertTrue("the name is the assistant's, never Hermes' auto title",
            "if (beacon || activeHere || assistantHere) LocalAssistantName.current else chatTitleText(chat.title)" in chatScreen)
        assertTrue("the mark comes with it", "beacon = activeHere || assistantHere" in chatScreen)
    }
}
