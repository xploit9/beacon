package dev.hermes.android.hermesprofileui

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import dev.hermes.android.BeaconViewModel
import dev.hermes.android.NativeExperienceFixture
import dev.hermes.android.ui.NativeProfileHermesModels
import dev.hermes.android.ui.rememberProfileHermesUiSession
import dev.hermes.android.uiux.gaps.useClient
import dev.hermes.android.uiux.gaps.withClientlessVm
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Rule
import org.junit.Test

/** A pick on the Settings page reaches Hermes and stays: the fixture saves only what Hermes would take. */
class ProfileHermesSaveUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val fixture = NativeExperienceFixture().apply {
        hermesSettings = JSONObject().put("agent.reasoning_effort", "").put("display.personality", "")
            .put("model.default", "synthetic-model").put("model.provider", "fixture")
        modelCapabilities["synthetic-model"] = JSONObject().put("reasoning_efforts", JSONArray(listOf("low", "high")))
    }

    @After fun close() = fixture.client.closeNative()

    private fun open(vm: BeaconViewModel) {
        compose.runOnUiThread { vm.useClient(fixture.client) }
        compose.setContent {
            MaterialTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    NativeProfileHermesModels(rememberProfileHermesUiSession(vm, fixture.client), null)
                }
            }
        }
        waitFor("profile-hermes:reasoning-effort")
    }

    private fun waitFor(tag: String) = compose.waitUntil(10_000) { compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }

    private fun assertStays(key: String, value: String, tag: String, shown: String) {
        compose.waitUntil(10_000) { fixture.hermesSettings?.optString(key) == value }
        compose.waitForIdle()
        compose.onNodeWithTag(tag).assertTextContains(shown, substring = true)
    }

    @Test fun pickedDefaultEffortStays() = withClientlessVm(compose) { vm ->
        open(vm)
        compose.onNodeWithTag("profile-hermes:reasoning-effort").performScrollTo().performClick()
        waitFor("reasoning-level:high")
        compose.onNodeWithTag("reasoning-level:high").performClick()
        assertStays("agent.reasoning_effort", "high", "profile-hermes:reasoning-effort", "High")
    }

    @Test fun pickedPersonalityStays() = withClientlessVm(compose) { vm ->
        open(vm)
        compose.onNodeWithTag("profile-hermes:personality").performScrollTo().performClick()
        waitFor("choice-option:Personality:pirate")
        compose.onNodeWithTag("choice-option:Personality:pirate").performClick()
        assertStays("display.personality", "pirate", "profile-hermes:personality", "Pirate")
    }
}
