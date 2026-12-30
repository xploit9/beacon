package dev.hermes.android.ui

import dev.hermes.android.agentphone.ClientMessage
import dev.hermes.android.agentphone.FrameHeader
import dev.hermes.android.agentphone.FrameSink
import dev.hermes.android.agentphone.ServerText
import dev.hermes.android.agentphone.StartAnswer
import dev.hermes.android.agentphone.ViewConnection
import dev.hermes.android.agentphone.ViewListener
import dev.hermes.android.agentphone.ViewSession
import dev.hermes.android.agentphone.ViewTicket
import dev.hermes.android.agentphone.ViewTransport
import dev.hermes.android.agentphone.ViewProtocol
import dev.hermes.android.agentphone.parseServerText
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Row 249: setup Go reuses open_app for the step package, and old Hermes disables the action. */
@OptIn(ExperimentalCoroutinesApi::class)
class AgentPhoneSetupGoTest {
    private class Connection(private val now: () -> Long) : ViewConnection {
        val sent = mutableListOf<Pair<Long, String>>()
        var open = true
        override fun send(text: String): Boolean { if (open) sent += now() to text; return open }
        override fun close(code: Int) { open = false }
        override fun cancel() { open = false }
    }

    private class Transport(private val now: () -> Long) : ViewTransport {
        val opened = mutableListOf<Pair<Connection, ViewListener>>()
        override suspend fun ticket() = ViewTicket("ticket")
        override fun open(ticket: ViewTicket, listener: ViewListener): ViewConnection = Connection(now).also { opened += it to listener }
        override suspend fun start(): StartAnswer = StartAnswer.Starting
        override suspend fun phoneNow() = dev.hermes.android.agentphone.PhoneNow("on", "", null)
        override suspend fun handBack(epoch: Long) {}
    }

    private class Sink : FrameSink {
        override fun submit(header: FrameHeader, data: ByteArray, done: (Boolean) -> Unit) { done(true) }
        override fun clear() {}
    }

    private class Rig {
        val scope = TestScope(StandardTestDispatcher())
        val lasting = CoroutineScope(SupervisorJob() + StandardTestDispatcher(scope.testScheduler))
        val transport = Transport { scope.testScheduler.currentTime }
        val session = ViewSession(transport, Sink(), scope, clock = { scope.testScheduler.currentTime }, lasting = lasting)
        val ui get() = session.ui.value
        val connection get() = transport.opened.last().first
        val listener get() = transport.opened.last().second
        fun run() = scope.runCurrent()
        fun accept(openApp: Boolean? = null, prompt: String? = null) {
            val state = JSONObject().put("t", "state").put("keyboard", false).put("rotation", 0).put("helper", "ready")
                .put("lease", "you").put("epoch", 17)
            if (openApp != null) state.put("open_app", openApp)
            if (prompt != null) state.put("prompt", prompt)
            listener.onText(state.toString())
            run()
        }
        fun messages() = connection.sent.map { JSONObject(it.second) }
        fun cancel() { lasting.cancel(); scope.cancel() }
    }

    private fun source(path: String): String {
        val root = listOf(".", "app", "beacon-android/app").map(::File).first { File(it, "src/main/assets/native-locales.json").isFile }
        return File(root, "src/main/java/dev/hermes/android/$path").readText().replace("\r\n", "\n")
    }

    @Test fun onlyTheAppStepsCarryAPackageForGo() {
        assertEquals("com.android.vending", AgentPhoneTask.Google.packageName)
        assertEquals("com.android.chrome", AgentPhoneTask.Chrome.packageName)
        assertEquals("com.android.chrome", AgentPhoneTask.ChromeAutofill.packageName)
        assertNull(AgentPhoneTask.Shops.packageName)
        assertEquals(listOf("google", "chrome", "chrome_autofill", "shops"), AgentPhoneTask.entries.map { it.key })
    }

    @Test fun theClientMessageIsExactAndLeavesPackageValidationToTheSession() {
        val open = JSONObject(ClientMessage.openApp("com.android.chrome"))
        assertEquals("open_app", open.getString("t"))
        assertEquals("com.android.chrome", open.getString("package"))
        assertEquals(setOf("t", "package"), open.keys().asSequence().toSet())
        assertTrue(ViewProtocol.PACKAGE.matches("com.android.chrome"))
        assertTrue(ViewProtocol.PACKAGE.matches("a." + "b".repeat(146) + ".c"))
        assertEquals("a." + "b".repeat(146) + ".c", JSONObject(ClientMessage.openApp("a." + "b".repeat(146) + ".c")).getString("package"))
        val socket = source("agentphone/ViewSocket.kt")
        val message = socket.substringAfter("fun openApp(packageName: String): String").substringBefore("private val PHASES")
        assertFalse("the message builder does not repeat ViewSession's package check", message.contains("ViewProtocol.PACKAGE"))
    }

    @Test fun stateParsesTheAdvertisedOpenAppCapability() {
        val on = parseServerText("""{"t":"state","keyboard":false,"rotation":0,"helper":"ready","lease":"you","epoch":17,"open_app":true}""") as ServerText.State
        val off = parseServerText("""{"t":"state","keyboard":false,"rotation":0,"helper":"ready","lease":"you","epoch":17}""") as ServerText.State
        assertTrue(on.openApp)
        assertFalse(off.openApp)
    }

    @Test fun openAppNeedsALiveControllingCapabilityAndAValidPackage() {
        val rig = Rig()
        try {
            assertFalse(rig.session.openApp("com.android.chrome"))
            rig.session.open(); rig.run()
            rig.listener.onOpen()
            assertFalse(rig.session.openApp("com.android.chrome"))
            rig.accept()
            rig.run()
            assertFalse("no capability yet", rig.ui.openApp)
            assertFalse(rig.session.openApp("com.android.chrome"))
            assertTrue("nothing sent before live capability", rig.messages().isEmpty())

            rig.accept(openApp = true)
            rig.run()
            assertTrue(rig.ui.openApp)
            assertFalse(rig.session.openApp("../com.android.chrome"))
            assertTrue(rig.session.openApp("com.android.chrome"))
            rig.run()
            val sent = rig.messages()
            assertEquals("open_app", sent.first().getString("t"))
            assertEquals("com.android.chrome", sent.first().getString("package"))
            assertEquals(setOf("t", "package"), sent.first().keys().asSequence().toSet())
            assertEquals(1, sent.count { it.optString("t") == "open_app" })
            assertTrue(sent.any { it.optString("t") == "refresh" })

            rig.accept(openApp = true, prompt = "usb_debugging")
            rig.run()
            assertTrue(rig.ui.prompt)
            assertFalse("prompt blocks Go", rig.session.openApp("com.android.chrome"))
            rig.run()
            assertEquals(sent.size, rig.messages().size)

            rig.accept(openApp = false)
            rig.run()
            assertFalse(rig.ui.openApp)
            assertFalse("removed capability disables Go", rig.session.openApp("com.android.chrome"))
        } finally { rig.cancel() }
    }

    @Test fun goIsWiredThroughTheExistingRoute() {
        val setup = source("ui/AgentPhoneSetup.kt")
        assertTrue(setup.contains("onGo = { task -> task.packageName?.let(onGo) }"))
        assertTrue(setup.contains("enabled = goAvailable && !row.done"))
        assertTrue(setup.contains("if (onGo != null && row.task.packageName != null)"))
        assertTrue(setup.contains("onGo = if (state.stage == AgentPhoneStage.Checklist) actions.go else null"))

        val activity = source("agentphone/AgentPhoneActivity.kt")
        assertTrue(activity.contains("LaunchedEffect(ui.phase, ui.openApp, ui.prompt)"))
        assertTrue(activity.contains("if (!model.watching && ui.phase == ViewPhase.Live && ui.openApp && !ui.prompt) model.openInitialApp()"))
        assertFalse("pendingOpenApp leaves validation to ViewSession.openApp",
            activity.contains("?.takeIf { it.length <= 150 && ViewProtocol.PACKAGE.matches(it) }"))
        assertTrue(activity.contains("fun openInitialApp()"))
        assertTrue(activity.contains("if (session.openApp(packageName)) pendingOpenApp = null"))
        assertTrue(activity.contains("openApp?.let { putExtra(EXTRA_OPEN_APP, it) }"))

        val settings = source("ui/AgentPhoneSettings.kt")
        val openSetup = settings.substringAfter("fun openSetupApp(task: AgentPhoneTask)").substringBefore("BackHandler")
        assertTrue(openSetup.contains("AgentPhoneActivity.intent(context, packageName)"))
        assertTrue(openSetup.contains("AgentPhoneLiveView.watchExtras(null, client?.scope)"))
        for (forbidden in listOf("AlertDialog", "Toast", "showToast", "controller?.notice")) assertFalse(forbidden, openSetup.contains(forbidden))
    }
}
