package dev.hermes.android.ui

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import dev.hermes.android.BeaconApplication
import dev.hermes.android.BeaconViewModel
import dev.hermes.android.NativeExperienceFixture
import dev.hermes.android.data.KANBAN_BOARDS_KEY
import dev.hermes.android.data.kanbanBoardKey
import dev.hermes.android.uiux.gaps.appFlow
import dev.hermes.android.uiux.gaps.dataFlow
import dev.hermes.android.uiux.gaps.useClient
import dev.hermes.android.uiux.gaps.withClientlessVm
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Rule
import org.junit.Test

/**
 * Row 19 (post-audit Should 12): the real ViewModel's board poll against the synthetic fixture. It reads the running boards one
 * after another on the one client, and stores a board document only when Hermes' latest event moved. Synthetic data only.
 */
class RunningNowBoardsDeviceTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun theBoardPollReadsOneBoardAtATimeAndStoresOnlyWhatChanged() = withClientlessVm(compose) { vm ->
        check(InstrumentationRegistry.getArguments().getString("native_ui_probe") == "1") { "Explicit synthetic UI probe flag required" }
        val app = ApplicationProvider.getApplicationContext<BeaconApplication>()
        val fixture = NativeExperienceFixture()
        runBlocking { app.auth.persist(fixture.client.auth) }
        try {
            compose.runOnIdle {
                vm.useClient(fixture.client)
                BeaconViewModel::class.java.getDeclaredField("originGeneration").apply { isAccessible = true }.setInt(vm, 100)
                vm.appFlow.update {
                    it.copy(origin = fixture.scope.origin, owner = fixture.scope.owner, profile = fixture.scope.profile,
                        authenticated = true, connected = true)
                }
            }
            // Both boards report one running task, and each answer is held long enough for an overlapping pair to show.
            fixture.boardRunning = 1
            fixture.boardEventId = 7L
            fixture.boardAnswerDelayMs = 150L

            runBlocking { vm.refreshRunningBoards() }
            val firstSummary = checkNotNull(vm.dataFlow.value[KANBAN_BOARDS_KEY]) { "the boards summary is stored" }
            val firstDefault = checkNotNull(vm.dataFlow.value[kanbanBoardKey("default")]) { "each running board's document is stored" }
            val firstWork = checkNotNull(vm.dataFlow.value[kanbanBoardKey("work")]) { "each running board's document is stored" }
            assertEquals("one read per running board", 2, fixture.boardReads.get())
            assertEquals("a board is read only after the previous one answered", 1, fixture.maxOpenBoardReads)

            runBlocking { vm.refreshRunningBoards() }
            assertEquals("an unchanged poll still asks Hermes", 4, fixture.boardReads.get())
            assertSame("an unmoved latest_event_id stores nothing new", firstDefault, vm.dataFlow.value[kanbanBoardKey("default")])
            assertSame("an unmoved latest_event_id stores nothing new", firstWork, vm.dataFlow.value[kanbanBoardKey("work")])
            assertSame("an unchanged summary stores nothing new", firstSummary, vm.dataFlow.value[KANBAN_BOARDS_KEY])

            fixture.boardEventId = 8L
            runBlocking { vm.refreshRunningBoards() }
            val moved = checkNotNull(vm.dataFlow.value[kanbanBoardKey("default")])
            assertNotSame("a moved event id replaces the stored document", firstDefault, moved)
            assertEquals(8L, moved.optLong("latest_event_id"))
        } finally {
            compose.runOnUiThread { fixture.client.closeNative() }
            runBlocking { app.auth.remove(fixture.scope.origin) }
        }
    }
}
