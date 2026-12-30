package dev.hermes.android.uiux.gaps

import androidx.activity.ComponentActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import dev.hermes.android.core.json
import dev.hermes.android.data.APP_CONNECTION_ERROR
import dev.hermes.android.data.HermesPairingSnapshot
import dev.hermes.android.ui.*
import org.json.JSONArray
import org.junit.Rule
import org.junit.Test

/** Row 295, S5: while the app's bar says the line is lost, no page offers a second button, and only a read that names that fault goes quiet. */
class ReadErrorUnderTheBarUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private fun underTheBar(page: @Composable () -> Unit) = compose.showPage { CompositionLocalProvider(LocalOfflineBannerShown provides true) { page() } }

    @Test fun toolsKeepTheirRowsWithoutASecondLine() = withClientlessVm(compose) { vm ->
        val rows = json("items" to JSONArray(listOf(json("name" to "alpha", "label" to "Tool alpha", "enabled" to true, "configured" to true))))
        underTheBar { NativeToolSettings(vm) }
        compose.waitForIdle()
        compose.runOnIdle { vm.storeData("native-tools", json("items" to rows.getJSONArray("items"), "_error" to APP_CONNECTION_ERROR)) }
        compose.onNodeWithTag("tool-row:alpha").assertIsDisplayed()
        for (line in listOf(APP_CONNECTION_ERROR, "Couldn't refresh", "Retry")) compose.onNodeWithText(line).assertDoesNotExist()
        compose.runOnIdle { vm.storeData("native-tools", json("items" to rows.getJSONArray("items"), "_error" to "Synthetic refresh failure")) }
        compose.onNodeWithText("Couldn't refresh").assertIsDisplayed()
        compose.onNodeWithTag("tools-retry").assertIsDisplayed()
    }

    @Test fun aVaultNeverReadSaysOnlyThatItCouldntLoad() = withClientlessVm(compose) { vm ->
        underTheBar { NativeVaultPage(vm) }
        compose.onNodeWithText("Couldn't load").assertIsDisplayed()
        compose.onNodeWithText(APP_CONNECTION_ERROR).assertDoesNotExist()
        compose.onNodeWithTag("vault-retry").assertDoesNotExist()
    }

    @Test fun aRefusedApprovalStaysSaid() {
        underTheBar { HermesPairingPage(HermesPairingUi(snapshot = HermesPairingSnapshot("work", emptyList(), emptyList()), loading = false, error = APP_CONNECTION_ERROR), true, {}, {}, {}) }
        compose.onNodeWithText(APP_CONNECTION_ERROR).assertIsDisplayed()
        compose.onNodeWithTag("pairing-retry").assertDoesNotExist()
    }

    @Test fun historyRetentionWaitsForTheBarWithItsButton() {
        underTheBar { HistoryRetentionControl(currentDays = null, saving = false, error = "Couldn't load history settings.", onSave = {}, onRetry = {}) }
        compose.onNodeWithText("Couldn't load history settings.").assertIsDisplayed()
        compose.onNodeWithTag("history-retention-retry").assertDoesNotExist()
    }
}
