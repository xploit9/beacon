package dev.hermes.android.ui

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import dev.hermes.android.BeaconTheme
import dev.hermes.android.core.json
import dev.hermes.android.uiux.gaps.withClientlessVm
import org.json.JSONArray
import org.junit.Rule
import org.junit.Test

/** Hermes 1.1.0: a tool card says what the action does, asks for sign-in only with a link, and says where an install key goes. */
class ConnectionCardUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun eachActionNamesItsTitleAndButtonAndSignInNeedsALink() = withClientlessVm(compose) { vm ->
        val shown = mutableStateOf(card("remove"))
        compose.setContent {
            NativeLocalization("en") {
                BeaconTheme(dark = true) {
                    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surfaceContainer) {
                        ConnectionRequestCard(vm, shown.value, promptScope = null)
                    }
                }
            }
        }
        compose.onNodeWithText("Remove a tool").assertIsDisplayed()
        compose.onNodeWithText("Remove").assertIsDisplayed()
        compose.onNodeWithText("Connect a tool").assertDoesNotExist()
        compose.onAllNodesWithText("Open its sign-in, then tap Done.").assertCountEquals(0)

        compose.runOnIdle { shown.value = card("disable") }
        compose.onNodeWithText("Turn off a tool").assertIsDisplayed()
        compose.onNodeWithText("Turn off").assertIsDisplayed()
        compose.onAllNodesWithText("Open its sign-in, then tap Done.").assertCountEquals(0)

        compose.runOnIdle { shown.value = card("install", required = true) }
        compose.onNodeWithText("Install a tool").assertIsDisplayed()
        compose.onNodeWithText("Install").assertIsDisplayed()
        compose.onNodeWithTag("connection-key:0").assertIsDisplayed()
        compose.onNodeWithText("Enter the key on the computer.").assertIsDisplayed()

        compose.runOnIdle { shown.value = card("connect", url = "https://example.test/sign-in") }
        compose.onNodeWithText("Connect a tool").assertIsDisplayed()
        compose.onNodeWithText("Connect").assertIsDisplayed()
        compose.onNodeWithText("Open its sign-in, then tap Done.").assertIsDisplayed()
        compose.onNodeWithTag("connection-open:0").assertIsDisplayed()

        compose.runOnIdle { shown.value = card("connect") }
        compose.onAllNodesWithText("Open its sign-in, then tap Done.").assertCountEquals(0)
        compose.onNodeWithTag("connection-open:0").assertDoesNotExist()
    }

    @Test fun installKeyNoticeOnlyForARequiredKey() = withClientlessVm(compose) { vm ->
        val shown = mutableStateOf(card("install", required = true))
        compose.setContent {
            NativeLocalization("en") {
                BeaconTheme(dark = true) {
                    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surfaceContainer) {
                        ConnectionRequestCard(vm, shown.value, promptScope = null)
                    }
                }
            }
        }
        compose.onNodeWithText("Enter the key on the computer.").assertIsDisplayed()
        compose.runOnIdle { shown.value = card("install", required = false) }
        compose.onAllNodesWithText("Enter the key on the computer.").assertCountEquals(0)
    }

    private fun card(action: String, required: Boolean = false, url: String = "") = json(
        "op_id" to "synthetic-op",
        "seq" to 1,
        "targets" to JSONArray().put(json(
            "name" to "Synthetic tool",
            "kind" to "mcp",
            "action" to action,
            "state" to "pending",
            "required_env" to if (required) JSONArray().put(json("name" to "API_KEY", "required" to true, "secret" to true)) else JSONArray(),
            "connect_url" to url,
        )),
    )
}
