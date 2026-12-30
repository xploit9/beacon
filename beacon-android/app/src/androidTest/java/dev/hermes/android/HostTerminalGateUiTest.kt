package dev.hermes.android

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.Button
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import dev.hermes.android.core.Scope
import dev.hermes.android.ui.NativeLocalization
import dev.hermes.android.ui.terminal.HostTerminalGate
import dev.hermes.android.updates.HostTerminalFeature
import dev.hermes.android.updates.PluginFeatureGate
import dev.hermes.android.updates.PluginVersionObservation
import dev.hermes.android.updates.PluginVersions
import dev.hermes.android.updates.pluginFeatureGate
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

/** The real Host Terminal gate: an old plugin only offers Update; 1.2.11 reveals the normal Unlock page. */
class HostTerminalGateUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val account = Scope("https://example.com", "owner", "main", nativeProvider = "portal")
    private fun gate(version: String): PluginFeatureGate =
        pluginFeatureGate(HostTerminalFeature, account, PluginVersionObservation(account, PluginVersions(version, version)))

    @Test fun oldPluginShowsTheUpdateGateAndOneTwoElevenRevealsUnlock() {
        var current by mutableStateOf(gate("1.2.10"))
        var updates by mutableIntStateOf(0)
        var unlocks by mutableIntStateOf(0)
        compose.setContent {
            NativeLocalization("en") {
                BeaconTheme(dark = true) {
                    Surface(Modifier.fillMaxSize()) {
                        Box(Modifier.fillMaxSize()) {
                            HostTerminalGate(current, onUpdate = { updates++ }) {
                                Column {
                                    Text("Locked")
                                    Button(onClick = { unlocks++ }, modifier = Modifier.heightIn(min = 48.dp).testTag("terminal-unlock")) { Text("Unlock") }
                                }
                            }
                        }
                    }
                }
            }
        }
        compose.onNodeWithTag("plugin-gate:host-terminal").assertIsDisplayed()
        compose.onNodeWithTag("plugin-gate-message:host-terminal").assertTextEquals("Needs Beacon 1.2.11 on Hermes")
        compose.onNodeWithTag("terminal-unlock").assertDoesNotExist()
        compose.onNodeWithTag("plugin-gate-update:host-terminal").assertTextEquals("Update").performClick()
        compose.runOnIdle { assertEquals(1, updates); assertEquals(0, unlocks) }

        compose.runOnIdle { current = gate("1.2.11") }
        compose.onNodeWithText("Locked").assertIsDisplayed()
        compose.onNodeWithTag("terminal-unlock").performClick()
        compose.runOnIdle { assertEquals(1, unlocks) }
    }
}
