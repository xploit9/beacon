package dev.hermes.android.ui

import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.core.app.ApplicationProvider
import dev.hermes.android.*
import dev.hermes.android.agentphone.AgentPhoneViewScreen
import dev.hermes.android.agentphone.ViewActions
import dev.hermes.android.agentphone.ViewPhase
import dev.hermes.android.agentphone.ViewUi
import dev.hermes.android.agentphone.ShownFrame
import dev.hermes.android.data.KANBAN_BOARDS_KEY
import dev.hermes.android.data.kanbanBoardKey
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import dev.hermes.android.core.json
import dev.hermes.android.uiux.gaps.appFlow
import dev.hermes.android.uiux.gaps.chatFlow
import dev.hermes.android.uiux.gaps.openSyntheticChat
import dev.hermes.android.uiux.gaps.stateFlowNamed
import dev.hermes.android.uiux.gaps.withClientlessVm
import dev.hermes.android.voice.CallState
import org.junit.Rule
import org.junit.Test
import java.io.File

class LayoutFoldTourTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun captureMainScreens() = withClientlessVm(compose) { vm ->
        val args = InstrumentationRegistry.getArguments()
        val variant = args.getString("layoutVariant", "dark")!!
        val orientation = args.getString("layoutOrientation", "upright")!!
        require(variant in setOf("dark", "light", "arabic", "large"))
        require(orientation in setOf("upright", "sideways"))
        val screen = mutableStateOf("chat")
        runBlocking { ApplicationProvider.getApplicationContext<BeaconApplication>().readTranslations(if (variant == "arabic") "ar" else "en") }
        val phoneBitmap = Bitmap.createBitmap(360, 720, Bitmap.Config.ARGB_8888).apply {
            eraseColor(android.graphics.Color.rgb(240, 242, 246))
            val canvas = android.graphics.Canvas(this)
            val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply { color = android.graphics.Color.DKGRAY; textSize = 32f }
            canvas.drawText("Example app", 28f, 75f, paint)
            paint.color = android.graphics.Color.WHITE
            canvas.drawRoundRect(20f, 110f, 340f, 240f, 18f, 18f, paint)
            canvas.drawRoundRect(20f, 260f, 340f, 390f, 18f, 18f, paint)
        }
        val phoneFrame = ShownFrame(phoneBitmap.asImageBitmap(), 360, 720, 0, 1)
        compose.runOnIdle {
            vm.openSyntheticChat("layout-synthetic", "Planning", scoped = true)
            vm.appFlow.value = vm.appFlow.value.copy(tab = "Chat", showSessions = true, morePage = "App updates",
                sessions = listOf(json("id" to "layout-synthetic", "title" to "Planning", "profile" to "default")))
            vm.chatFlow.value = vm.chatFlow.value.copy(messages = listOf(
                Message.from(json("role" to "user", "content" to "Plan a quiet weekend", "row_id" to 1), 0, "layout-synthetic"),
                Message.from(json("role" to "assistant", "content" to "A walk, a museum and dinner.", "row_id" to 2), 1, "layout-synthetic")))
            vm.stateFlowNamed<TextFieldValue>("_composer").value = TextFieldValue("A draft stays here", TextRange(2, 7))
            vm.storeData(KANBAN_BOARDS_KEY, json("current" to "default", "boards" to JSONArray().put(json("slug" to "default", "name" to "Example board"))))
            vm.storeData(kanbanBoardKey("default"), json("columns" to JSONArray()
                .put(json("name" to "todo", "tasks" to JSONArray().put(json("id" to "task-1", "title" to "Plan the trip"))))
                .put(json("name" to "done", "tasks" to JSONArray().put(json("id" to "task-2", "title" to "Choose dates"))))))
        }
        compose.setContent {
            val density = LocalDensity.current
            CompositionLocalProvider(
                LocalDensity provides Density(density.density, if (variant == "large") 1.3f else 1f),
                LocalLayoutDirection provides if (variant == "arabic") LayoutDirection.Rtl else LayoutDirection.Ltr,
            ) {
                NativeLocalization(if (variant == "arabic") "ar" else "en") {
                    BeaconTheme(dark = variant == "dark" || variant == "arabic") {
                        Box(Modifier.fillMaxSize().safeDrawingPadding().testTag("scene-${screen.value}")) {
                        when (screen.value) {
                            "chat" -> AdaptiveCallNavigation(rememberDrawerState(androidx.compose.material3.DrawerValue.Closed), true, navigation = { SessionList(vm) }) { ChatScreen(vm) }
                            "drawer", "drawer-history" -> AdaptiveCallNavigation(rememberDrawerState(androidx.compose.material3.DrawerValue.Open), true, navigation = {
                                SessionList(vm, Modifier.fillMaxSize().testTag("tour-drawer-list"), beforeHistory = { SidebarNavigation(vm) })
                            }) { ChatScreen(vm) }
                            "history" -> SessionList(vm)
                            "settings" -> MoreScreen(vm)
                            "call" -> LiveCallSurface(CallState(active = true, state = "listening", callId = "synthetic"),
                                CallUiActions({}, {}, {}, {}, {}, {}), false, onConversation = {}) { }
                            "setup" -> SetupShell(2, uiText("Connect"), content = { Text(uiText("Connection")) }, actions = { Button(onClick = {}) { Text(uiText("Continue")) } })
                            "agent-phone" -> AgentPhoneViewScreen(ViewUi(phase = ViewPhase.Live, hasFrame = true), phoneFrame, "Beacon", ViewActions(), checklist = { Text(uiText("Setup steps")) })
                            "tasks" -> KanbanScreen(vm)
                            "bot-mode" -> MoreScreen(vm)
                        }
                        }
                    }
                }
            }
        }
        val folder = File(requireNotNull(compose.activity.getExternalFilesDir("layout-s3")), "$variant-$orientation").apply { mkdirs() }
        for (name in listOf("chat", "drawer", "drawer-history", "history", "settings", "call", "setup", "agent-phone", "tasks", "bot-mode")) {
            compose.runOnIdle {
                if (name == "bot-mode") { vm.storeData("bot-mode:roster", org.json.JSONObject()); vm.appFlow.value = vm.appFlow.value.copy(tab = "More", morePage = "Bots", botModeEnabled = true) }
                screen.value = name
            }
            compose.waitForIdle()
            compose.onNodeWithTag("scene-$name").assertExists()
            if (name == "chat") { compose.onNodeWithTag("message-input").assertIsDisplayed(); compose.onNodeWithTag("message-send").assertIsDisplayed() }
            if (name == "drawer") {
                compose.onNodeWithTag("navigation-profile").assertIsDisplayed()
                compose.onNodeWithTag("navigation-new-chat").assertIsDisplayed()
                compose.onNodeWithTag("navigation-new-thread").assertIsDisplayed()
                if (variant != "arabic") for (label in listOf("New chat", "New thread", "Schedules")) {
                    val nodes = compose.onAllNodesWithText(label, useUnmergedTree = true)
                    check(nodes.fetchSemanticsNodes().isNotEmpty()) { "Missing drawer label: $label" }
                    val layouts = mutableListOf<TextLayoutResult>()
                    nodes[0].performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
                    check(layouts.isNotEmpty() && !layouts.single().didOverflowHeight && (0 until layouts.single().lineCount).none { layouts.single().isLineEllipsized(it) }) { "Clipped drawer label: $label" }
                }
            }
            if (name == "drawer-history") {
                compose.onNodeWithTag("tour-drawer-list").performScrollToNode(hasTestTag("history-folder:threads"))
                val tops = listOf("history-folder:all", "history-folder:pinned", "history-folder:threads").map { compose.onNodeWithTag(it).fetchSemanticsNode().boundsInRoot.top }
                check(tops.max() - tops.min() < 2f) { "History filters wrapped: $tops" }
            }
            if (name == "call") compose.onNodeWithTag("beacon-hang-up").assertIsDisplayed()
            if (name == "bot-mode") {
                compose.onNodeWithTag("bot-mode-home").assertExists()
                if (compose.onAllNodesWithTag("bot-mode-home-team").fetchSemanticsNodes().isNotEmpty()) {
                    compose.onNodeWithTag("bot-mode-home-activity").assertExists()
                } else {
                    compose.onNodeWithTag("bot-mode-home-list").assertExists()
                }
            }
            val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
            automation.waitForIdle(400, 4000)
            requireNotNull(automation.takeScreenshot()).recycle()
            Thread.sleep(350)
            compose.waitForIdle()
            val image = requireNotNull(automation.takeScreenshot())
            File(folder, "$name.png").outputStream().use { check(image.compress(Bitmap.CompressFormat.PNG, 100, it)) }
            image.recycle()
        }
    }
}


