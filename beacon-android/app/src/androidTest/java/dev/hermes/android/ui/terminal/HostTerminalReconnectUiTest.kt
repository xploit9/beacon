package dev.hermes.android.ui.terminal

import dev.hermes.android.AppState
import dev.hermes.android.BeaconViewModel
import dev.hermes.android.data.BeaconClient
import dev.hermes.android.uiux.failures.FailureTour
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test

/** Row 471: the shell on the PC runs on through everything but the end of the sign-in. Run with `--arg native_ui_probe=1`. */
class HostTerminalReconnectUiTest : FailureTour() {
    private val shell = "T".repeat(43)

    @Test fun aReconnectLeavesTheShellRunningAndASignOutClosesIt() = tour(savedSignIn = true) { vm, fixture ->
        val transport = shellOf(vm)
        val before = compose.runOnIdle { vm.client }

        // The network went and the sign-in stayed; the first attempt comes too early, one is left half way, and then it is back.
        fixture.refuseConnection = true
        compose.runOnIdle {
            flow<AppState>(vm, "_ui").value = vm.ui.value.copy(connected = false)
            vm.connect(vm.ui.value.origin)
        }
        compose.waitUntil(30_000) { vm.client == null && !vm.ui.value.loading }
        compose.runOnIdle { vm.connect(vm.ui.value.origin); vm.foreground(false); vm.foreground(true) }
        fixture.refuseConnection = false
        compose.runOnIdle { vm.connect(vm.ui.value.origin) }
        compose.waitUntil(30_000) { vm.client != null && vm.client !== before && vm.ui.value.run { connected && !loading } }
        assertEquals(emptyList<String?>(), transport.closed.toList())
        open(vm)
        assertEquals("the same shell is attached again", shell, transport.lastDial()["attach"])

        compose.runOnIdle { vm.reopenSetupWizard() }
        compose.waitForIdle()
        compose.runOnIdle { vm.cancelSetupWizard() }
        compose.waitForIdle()
        assertEquals("Change server, then Back", emptyList<String?>(), transport.closed.toList())

        compose.runOnIdle { vm.logout() }
        compose.waitUntil(15_000) { transport.closed.isNotEmpty() }
        assertEquals(listOf<String?>(shell), transport.closed.toList())
    }

    @Test fun aLapsedSignInDoesNotEndTheShell() = tour(savedSignIn = true) { vm, fixture ->
        val transport = shellOf(vm)
        fixture.webappRefusesSignIn = true
        compose.runOnIdle { vm.refreshSessions() }
        compose.waitUntil(30_000) { vm.ui.value.signInLapsed }
        compose.waitForIdle()
        assertEquals(emptyList<String?>(), transport.closed.toList())
    }

    private fun shellOf(vm: BeaconViewModel) = HostTerminalReattachUiTest.FakeTransport(shell, "A".repeat(43)).also { transport ->
        compose.runOnIdle { field(vm, "hostTerminals", HostTerminalSessions<BeaconClient>(kotlinx.coroutines.MainScope()) { _, _ -> transport }) }
        open(vm)
    }

    private fun open(vm: BeaconViewModel) {
        val controller = compose.runOnIdle {
            val client = checkNotNull(vm.client)
            val account = hostTerminalAccount(client.auth, client.scope, true)
            assertNotNull(account)
            vm.hostTerminalTabs(client, account!!).current!!.controller.also {
                it.unlock()
                it.prepare(HostTerminalReattachUiTest.IgnoreSink, client.scope.profile, 80, 24)
            }
        }
        compose.waitUntil(10_000) { controller.state.value.phase == HostTerminalPhase.Open }
    }
}
