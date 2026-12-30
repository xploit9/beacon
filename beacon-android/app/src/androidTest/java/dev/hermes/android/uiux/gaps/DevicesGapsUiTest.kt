package dev.hermes.android.uiux.gaps

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.core.app.ApplicationProvider
import dev.hermes.android.AppState
import dev.hermes.android.BeaconApplication
import dev.hermes.android.BeaconViewModel
import dev.hermes.android.NativeExperienceFixture
import dev.hermes.android.core.json
import dev.hermes.android.core.string
import dev.hermes.android.data.NativePairing
import dev.hermes.android.data.PairedDevice
import dev.hermes.android.ui.DevicesList
import dev.hermes.android.ui.DevicesSettingsSection
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

/** The Devices section of Connection on a device: this phone, the others with Remove, Show all, the add-this-phone offer, a failure line, and the missing-plugin and signed-out states. */
class DevicesGapsUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private fun phone(id: String, name: String = "Phone $id") = PairedDevice(id, name, "")
    private fun others(count: Int) = (1..count).map { phone("o$it") }

    @Test fun thisPhoneLeadsWithALinkedPillAndHasNoRemoveWhileOthersDo() {
        val removed = mutableListOf<PairedDevice>()
        compose.showPage { DevicesList(listOf(phone("a"), phone("b"), phone("c")), "a") { removed += it } }
        compose.onNodeWithTag("settings-device-a").assertIsDisplayed().assertTextContains("This phone").assertTextContains("Linked")
        compose.onNodeWithTag("settings-device-remove-a").assertDoesNotExist()
        compose.onNodeWithTag("settings-device-remove-b").assertIsDisplayed().performClick()
        compose.runOnIdle { assertEquals(listOf(phone("b")), removed) }
        compose.onAllNodesWithText("Last seen unavailable", useUnmergedTree = true).assertCountEquals(2)
        compose.onNodeWithText("Other phones").assertIsDisplayed()
    }

    @Test fun withNoOtherPhonesTheSectionSaysSoAndHasNoOtherPhonesList() {
        compose.showPage { DevicesList(listOf(phone("a")), "a") {} }
        compose.onNodeWithText("No other phones").assertIsDisplayed()
        compose.onNodeWithText("Other phones").assertDoesNotExist()
    }

    @Test fun fourOtherPhonesShowInFullButMoreFoldToThreeWithShowAll() {
        compose.showPage { DevicesList(listOf(phone("a")) + others(4), "a") {} }
        for (n in 1..4) compose.onNodeWithTag("settings-device-o$n").assertExists()
        compose.onNodeWithTag("devices-show-all").assertDoesNotExist()
    }

    @Test fun moreThanFourOtherPhonesFoldAndShowAllOpensThemAll() {
        compose.showPage { DevicesList(listOf(phone("a")) + others(6), "a") {} }
        for (n in 1..3) compose.onNodeWithTag("settings-device-o$n").assertExists()
        compose.onNodeWithTag("settings-device-o4").assertDoesNotExist()
        compose.onNodeWithTag("devices-show-all").assertTextContains("Show all (6)").performClick()
        for (n in 1..6) compose.onNodeWithTag("settings-device-o$n").assertExists()
        compose.onNodeWithTag("devices-show-all").assertDoesNotExist()
    }

    @Test fun whenThisPhoneIsNotListedTheSectionOffersToAddIt() {
        var added = 0
        compose.showPage { DevicesList(listOf(phone("b")), "a", onAddThisPhone = { added++ }) {} }
        compose.onNodeWithTag("devices-link-this-phone").assertIsEnabled().assertTextContains("Not linked").performClick()
        compose.runOnIdle { assertEquals(1, added) }
    }

    @Test fun addingThisPhoneWaitsWhileAChangeRuns() {
        compose.showPage { DevicesList(listOf(phone("b")), "a", enabled = false, onAddThisPhone = {}) {} }
        compose.onNodeWithTag("devices-link-this-phone").assertIsNotEnabled()
        compose.onNodeWithTag("settings-device-remove-b").assertIsNotEnabled()
    }

    @Test fun aFailureShowsAboveTheRowsWithoutRetryAndTheRowsStay() {
        compose.showPage { DevicesList(listOf(phone("a"), phone("b")), "a", error = "Couldn't remove this phone. Try again.") {} }
        compose.onNodeWithText("Couldn't remove this phone. Try again.").assertIsDisplayed()
        compose.onNodeWithText("Retry").assertDoesNotExist()
        compose.onNodeWithTag("settings-device-a").assertIsDisplayed()
        compose.onNodeWithTag("settings-device-b").assertIsDisplayed()
    }

    @Test fun phonesOfOneModelAlsoShowWhenEachWasAdded() {
        val added = 1_760_000_000_000L
        compose.showPage {
            DevicesList(listOf(
                PairedDevice("a", "sdk_gphone64_x86_64", "", added),
                PairedDevice("b", "sdk_gphone64_x86_64", "", added + 86_400_000L),
            ), "a") {}
        }
        val lines = compose.onAllNodesWithText("Added", substring = true, useUnmergedTree = true).fetchSemanticsNodes()
        assertTrue("both same-model rows say when each was added", lines.size >= 2)
    }

    @Test fun aUniquePhoneNameStaysASecondLineWithoutAdded() {
        compose.showPage { DevicesList(listOf(phone("a", "Pixel 9"), phone("b", "Galaxy Fold")), "a") {} }
        compose.onAllNodesWithText("Added", substring = true, useUnmergedTree = true).assertCountEquals(0)
    }

    @Test fun aMissingPluginReplacesTheListWithItsOwnState() = withClientlessVm(compose) { vm ->
        compose.showPage { DevicesSettingsSection(vm, pluginAbsent = true) }
        compose.onNodeWithTag("settings-section:Devices").assertIsDisplayed()
        compose.onNodeWithText("Reconnect to see devices").assertDoesNotExist()
        compose.onNodeWithTag("settings-devices-refresh").assertDoesNotExist()
    }

    /** From the tap to Hermes and back: the app's own gate once refused this request, and the page said "Couldn't remove" every time. */
    @Test fun removeAllOtherPhonesTakesThemOffTheList() = withClientlessVm(compose) { vm ->
        val app = ApplicationProvider.getApplicationContext<BeaconApplication>()
        val fixture = NativeExperienceFixture()
        try {
            assertEquals("device-123", runBlocking { NativePairing.link(app, fixture.client) })
            fixture.pairedDevices += json("device_id" to "old-1", "name" to "Old phone", "last_seen" to "2026-10-21T00:00:00Z")
            compose.runOnIdle {
                BeaconViewModel::class.java.getDeclaredField("client").apply { isAccessible = true }.set(vm, fixture.client)
                vm.stateFlowNamed<AppState>("_ui").value = AppState(origin = fixture.scope.origin, owner = fixture.scope.owner, profile = fixture.scope.profile,
                    authenticated = true, connected = true, restoringSession = false)
            }
            compose.showPage { Column(Modifier.verticalScroll(rememberScrollState())) { DevicesSettingsSection(vm, pluginAbsent = false) } }
            compose.waitUntil(15_000) { compose.onAllNodesWithText("Old phone").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("devices-remove-others").performScrollTo().performClick()
            compose.onNodeWithTag("settings-devices-remove-others-confirm").performClick()
            compose.waitUntil(15_000) { compose.onAllNodesWithText("Old phone").fetchSemanticsNodes().isEmpty() }
            compose.onNodeWithTag("settings-device-device-123").assertExists()
            compose.onNodeWithText("Couldn't remove the other phones. Try again.").assertDoesNotExist()
            assertEquals(listOf("device-123"), fixture.pairedDevices.map { it.string("device_id") })
        } finally {
            NativePairing.takeDeviceId(app, fixture.scope)
            compose.runOnUiThread { fixture.client.closeNative() }
        }
    }

    @Test fun withoutAConnectionTheSectionOffersReconnectAndNoList() = withClientlessVm(compose) { vm ->
        compose.showPage { DevicesSettingsSection(vm, pluginAbsent = false) }
        compose.onNodeWithText("Reconnect to see devices").assertIsDisplayed()
        compose.onNodeWithText("Reconnect").assertIsDisplayed().assertHasClickAction()
        compose.onNodeWithText("Other phones").assertDoesNotExist()
        compose.onNodeWithTag("devices-link-this-phone").assertDoesNotExist()
    }
}
