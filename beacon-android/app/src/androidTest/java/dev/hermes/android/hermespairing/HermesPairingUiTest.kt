package dev.hermes.android.hermespairing

import android.Manifest
import android.app.NotificationManager
import android.os.Build
import androidx.activity.ComponentActivity
import androidx.compose.material3.Surface
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.core.app.NotificationCompat
import androidx.test.platform.app.InstrumentationRegistry
import dev.hermes.android.BeaconTheme
import dev.hermes.android.data.HermesPairingApproved
import dev.hermes.android.data.HermesPairingRequest
import dev.hermes.android.data.HermesPairingSnapshot
import dev.hermes.android.push.alertingChannel
import dev.hermes.android.push.pairingActionCurrent
import dev.hermes.android.push.pairingActions
import dev.hermes.android.push.pairingRequest
import dev.hermes.android.push.pushNoticeTag
import dev.hermes.android.push.updatePairingNotification
import dev.hermes.android.ui.HermesPairingPage
import dev.hermes.android.ui.HermesPairingUi
import dev.hermes.android.ui.NativeLocalization
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class HermesPairingUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val first = HermesPairingRequest("telegram", "0123456789abcdef", "u1", "Maya", 2)
    private val second = HermesPairingRequest("discord", "fedcba9876543210", "u2", "Noah", 7)

    private fun page(state: HermesPairingUi, onApprove: (HermesPairingRequest) -> Unit = {}, onDeny: (List<String>) -> Unit = {}) {
        compose.setContent {
            NativeLocalization("en") {
                BeaconTheme(false) {
                    Surface { HermesPairingPage(state, true, {}, onApprove, onDeny) }
                }
            }
        }
    }

    @Test fun aSinglePendingRowOffersApproveAndDeny() {
        var denied = emptyList<String>()
        page(HermesPairingUi(snapshot = HermesPairingSnapshot("work", listOf(first), emptyList()), loading = false), onDeny = { denied = it })
        compose.onNodeWithTag("pairing-approve-${first.requestId}").assertExists()
        compose.onNodeWithTag("pairing-deny-single").assertExists().performClick()
        assertEquals(listOf(first.identity), denied)
        compose.onNodeWithTag("pairing-deny-all").assertDoesNotExist()
    }

    @Test fun multiplePendingRowsGetOnlyApproveBesideOneDenyAll() {
        page(HermesPairingUi(snapshot = HermesPairingSnapshot("work", listOf(first, second), emptyList()), loading = false))
        compose.onNodeWithTag("pairing-approve-${first.requestId}").assertExists()
        compose.onNodeWithTag("pairing-approve-${second.requestId}").assertExists()
        compose.onNodeWithTag("pairing-deny-all").assertExists()
        compose.onNodeWithTag("pairing-deny-single").assertDoesNotExist()
    }

    @Test fun anApprovedPersonCanBeRemoved() {
        val person = HermesPairingApproved("telegram", "u3", "Iris")
        var removed: HermesPairingApproved? = null
        compose.setContent {
            NativeLocalization("en") {
                BeaconTheme(false) {
                    Surface { HermesPairingPage(HermesPairingUi(snapshot = HermesPairingSnapshot("work", emptyList(), listOf(person)), loading = false),
                        true, {}, {}, {}, { removed = it }) }
                }
            }
        }
        compose.onNodeWithText("Iris").assertExists()
        compose.onNodeWithTag("pairing-remove-0").performClick()
        assertEquals("the tap only asks", null, removed)
        compose.onNodeWithTag("pairing-remove-confirm").performClick()
        assertEquals(person, removed)
    }

    @Test fun twoPeopleWithOneNameShowTheirIds() {
        val people = listOf(HermesPairingApproved("telegram", "111", "Sam"), HermesPairingApproved("telegram", "222", "Sam"))
        page(HermesPairingUi(snapshot = HermesPairingSnapshot("work", emptyList(), people), loading = false))
        compose.onNodeWithText("Telegram · 111").assertExists()
        compose.onNodeWithText("Telegram · 222").assertExists()
        compose.onNodeWithTag("pairing-remove-1").performClick()
        compose.onNodeWithText("Remove Sam · 222?").assertExists()
    }

    @Test fun anEmptyListSaysNoOneIsWaiting() {
        page(HermesPairingUi(snapshot = HermesPairingSnapshot("work", emptyList(), emptyList()), loading = false))
        compose.onNodeWithTag("pairing-empty").assertExists()
        compose.onNodeWithText("No one is waiting").assertExists()
    }

    @Test fun anOlderHermesShowsNoBrokenControls() {
        page(HermesPairingUi(loading = false, unsupported = true))
        compose.onNodeWithTag("pairing-unsupported").assertExists()
        compose.onNodeWithTag("pairing-deny-all").assertDoesNotExist()
        compose.onNodeWithTag("pairing-deny-single").assertDoesNotExist()
    }

    @Test fun receiptAndRefusalAreInlineOnThePage() {
        page(HermesPairingUi(snapshot = HermesPairingSnapshot("work", listOf(first), emptyList()), loading = false,
            receipt = "Approved", error = "Pairing changed. Nothing was denied."))
        compose.onNodeWithTag("pairing-receipt").assertExists()
        compose.onNodeWithTag("pairing-retry").assertExists()
        compose.onNodeWithText("Pairing changed. Nothing was denied.").assertExists()
    }

    @Test fun postedPushActionsStayBoundAndAreRemovedWhenResolved() {
        val context = compose.activity.applicationContext
        val manager = context.getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 33) runCatching {
            InstrumentationRegistry.getInstrumentation().uiAutomation.grantRuntimePermission(context.packageName, Manifest.permission.POST_NOTIFICATIONS)
        }
        // Beacon's own channel, made the way Beacon makes it: one made quieter here stays quieter for every test after it.
        val channel = alertingChannel(manager, "hermes-messages", context)
        val source = "a".repeat(64)
        val event = "b".repeat(64)
        val conversation = "notice:$event"
        val request = requireNotNull(pairingRequest("telegram", first.requestId))
        val tag = pushNoticeTag(source, event, conversation, "pairing_request")
        val actions = pairingActions(context, source, event, conversation, request)
        assertEquals(2, actions.size)
        val posted = NotificationCompat.Builder(context, channel)
            .setSmallIcon(dev.hermes.android.R.drawable.ic_beacon_logo).setContentTitle("Someone new wants to talk")
            .setContentText("Approve or deny it in Beacon.").also { builder -> actions.forEach(builder::addAction) }.build()
        manager.notify(tag, 1, posted)
        compose.waitUntil(5_000) { manager.activeNotifications.any { it.tag == tag && it.id == 1 } }
        assertTrue(pairingActionCurrent(context, source, event, conversation, request, "approve"))
        assertFalse(pairingActionCurrent(context, source, event, conversation, request, "invalid"))
        updatePairingNotification(context, source, event, conversation, "Approved")
        compose.waitUntil(5_000) { manager.activeNotifications.first { it.tag == tag }.notification.let { NotificationCompat.getActionCount(it) == 0 } }
        val after = manager.activeNotifications.first { it.tag == tag }.notification
        assertEquals("Approved", after.extras.getCharSequence(android.app.Notification.EXTRA_TEXT).toString())
        manager.cancel(tag, 1)
        compose.waitUntil(5_000) { manager.activeNotifications.none { it.tag == tag && it.id == 1 } }
        assertFalse(pairingActionCurrent(context, source, event, conversation, request, "approve"))
    }
}
