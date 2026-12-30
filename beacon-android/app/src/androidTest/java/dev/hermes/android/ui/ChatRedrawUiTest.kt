package dev.hermes.android.ui

import androidx.activity.ComponentActivity
import androidx.compose.material3.Surface
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import dev.hermes.android.BeaconTheme
import dev.hermes.android.BeaconViewModel
import dev.hermes.android.Message
import dev.hermes.android.core.Scope
import dev.hermes.android.core.json
import dev.hermes.android.uiux.gaps.chatFlow
import dev.hermes.android.uiux.gaps.openSyntheticChat
import dev.hermes.android.uiux.gaps.openSyntheticScreens
import dev.hermes.android.uiux.gaps.stateFlowNamed
import dev.hermes.android.uiux.gaps.withClientlessVm
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/** What a letter, a write or a streamed frame redraws on the chat screen, counted by what the redraw reads. */
class ChatRedrawUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private fun chat(vm: BeaconViewModel) {
        vm.openSyntheticScreens()
        compose.runOnIdle {
            vm.openSyntheticChat("redraw-chat", scoped = true)
            vm.storeData("slash:catalog", json())
        }
        compose.setContent { NativeLocalization("en") { BeaconTheme(dark = true) { Surface { ChatScreen(vm) } } } }
        compose.waitForIdle()
    }

    private fun type(vm: BeaconViewModel, text: String) {
        compose.runOnIdle { vm.stateFlowNamed<TextFieldValue>("_composer").value = TextFieldValue(text, TextRange(text.length)) }
        compose.waitForIdle()
    }

    private var rowReads = 0

    /** A saved row: its bubble asks on each redraw whether Hermes cut its text. */
    private inner class SavedRow(role: String, id: Int) : JSONObject() {
        init { put("role", role).put("content", "Synthetic $role words").put("row_id", id).put("platform_message_id", "turn-1") }
        override fun optBoolean(name: String): Boolean {
            if (name == "content_truncated") rowReads++
            return super.optBoolean(name)
        }
    }

    @Test fun aRedrawOfTheBodyLeavesTheMessageRowsAlone() {
        withClientlessVm(compose) { vm ->
            chat(vm)
            val rows = listOf(SavedRow("user", 1), SavedRow("assistant", 2))
            compose.runOnIdle {
                vm.chatFlow.value = vm.chatFlow.value.copy(raw = json("messages" to JSONArray(rows)), projectionReady = true,
                    messages = rows.mapIndexed { at, row -> Message.from(row, at, "redraw-chat") })
            }
            compose.waitForIdle()
            val drawn = rowReads
            assertTrue("the rows were drawn", drawn > 0)
            // A Try again of another chat: the body reads it and changes nothing.
            compose.runOnIdle {
                vm.stateFlowNamed<BeaconViewModel.ReplacingTurn?>("_replacing").value = BeaconViewModel.ReplacingTurn(
                    Scope("https://hermes.example.com", "synthetic-owner", "default", "other-chat"),
                    Message.from(json("role" to "user", "content" to "Synthetic other", "row_id" to 9), 0, "other-chat"), "carrier")
            }
            compose.waitForIdle()
            assertEquals("row redraws for a redraw of the body", drawn, rowReads)
        }
    }

    private var projectReads = 0

    /** The chat's project record: the header and the box ask it for the project on each redraw. */
    private inner class Project : JSONObject() {
        init { put("session_id", "redraw-chat").put("project", json("id" to "p", "name" to "Synthetic project")) }
        override fun optJSONObject(name: String): JSONObject? {
            if (name == "project") projectReads++
            return super.optJSONObject(name)
        }
    }

    @Test fun streamedWordsDoNotRedrawTheHeader() {
        withClientlessVm(compose) { vm ->
            chat(vm)
            compose.runOnIdle { vm.storeData("project-of:redraw-chat", Project()) }
            fun stream(words: String) {
                compose.runOnIdle { vm.chatFlow.value = vm.chatFlow.value.copy(streamId = "run-1", liveText = words) }
                compose.waitForIdle()
            }
            stream("One")
            val drawn = projectReads
            assertTrue("the header read its project", drawn > 0)
            stream("One two")
            stream("One two three")
            assertEquals("header redraws for two more streamed frames", drawn, projectReads)
        }
    }

    @Test fun aScreenThatReadTheOpenChatIsToldWhenItChanges() {
        withClientlessVm(compose) { vm ->
            var seen = ""
            compose.setContent { seen = vm.authenticatedScope()?.session.orEmpty() }
            compose.waitForIdle()
            // The field's own writer, as the view model uses it: no flow and no record changes with it.
            compose.runOnIdle {
                BeaconViewModel::class.java.getDeclaredMethod("setSourceScope", Scope::class.java).apply { isAccessible = true }
                    .invoke(vm, Scope("https://hermes.example.com", "synthetic-owner", "default", "told-chat"))
            }
            compose.waitForIdle()
            assertEquals("told-chat", seen)
        }
    }

    @Test fun anotherPagesRecordDoesNotRedrawTheBox() {
        withClientlessVm(compose) { vm ->
            chat(vm)
            compose.runOnIdle { vm.storeData("project-of:redraw-chat", Project()) }
            compose.waitForIdle()
            val atStart = projectReads
            type(vm, "h")
            val typed = projectReads
            assertTrue("a letter redraws the box", typed > atStart)
            compose.runOnIdle { vm.storeData("another-page", JSONObject()) }
            compose.waitForIdle()
            assertEquals("redraws of the box for another page's record", typed, projectReads)
        }
    }
}
