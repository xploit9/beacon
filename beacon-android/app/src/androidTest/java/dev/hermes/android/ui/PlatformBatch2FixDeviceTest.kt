package dev.hermes.android.ui

import android.graphics.Bitmap
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.click
import androidx.test.core.app.ApplicationProvider
import dev.hermes.android.AppState
import dev.hermes.android.BeaconApplication
import dev.hermes.android.BeaconTheme
import dev.hermes.android.BeaconViewModel
import dev.hermes.android.agentphone.DeviceAccessibility
import dev.hermes.android.core.json
import dev.hermes.android.data.AgentPhoneInstall
import dev.hermes.android.data.AgentPhoneInstallPhase
import dev.hermes.android.data.AgentPhoneInstallState
import dev.hermes.android.data.AuthContext
import dev.hermes.android.data.BeaconClient
import dev.hermes.android.uiux.gaps.appFlow
import dev.hermes.android.uiux.gaps.openSyntheticChat
import dev.hermes.android.uiux.gaps.useClient
import dev.hermes.android.uiux.gaps.withClientlessVm
import java.io.File
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/**
 * Platform batch 2 fixes on full-size screens. Captures are the real activity window, not a constrained component host.
 * Synthetic room traffic runs through the app's own client and controller against an in-process OkHttp interceptor.
 */
class PlatformBatch2FixDeviceTest {
    companion object {
        // Connect before the Compose rule's activity exists, as DeviceAccessibility requires for the first UiAutomation in the process.
        init { DeviceAccessibility.automation() }
    }

    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val app get() = ApplicationProvider.getApplicationContext<BeaconApplication>()

    private fun render(content: @Composable () -> Unit) {
        compose.setContent {
            NativeLocalization("en") {
                BeaconTheme(dark = true, skin = "default") {
                    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) { content() }
                }
            }
        }
    }

    private fun capture(name: String) {
        compose.waitForIdle()
        val automation = DeviceAccessibility.automation()
        automation.waitForIdle(350, 4_000)
        val bitmap = requireNotNull(automation.takeScreenshot()) { "No full-screen capture for $name" }
        val directory = File(requireNotNull(app.getExternalFilesDir("platform-b2-fix")), "").apply { mkdirs() }
        val file = File(directory, "$name.png")
        val saved = file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bitmap.recycle()
        assertTrue("Could not save $name", saved && file.length() > 1024)
    }

    @Test fun openChatHasNoCreateButton() = withClientlessVm(compose) { vm ->
        compose.runOnIdle { vm.openSyntheticChat("platform-b2-fix-chat", title = "Platform fix chat", raw = json("session_id" to "platform-b2-fix-chat"), scoped = true) }
        render { ChatScreen(vm) }
        compose.waitForIdle()
        compose.onNodeWithTag("message-input").assertIsDisplayed()
        compose.onNodeWithTag("conversation-transcript").assertIsDisplayed()
        compose.onAllNodesWithContentDescription("New chat").assertCountEquals(0)
        capture("open-chat")
    }

    @Test fun sharedSpaceRoomShowsSendUnobstructed() = withClientlessVm(compose) { vm ->
        val requests = Collections.synchronizedList(mutableListOf<String>())
        val origin = "https://platform-b2-fix.example"
        val owner = "synthetic-owner"
        val member = json("profile" to "coder", "member_id" to "coder", "handle" to "coder", "display_name" to "Research bot")
        val roster = json(
            "bots" to JSONArray().put(json("profile" to "coder", "title" to "Research bot", "description" to "Finds sources")),
            "spaces" to JSONArray().put(json(
                "room_id" to "fixture-room", "name" to "Review room", "members" to JSONArray().put(member), "updated_at" to 1_800_000_000L,
            )),
            "capabilities" to json("rename" to false, "delete" to false),
        )
        val room = json(
            "room" to json("room_id" to "fixture-room", "name" to "Review room", "members" to JSONArray().put(member)),
            "events" to JSONArray().put(
                json("event_id" to "fix-1", "kind" to "message.user", "payload" to json("text" to "Synthetic room message"), "created_at" to 1_800_000_000L),
            ).put(
                json("event_id" to "fix-2", "kind" to "message.member", "payload" to json("member_id" to "coder", "text" to "Synthetic research reply."), "created_at" to 1_800_000_010L),
            ),
            "driver_status" to json("running" to true, "working" to false, "counts" to json("failed" to 0), "member_activity" to JSONArray()),
            "capabilities" to json("approval" to false),
        )
        val auth = AuthContext(origin, emptyList(), owner, "default", backend = "hermes-dashboard", nativeProvider = "fixture")
        val client = BeaconClient(auth, null, persistContext = false, configureHttp = { builder ->
            builder.addInterceptor { chain ->
                val request = chain.request()
                val path = request.url.encodedPath
                requests += "${request.method} $path"
                val body: JSONObject = when {
                    request.method == "POST" && path.endsWith("/mobile/bot-mode/space/fixture-room/messages") -> json("ok" to true)
                    path.endsWith("/mobile/bot-mode/space/fixture-room") -> room
                    path.endsWith("/mobile/bot-mode") -> roster
                    else -> json("error" to "Unexpected synthetic route $path")
                }
                Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                    .body(body.toString().toResponseBody("application/json; charset=utf-8".toMediaType())).build()
            }
        })
        compose.runOnIdle {
            vm.useClient(client)
            vm.appFlow.value = AppState(origin = origin, owner = owner, profile = "default", authenticated = true, connected = false,
                tab = "More", morePage = "Bots", botModeEnabled = true, initialChatReady = true, restoringSession = false, setupComplete = true)
        }
        render { NativeBotModeScreen(vm) }
        compose.waitUntil(5_000) { vm.botMode.state.value.loaded && vm.botMode.state.value.spaces.any { it.id == "fixture-room" } }
        compose.runOnIdle { vm.openBotSpace("fixture-room") }
        compose.waitUntil(5_000) { vm.botMode.state.value.selectedSpace == "fixture-room" && !vm.botMode.state.value.loading && vm.botMode.state.value.events.isNotEmpty() }
        compose.onNodeWithTag("bot-mode-shared").assertIsDisplayed()
        compose.onAllNodesWithTag("bot-mode-create").assertCountEquals(0)
        compose.onNodeWithTag("bot-shared-composer").performTextInput("Synthetic room draft")
        compose.waitUntil(5_000) { vm.botMode.state.value.draft == "Synthetic room draft" }
        val send = compose.onNodeWithTag("bot-shared-send").assertIsDisplayed().assertIsEnabled().assertHasClickAction()
        capture("shared-space-room")
        send.performTouchInput { click() }
        compose.waitUntil(5_000) { requests.any { it == "POST /api/plugins/beacon/mobile/bot-mode/space/fixture-room/messages" } }
        assertTrue("a real touch on Send reaches the messages route", requests.any { it == "POST /api/plugins/beacon/mobile/bot-mode/space/fixture-room/messages" })
        compose.onAllNodesWithTag("bot-mode-create").assertCountEquals(0)
    }

    @Test fun emptyToolsGhostIsDecorativeInTalkBackOrder() = withClientlessVm(compose) { vm ->
        render { NativeToolSettings(vm, mcp = false) }
        compose.runOnIdle { vm.storeData("native-tools", json("items" to JSONArray())) }
        compose.waitForIdle()
        compose.onNodeWithText("No tools yet").assertIsDisplayed()
        val ghost = compose.onNodeWithTag("tools-empty-ghost", useUnmergedTree = true).fetchSemanticsNode()
        assertTrue("the ghost occupies real layout space", ghost.size.width > 0 && ghost.size.height > 0)
        assertFalse("the ghost itself has no click action", ghost.config.contains(SemanticsActions.OnClick))
        assertFalse("the ghost itself has no long-press action", ghost.config.contains(SemanticsActions.OnLongClick))
        assertFalse("the ghost itself has no content description", ghost.config.contains(SemanticsProperties.ContentDescription))
        assertTrue("the ghost text is absent from Compose semantics", compose.onAllNodesWithText("Web search").fetchSemanticsNodes().isEmpty())
        val spoken = accessibilityOrder("No tools yet")
        assertTrue("TalkBack reaches the page title; saw $spoken", spoken.any { it.contains("No tools yet") })
        assertFalse("TalkBack skips the ghost text", spoken.any { it.contains("Web search", ignoreCase = true) })
        capture("empty-tools")
    }

    @Test fun downloadAtNinetyFivePercentStaysGold() {
        val state = AgentPhoneSetupState().copy(
            stage = AgentPhoneStage.Download,
            install = AgentPhoneInstall(AgentPhoneInstallState.Running, AgentPhoneInstallPhase.Download, 95L, 100L),
            minutesLeft = 1,
        )
        val expectedGold = AtomicInteger()
        compose.setContent {
            NativeLocalization("en") {
                BeaconTheme(dark = true, skin = "default") {
                    val hues = rememberBeaconHues()
                    SideEffect { expectedGold.set(hues.ink(BeaconState.Working).toArgb()) }
                    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                        AgentPhoneSetupScreen(state, AgentPhoneSetupActions())
                    }
                }
            }
        }
        compose.waitForIdle()
        val bar = compose.onNodeWithTag("agent-phone-progress", useUnmergedTree = true)
        val progress = bar.fetchSemanticsNode().config[SemanticsProperties.ProgressBarRangeInfo]
        assertEquals("the real setup bar is at 95%", .95f, progress.current, .0001f)
        val image = bar.captureToImage().asAndroidBitmap()
        val pixel = image.getPixel(image.width / 4, image.height / 2)
        image.recycle()
        assertColorNear("a download at 95% uses working gold", expectedGold.get(), pixel)
        capture("download-95-gold")
    }

    private fun accessibilityOrder(untilTitle: String): List<String> {
        val automation = DeviceAccessibility.automation()
        val until = System.currentTimeMillis() + 5_000
        while (true) {
            val roots = automation.windows.mapNotNull { window -> window.root }.toMutableList()
            automation.rootInActiveWindow?.let { root -> if (roots.none { it == root }) roots.add(root) }
            val out = ArrayList<String>()
            fun walk(node: AccessibilityNodeInfo?) {
                if (node == null) return
                val words = listOfNotNull(node.text?.toString(), node.contentDescription?.toString())
                    .map(String::trim).filter(String::isNotBlank).joinToString(" ")
                if (words.isNotBlank()) out += words
                for (index in 0 until node.childCount) walk(node.getChild(index))
            }
            roots.forEach(::walk)
            if (out.any { it.contains(untilTitle) } || System.currentTimeMillis() >= until) return out
            compose.waitForIdle()
            Thread.sleep(150)
        }
    }

    private fun assertColorNear(what: String, expected: Int, actual: Int) {
        val distance = maxOf(
            abs(android.graphics.Color.red(expected) - android.graphics.Color.red(actual)),
            abs(android.graphics.Color.green(expected) - android.graphics.Color.green(actual)),
            abs(android.graphics.Color.blue(expected) - android.graphics.Color.blue(actual)),
        )
        assertTrue("$what: expected #${Integer.toHexString(expected)} but read #${Integer.toHexString(actual)}", distance <= 12)
    }
}
