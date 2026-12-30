package dev.hermes.android.ui

import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import dev.hermes.android.BeaconViewModel
import dev.hermes.android.NativeExperienceFixture
import dev.hermes.android.core.json
import dev.hermes.android.core.rows
import dev.hermes.android.core.string
import dev.hermes.android.data.historyFilterRequest
import dev.hermes.android.uiux.gaps.appFlow
import dev.hermes.android.uiux.gaps.useClient
import dev.hermes.android.uiux.gaps.withClientlessVm
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import kotlinx.coroutines.runBlocking
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class HistoryRefreshThreadUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    /** A History refresh writes the whole list out off the main thread, so a tap or a letter is not held behind a long list. */
    @Test fun aHistoryRefreshWritesTheListOutOffTheMainThread() = withClientlessVm(compose) { vm ->
        val fixture = NativeExperienceFixture("synthetic-owner-${System.nanoTime()}")
        val onMain = AtomicInteger()
        val offMain = AtomicInteger()
        // org.json writes an unknown value out through toString, so this counts every write-out of a list that holds it.
        val counted = object { override fun toString(): String { (if (Looper.getMainLooper().isCurrentThread) onMain else offMain).incrementAndGet(); return "row" } }
        try {
            // The connect this case leaves out opens the saved lists; until then none is kept.
            runBlocking { vm.screens.open(fixture.scope) }
            compose.runOnIdle {
                vm.useClient(fixture.client)
                val scope = fixture.scope
                vm.appFlow.value = vm.appFlow.value.copy(origin = scope.origin, owner = scope.owner, profile = scope.profile, authenticated = true, connected = true)
                // A chat confirmed in this run stands in the list before Hermes lists it.
                @Suppress("UNCHECKED_CAST")
                val confirmed = BeaconViewModel::class.java.getDeclaredField("confirmedSessions").apply { isAccessible = true }.get(vm) as MutableMap<String, JSONObject>
                confirmed["${scope.key}:counted-chat"] = json("session_id" to "counted-chat", "profile" to scope.profile, "extra" to counted)
                vm.refreshSessions("")
            }
            val request = historyFilterRequest("", archived = false, threads = false, hidden = vm.preferences.value.historyHiddenSources.sorted().joinToString(","),
                order = vm.preferences.value.historyOrder, allProfiles = false)
            compose.waitUntil(20_000) {
                vm.screens.exact(fixture.scope, "history-filter", request)?.value?.rows("sessions").orEmpty().any { it.string("session_id") == "counted-chat" }
            }
            compose.waitForIdle()
            assertEquals("write-outs of the list on the main thread", 0, onMain.get())
            assertTrue("the list was written out", offMain.get() > 0)
        } finally {
            compose.runOnIdle { vm.useClient(null); fixture.client.closeNative() }
        }
    }
}
