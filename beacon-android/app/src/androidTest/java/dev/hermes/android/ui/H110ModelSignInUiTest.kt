package dev.hermes.android.ui

import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.assertIsDisplayed
import dev.hermes.android.BeaconTheme
import dev.hermes.android.data.MODEL_SIGN_IN_ERROR
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

/** Hermes 1.1.0's refused provider pick offers the existing Providers page in the composer. */
class H110ModelSignInUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun theSignInRefusalOffersProviders() {
        var opened = 0
        compose.setContent {
            NativeLocalization("en") {
                BeaconTheme(dark = true) {
                    Surface(color = MaterialTheme.colorScheme.surface) {
                        ComposerModelError(MODEL_SIGN_IN_ERROR) { opened++ }
                    }
                }
            }
        }
        compose.onNodeWithTag("composer-model-error").assertIsDisplayed()
        compose.onNodeWithText("Providers").assertIsDisplayed().performClick()
        assertEquals(1, opened)
    }
}
