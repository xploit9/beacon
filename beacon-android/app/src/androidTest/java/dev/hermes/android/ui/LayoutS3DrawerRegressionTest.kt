package dev.hermes.android.ui

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import dev.hermes.android.BeaconRoot
import dev.hermes.android.BeaconTheme
import dev.hermes.android.core.json
import dev.hermes.android.data.BotModeBot
import dev.hermes.android.data.BotModePreview
import dev.hermes.android.data.BotModeSpace
import dev.hermes.android.data.NativeBotModeState
import dev.hermes.android.uiux.gaps.GapsOwner
import dev.hermes.android.uiux.gaps.appFlow
import dev.hermes.android.uiux.gaps.openSyntheticChat
import dev.hermes.android.uiux.gaps.useClient
import dev.hermes.android.uiux.gaps.withClientlessVm
import dev.hermes.android.data.AuthContext
import dev.hermes.android.data.BeaconClient
import dev.hermes.android.voice.CallState
import kotlinx.coroutines.flow.MutableStateFlow
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import java.util.concurrent.atomic.AtomicInteger
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class LayoutS3DrawerRegressionTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @androidx.compose.runtime.Composable
    private fun testWindow(width: Int, height: Int, content: @androidx.compose.runtime.Composable () -> Unit) {
        CompositionLocalProvider(LocalWindowInfo provides testWindowInfo(width.toFloat(), height.toFloat())) {
            NativeLocalization("en") { BeaconTheme { Box(Modifier.requiredSize(width.dp, height.dp)) { content() } } }
        }
    }

    @androidx.compose.runtime.Composable
    private fun testWindow(width: Int, height: Int, fontScale: Float, content: @androidx.compose.runtime.Composable () -> Unit) {
        val density = LocalDensity.current.density
        CompositionLocalProvider(
            LocalDensity provides Density(density, fontScale),
            LocalWindowInfo provides testWindowInfo(width.toFloat(), height.toFloat(), density),
        ) {
            NativeLocalization("en") { BeaconTheme { Box(Modifier.requiredSize(width.dp, height.dp)) { content() } } }
        }
    }

    private fun phone(content: @androidx.compose.runtime.Composable () -> Unit) = compose.setContent { testWindow(360, 740, content) }

    @Test fun backDuringCallOpensHistory() = withClientlessVm(compose) { vm ->
        val before = vm.app.calls.state.value
        val owner = vm.app.calls.ownerScope
        try {
            compose.runOnIdle {
                vm.openSyntheticChat("layout-drawer", scoped = true)
                vm.appFlow.value = vm.appFlow.value.copy(setupWizard = false, setupComplete = true, initialChatReady = true, tab = "Chat", showSessions = false)
                vm.app.calls.ownerScope = GapsOwner
                vm.app.calls.update { CallState(active = true, state = "listening", callId = "synthetic", conversationScope = GapsOwner.session("layout-drawer")) }
            }
            phone { BeaconRoot(vm) }
            compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
            compose.onNodeWithTag("navigation-menu").assertIsDisplayed()
        } finally {
            compose.runOnIdle { vm.app.calls.update { before }; vm.app.calls.ownerScope = owner }
        }
    }

    @Test fun settingsPagePickClosesDrawer() = withClientlessVm(compose) { vm ->
        compose.runOnIdle {
            vm.openSyntheticChat("layout-drawer", scoped = true)
            vm.appFlow.value = vm.appFlow.value.copy(setupWizard = false, setupComplete = true, initialChatReady = true, tab = "More", morePage = "", showSessions = false)
        }
        phone { BeaconRoot(vm) }
        compose.onNodeWithTag("navigation-toggle").performClick()
        compose.onNodeWithTag("navigation-vault").performClick()
        compose.onNodeWithTag("navigation-menu").assertIsNotDisplayed()
    }

    @Test fun backFromSettingsReturnsToTheListItWasOpenedFrom() = withClientlessVm(compose) { vm ->
        compose.runOnIdle {
            vm.openSyntheticChat("layout-drawer", scoped = true)
            vm.appFlow.value = vm.appFlow.value.copy(setupWizard = false, setupComplete = true, initialChatReady = true, tab = "Chat", showSessions = false)
        }
        phone { BeaconRoot(vm) }
        compose.onNodeWithTag("navigation-toggle").performClick()
        compose.onNodeWithTag("navigation-settings").performClick()
        compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
        compose.runOnIdle { assertEquals("Chat", vm.ui.value.tab); assertTrue(vm.ui.value.showSessions) }
        compose.onNodeWithTag("navigation-menu").assertIsDisplayed()
    }

    @Test fun settingsDrawerRemainsOpenAfterStateRestoration() = withClientlessVm(compose) { vm ->
        compose.runOnIdle {
            vm.openSyntheticChat("layout-drawer", scoped = true)
            vm.appFlow.value = vm.appFlow.value.copy(setupWizard = false, setupComplete = true, initialChatReady = true, tab = "More", morePage = "", showSessions = false)
        }
        val restoration = StateRestorationTester(compose)
        restoration.setContent { testWindow(360, 740) { BeaconRoot(vm); DisposableEffect(Unit) { onDispose { vm.toggleSessions(false); vm.listSettled = false } } } }
        compose.onNodeWithTag("navigation-toggle").performClick()
        compose.onNodeWithTag("navigation-menu").assertIsDisplayed()
        restoration.emulateSavedInstanceStateRestore()
        compose.onNodeWithTag("navigation-menu").assertIsDisplayed()
    }

    @Test fun settingsDrawerRemainsClosedAfterStateRestoration() = withClientlessVm(compose) { vm ->
        compose.runOnIdle {
            vm.openSyntheticChat("layout-drawer", scoped = true)
            vm.appFlow.value = vm.appFlow.value.copy(setupWizard = false, setupComplete = true, initialChatReady = true, tab = "More", morePage = "", showSessions = false)
        }
        val restoration = StateRestorationTester(compose)
        restoration.setContent { testWindow(360, 740) { BeaconRoot(vm) } }
        compose.onNodeWithTag("navigation-menu").assertIsNotDisplayed()
        restoration.emulateSavedInstanceStateRestore()
        compose.onNodeWithTag("navigation-menu").assertIsNotDisplayed()
    }

    @Test fun openingSettingsDrawerRefreshesHistory() = withClientlessVm(compose) { vm ->
        val reads = AtomicInteger()
        val auth = AuthContext(GapsOwner.origin, emptyList(), GapsOwner.owner, GapsOwner.profile, backend = "hermes-dashboard", nativeProvider = "fixture")
        val client = BeaconClient(auth, null, persistContext = false, configureHttp = { builder ->
            builder.addInterceptor { chain ->
                val request = chain.request()
                check(request.url.host == "gaps.example.com")
                if (request.url.encodedPath == "/api/sessions") reads.incrementAndGet()
                Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("Synthetic")
                    .body("{\"sessions\":[]}".toResponseBody("application/json".toMediaType())).build()
            }
        })
        try {
            compose.runOnIdle {
                vm.openSyntheticChat("layout-drawer", scoped = true)
                vm.appFlow.value = vm.appFlow.value.copy(setupWizard = false, setupComplete = true, initialChatReady = true, tab = "More", morePage = "", showSessions = false)
                vm.useClient(client)
            }
            phone { BeaconRoot(vm) }
            compose.waitUntil(10_000) { reads.get() > 0 && !vm.ui.value.historyLoading }
            val before = reads.get()
            compose.onNodeWithTag("navigation-toggle").performClick()
            compose.waitUntil(10_000) { reads.get() > before }
        } finally { compose.runOnIdle { vm.useClient(null) } }
    }

    @Test fun uprightFoldShowsCallAndConversationTogether() = withClientlessVm(compose) { vm ->
        val before = vm.app.calls.state.value
        val owner = vm.app.calls.ownerScope
        try {
            compose.runOnIdle {
                vm.openSyntheticChat("layout-drawer", scoped = true)
                vm.appFlow.value = vm.appFlow.value.copy(setupWizard = false, setupComplete = true, initialChatReady = true, tab = "Chat", showSessions = false)
                vm.app.calls.ownerScope = GapsOwner
                vm.app.calls.update { CallState(active = true, state = "listening", callId = "synthetic", conversationScope = GapsOwner.session("layout-drawer")) }
            }
            compose.setContent { testWindow(724, 784) { BeaconRoot(vm) } }
            compose.onNodeWithTag("beacon-call-hero").assertIsDisplayed()
            compose.onNodeWithTag("conversation-transcript").assertIsDisplayed()
        } finally { compose.runOnIdle { vm.app.calls.update { before }; vm.app.calls.ownerScope = owner } }
    }

    @Test fun pinnedTabletSidebarStaysOpenWhenSettingsFits() = withClientlessVm(compose) { vm ->
        compose.runOnIdle {
            vm.openSyntheticChat("layout-drawer", scoped = true)
            vm.appFlow.value = vm.appFlow.value.copy(setupWizard = false, setupComplete = true, initialChatReady = true, tab = "Chat", showSessions = true)
        }
        compose.setContent { testWindow(1200, 900) { BeaconRoot(vm) } }
        compose.onNodeWithTag("beacon-persistent-navigation").assertExists()
        compose.onNodeWithTag("navigation-settings").performClick()
        compose.onNodeWithTag("beacon-persistent-navigation").assertExists()
        compose.runOnIdle { assertEquals("More", vm.ui.value.tab) }
    }

    private fun botsFromSettings(width: Int, height: Int) = withClientlessVm(compose) { vm ->
        compose.runOnIdle {
            vm.openSyntheticChat("layout-bots", scoped = true)
            vm.storeData("bot-mode:roster", org.json.JSONObject())
            vm.appFlow.value = vm.appFlow.value.copy(setupWizard = false, setupComplete = true, initialChatReady = true, tab = "More", morePage = "", showSessions = false, botModeEnabled = true)
        }
        compose.setContent { testWindow(width, height) { BeaconRoot(vm) } }
        compose.onNodeWithTag("settings-wide-list").assertExists()
        compose.runOnIdle { vm.showBotMode() }
        compose.onNodeWithTag("settings-wide-list").assertDoesNotExist()
        compose.onNodeWithTag("bot-mode-home-team").assertWidthIsAtLeast(300.dp)
    }

    @Test fun botsFromSettingsOnUprightFold() = botsFromSettings(724, 784)
    @Test fun botsFromSettingsOnSidewaysFold() = botsFromSettings(784, 724)

    @Suppress("UNCHECKED_CAST")
    private fun botState(vm: dev.hermes.android.BeaconViewModel) =
        vm.botMode.javaClass.getDeclaredField("mutable").apply { isAccessible = true }.get(vm.botMode) as MutableStateFlow<NativeBotModeState>

    private fun captureBotsFromSettings(width: Int, height: Int, fontScale: Float) = withClientlessVm(compose) { vm ->
        compose.runOnIdle {
            vm.openSyntheticChat("layout-bots-capture", scoped = true)
            vm.storeData("bot-mode:roster", JSONObject())
            vm.appFlow.value = vm.appFlow.value.copy(setupWizard = false, setupComplete = true, initialChatReady = true, tab = "More", morePage = "", showSessions = false, botModeEnabled = true)
        }
        compose.setContent { testWindow(width, height, fontScale) { BeaconRoot(vm) } }
        compose.onNodeWithTag("settings-wide-list").assertExists()
        compose.runOnIdle { vm.showBotMode() }
        compose.onNodeWithTag("settings-wide-list").assertDoesNotExist()
        compose.runOnIdle {
            botState(vm).value = NativeBotModeState(
                bots = listOf(BotModeBot("default", "Default", "Your main assistant"), BotModeBot("coder", "Coder", "Reviews code")),
                spaces = listOf(BotModeSpace("room-1", "Review room", listOf("default", "coder"), 1_700_000_000L, BotModePreview("coder", "Looks good to me"))),
                loaded = true,
            )
            val at = java.time.OffsetDateTime.now().plusMinutes(45).plusSeconds(30).toString()
            vm.storeData("crons", json("jobs" to JSONArray(listOf(
                json("id" to "news", "name" to "Morning news", "enabled" to true, "state" to "scheduled", "next_run_at" to at, "prompt" to "Example"),
                json("id" to "review", "name" to "Code review", "enabled" to true, "state" to "scheduled", "next_run_at" to at, "prompt" to "Example", "profile" to "coder"),
            ))))
        }
        compose.waitForIdle()
        compose.onNodeWithTag("bot-mode-home-team").assertWidthIsAtLeast(300.dp)
        compose.onNodeWithTag("teammate-row:default").assertExists()
        compose.onNodeWithTag("up-next:news").assertExists()
        val image = requireNotNull(InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot())
        val folder = requireNotNull(compose.activity.getExternalFilesDir("layout-s3-routed")).apply { mkdirs() }
        folder.resolve("routed-$width-${if (fontScale > 1f) "large" else "normal"}.png").outputStream().use {
            check(image.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it))
        }
        image.recycle()
    }

    @Test fun routedBotModeUprightNormal() = captureBotsFromSettings(724, 784, 1f)
    @Test fun routedBotModeUprightLarge() = captureBotsFromSettings(724, 784, 1.3f)
    @Test fun routedBotModeSidewaysNormal() = captureBotsFromSettings(784, 724, 1f)
    @Test fun routedBotModeSidewaysLarge() = captureBotsFromSettings(784, 724, 1.3f)

    @Test fun settingsClosesPinnedSidebarWhenItDoesNotFit() = withClientlessVm(compose) { vm ->
        compose.runOnIdle {
            vm.openSyntheticChat("layout-drawer", scoped = true)
            vm.appFlow.value = vm.appFlow.value.copy(setupWizard = false, setupComplete = true, initialChatReady = true, tab = "Chat", showSessions = true)
        }
        compose.setContent { testWindow(1000, 800) { BeaconRoot(vm) } }
        compose.onNodeWithTag("beacon-persistent-navigation").assertExists()
        compose.onNodeWithTag("navigation-settings").performClick()
        compose.runOnIdle { assertFalse(vm.ui.value.showSessions) }
    }


    @Test fun backFromBotModeWithPinnedSidebarKeepsActivityOpen() = withClientlessVm(compose) { vm ->
        compose.runOnIdle {
            vm.openSyntheticChat("layout-bots", scoped = true)
            vm.storeData("bot-mode:roster", org.json.JSONObject())
            vm.appFlow.value = vm.appFlow.value.copy(setupWizard = false, setupComplete = true, initialChatReady = true, tab = "More", morePage = "Bots", showSessions = true, botModeEnabled = true)
        }
        compose.setContent { testWindow(1200, 900) { BeaconRoot(vm) } }
        compose.onNodeWithTag("beacon-persistent-navigation").assertExists()
        compose.onNodeWithTag("bot-mode-home").assertExists()
        compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
        compose.runOnIdle { assertFalse(compose.activity.isFinishing) }
    }


    @Test fun backFromBotChatCallOnSidewaysFoldKeepsActivityOpen() = withClientlessVm(compose) { vm ->
        val before = vm.app.calls.state.value
        val owner = vm.app.calls.ownerScope
        try {
            compose.runOnIdle {
                vm.openSyntheticChat("layout-bot-call", scoped = true)
                vm.storeData("bot-mode:roster", org.json.JSONObject())
                vm.appFlow.value = vm.appFlow.value.copy(setupWizard = false, setupComplete = true, initialChatReady = true, tab = "More", morePage = "Bots", showSessions = true, botModeEnabled = true)
                vm.app.calls.ownerScope = GapsOwner
                vm.app.calls.update { CallState(active = true, state = "listening", callId = "synthetic", conversationScope = GapsOwner.session("layout-bot-call")) }
            }
            compose.setContent { testWindow(784, 724) { BeaconRoot(vm) } }
            compose.waitForIdle()
            compose.runOnIdle {
                @Suppress("UNCHECKED_CAST")
                val state = vm.botMode.javaClass.getDeclaredField("mutable").apply { isAccessible = true }.get(vm.botMode) as kotlinx.coroutines.flow.MutableStateFlow<dev.hermes.android.data.NativeBotModeState>
                state.value = dev.hermes.android.data.NativeBotModeState(activeBot = dev.hermes.android.data.BotModeBot("default", "Example bot", ""), sessionId = "layout-bot-call", loaded = true)
            }
            compose.onNodeWithTag("beacon-persistent-navigation").assertExists()
            compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
            compose.runOnIdle { assertFalse(compose.activity.isFinishing) }
            compose.runOnIdle { assertFalse(vm.ui.value.showSessions) }
            compose.onNodeWithTag("bot-mode-home").assertExists()
        } finally { compose.runOnIdle { vm.app.calls.update { before }; vm.app.calls.ownerScope = owner } }
    }

    @Test fun openBotSpaceFromPinnedSidebarDuringCallClosesDrawer() = withClientlessVm(compose) { vm ->
        val before = vm.app.calls.state.value
        val owner = vm.app.calls.ownerScope
        try {
            compose.runOnIdle {
                vm.openSyntheticChat("layout-bot-space-call", scoped = true)
                vm.storeData("bot-mode:roster", JSONObject())
                vm.appFlow.value = vm.appFlow.value.copy(setupWizard = false, setupComplete = true, initialChatReady = true, tab = "More", morePage = "Bots", showSessions = true, botModeEnabled = true)
                vm.app.calls.ownerScope = GapsOwner
                vm.app.calls.update { CallState(active = true, state = "listening", callId = "synthetic", conversationScope = GapsOwner.session("layout-bot-space-call")) }
            }
            compose.setContent { testWindow(784, 724) { BeaconRoot(vm) } }
            compose.waitForIdle()
            compose.runOnIdle {
                botState(vm).value = NativeBotModeState(
                    bots = listOf(BotModeBot("default", "Default", "")),
                    spaces = listOf(BotModeSpace("room-1", "Shared space", listOf("default"), 1_700_000_000L, BotModePreview("default", "Example"))),
                    activeBot = BotModeBot("default", "Default", ""),
                    sessionId = "layout-bot-space-call",
                    loaded = true,
                )
            }
            compose.waitForIdle()
            compose.onNodeWithTag("beacon-persistent-navigation").assertExists()
            compose.onNodeWithTag("bot-mode-sidebar").performScrollToNode(hasTestTag("bot-space-room-1"))
            compose.onNodeWithTag("bot-space-room-1").performClick()
            compose.waitForIdle()
            compose.runOnIdle { assertFalse(vm.ui.value.showSessions) }
            compose.onAllNodesWithTag("navigation-menu").assertCountEquals(0)
        } finally { compose.runOnIdle { vm.app.calls.update { before }; vm.app.calls.ownerScope = owner } }
    }

    @Test fun pinnedTabletSidebarStaysOpenWhenPickingChatAndStartingNewChat() = withClientlessVm(compose) { vm ->
        val auth = AuthContext(GapsOwner.origin, emptyList(), GapsOwner.owner, GapsOwner.profile, backend = "hermes-dashboard", nativeProvider = "fixture")
        val client = BeaconClient(auth, null, persistContext = false, configureHttp = { builder ->
            builder.addInterceptor { chain ->
                val request = chain.request()
                check(request.url.host == "gaps.example.com")
                val body = when (request.url.encodedPath) {
                    "/api/sessions" -> """{"sessions":[{"session_id":"layout-drawer","title":"Synthetic chat","profile":"default"},{"session_id":"layout-picked","title":"Picked chat","profile":"default"}]}"""
                    "/api/session/new" -> """{"session_id":"layout-new","title":"New chat"}"""
                    "/api/session" -> "{\"session_id\":\"" + (request.url.queryParameter("session_id") ?: "layout-picked") + "\",\"title\":\"Synthetic chat\",\"messages\":[]}"
                    else -> "{}"
                }
                Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("Synthetic")
                    .body(body.toResponseBody("application/json".toMediaType())).build()
            }
        })
        try {
            compose.runOnIdle {
                vm.openSyntheticChat("layout-drawer", scoped = true)
                vm.useClient(client)
                vm.appFlow.value = vm.appFlow.value.copy(
                    setupWizard = false, setupComplete = true, initialChatReady = true,
                    tab = "Chat", showSessions = true,
                    sessions = listOf(
                        json("session_id" to "layout-drawer", "title" to "Synthetic chat", "profile" to GapsOwner.profile),
                        json("session_id" to "layout-picked", "title" to "Picked chat", "profile" to GapsOwner.profile),
                    ),
                )
            }
            compose.setContent { testWindow(1200, 900) { BeaconRoot(vm) } }
            compose.onNodeWithTag("beacon-persistent-navigation").assertExists()
            compose.onNodeWithTag("history-row:layout-picked").performClick()
            compose.waitUntil(10_000) { vm.chat.value.sessionId == "layout-picked" }
            compose.onNodeWithTag("beacon-persistent-navigation").assertExists()
            compose.runOnIdle { assertTrue(vm.ui.value.showSessions) }
            compose.onNodeWithTag("navigation-new-chat").performClick()
            compose.waitUntil(10_000) { !vm.ui.value.newChatOpening }
            compose.onNodeWithTag("beacon-persistent-navigation").assertExists()
            compose.runOnIdle { assertTrue(vm.ui.value.showSessions) }
        } finally { compose.runOnIdle { vm.useClient(null) } }
    }

}
