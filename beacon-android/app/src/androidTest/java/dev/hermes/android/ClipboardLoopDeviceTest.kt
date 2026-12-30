package dev.hermes.android

import android.app.RemoteInput
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import dev.hermes.android.agentphone.AgentPhoneViewScreen
import dev.hermes.android.agentphone.TextRowState
import dev.hermes.android.agentphone.ViewActions
import dev.hermes.android.agentphone.ViewPhase
import dev.hermes.android.agentphone.ViewUi
import dev.hermes.android.core.json
import dev.hermes.android.data.VoiceKeyStore
import dev.hermes.android.push.NotificationReplyReceiver
import dev.hermes.android.push.REPLY_ACTION
import dev.hermes.android.push.REPLY_KEY
import dev.hermes.android.share.ShareActivity
import dev.hermes.android.ui.ChatScreen
import dev.hermes.android.ui.LocalAssistantName
import dev.hermes.android.ui.LocalBeaconSettings
import dev.hermes.android.ui.MoreScreen
import dev.hermes.android.ui.NativeLocalization
import dev.hermes.android.ui.NativePaletteTheme
import dev.hermes.android.ui.voiceKeyPage
import dev.hermes.android.uiux.gaps.GapsOwner
import dev.hermes.android.uiux.gaps.appFlow
import dev.hermes.android.uiux.gaps.chatFlow
import dev.hermes.android.uiux.gaps.openSyntheticChat
import dev.hermes.android.uiux.gaps.withClientlessVm
import java.util.UUID
import kotlinx.coroutines.flow.update
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test

/**
 * Synthetic device-loop harness for row 452. Each method is one host-observable appops step; the
 * host script samples READ_CLIPBOARD and WRITE_CLIPBOARD around the instrumentation call. No
 * network client is installed, and every marker is made up for this test.
 */
class ClipboardLoopDeviceTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val args get() = InstrumentationRegistry.getArguments()
    private val marker get() = args.getString("clipboardMarker").orEmpty()

    private fun optIn() {
        assumeTrue(args.getString("clipboardLoop") == "1")
        require(marker.startsWith("clipboard-452-synthetic"))
    }

    private val settingsPages = listOf(
        "", "Connection", "Assistant", "Beacon", "Phone access", "Agent phone", "Notifications",
        "Appearance", "Privacy", "App updates", "Licenses", "Settings", "Profiles",
        "Providers & models", "Skills", "Tools & commands", "MCP servers", "Health", "Logs",
        "Server updates", "Session checkpoints", "Devices", "Memory", "Vault", "Bots", "Commands",
        "Session usage",
    )
    private val agePattern = Regex("time=\\+((?:(?:\\d+)h)?(?:(?:\\d+)m)?(?:(?:\\d+)s)?(?:(?:\\d+)ms)?) ago")
    private val agePart = Regex("(\\d+)(ms|h|m|s)")

    private fun shell(command: String): String {
        val fd = InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command)
        return ParcelFileDescriptor.AutoCloseInputStream(fd).bufferedReader().use { it.readText() }
    }

    private data class ClipboardStamp(val readAge: Long?, val writeAge: Long?, val at: Long, val readRaw: String, val writeRaw: String)

    private fun parseAge(raw: String): Long? {
        val match = agePattern.find(raw) ?: return null
        return agePart.findAll(match.groupValues[1]).sumOf {
            val scale = when (it.groupValues[2]) {
                "h" -> 3_600_000L
                "m" -> 60_000L
                "s" -> 1_000L
                else -> 1L
            }
            it.groupValues[1].toLong() * scale
        }
    }

    private fun snapshot(clearLogcat: Boolean, withLog: Boolean): Pair<ClipboardStamp, List<String>> {
        val pkg = InstrumentationRegistry.getInstrumentation().targetContext.packageName
        if (clearLogcat) shell("logcat -c")
        val readRaw = shell("cmd appops get $pkg READ_CLIPBOARD")
        val writeRaw = shell("cmd appops get $pkg WRITE_CLIPBOARD")
        val at = System.currentTimeMillis()
        val logText = if (withLog) shell("logcat -d -v brief") else ""
        val hits = logText.lineSequence()
            .map { it.trim() }
            .filter { line ->
                val low = line.lowercase()
                "clipboard" in low && (pkg in line || "$pkg.test" in line || "ClipboardService" in line)
            }
            .map { it.replace(Regex("\\s+"), " ").take(300) }
            .toList()
        return ClipboardStamp(
            parseAge(readRaw), parseAge(writeRaw), at,
            readRaw.trim().replace(Char(10), ' ').take(160),
            writeRaw.trim().replace(Char(10), ' ').take(160),
        ) to hits
    }

    private fun batchMeasure(step: String, settleMs: Long = 500, action: () -> Unit) {
        val (before, _) = snapshot(clearLogcat = true, withLog = false)
        action()
        compose.waitForIdle()
        SystemClock.sleep(settleMs)
        val (after, hits) = snapshot(clearLogcat = false, withLog = true)
        val elapsed = after.at - before.at
        fun accessed(old: Long?, new: Long?): Boolean = when {
            new == null -> false
            old == null -> true
            else -> new + 500 < old + elapsed
        }
        val read = accessed(before.readAge, after.readAge)
        val write = accessed(before.writeAge, after.writeAge)
        val file = InstrumentationRegistry.getInstrumentation().targetContext.filesDir.resolve("clipboard-452-loop.txt")
        file.appendText("STEP|$step|${if (read) 1 else 0}|${if (write) 1 else 0}\n")
        file.appendText("INFO|$step|${before.readAge ?: -1}|${after.readAge ?: -1}|$elapsed|${hits.size}\n")
        file.appendText("RAW|$step|${before.readRaw}|${after.readRaw}\n")
        hits.forEach { file.appendText("HIT|$step|$it\n") }
    }

    @Test fun seedClipboard() {
        optIn()
        val manager = InstrumentationRegistry.getInstrumentation().targetContext.getSystemService(ClipboardManager::class.java)!!
        manager.setPrimaryClip(ClipData.newPlainText("clipboard-452-synthetic", marker))
    }

    @Test fun clearClipboard() {
        optIn()
        val manager = InstrumentationRegistry.getInstrumentation().targetContext.getSystemService(ClipboardManager::class.java)!!
        manager.clearPrimaryClip()
    }

    @Composable
    private fun AppHarness(content: @Composable () -> Unit) {
        CompositionLocalProvider(
            LocalAssistantName provides "Beacon",
            LocalBeaconSettings provides JSONObject(),
        ) {
            NativeLocalization("en") {
                BeaconTheme(dark = true) {
                    Surface(Modifier.fillMaxSize()) {
                        Box(Modifier.fillMaxSize()) { content() }
                    }
                }
            }
        }

    }

    private fun rows(session: String): List<JSONObject> = (0 until 10).map { i ->
        json(
            "id" to "$session-row-$i",
            "row_id" to (i + 1),
            "role" to if (i % 2 == 0) "user" else "assistant",
            "content" to "clipboard-452 synthetic transcript line $i",
            "timestamp" to "2026-12-17T03:00:00Z",
        )
    }

    private fun prepareChat(vm: BeaconViewModel, session: String, variant: String, iteration: Int) {
        val messageRows = rows(session)
        val raw = when (variant) {
            "cold" -> json()
            else -> json("messages" to JSONArray(messageRows), "model" to "synthetic-model", "model_provider" to "synthetic-provider")
        }
        vm.openSyntheticChat(session, "Synthetic clipboard chat $session", raw, scoped = true)
        val profile = if (variant == "profile" && iteration % 2 == 1) "coder" else "default"
        vm.appFlow.update {
            it.copy(
                origin = GapsOwner.origin, owner = GapsOwner.owner, profile = profile, chatProfile = profile,
                tab = "Chat", authenticated = true, connected = false, loading = false,
                restoringSession = false, initialChatReady = true, setupWizard = false,
            )
        }
        val streaming = variant == "stream"
        val draft = when (variant) {
            "draft" -> TextFieldValue("clipboard-452 synthetic draft", TextRange(29))
            "selection", "profile" -> TextFieldValue("clipboard-452 synthetic draft", TextRange(0, 9))
            else -> TextFieldValue()
        }
        vm.chatFlow.value = vm.chatFlow.value.copy(
            sessionId = session,
            title = "Synthetic clipboard chat $session",
            raw = raw,
            messages = if (variant == "cold") emptyList() else messageRows.mapIndexed { i, row -> Message.from(row, i, session) },
            projectionReady = true,
            streamId = if (streaming) "runtime-clipboard-stream" else "",
            status = if (streaming) "Responding" else "",
            liveText = if (streaming) "clipboard-452 synthetic live reply" else "",
        )
        vm.composer(draft)
    }

    @Composable
    private fun ChatHarness(vm: BeaconViewModel, shown: () -> Boolean, content: @Composable () -> Unit) {
        AppHarness {
            if (shown()) content() else Box(Modifier.testTag("clipboard-blank"))
        }
    }

    @Test fun chatOpenVariant() = withClientlessVm(compose) { vm ->
        optIn()
        val variant = args.getString("clipboardVariant").orEmpty()
        var visible by mutableStateOf(true)
        prepareChat(vm, "clipboard-$variant-0", variant, 0)
        compose.setContent { ChatHarness(vm, { visible }) { ChatScreen(vm) } }
        compose.waitForIdle()
        compose.waitUntil(15_000) { compose.onAllNodesWithTag("message-input").fetchSemanticsNodes().isNotEmpty() }
        repeat(20) { iteration ->
            compose.runOnUiThread { visible = false }
            compose.waitForIdle()
            compose.runOnUiThread {
                prepareChat(vm, "clipboard-$variant-$iteration", variant, iteration)
                visible = true
            }
            compose.waitForIdle()
            compose.waitUntil(15_000) { compose.onAllNodesWithTag("message-input").fetchSemanticsNodes().isNotEmpty() }
            SystemClock.sleep(80)
        }
        SystemClock.sleep(600)
    }

    private fun showChatForComposer(vm: BeaconViewModel, variant: String = "cached") {
        prepareChat(vm, "clipboard-composer", variant, 0)
        compose.setContent { AppHarness { ChatScreen(vm) } }
        compose.waitForIdle()
        compose.waitUntil(15_000) { compose.onAllNodesWithTag("message-input").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("message-input").performClick()
        compose.waitForIdle()
    }

    @Test fun composerFocus() = withClientlessVm(compose) { vm ->
        optIn()
        showChatForComposer(vm, "cached")
        repeat(20) {
            compose.waitForIdle()
            SystemClock.sleep(60)
        }
    }

    @Test fun composerRecomposition() = withClientlessVm(compose) { vm ->
        optIn()
        showChatForComposer(vm, "draft")
        repeat(20) { iteration ->
            compose.runOnUiThread { vm.chatFlow.value = vm.chatFlow.value.copy(title = "Synthetic recomposition $iteration") }
            compose.waitForIdle()
            SystemClock.sleep(40)
        }
    }

    @Test fun composerType() = withClientlessVm(compose) { vm ->
        optIn()
        showChatForComposer(vm, "cached")
        compose.onNodeWithTag("message-input").performTextInput("clipboard-452 synthetic typed")
        compose.waitForIdle()
        SystemClock.sleep(500)
    }

    @OptIn(ExperimentalTestApi::class) @Test fun composerCursor() = withClientlessVm(compose) { vm ->
        optIn()
        showChatForComposer(vm, "cached")
        compose.onNodeWithTag("message-input").performTextInput("clipboard-452 synthetic cursor")
        repeat(12) {
            compose.onNodeWithTag("message-input").performKeyInput { pressKey(Key.DirectionLeft) }
        }
        compose.waitForIdle()
        SystemClock.sleep(500)
    }

    @Test fun composerLongPress() = withClientlessVm(compose) { vm ->
        optIn()
        showChatForComposer(vm, "draft")
        compose.onNodeWithTag("message-input").performTouchInput { longClick() }
        compose.waitForIdle()
        SystemClock.sleep(900)
    }

    @Test fun settingsPage() = withClientlessVm(compose) { vm ->
        optIn()
        val page = args.getString("clipboardArg").orEmpty()
        if (page == "Beacon") vm.setVoicePage("key")
        vm.appFlow.update {
            AppState(
                origin = GapsOwner.origin, owner = GapsOwner.owner, profile = "default",
                authenticated = true, connected = false, loading = false, restoringSession = false,
                initialChatReady = true, setupWizard = false, tab = "More", morePage = page,
            )
        }
        compose.setContent { AppHarness { MoreScreen(vm) } }
        compose.waitForIdle()
        SystemClock.sleep(700)
    }

    @Test fun voiceKeyStep() = withClientlessVm(compose) { vm ->
        optIn()
        val step = args.getString("clipboardArg").orEmpty()
        vm.setVoicePage("key")
        vm.appFlow.update {
            AppState(
                origin = GapsOwner.origin, owner = GapsOwner.owner, profile = "default",
                authenticated = true, connected = false, loading = false, restoringSession = false,
                initialChatReady = true, setupWizard = false, tab = "More", morePage = "Beacon",
            )
        }
        compose.setContent { AppHarness { MoreScreen(vm) } }
        compose.waitForIdle()
        compose.waitUntil(15_000) { compose.onAllNodesWithTag("voice-provider-key").fetchSemanticsNodes().isNotEmpty() }
        if (step != "open") {
            compose.onNodeWithTag("voice-provider-key").performClick()
            if (step == "type" || step == "longpress") {
                compose.onNodeWithTag("voice-provider-key").performTextInput("clipboard-452 synthetic key")
                compose.waitForIdle()
            }
            if (step == "longpress") compose.onNodeWithTag("voice-provider-key").performTouchInput { longClick() }
            if (step == "paste") {
                compose.onNodeWithContentDescription("Paste key").performClick()
            }
        }
        compose.waitForIdle()
        SystemClock.sleep(800)
    }

    @Test fun testKeyClearsOnlyThePastedClip() {
        optIn()
        val route = args.getString("clipboardKeyRoute") ?: error("Choose a clipboard key route")
        val context = compose.activity.applicationContext
        val store = VoiceKeyStore(context)
        val provider = "openai"
        val previous = store.key(provider)
        val previousSelection = store.settings("default")
        val clipboard = requireNotNull(context.getSystemService(ClipboardManager::class.java))
        // OkHttp rejects the Unicode header locally, so Test exercises cleanup without a provider request.
        val syntheticKey = "clipboard-452-synthetic${'@'}example.test\u2603"
        val laterLabel = "clipboard-452-synthetic-later-copy"
        var shown by mutableStateOf(true)
        try {
            store.removeKey(provider)
            compose.setContent {
                AppHarness {
                    if (shown) {
                        val page = voiceKeyPage("default", provider, {}, {}, {}, {})
                        Column {
                            page.content(this)
                            page.actions(this)
                        }
                    }
                }
            }
            compose.runOnIdle { clipboard.setPrimaryClip(ClipData.newPlainText(marker, syntheticKey)) }
            val field = compose.onNodeWithTag("voice-provider-key")
            when (route) {
                "button", "later-copy" -> compose.onNodeWithContentDescription("Paste key").performClick()
                "field" -> field.performClick().performSemanticsAction(SemanticsActions.PasteText)
                "ime-edit" -> field.performTextInput(syntheticKey)
                else -> error("Unknown clipboard key route")
            }
            assertNotNull(compose.runOnIdle { clipboard.primaryClipDescription })
            if (route == "later-copy") {
                val output = shell("am start -n dev.beacon.clipboardfixture/.CopyActivity --es marker $laterLabel --ez return_to_beacon true")
                check("Error" !in output) { output }
                compose.waitUntil(5_000) {
                    compose.runOnUiThread { clipboard.primaryClipDescription?.label?.toString() == laterLabel }
                }
            }
            // Separate the earlier clipboard event from Test by more than the AppOps clock tolerance.
            SystemClock.sleep(650)
            batchMeasure("voice-key-test-$route", settleMs = 700) {
                compose.onNodeWithTag("voice-key-test").performClick()
                compose.waitUntil(10_000) { compose.onAllNodesWithText("OpenAI returned an error").fetchSemanticsNodes().isNotEmpty() }
            }
            compose.runOnIdle {
                val description = clipboard.primaryClipDescription
                if (route == "later-copy") assertEquals(laterLabel, description?.label?.toString())
                else assertFalse("Test should clear the pasted key", clipboard.hasPrimaryClip())
            }
        } finally {
            compose.runOnIdle { shown = false; clipboard.clearPrimaryClip() }
            compose.waitForIdle()
            if (previous == null) store.removeKey(provider) else store.saveKey(provider, previous)
            store.setSelection("default", previousSelection)
        }
    }

    @Test fun profileSwitch() = withClientlessVm(compose) { vm ->
        optIn()
        vm.appFlow.update {
            AppState(
                origin = GapsOwner.origin, owner = GapsOwner.owner, profile = "default",
                authenticated = true, connected = false, loading = false, restoringSession = false,
                initialChatReady = true, setupWizard = false, tab = "More", morePage = "",
            )
        }
        compose.setContent { AppHarness { MoreScreen(vm) } }
        compose.waitForIdle()
        repeat(20) { i ->
            val profile = if (i % 2 == 0) "coder" else "default"
            compose.runOnUiThread { vm.appFlow.update { it.copy(profile = profile, chatProfile = profile) } }
            compose.waitForIdle()
        }
        SystemClock.sleep(300)
    }

    @Test fun shareSheet() {
        optIn()
        val app = ApplicationProvider.getApplicationContext<BeaconApplication>()
        val intent = Intent(app, ShareActivity::class.java).apply {
            action = Intent.ACTION_SEND
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, marker)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        ActivityScenario.launch<ShareActivity>(intent).use {
            SystemClock.sleep(900)
        }
    }

    @Test fun notificationReply() {
        optIn()
        val app = ApplicationProvider.getApplicationContext<BeaconApplication>()
        val token = UUID.randomUUID().toString().replace("-", "").take(12)
        val intent = Intent(app, NotificationReplyReceiver::class.java).apply {
            action = REPLY_ACTION
            putExtra("source", "clip452source$token")
            putExtra("event", "clip452event$token")
            putExtra("conversation", "clip452conversation$token")
            putExtra("session", "clip452session$token")
        }
        val results = Bundle().apply { putCharSequence(REPLY_KEY, marker) }
        RemoteInput.addResultsToIntent(arrayOf(RemoteInput.Builder(REPLY_KEY).build()), intent, results)
        NotificationReplyReceiver().onReceive(app, intent)
        SystemClock.sleep(700)
    }

    @Test fun assistOverlayField() = withClientlessVm(compose) { _ ->
        optIn()
        var value by mutableStateOf(TextFieldValue("clipboard-452 synthetic assist", TextRange(0, 9)))
        compose.setContent {
            NativeLocalization("en") {
                NativePaletteTheme(dark = true, skin = "default") {
                    Surface(Modifier.fillMaxSize()) {
                        BasicTextField(value, { value = it }, Modifier.testTag("clipboard-assist-field"))
                    }
                }
            }
        }
        compose.waitForIdle()
        compose.onNodeWithTag("clipboard-assist-field").performClick()
        compose.waitForIdle()
        SystemClock.sleep(700)
    }

    @Test fun agentPhoneLiveView() = withClientlessVm(compose) { _ ->
        optIn()
        val row = TextRowState().apply { open = true }
        compose.setContent {
            AppHarness {
                AgentPhoneViewScreen(
                    ViewUi(phase = ViewPhase.Live, keyboard = true),
                    frame = null,
                    name = "Beacon",
                    actions = ViewActions(),
                    row = row,
                )
            }
        }
        compose.waitForIdle()
        SystemClock.sleep(700)
    }

    @OptIn(ExperimentalTestApi::class) @Test fun interactiveBatch() = withClientlessVm(compose) { vm ->
        optIn()
        InstrumentationRegistry.getInstrumentation().targetContext.filesDir.resolve("clipboard-452-loop.txt").writeText("")
        var mode by mutableStateOf("blank")
        var chatVisible by mutableStateOf(false)
        var assistValue by mutableStateOf(TextFieldValue("clipboard-452 synthetic assist", TextRange(0, 9)))
        val agentRow = TextRowState().apply { open = true }
        val agentActions = ViewActions()
        compose.setContent {
            when (mode) {
                "chat" -> AppHarness { if (chatVisible) ChatScreen(vm) else Box(Modifier.testTag("clipboard-blank")) }
                "more" -> AppHarness { MoreScreen(vm) }
                "assist" -> NativeLocalization("en") {
                    NativePaletteTheme(dark = true, skin = "default") {
                        Surface(Modifier.fillMaxSize()) {
                            BasicTextField(assistValue, { assistValue = it }, Modifier.testTag("clipboard-assist-field"))
                        }
                    }
                }
                "agent" -> AppHarness {
                    AgentPhoneViewScreen(
                        ViewUi(phase = ViewPhase.Live, keyboard = true),
                        frame = null,
                        name = "Beacon",
                        actions = agentActions,
                        row = agentRow,
                    )
                }
                else -> AppHarness { Box(Modifier.testTag("clipboard-blank")) }
            }
        }
        compose.waitForIdle()

        fun blank() {
            compose.runOnUiThread {
                chatVisible = false
                mode = "blank"
            }
            compose.waitForIdle()
        }

        fun showChat(variant: String) {
            compose.runOnUiThread { mode = "chat"; chatVisible = false }
            compose.waitForIdle()
            compose.runOnUiThread { prepareChat(vm, "clipboard-$variant", variant, 0); chatVisible = true }
            compose.waitForIdle()
            compose.waitUntil(15_000) { compose.onAllNodesWithTag("message-input").fetchSemanticsNodes().isNotEmpty() }
        }

        fun setMorePage(page: String, voice: Boolean = false) {
            if (voice) vm.setVoicePage("key")
            vm.appFlow.update {
                it.copy(
                    origin = GapsOwner.origin, owner = GapsOwner.owner, profile = "default", chatProfile = "default",
                    tab = "More", morePage = page, authenticated = true, connected = false, loading = false,
                    restoringSession = false, initialChatReady = true, setupWizard = false,
                )
            }
        }

        for ((variant, label) in listOf(
            "cold" to "chat-open-cold-x20",
            "cached" to "chat-open-cached-x20",
            "draft" to "chat-open-draft-x20",
            "selection" to "chat-open-restored-selection-x20",
            "stream" to "chat-open-reply-stream-x20",
            "profile" to "chat-open-profile-switch-x20",
            "switch" to "chat-switch-x20",
        )) {
            blank()
            batchMeasure(label, settleMs = 700) {
                compose.runOnUiThread { mode = "chat" }
                repeat(20) { iteration ->
                    compose.runOnUiThread { chatVisible = false }
                    compose.waitForIdle()
                    compose.runOnUiThread {
                        prepareChat(vm, "clipboard-$variant-$iteration", variant, iteration)
                        chatVisible = true
                    }
                    compose.waitForIdle()
                    compose.waitUntil(15_000) { compose.onAllNodesWithTag("message-input").fetchSemanticsNodes().isNotEmpty() }
                    SystemClock.sleep(80)
                }
            }
        }

        blank()
        batchMeasure("composer-focus") {
            showChat("cached")
            compose.onNodeWithTag("message-input").performClick()
            compose.waitForIdle()
            repeat(20) { compose.waitForIdle(); SystemClock.sleep(60) }
        }
        blank()
        batchMeasure("composer-recomposition") {
            showChat("draft")
            compose.onNodeWithTag("message-input").performClick()
            repeat(20) { iteration ->
                compose.runOnUiThread { vm.chatFlow.value = vm.chatFlow.value.copy(title = "Synthetic recomposition $iteration") }
                compose.waitForIdle()
                SystemClock.sleep(40)
            }
        }
        blank()
        batchMeasure("composer-type") {
            showChat("cached")
            compose.onNodeWithTag("message-input").performTextInput("clipboard-452 synthetic typed")
            compose.waitForIdle()
        }
        blank()
        batchMeasure("composer-move-cursor") {
            showChat("cached")
            compose.onNodeWithTag("message-input").performTextInput("clipboard-452 synthetic cursor")
            repeat(12) { compose.onNodeWithTag("message-input").performKeyInput { pressKey(Key.DirectionLeft) } }
            compose.waitForIdle()
        }
        blank()
        batchMeasure("composer-long-press") {
            showChat("draft")
            compose.onNodeWithTag("message-input").performClick()
            compose.onNodeWithTag("message-input").performTouchInput { longClick() }
            SystemClock.sleep(900)
        }
        blank()
        batchMeasure("profile-switch-x20") {
            compose.runOnUiThread { setMorePage(""); mode = "more" }
            compose.waitForIdle()
            repeat(20) { iteration ->
                val profile = if (iteration % 2 == 0) "coder" else "default"
                compose.runOnUiThread { vm.appFlow.update { it.copy(profile = profile, chatProfile = profile) } }
                compose.waitForIdle()
            }
        }
        blank()
        for (page in settingsPages) {
            val label = "settings-" + page.ifEmpty { "hub" }.lowercase().replace(" ", "-").replace("&", "and")
            batchMeasure(label, settleMs = 400) {
                compose.runOnUiThread { setMorePage(page, voice = page == "Beacon"); mode = "more" }
                compose.waitForIdle()
            }
            blank()
        }
        for (step in listOf("open", "focus", "type", "longpress", "paste")) {
            blank()
            batchMeasure("voice-key-$step", settleMs = 400) {
                compose.runOnUiThread { setMorePage("Beacon", voice = true); mode = "more" }
                compose.waitForIdle()
                compose.waitUntil(15_000) { compose.onAllNodesWithTag("voice-provider-key").fetchSemanticsNodes().isNotEmpty() }
                if (step != "open") {
                    compose.onNodeWithTag("voice-provider-key").performClick()
                    if (step == "type" || step == "longpress") {
                        compose.onNodeWithTag("voice-provider-key").performTextInput("clipboard-452 synthetic key")
                        compose.waitForIdle()
                    }
                    if (step == "longpress") compose.onNodeWithTag("voice-provider-key").performTouchInput { longClick() }
                    if (step == "paste") compose.onNodeWithContentDescription("Paste key").performClick()
                }
            }
        }
        blank()
        batchMeasure("share-sheet", settleMs = 400) {
            val app = ApplicationProvider.getApplicationContext<BeaconApplication>()
            val intent = Intent(app, ShareActivity::class.java).apply {
                action = Intent.ACTION_SEND
                type = "text/plain"
                putExtra(Intent.EXTRA_TEXT, marker)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            ActivityScenario.launch<ShareActivity>(intent).use { SystemClock.sleep(900) }
        }
        blank()
        batchMeasure("notification-reply") {
            val app = ApplicationProvider.getApplicationContext<BeaconApplication>()
            val token = UUID.randomUUID().toString().replace("-", "").take(12)
            val intent = Intent(app, NotificationReplyReceiver::class.java).apply {
                action = REPLY_ACTION
                putExtra("source", "clip452source$token")
                putExtra("event", "clip452event$token")
                putExtra("conversation", "clip452conversation$token")
                putExtra("session", "clip452session$token")
            }
            val results = Bundle().apply { putCharSequence(REPLY_KEY, marker) }
            RemoteInput.addResultsToIntent(arrayOf(RemoteInput.Builder(REPLY_KEY).build()), intent, results)
            app.sendBroadcast(intent)
            SystemClock.sleep(700)
        }
        blank()
        batchMeasure("assist-overlay", settleMs = 400) {
            compose.runOnUiThread { mode = "assist" }
            compose.waitForIdle()
            compose.onNodeWithTag("clipboard-assist-field").performClick()
            compose.waitForIdle()
        }
        blank()
        batchMeasure("agent-phone-view", settleMs = 400) {
            compose.runOnUiThread { mode = "agent" }
            compose.waitForIdle()
        }
        InstrumentationRegistry.getInstrumentation().targetContext
            .getSystemService(ClipboardManager::class.java)?.clearPrimaryClip()
    }
}
