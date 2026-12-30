package dev.hermes.android.ui

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.unit.Density
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import dev.hermes.android.BeaconTheme
import dev.hermes.android.uiux.gaps.appFlow
import dev.hermes.android.uiux.gaps.openSyntheticChat
import dev.hermes.android.uiux.gaps.withClientlessVm
import org.junit.Rule
import org.junit.Test

class LayoutBaselineBehaviorTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Composable private fun window(width: Int, height: Int, content: @Composable () -> Unit) {
        CompositionLocalProvider(LocalWindowInfo provides testWindowInfo(width.toFloat(), height.toFloat())) {
            Box(Modifier.requiredSize(width.dp, height.dp)) { content() }
        }
    }

    private fun unfoldedChatUsesDrawer(width: Int, height: Int) = withClientlessVm(compose) { vm ->
        compose.runOnIdle { vm.openSyntheticChat("layout-baseline", scoped = true) }
        compose.setContent { NativeLocalization("en") { BeaconTheme {
            window(width, height) {
                AdaptiveCallNavigation(rememberDrawerState(DrawerValue.Closed), true,
                    navigation = { SessionList(vm) }) { ChatScreen(vm) }
            }
        } } }
        compose.onAllNodesWithTag("beacon-persistent-navigation").assertCountEquals(0)
        compose.onNodeWithTag("message-input").assertIsDisplayed()
    }

    @Test fun unfoldedUprightChatUsesDrawer() = unfoldedChatUsesDrawer(724, 784)
    @Test fun unfoldedSidewaysChatUsesDrawer() = unfoldedChatUsesDrawer(784, 724)

    @Test fun sidewaysComposerAndSendAreVisible() = withClientlessVm(compose) { vm ->
        compose.runOnIdle { vm.openSyntheticChat("layout-baseline", scoped = true); vm.composer(TextFieldValue("Synthetic draft")) }
        compose.setContent { NativeLocalization("en") { BeaconTheme {
            // Scaled so the 900 dp frame lies wholly on a phone; unscaled, its sides hang off the screen.
            val density = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(density.density * LocalConfiguration.current.screenWidthDp / 900f, density.fontScale)) {
                window(900, 650) { ChatScreen(vm) }
            }
        } } }
        compose.onNodeWithTag("message-input").assertIsDisplayed()
        compose.onNodeWithTag("message-send").assertIsDisplayed()
    }

    @Test fun unfoldedSettingsShowsListAndDetail() = withClientlessVm(compose) { vm ->
        compose.runOnIdle { vm.appFlow.value = vm.appFlow.value.copy(tab = "More", morePage = "App updates") }
        compose.setContent { NativeLocalization("en") { BeaconTheme {
            window(740, 900) { MoreScreen(vm) }
        } } }
        compose.onNodeWithTag("settings-wide-list").assertIsDisplayed()
        compose.onNodeWithTag("settings-wide-detail").assertIsDisplayed()
    }

    @Test fun sidewaysPhoneKeepsAgentPhoneInOnePane() {
        compose.setContent { NativeLocalization("en") { BeaconTheme {
            window(915, 412) {
                dev.hermes.android.agentphone.AgentPhoneViewScreen(
                    dev.hermes.android.agentphone.ViewUi(), null, "Beacon", dev.hermes.android.agentphone.ViewActions(),
                    checklist = { androidx.compose.material3.Text("Setup steps") },
                )
            }
        } } }
        compose.onNodeWithTag("agent-phone-steps").assertExists()
        compose.onNodeWithTag("agent-phone-side").assertDoesNotExist()
    }

}
