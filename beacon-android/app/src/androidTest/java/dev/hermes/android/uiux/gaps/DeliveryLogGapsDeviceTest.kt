package dev.hermes.android.uiux.gaps

import android.Manifest
import android.content.Context
import android.net.ConnectivityManager
import android.os.Build
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import dev.hermes.android.AppState
import dev.hermes.android.BeaconViewModel
import dev.hermes.android.push.DeliveryLog
import dev.hermes.android.push.KeepConnectedService
import dev.hermes.android.ui.NativeLocalization
import dev.hermes.android.ui.NotificationSettings
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/**
 * What the phone itself remembers about alerts (Notifications > Last alert, Heard from Hermes, held alerts). It writes the app's own
 * `notification-delivery` file, so each test starts from an empty file and puts the earlier contents back afterwards.
 */
class DeliveryLogGapsDeviceTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val prefs get() = context.getSharedPreferences("notification-delivery", Context.MODE_PRIVATE)
    private var saved: Map<String, Any?> = emptyMap()

    // The Keep connected poll's own "heard" time counts as hearing from Hermes too; clearing the log clears it, so the test puts it back.
    private val keep get() = context.getSharedPreferences(KeepConnectedService.PREFS, Context.MODE_PRIVATE)
    private var keptHeard: Long? = null

    @Before fun startEmpty() {
        saved = prefs.all
        keptHeard = keep.all[KeepConnectedService.KEY_HEARD_AT] as? Long
        assertTrue(prefs.edit().clear().commit())
    }

    @After fun putBackWhatWasThere() {
        keep.edit().apply { keptHeard?.let { putLong(KeepConnectedService.KEY_HEARD_AT, it) } ?: remove(KeepConnectedService.KEY_HEARD_AT) }.commit()
        val edit = prefs.edit().clear()
        saved.forEach { (key, value) ->
            when (value) {
                is Long -> edit.putLong(key, value)
                is Int -> edit.putInt(key, value)
                is String -> edit.putString(key, value)
                is Boolean -> edit.putBoolean(key, value)
            }
        }
        edit.commit()
    }

    private val automation get() = InstrumentationRegistry.getInstrumentation().uiAutomation

    private fun shell(command: String) = automation.executeShellCommand(command).use { out ->
        java.io.FileInputStream(out.fileDescriptor).bufferedReader().readText().trim()
    }

    private fun withPage(block: (BeaconViewModel) -> Unit) = withClientlessVm(compose) { vm ->
        compose.runOnUiThread {
            vm.appFlow.value = AppState(origin = "https://gaps.example.com", owner = "owner", profile = "default", chatProfile = "default",
                authenticated = true, connected = true, loading = false, restoringSession = false, setupComplete = true,
                tab = "More", morePage = "Notifications & Keep connected")
        }
        compose.showPage { NativeLocalization("en") { NotificationSettings(vm) } }
        block(vm)
    }

    /** Notifications with the 24-hour strip on screen, which stands there while Keep connected is on. */
    private fun withStrip(block: (BeaconViewModel) -> Unit) {
        val wasKept = KeepConnectedService.isEnabled(context)
        try {
            assertTrue(keep.edit().putBoolean(KeepConnectedService.KEY_ENABLED, true).commit())
            withPage { vm ->
                compose.onNodeWithTag("notification-last-seen").performScrollTo().assertIsDisplayed()
                block(vm)
            }
        } finally { keep.edit().putBoolean(KeepConnectedService.KEY_ENABLED, wasKept).commit() }
    }

    /** 412: the strip said nothing about when Hermes was last heard. */
    @Test fun theStripSaysWhenHermesWasLastHeard() {
        DeliveryLog.clearAccountTimes(context)
        DeliveryLog.markHeard(context, now = System.currentTimeMillis() - 5 * 3_600_000L - 60_000L)
        withStrip { compose.onNodeWithText("Heard 5 h ago", useUnmergedTree = true).assertIsDisplayed() }
    }

    /** 412: a tap on the strip did nothing. */
    @Test fun aTapOnTheStripOpensThePageWithTheDrops() = withStrip { vm ->
        assertEquals("Notifications & Keep connected", vm.ui.value.morePage)
        compose.onNodeWithTag("notification-last-seen").performClick()
        compose.waitForIdle()
        assertEquals("Connection", vm.ui.value.morePage)
    }

    /** 224: with Data Saver on, a metered network, Keep connected stopped and no exception for Beacon the page never said that Android holds it back. */
    @Test fun dataSaverHoldingBeaconBackIsNamedWithItsFixOnlyWhileItIsOn() {
        fun dataSaver(on: Boolean) = shell("cmd netpolicy set restrict-background $on")
        if (Build.VERSION.SDK_INT >= 33) automation.grantRuntimePermission(context.packageName, Manifest.permission.POST_NOTIFICATIONS)
        val network = context.getSystemService(ConnectivityManager::class.java)
        val wasOn = network.restrictBackgroundStatus != ConnectivityManager.RESTRICT_BACKGROUND_STATUS_DISABLED
        val wasKept = KeepConnectedService.isEnabled(context)
        val wasStatus = keep.getString(KeepConnectedService.KEY_STATUS, null)
        fun keptStatus(status: String?) = assertTrue(keep.edit().putString(KeepConnectedService.KEY_STATUS, status).commit())
        val wifiWasOn = shell("settings get global wifi_on") in setOf("1", "2")
        try {
            assertTrue(keep.edit().putBoolean(KeepConnectedService.KEY_ENABLED, true).commit())
            keptStatus(KeepConnectedService.STATUS_RECONNECTING)
            // Without Wi-Fi the emulator is on its mobile network, which is metered.
            shell("svc wifi disable")
            dataSaver(true)
            compose.waitUntil(15_000) { network.isActiveNetworkMetered && network.restrictBackgroundStatus == ConnectivityManager.RESTRICT_BACKGROUND_STATUS_ENABLED }
            withPage {
                fun held() = compose.onAllNodesWithText("Android is holding Beacon back", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
                compose.onNodeWithTag("notification-hero").assertIsDisplayed()
                compose.waitUntil(5_000) { held() }
                compose.onNodeWithText("Fix").assertIsDisplayed()
                // Signed out, Keep connected stops by itself: that is not Android's doing. The page looks at the phone again every 15 seconds.
                keptStatus(KeepConnectedService.STATUS_SIGNED_OUT)
                compose.waitUntil(20_000) { !held() }
                keptStatus(KeepConnectedService.STATUS_RECONNECTING)
                compose.waitUntil(20_000) { held() }
                dataSaver(false)
                // The page looks at the phone again every 15 seconds.
                compose.waitUntil(20_000) { !held() }
            }
        } finally {
            keep.edit().putBoolean(KeepConnectedService.KEY_ENABLED, wasKept).commit()
            keptStatus(wasStatus)
            dataSaver(wasOn)
            if (wifiWasOn) {
                shell("svc wifi enable")
                compose.waitUntil(20_000) { !network.isActiveNetworkMetered }
            }
        }
    }

    /** 224: Android held Beacon back overnight, and once Beacon was open again the page said nothing about it. */
    @Test fun whatAndroidHeldBackIsStillNamedWithItsTime() {
        val power = context.getSystemService(android.os.PowerManager::class.java)
        val wasExempt = power.isIgnoringBatteryOptimizations(context.packageName)
        val wasKept = KeepConnectedService.isEnabled(context)
        val wasStatus = keep.getString(KeepConnectedService.KEY_STATUS, null)
        try {
            shell("dumpsys deviceidle whitelist -${context.packageName}")
            compose.waitUntil(5_000) { !power.isIgnoringBatteryOptimizations(context.packageName) }
            assertTrue(keep.edit().putBoolean(KeepConnectedService.KEY_ENABLED, true).putString(KeepConnectedService.KEY_STATUS, KeepConnectedService.STATUS_RECONNECTING).commit())
            DeliveryLog.recordLatePush(context)
            withPage {
                fun said() = compose.onAllNodesWithText("Android held Beacon back at", substring = true, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
                compose.waitUntil(5_000) { said() }
                compose.onNodeWithText("Fix").assertIsDisplayed()
                // Allowed, the line goes. The page looks at the phone again every 15 seconds.
                shell("dumpsys deviceidle whitelist +${context.packageName}")
                compose.waitUntil(20_000) { !said() }
            }
        } finally {
            shell("dumpsys deviceidle whitelist ${if (wasExempt) "+" else "-"}${context.packageName}")
            keep.edit().putBoolean(KeepConnectedService.KEY_ENABLED, wasKept).putString(KeepConnectedService.KEY_STATUS, wasStatus).commit()
        }
    }

    @Test fun anEmptyLogHasNothingToReport() {
        assertEquals(0L, DeliveryLog.lastAlertAt(context))
        assertEquals(0, DeliveryLog.held(context))
        assertEquals(0L, DeliveryLog.droppedAt(context))
        assertNull(DeliveryLog.lastStop(context))
        assertNull(DeliveryLog.testArrivedAt(context, "any-event"))
    }

    @Test fun anAlertRemembersWhenItArrivedAndATestAlsoRemembersItsEvent() {
        DeliveryLog.recordArrival(context, "alert", "event-1", now = 1_000)
        assertEquals(1_000L, DeliveryLog.lastAlertAt(context))
        assertNull("A real alert is not a test arrival", DeliveryLog.testArrivedAt(context, "event-1"))
        DeliveryLog.recordArrival(context, "test", "event-2", now = 2_000)
        assertEquals(2_000L, DeliveryLog.lastAlertAt(context))
        assertEquals(2_000L, DeliveryLog.testArrivedAt(context, "event-2"))
    }

    @Test fun onlyTheTestsOwnEventConfirmsItAndALaterAlertDoesNotForgetIt() {
        DeliveryLog.recordArrival(context, "test", "event-2", now = 2_000)
        assertNull("Another event is not this test", DeliveryLog.testArrivedAt(context, "event-1"))
        assertNull("A blank event never matches", DeliveryLog.testArrivedAt(context, ""))
        DeliveryLog.recordArrival(context, "alert", "event-3", now = 3_000)
        assertEquals(3_000L, DeliveryLog.lastAlertAt(context))
        assertEquals("The test arrival stays confirmed after a later alert", 2_000L, DeliveryLog.testArrivedAt(context, "event-2"))
    }

    @Test fun aNewerTestReplacesTheOlderOnesEvent() {
        DeliveryLog.recordArrival(context, "test", "event-2", now = 2_000)
        DeliveryLog.recordArrival(context, "test", "event-4", now = 4_000)
        assertNull(DeliveryLog.testArrivedAt(context, "event-2"))
        assertEquals(4_000L, DeliveryLog.testArrivedAt(context, "event-4"))
    }

    @Test fun heardFromHermesIsTheNewestSignOfLife() {
        val now = System.currentTimeMillis()
        DeliveryLog.markHeard(context, now = now)
        assertEquals("The newest of the poll answer, the status read and the last alert wins", now, DeliveryLog.heardAt(context, now))
        DeliveryLog.markHeard(context, now = now + 86_400_000L)
        assertTrue("A time still to come, written while the clock was ahead, does not count", DeliveryLog.heardAt(context, now) <= now)
        DeliveryLog.markHeard(context, now = 100)
        DeliveryLog.recordArrival(context, "alert", "event-5", now = 9_000)
        assertTrue("An alert counts as hearing from Hermes", DeliveryLog.heardAt(context) >= 9_000)
    }

    @Test fun heldAlertsNeverCountBelowZeroAndDropsRememberTheirTime() {
        DeliveryLog.setHeld(context, 4)
        assertEquals(4, DeliveryLog.held(context))
        DeliveryLog.setHeld(context, -3)
        assertEquals(0, DeliveryLog.held(context))
        DeliveryLog.recordDropped(context, now = 777)
        assertEquals(777L, DeliveryLog.droppedAt(context))
    }
    @Test fun clearingForgetsTheAccountsTimesButNotWhyTheProcessStopped() {
        assertTrue(keep.edit().putLong(KeepConnectedService.KEY_HEARD_AT, 5_000).commit())
        DeliveryLog.recordArrival(context, "test", "event-9", now = 9_000)
        DeliveryLog.markHeard(context, now = 8_000)
        DeliveryLog.setHeld(context, 2)
        DeliveryLog.recordDropped(context, now = 7_000)
        DeliveryLog.recordHeldBack(context, now = 6_500)
        assertEquals(6_500L, DeliveryLog.heldBackAt(context, 9_000))
        assertEquals("A time still to come, written while the clock was ahead, is not said", 0L, DeliveryLog.heldBackAt(context, 6_000))
        assertTrue(prefs.edit().putString("stop_label", "Closed by Android").putLong("stop_at", 6_000).commit())
        assertEquals(9_000L, DeliveryLog.heardAt(context))
        DeliveryLog.clearAccountTimes(context)
        assertEquals(0L, DeliveryLog.lastAlertAt(context))
        assertEquals("Neither the status read, the poll's answer nor an alert is left to hear", 0L, DeliveryLog.heardAt(context))
        assertEquals(0, DeliveryLog.held(context))
        assertEquals(0L, DeliveryLog.droppedAt(context))
        assertEquals("nor what Android did while that account was signed in", 0L, DeliveryLog.heldBackAt(context, 9_000))
        assertNull(DeliveryLog.testArrivedAt(context, "event-9"))
        assertEquals("Why the process stopped belongs to the phone, not the account", "Closed by Android" to 6_000L, DeliveryLog.lastStop(context))
    }

    @Test fun signingOutClearsThemEvenWhenKeepConnectedWasNeverOn() = kotlinx.coroutines.runBlocking {
        DeliveryLog.recordArrival(context, "alert", "event-10", now = 3_000)
        DeliveryLog.markHeard(context, now = 4_000)
        // An origin Keep connected never ran for: it stops nothing, but the next account must not read this account's times.
        val name = "retirement-${java.util.UUID.randomUUID()}"
        val scoped = object : android.content.ContextWrapper(context) {
            override fun getSharedPreferences(ignored: String, mode: Int) = context.getSharedPreferences(name, mode)
        }
        val auth = dev.hermes.android.data.AuthContext("https://gaps.example.com", emptyList(), "synthetic-owner", backend = "hermes-dashboard",
            bearer = dev.hermes.android.data.NativeBearerRecord("synthetic-access", "synthetic-refresh", 4_000_000_000, "https://gaps.example.com", "synthetic-owner", "default", "fixture"))
        try {
            val store = dev.hermes.android.data.AuthStore(scoped, dev.hermes.android.data.AppCipher())
            store.write(auth)
            val retired = store.retireIfUnchanged(auth.scope(), store.authorityEpoch.readVersion())
            KeepConnectedService.onUserSignedOut(context, requireNotNull(retired.authority))
        } finally { context.deleteSharedPreferences(name) }
        assertEquals(0L, DeliveryLog.lastAlertAt(context))
        assertEquals(0L, DeliveryLog.heardAt(context))
    }
}
