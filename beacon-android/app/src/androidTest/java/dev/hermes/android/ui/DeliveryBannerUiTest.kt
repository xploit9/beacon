package dev.hermes.android.ui

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import dev.hermes.android.BeaconTheme
import org.junit.Rule
import org.junit.Test

/**
 * 316, owner 14 Dec 2026: the phone now says when Hermes runs chats only. This is the line itself: it shows for a
 * reduced gateway and clears the moment scheduled jobs and the phone link are back.
 */
class DeliveryBannerUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private class Scene {
        var line by mutableStateOf(deliveryOffLine("off", "off"))
        @Composable fun Show() {
            BeaconTheme(dark = true) {
                Surface(Modifier.fillMaxSize().safeDrawingPadding()) {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) { DeliveryBanner(line) }
                }
            }
        }
    }

    @Test fun theLineShowsForAReducedHermesAndClearsWhenBothAreBack() {
        val scene = Scene()
        compose.setContent { scene.Show() }
        compose.waitForIdle()
        compose.onNodeWithTag("beacon-delivery-banner").assertIsDisplayed()
        compose.onNodeWithText(DELIVERY_OFF_BOTH).assertIsDisplayed()

        compose.runOnUiThread { scene.line = deliveryOffLine("on", "on") }
        compose.waitForIdle()
        compose.onNodeWithTag("beacon-delivery-banner").assertDoesNotExist()

        compose.runOnUiThread { scene.line = deliveryOffLine("on", "off") }
        compose.waitForIdle()
        compose.onNodeWithText(DELIVERY_OFF_JOBS).assertIsDisplayed()
    }
}
