package dev.hermes.android

import android.graphics.Bitmap
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.core.app.ActivityOptionsCompat
import androidx.activity.ComponentActivity
import androidx.activity.enableEdgeToEdge
import androidx.activity.SystemBarStyle
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.*
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import dev.hermes.android.core.*
import dev.hermes.android.data.APP_CIPHER_OVERHEAD
import dev.hermes.android.data.AttachmentLimits
import dev.hermes.android.data.ChatAttachmentStore
import dev.hermes.android.data.DeviceRemovalAuthority
import dev.hermes.android.data.HermesReach
import dev.hermes.android.data.DELETED_HISTORY_KIND
import dev.hermes.android.data.INLINE_RECEIPT_BYTES
import dev.hermes.android.data.MAX_PROJECTION_BYTES
import dev.hermes.android.data.NativeDeviceRemoval
import dev.hermes.android.data.NativePairing
import dev.hermes.android.data.ProjectionCache
import dev.hermes.android.data.ProjectionDb
import dev.hermes.android.data.ThreadMarks
import dev.hermes.android.data.attachmentFitsLocalCheckpoint
import dev.hermes.android.data.changeBox
import dev.hermes.android.data.claimQueued
import dev.hermes.android.data.rememberDeletedHistoryChat
import dev.hermes.android.data.requireQueueReceiptFits
import dev.hermes.android.data.stageDeletedHistoryRetry
import dev.hermes.android.data.VoiceKeyStore
import dev.hermes.android.cameraPendingMarker
import dev.hermes.android.ui.*
import dev.hermes.android.voice.*
import kotlinx.coroutines.Job
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.launch
import org.json.JSONObject
import org.json.JSONArray
import org.junit.Assert.*
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Rule
import org.junit.Test
import org.junit.Before
import java.io.File
import kotlin.coroutines.Continuation
import kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn

/** Real Compose controls and Android rendering, explicitly synthetic state and native responses. */
class NativeExperienceUiTest {
    companion object {
        private var artifactsPrepared = false
        /** Heap probe: what the previous cases still hold, by weak reference, so a leak names its own objects. */
        private val caseCanaries = mutableListOf<java.lang.ref.WeakReference<Any>>()
        private var caseNumber = 0
    }
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val args get() = InstrumentationRegistry.getArguments()
    private val app get() = ApplicationProvider.getApplicationContext<BeaconApplication>()
    private val receipts = mutableListOf<String>()
    @Before fun prepareArtifacts() {
        check(args.getString("native_ui_probe") == "1")
        val case = args.getString("native_ui_case", "default")
        require(case in setOf("compact", "expanded", "large-text", "light", "default", "ar"))
        if (!artifactsPrepared) {
            File(app.filesDir, "native-experience/$case").listFiles()?.filter { it.isFile && (it.extension == "png" || it.name == "checks.txt") }?.forEach { check(it.delete()) }
            artifactsPrepared = true
        }
    }

    @Suppress("UNCHECKED_CAST") private fun <T> flow(vm: BeaconViewModel, name: String) =
        BeaconViewModel::class.java.getDeclaredField(name).apply { isAccessible = true }.get(vm) as MutableStateFlow<T>
    private fun field(vm: BeaconViewModel, name: String, value: Any?) {
        BeaconViewModel::class.java.getDeclaredField(name).apply { isAccessible = true }.set(vm, value)
    }
    private fun prepareWindow() = compose.runOnUiThread {
        val bars = if (args.getString("native_ui_theme") == "light") SystemBarStyle.light(android.graphics.Color.TRANSPARENT, android.graphics.Color.TRANSPARENT) else SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
        compose.activity.enableEdgeToEdge(statusBarStyle = bars, navigationBarStyle = bars)
        @Suppress("DEPRECATION")
        compose.activity.window.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
    }
    /** A line as this run's language shows it (the run's catalog; English as written). */
    private fun shown(value: String): String = args.getString("native_ui_language", "en").orEmpty().let { language ->
        if (language == "en" || language.isBlank()) value else dev.hermes.android.ui.translateUi(app.readTranslations().optJSONObject(language) ?: JSONObject(), value)
    }

    private fun capture(name: String) {
        compose.waitForIdle()
        InstrumentationRegistry.getInstrumentation().uiAutomation.waitForIdle(350, 3000)
        val directory = File(app.filesDir, "native-experience/${args.getString("native_ui_case", "default")}").apply { mkdirs() }
        val bitmap = requireNotNull(InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot())
        File(directory, "$name.png").outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        bitmap.recycle()
        val checks = File(directory, "checks.txt")
        checks.writeText(((if (checks.exists()) checks.readLines() else emptyList()) + receipts).distinct().joinToString("\n"))
    }
    private fun withFixture(pickerRegistry: ActivityResultRegistry? = null, restoration: StateRestorationTester? = null,
        canonical: Boolean = false, testContext: Context? = null,
        language: String = args.getString("native_ui_language", "en").orEmpty(), block: (BeaconViewModel, NativeExperienceFixture) -> Unit) {
        check(args.getString("native_ui_probe") == "1") { "Explicit synthetic UI probe flag required" }
        check(!app.calls.state.value.active && app.calls.service == null) { "Never replace an active real call" }
        val heapProbeOn = args.getString("native_ui_heap_probe") == "1"
        if (heapProbeOn) {
            caseNumber++
            heapProbe("start:$caseNumber")
        }
        prepareWindow()
        val caseActivity = compose.activity
        val originKey = stringPreferencesKey("origin")
        val prior = runBlocking { app.preferences.data.first() }
        runBlocking { app.preferences.edit { it[originKey] = "" } }
        // Motion follows the phone's "Remove animations" setting; still frames keep the synthetic UI deterministic.
        val shell = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().uiAutomation
        fun shellRun(command: String): String = shell.executeShellCommand(command).use { java.io.FileInputStream(it.fileDescriptor).bufferedReader().readText().trim() }
        val priorAnimatorScale = shellRun("settings get global animator_duration_scale")
        shellRun("settings put global animator_duration_scale 0")
        val store = ViewModelStore()
        // Each case gets its own owner scope: a fixed owner let one case's saved chats, bot chat or previews leak into the next.
        val fixture = NativeExperienceFixture("synthetic-owner-${System.nanoTime()}").apply { canonicalAuthority = canonical }
        // The fixture origin is shared by every case: a reach failure another case left is not this case's starting state.
        runBlocking { dev.hermes.android.data.HermesReach.answered(fixture.scope.origin) }
        runBlocking { app.auth.persist(fixture.client.auth) }
        runBlocking {
            for (key in listOf("read-invalidated-at", "settings:skills", "settings:memory")) app.cache.delete(fixture.scope, key)
            app.cache.delete(fixture.scope.copy(profile = "", session = ""), "screens")
        }
        val priorChatPreferences = runBlocking { app.cache.read(fixture.scope, "chat-preferences") }
        runBlocking { app.cache.write(fixture.scope, "chat-preferences", json("render_user_markdown" to true, "show_thinking" to true, "send_key" to "enter").toString(), true) }
        // Each case starts without another case's initial-chat pointers (a shell id unknown to this fixture would block sends).
        // A profile switch opens a new chat in the other profile too, so the coder profile starts clean as well.
        val profiles = listOf(fixture.scope, fixture.scope.copy(profile = "coder"))
        runBlocking { profiles.forEach { owner -> listOf("new-chat-shell", "new-chat-attempt", "initial-draft", "selected-session", DELETED_HISTORY_KIND).forEach { app.cache.delete(owner, it) } } }
        dropReusedChatCaches(profiles, fixture)
        runBlocking { app.cache.delete(fixture.scope, "bot-mode-return"); app.cache.delete(fixture.scope, "beacon-session"); app.cache.delete(fixture.scope, "beacon-opening"); app.cache.delete(fixture.scope, "phone-editors"); app.cache.delete(fixture.scope, "editor:C:/synthetic-workspace/notes.md") }
        lateinit var vm: BeaconViewModel
        val profileSwitchClientFactory: (dev.hermes.android.data.AuthContext) -> dev.hermes.android.data.BeaconClient = { auth -> fixture.freshClientFor(auth, app.auth) }
        try {
            compose.runOnUiThread { vm = ViewModelProvider(store, viewModelFactory { initializer { BeaconViewModel(app, SavedStateHandle()) } })[BeaconViewModel::class.java] }
            diagnosticVm = vm; diagnosticFixture = fixture
            // Every notice the app shows is short-lived: by the time a wait times out it is gone. Keep what was said, so a refusal that left no other trace can be read from the failure text.
            noticeLog.clear()
            val caseStart = android.os.SystemClock.elapsedRealtime()
            compose.runOnUiThread {
                noticeWatch = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Main.immediate).launch {
                    vm.ui.map { it.notice }.distinctUntilChanged().collect { if (it.isNotBlank()) noticeLog += "+${android.os.SystemClock.elapsedRealtime() - caseStart}ms '$it'" }
                }
            }
            compose.runOnIdle {
                field(vm, "originGeneration", 100)
                field(vm, "client", fixture.client)
                field(vm, "profileSwitchClientFactoryForTest", profileSwitchClientFactory)
                field(vm, "sourceScope", fixture.scope.session("chat-a"))
                app.calls.ownerScope = fixture.scope
                flow<AppState>(vm, "_ui").value = AppState(origin = fixture.scope.origin, authenticated = true, owner = fixture.scope.owner, connected = true, restoringSession = false,
                    bootstrap = json("voice" to json("available" to false)), sessions = fixture.sessions.keys.sorted().map { fixture.snapshot(it) })
                // Opening stock history does not bind a runtime (as in NativeOperations.passiveHistory).
                val snapshot = fixture.snapshot("chat-a").apply { remove("runtime_session_id") }
                flow<ChatState>(vm, "_chat").value = ChatState(sessionId = "chat-a", title = "Travel planning", raw = snapshot,
                    messages = snapshot.rows("messages").mapIndexed { index, row -> Message.from(row, index, "chat-a") })
                vm.storeData("profile-settings", json("render_user_markdown" to true, "show_thinking" to true, "send_key" to "enter"))
            }
            if (pickerRegistry != null) saveColdReconnectSignIn(vm)
            fixture.client.markAuthPersisted(checkNotNull(app.auth.read(fixture.scope.origin).signInAdmission))
            val content: @Composable () -> Unit = {
                val settings by vm.data.collectAsState()
                val prefs by vm.preferences.collectAsState()
                val density = LocalDensity.current
                val font = args.getString("native_ui_font", "1.0").orEmpty().toFloatOrNull() ?: 1f
                CompositionLocalProvider(LocalDensity provides Density(density.density, font), LocalContext provides (testContext ?: LocalContext.current), LocalBeaconSettings provides (settings["profile-settings"] ?: JSONObject()), LocalAssistantName provides prefs.assistantName, LocalActivityResultRegistryOwner provides (pickerRegistry?.let { registry -> object : ActivityResultRegistryOwner { override val activityResultRegistry = registry } } ?: requireNotNull(LocalActivityResultRegistryOwner.current))) {
                    // CHATFIX-121 follow-up 1 shots: native_ui_language picks the catalog (Arabic also reads right to left); English otherwise, as before.
                    CompositionLocalProvider(androidx.compose.ui.platform.LocalLayoutDirection provides if (language == "ar") androidx.compose.ui.unit.LayoutDirection.Rtl else androidx.compose.ui.platform.LocalLayoutDirection.current) {
                    NativeLocalization(language) { BeaconTheme(dark = args.getString("native_ui_theme") != "light") {
                        NativeWindowLayout(compose.activity) { Box(Modifier.fillMaxSize().testTag("experience-viewport")) { BeaconRoot(vm) } }
                    } }
                    }
                }
            }
            if (restoration == null) compose.setContent(content) else restoration.setContent(content)
            block(vm, fixture)
        } finally {
            compose.runOnUiThread { noticeWatch?.cancel(); noticeWatch = null; store.clear(); fixture.client.closeNative(); fixture.clearCustomTabSeam(); app.calls.ownerScope = null }
            if (heapProbeOn) {
                heapProbe("end:$caseNumber")
                caseCanaries += java.lang.ref.WeakReference<Any>(vm)
                caseCanaries += java.lang.ref.WeakReference<Any>(fixture)
                caseCanaries += java.lang.ref.WeakReference<Any>(caseActivity)
                if (caseCanaries.size > 1_200) caseCanaries.subList(0, caseCanaries.size - 1_200).clear()
            }
            // Restore every preference, including setup_* written by wizard and sign-out cases, so the real app never reopens on the wizard.
            runBlocking { app.preferences.updateData { prior } }
            shellRun(if (priorAnimatorScale == "null" || priorAnimatorScale.isBlank()) "settings delete global animator_duration_scale" else "settings put global animator_duration_scale $priorAnimatorScale")
            runBlocking {
                app.auth.remove(fixture.scope.origin)
                if (priorChatPreferences == null) app.cache.delete(fixture.scope, "chat-preferences") else app.cache.write(fixture.scope, "chat-preferences", priorChatPreferences, true)
                dev.hermes.android.data.HermesReach.answered(fixture.scope.origin)
            }
            runBlocking { app.cache.delete(fixture.scope, "bot-mode-return"); app.cache.delete(fixture.scope, "beacon-session"); app.cache.delete(fixture.scope, "beacon-opening"); app.cache.delete(fixture.scope, "phone-editors"); app.cache.delete(fixture.scope, "editor:C:/synthetic-workspace/notes.md") }
        }
    }

    /** A heap line per case: used and max Java heap, native heap, and which earlier case objects are still reachable. */
    private fun heapProbe(label: String) {
        System.gc(); System.gc()
        val runtime = Runtime.getRuntime()
        val usedMb = (runtime.totalMemory() - runtime.freeMemory()) / 1_048_576
        val nativeMb = android.os.Debug.getNativeHeapAllocatedSize() / 1_048_576
        val alive = caseCanaries.mapNotNull { it.get()?.javaClass?.simpleName }.groupingBy { it }.eachCount()
        InstrumentationRegistry.getInstrumentation().sendStatus(2, android.os.Bundle().apply {
            putString("heap_probe", "$label used=${usedMb}MB max=${runtime.maxMemory() / 1_048_576}MB native=${nativeMb}MB alive=${alive.values.sum()}/${caseCanaries.size} $alive")
        })
        // One dump of the live set, taken where the class run died (start of the 16 MiB Retry case); proof of what the class retains.
        if (args.getString("native_ui_heap_dump") == caseNumber.toString()) {
            val dump = File(app.filesDir, "ne-class-heap.hprof")
            android.os.Debug.dumpHprofData(dump.absolutePath)
            InstrumentationRegistry.getInstrumentation().sendStatus(2, android.os.Bundle().apply {
                putString("heap_dump", "$label file=${dump.absolutePath} bytes=${dump.length()}")
            })
        }
    }

    /** The working set at one heavy step of the 16 MiB draft case, for the peak before and after the cipher change. */
    private fun heapStep(label: String) {
        if (args.getString("native_ui_heap_probe") != "1") return
        val runtime = Runtime.getRuntime()
        val usedMb = (runtime.totalMemory() - runtime.freeMemory()) / 1_048_576
        InstrumentationRegistry.getInstrumentation().sendStatus(2, android.os.Bundle().apply {
            putString("heap_step", "$label used=${usedMb}MB max=${runtime.maxMemory() / 1_048_576}MB")
        })
    }

    private inline fun withStallLink(client: dev.hermes.android.data.BeaconClient, block: () -> Unit) {
        val pairing = app.getSharedPreferences("native-pairing", android.content.Context.MODE_PRIVATE)
        val deviceKey = NativePairing.accountKey(client.scope)
        val unlinkedKey = "unlinked:${deviceKey.removePrefix("device:")}"
        val device = pairing.getString(deviceKey, null)
        val unlinked = pairing.getBoolean(unlinkedKey, false).takeIf { pairing.contains(unlinkedKey) }
        try {
            val linkOnly = client.detachedForLogout()
            try { runBlocking { NativePairing.link(app, linkOnly) } } finally { linkOnly.closeNative() }
            block()
        } finally {
            pairing.edit().apply {
                if (device == null) remove(deviceKey) else putString(deviceKey, device)
                if (unlinked == null) remove(unlinkedKey) else putBoolean(unlinkedKey, unlinked)
            }.commit()
            app.stalls.forget(client.scope.origin)
        }
    }
    /**
     * Fixture chat ids repeat across cases and runs: every fixture counts its new chats (new-N) from 1, and a branch it makes (branch-N) takes the next number, so the app's
     * per-chat receipts, drafts and cached sessions from an earlier case sit under the same key. Hermes' own ids are never reused, so this is the fixture's to clean, not the app's.
     * #292 opened branch-N and read the title "Renamed branch" an earlier case (#275) had cached for the same id.
     * shortcut: ids come from one counter shared with projects and branches; 24 covers every current case, widen it if one creates more.
     */
    private fun dropReusedChatCaches(profiles: List<Scope>, fixture: NativeExperienceFixture) {
        val reused = (1..24).flatMap { listOf("new-$it", "branch-$it") }
        // Recorded, not asserted: which cached branch an earlier case left behind at the moment this case starts (the ordered G3F run reads these lines).
        runBlocking { profiles.forEach { owner -> (1..6).forEach { n ->
            app.cache.read(owner.session("branch-$n"), "session")?.let { println("FIXTURE_LEFTOVER branch-$n profile=${owner.profile.ifBlank { "default" }} title=${runCatching { JSONObject(it).optString("title") }.getOrDefault("")}") }
        } } }
        runBlocking { profiles.forEach { owner -> reused.forEach { id -> listOf("pending", "draft", "session", "client-created-shell", "side-question").forEach { app.cache.delete(owner.session(id), it) } } } }
        // A reply another case left running marks its chat (the reattach marker), so this case would ask Hermes once on open.
        runBlocking { profiles.forEach { owner -> (fixture.sessions.keys + reused).forEach { app.cache.delete(owner.session(it), "running-turn") } } }
    }
    private fun clickText(text: String) = compose.onNodeWithText(text, useUnmergedTree = true).performScrollTo().performClick()
    /** The confirmation is a dialog window of its own, there a moment after the click that asks for it: the tap waits for it (fl5-final-2 tapped before it existed). */
    private fun clickDiscardChanges() {
        await { compose.onAllNodesWithText("Discard changes").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Discard changes").performClick()
    }
    private fun clickLabel(label: String) = compose.onNodeWithContentDescription(label, useUnmergedTree = true).performScrollTo().performClick()
    /** Schedule rows keep their actions in one overflow menu: open it, then pick the action by its tag. */
    private fun scheduleAction(id: String, action: String) {
        compose.onNodeWithTag("schedule-menu:$id", useUnmergedTree = true).performScrollTo().performClick()
        compose.onNodeWithTag("schedule-action:$id:$action").performClick()
    }
    private var diagnosticVm: BeaconViewModel? = null
    private var diagnosticFixture: NativeExperienceFixture? = null
    private val noticeLog = java.util.concurrent.CopyOnWriteArrayList<String>()
    private var noticeWatch: kotlinx.coroutines.Job? = null
    private fun await(condition: () -> Boolean) = AwaitDiagnostics.await(compose, { waitState() }, condition)
    /** What a timed-out wait reports about the case: the chat, the notice, Bot Mode and the last calls Hermes (the fixture) received. */
    private fun waitState(): String {
        val vm = diagnosticVm ?: return "no case running"
        val chat = vm.chat.value; val ui = vm.ui.value; val room = vm.botMode.state.value
        return "client=${vm.client?.scope?.profile} uiProfile=${ui.profile} newChatOpening=${ui.newChatOpening} newChatError='${ui.newChatError}'; ${internals(vm)}; " +
            "chat=${chat.sessionId} streamId='${chat.streamId}' status='${chat.status}' ready=${chat.projectionReady} raw=${chat.raw.length()}; tab=${ui.tab} assistantSessionId='${ui.assistantSessionId}' listed=${ui.sessions.size} historyLoading=${ui.historyLoading}; notice='${ui.notice}' error='${ui.error}'; " +
            "botMode loading=${room.loading} sending=${room.sending} space='${room.selectedSpace}' draft='${room.draft.take(30)}' error='${room.error}'; " +
            "${promptState(vm)}; " +
            "history revision=${historyRevision(vm)}; sockets (id, method): ${diagnosticFixture?.nativeSocketMethods?.toList().orEmpty().takeLast(10)}; " +
            "last calls: ${diagnosticFixture?.let { recentCalls(it).joinToString() }}; " +
            "Hermes (fixture): chats with no saved row=${diagnosticFixture?.unpromptedShellIds()} chats the gateway was asked to resume=${diagnosticFixture?.resumedSessionIds()?.takeLast(6)}; ${sendState(vm)}"
    }
    /**
     * Whether a send is still unsettled and what the queue and the composer hold, with the notices the app showed (they are gone by the time a wait times out). A queue asked while the send is
     * unsettled is refused with a notice and nothing else (G3 run F6, #273: the chat said Working, the queue was empty, and no notice was left to read).
     */
    /**
     * The open approval and question with the ones queued behind them, when the shown card came up as a next request (its promoted stamp, elapsed-realtime ms; blank = it did not), when the last answer was tapped
     * and what Hermes (the fixture) was answered: a prompt case that timed out says which card was up, whether its tap was guarded and which responses went (G3 run 1, #276, found none of this in its failure text).
     */
    private fun promptState(vm: BeaconViewModel): String = runCatching {
        val chat = vm.chat.value; val now = android.os.SystemClock.elapsedRealtime()
        fun id(p: JSONObject?) = p?.string("approval_id", p.string("clarify_id", p.string("id"))).orEmpty()
        val shown = chat.approval ?: chat.clarification
        val promoted = shown?.takeIf { it.has(PROMPT_PROMOTED_AT) }?.optLong(PROMPT_PROMOTED_AT)
        "prompts: approval='${id(chat.approval)}' waitingApprovals=${chat.waitingApprovals.map(::id)} question='${id(chat.clarification)}' waitingQuestions=${chat.waitingClarifications.map(::id)} " +
            "promotedAt=${promoted ?: "none"} guardedForMs=${promoted?.let { (promptGuardedUntil(shown) - now).coerceAtLeast(0) } ?: 0} settleWindowMs=${PromptSettleWindow.ms} lastAnswerAgoMs=${chat.lastAnswerAt?.let { now - it } ?: -1} " +
            "responses=${diagnosticFixture?.nativeServerResponses?.map { r -> r.optString("id") + "=" + (r.optJSONObject("result")?.let { it.optString("choice").ifBlank { it.optString("outcome") } } ?: "?") }.orEmpty()}"
    }.getOrElse { "prompt state unavailable: $it" }
    private fun sendState(vm: BeaconViewModel): String = runCatching {
        val chat = vm.chat.value
        @Suppress("UNCHECKED_CAST") val pending = (BeaconViewModel::class.java.getDeclaredField("pending").apply { isAccessible = true }.get(vm) as Map<String, *>).keys
        "send: uncertain='${chat.uncertain}' pending=$pending queued=${chat.queued.map { "${it.kind}/${it.state}:${it.text.take(16)}" }} composer='${vm.composer.value.text.take(24)}' notices=${noticeLog.toList().takeLast(4)}"
    }.getOrElse { "send state unavailable: $it" }
    private fun originGeneration(vm: BeaconViewModel): Int = runCatching { BeaconViewModel::class.java.getDeclaredField("originGeneration").apply { isAccessible = true }.getInt(vm) }.getOrDefault(-1)
    /** The view model's counter of rendered chat copies (a render bumps it); a completion read that finds it changed leaves the screen steps alone. */
    private fun historyRevision(vm: BeaconViewModel): Long = runCatching { BeaconViewModel::class.java.getDeclaredField("chatHistoryRevision").apply { isAccessible = true }.getLong(vm) }.getOrDefault(-1L)
    private fun bumpHistoryRevision(vm: BeaconViewModel) {
        val revision = BeaconViewModel::class.java.getDeclaredField("chatHistoryRevision").apply { isAccessible = true }
        compose.runOnUiThread { revision.setLong(vm, revision.getLong(vm) + 1) }
    }
    /** Hermes reports display names on its first profile read; a case that adds them after the UI loaded the catalog reloads it. */
    private fun showProfileDisplayNames(vm: BeaconViewModel, fixture: NativeExperienceFixture) {
        fixture.profileDisplayNames = mapOf("default" to "Personal profile", "coder" to "Code profile")
        compose.runOnIdle { vm.load("navigation-profiles", "/api/profiles", force = true) }
        await { vm.data.value["navigation-profiles"]?.rows("profiles")?.any { it.string("display_name") == "Code profile" } == true }
    }
    /**
     * The send is accepted once its receipt is cleared and the chat is no longer unsure about it; accepted() attaches its stream in that same step. A test that cancels the streams has to wait
     * for this: reattachMarkedRun can set streamId earlier (fl6 trace under load), and the stream attached afterwards would survive the cancel. The same race can make aNewChatsFirstReply stick.
     */
    private fun sendAccepted(vm: BeaconViewModel, fixture: NativeExperienceFixture, session: String): Boolean {
        @Suppress("UNCHECKED_CAST") val pending = BeaconViewModel::class.java.getDeclaredField("pending").apply { isAccessible = true }.get(vm) as Map<String, *>
        return !pending.containsKey(fixture.scope.session(session).key) && vm.chat.value.uncertain.isBlank()
    }
    /** The last calls Hermes (the fixture) received, each with the profile it named: a session.create names it in its params, a plugin or stock route in its query. */
    private fun recentCalls(fixture: NativeExperienceFixture) = fixture.requests.takeLast(14).map { call ->
        val profile = call.optString("profile").ifBlank { call.optJSONObject("params")?.optString("profile").orEmpty() }
        "${call.string("method")} ${call.string("path")}".trim() + profile.takeIf(String::isNotBlank)?.let { " [$it]" }.orEmpty()
    }
    /** Every read of one chat, in the order asked, so a failure says which path kept asking about it. */
    private fun recoveryAsked(fixture: NativeExperienceFixture, id: String) = fixture.requests.filter { call ->
        call.string("path") == "/api/sessions/$id" || call.optJSONObject("params")?.string("session_id") == id
    }.map { call -> "${call.string("method")} ${call.string("path").ifBlank { "socket" }}".trim() }
    /** The chat each scope would resume instead of starting fresh: a resume of a chat Hermes deleted is asked because it is still remembered here. */
    private fun rememberedShells(vm: BeaconViewModel) = runCatching {
        @Suppress("UNCHECKED_CAST") val shells = BeaconViewModel::class.java.getDeclaredField("initialShells")
            .apply { isAccessible = true }.get(vm) as Map<String, String>
        shells.entries.joinToString { (scope, id) -> "${scope.takeLast(12)}->$id" }
    }.getOrElse { "shells unavailable: $it" }
    /** The view model's own counters and jobs that decide whether a profile switch or a new chat is still going on or was dropped; read by reflection, so a wait that times out says which. */
    private fun internals(vm: BeaconViewModel): String = runCatching {
        @Suppress("UNCHECKED_CAST") fun <T> read(name: String): T? = BeaconViewModel::class.java.getDeclaredField(name).apply { isAccessible = true }.get(vm) as T?
        val creating = read<Map<String, kotlinx.coroutines.Job>>("newChatJobs").orEmpty().values.count { it.isActive }
        "foreground=${read<Boolean>("foreground")} storedProfile=${diagnosticFixture?.let { app.auth.read(it.scope.origin).profile }}; " +
            "generations origin=${read<Int>("originGeneration")} session=${read<Int>("sessionGeneration")} navigation=${read<Int>("navigationGeneration")}; " +
            "sourceScope=${read<dev.hermes.android.core.Scope>("sourceScope")?.let { "${it.profile}/${it.session}" }}; selectionActive=${read<kotlinx.coroutines.Job>("selectionJob")?.isActive}; newChatJobsActive=$creating"
    }.getOrElse { "internals unavailable: $it" }
    /**
     * The same 15-second wait, but a timeout names which of its conditions held and which did not: a bare "Condition still not satisfied" cannot tell a client on the wrong profile from a
     * chat that never settled (G3 run F5, #379).
     */
    private fun awaitAll(vararg conditions: Pair<String, () -> Boolean>, extra: () -> String = { "" }) {
        try { await { conditions.all { it.second() } } }
        catch (timeout: AssertionError) {
            throw AssertionError("${timeout.message}\nConditions: " + conditions.joinToString("; ") { (name, check) -> "$name=${runCatching(check).getOrElse { "error $it" }}" } +
                extra().let { if (it.isBlank()) "" else "\n$it" }, timeout)
        }
    }
    /** The four things a profile switch that opened a chat must end with. */
    private fun awaitProfileChat(vm: BeaconViewModel, profile: String, extra: Pair<String, () -> Boolean>? = null) = awaitAll(
        *listOfNotNull(
            "client profile is $profile" to { vm.client?.scope?.profile == profile },
            "chat id starts with new-" to { vm.chat.value.sessionId.startsWith("new-") },
            "chat is ready" to { vm.chat.value.projectionReady },
            "no new chat is opening" to { !vm.ui.value.newChatOpening },
            extra,
        ).toTypedArray(),
    )
    /** Menus and sheets are checked with the IME away, so neither a keyboard nor a stale focus can cover them. */
    private fun closeKeyboard() {
        compose.runOnIdle { compose.activity.getSystemService(android.view.inputmethod.InputMethodManager::class.java).hideSoftInputFromWindow(compose.activity.window.decorView.windowToken, 0) }
        await { androidx.core.view.ViewCompat.getRootWindowInsets(compose.activity.window.decorView)?.isVisible(androidx.core.view.WindowInsetsCompat.Type.ime()) != true }
    }

    /** A modal sheet taller than half the window opens half-expanded, with its lower rows off screen. Use the sheet's own Expand action when it offers one. */
    private fun expandModalSheet() {
        val expand = compose.onAllNodes(SemanticsMatcher.keyIsDefined(androidx.compose.ui.semantics.SemanticsActions.Expand), useUnmergedTree = true)
        if (expand.fetchSemanticsNodes().isNotEmpty()) expand.onFirst().performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.Expand) { it() }
        compose.waitForIdle()
    }

    private class PickerRegistry(private val context: Context) : ActivityResultRegistry() {
        var code = -1
        var intent: Intent? = null
        var contract: ActivityResultContract<*, *>? = null
        override fun <I, O> onLaunch(requestCode: Int, contract: ActivityResultContract<I, O>, input: I, options: ActivityOptionsCompat?) {
            code = requestCode; this.contract = contract; intent = contract.createIntent(context, input)
        }
        fun deliver(granted: Boolean) { check(dispatchResult(code, granted)) }
        fun deliver(resultCode: Int, data: Intent? = null) { check(dispatchResult(code, resultCode, data)) }
        fun deliver(uris: List<Uri>) {
            val result = Intent().apply { data = uris.singleOrNull() }
            if (uris.isNotEmpty()) result.clipData = ClipData.newRawUri("Selected files", uris.first()).apply { uris.drop(1).forEach { addItem(ClipData.Item(it)) } }
            check(dispatchResult(code, if (uris.isEmpty()) Activity.RESULT_CANCELED else Activity.RESULT_OK, result))
        }
    }

    @Test fun reconnectingTheSameOwnerLoadsMemoryAfterTheClientIsInstalled() = withFixture { vm, fixture ->
        compose.runOnIdle {
            field(vm, "client", null)
            flow<AppState>(vm, "_ui").value = vm.ui.value.copy(connected = false, loading = true)
            vm.more("Memory")
        }
        compose.waitForIdle()
        assertEquals("", vm.phoneSettings.scopeKey)
        fixture.memoryNotes["memory"] = "Notes refreshed after reconnect"
        compose.runOnIdle {
            field(vm, "client", fixture.client.detached())
            flow<AppState>(vm, "_ui").value = vm.ui.value.copy(connected = true, loading = false)
        }
        await { vm.phoneSettings.memory.value.documents.any { it.content == "Notes refreshed after reconnect" } }
        compose.onNodeWithText("Notes refreshed after reconnect").assertIsDisplayed()
        receipts += "Same-owner reconnect binds the installed client and reads native memory without a stranded spinner."
        capture("audit-reconnect-memory")
    }

    @Test fun boardRefreshCannotHideAnUnreadableRetainedTaskDraft() = withFixture { vm, fixture ->
        val kind = "kanban-draft:default"
        val key = "${fixture.scope.key}:${kind.digest()}"
        val prior = runBlocking { app.cache.read(fixture.scope, kind) }
        val db = dev.hermes.android.data.ProjectionCache::class.java.getDeclaredField("db").apply { isAccessible = true }.get(app.cache) as dev.hermes.android.data.ProjectionDb
        runBlocking { db.rows().put(dev.hermes.android.data.Projection(key, fixture.scope.key, byteArrayOf(1, 2, 3), System.currentTimeMillis(), true, 3)) }
        try {
            compose.runOnIdle { vm.tab("Kanban") }
            val warning = "Couldn't read the saved draft. It stays on this phone."
            await { compose.onAllNodesWithText("Review travel options").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText(warning).assertIsDisplayed()
            assertNotNull(runBlocking { db.rows().get(key) })
            receipts += "A corrupt encrypted task draft stays retained and its warning remains visible after the board refresh completes."
            capture("audit-kanban-retained-draft-warning")
        } finally {
            runBlocking { if (prior == null) app.cache.delete(fixture.scope, kind) else app.cache.write(fixture.scope, kind, prior, protected = true) }
        }
    }

    @Test fun projectsRecoverWhenTheSameOwnersClientFinishesConnecting() = withFixture { vm, fixture ->
        compose.runOnIdle {
            field(vm, "client", null)
            flow<AppState>(vm, "_ui").value = vm.ui.value.copy(connected = false, loading = true)
            vm.tab("Projects")
        }
        await { vm.data.value["native-projects"]?.string("_error")?.contains("Reconnect") == true }
        compose.runOnIdle {
            field(vm, "client", fixture.client.detached())
            flow<AppState>(vm, "_ui").value = vm.ui.value.copy(connected = true, loading = false)
        }
        await { vm.data.value["native-projects"]?.has("projects") == true }
        assertFalse(vm.data.value.getValue("native-projects").has("_error"))
        val beforeRefresh = fixture.requests.count { it.string("method") == "projects.list" }
        compose.onNodeWithTag("projects-screen").performTouchInput { swipeDown(startY = top + height * 0.3f, endY = bottom) }
        await { fixture.requests.count { it.string("method") == "projects.list" } > beforeRefresh }
        compose.onNodeWithText("Refresh projects").assertDoesNotExist()
        receipts += "Restored Projects reads the installed native client after same-owner reconnect without requiring page re-entry."
        capture("audit-reconnect-projects")
    }

    @Test fun reconnectingDuringAToolWriteDoesNotLeaveControlsDisabled() = withFixture { vm, fixture ->
        compose.runOnIdle { vm.more("Tools & commands") }
        await { vm.data.value["native-tools"] != null && "native-tools" !in vm.refreshing.value }
        fixture.holdNextToolOperation.set(true)
        try {
            compose.onNode(hasText("Web research") and isToggleable()).performScrollTo().performClick()
            assertTrue(fixture.toolOperationCaptured.await(5, java.util.concurrent.TimeUnit.SECONDS))
            compose.runOnIdle {
                field(vm, "client", fixture.client.detached())
                flow<AppState>(vm, "_ui").value = vm.ui.value.copy(notice = "Connection restored")
            }
            await { "native-tools" !in vm.refreshing.value }
            compose.onNodeWithContentDescription("Refresh tools").assertIsEnabled()
            fixture.releaseToolOperation.countDown()
            compose.onNodeWithContentDescription("Refresh tools").performClick()
            await { "native-tools" !in vm.refreshing.value }
            receipts += "A replacement client resets only its own operation latch; old completion cannot disable the new tool controls."
            capture("audit-reconnect-tools")
        } finally { fixture.releaseToolOperation.countDown() }
    }

    @Test fun commandsLeaveTheirPickerAndExplicitRefreshReadsTheServer() = withFixture { vm, fixture ->
        compose.runOnIdle { vm.openCatalog("Toolsets") }
        // The chat's Toolsets sheet is the Settings Tools page itself.
        await { vm.data.value["native-tools"] != null }
        compose.onNodeWithTag("tools-commands", useUnmergedTree = true).performScrollTo().performClick()
        await { vm.catalog.value.isBlank() && vm.ui.value.morePage == "Commands" && vm.data.value["slash:catalog"] != null }
        val before = fixture.requests.count { it.string("method") == "commands.catalog" }
        compose.onNodeWithContentDescription("Refresh commands").performClick()
        await { fixture.requests.count { it.string("method") == "commands.catalog" } > before }
        compose.onNodeWithContentDescription("Back").performClick()
        await { vm.ui.value.tab == "Chat" }
        receipts += "The chat's Toolsets sheet holds the Settings Tools page; Browse commands closes the sheet, explicit Refresh reads Hermes, and Back returns to Chat."
        capture("audit-commands-picker-return")
    }

    @Test fun clarificationAnswersSurviveSavedStateRestoration() {
        val restoration = StateRestorationTester(compose)
        withFixture(restoration = restoration) { vm, _ ->
            compose.runOnIdle { flow<ChatState>(vm, "_chat").value = vm.chat.value.copy(clarification = json("clarify_id" to "clarify-fixture", "questions" to JSONArray()
                .put(json("qid" to "first", "question" to "First choice"))
                .put(json("qid" to "second", "question" to "Second choice")))) }
            compose.onAllNodesWithText("Your answer").assertCountEquals(2).onFirst().performTextInput("Retain one")
            compose.onAllNodesWithText("Your answer").onLast().performTextInput("Retain two")
            androidx.test.espresso.Espresso.closeSoftKeyboard()
            restoration.emulateSavedInstanceStateRestore()
            compose.onNodeWithText("Retain one").assertExists()
            compose.onNodeWithText("Retain two").assertExists()
            compose.onNodeWithText("Continue").assertIsEnabled()
            receipts += "Multiple clarification answers survive the Compose saved-state lifecycle and remain submittable."
            capture("audit-restored-questions")
        }
    }

    /**
     * fixrev-send-129 (1.2.9): an unconfirmed send with no client. The chat's check (reviewPendingSend is reconcileSend now) does nothing without a
     * connection: the send's record, its unconfirmed bubble and the draft stay as they are and nothing is sent. Once connected the same check settles it:
     * this Hermes never got it, so it is asked once under its own submission id and admitted once, and its record goes.
     */
    @Test fun anOfflineUnconfirmedSendKeepsItsRecordAndDraftUntilConnectedThenGoesOnce() = withFixture(canonical = true) { vm, fixture ->
        val scope = fixture.scope.session("chat-a")
        // Hermes holds no admission for a send it never got: its receipt lookup answers not_found (gateway/session_authority.py:784).
        fixture.receiptsOnlyForAdmissions = true
        // Hermes keeps the person's row with its submission stamp; a same-text decoy sits in another chat.
        fixture.persistCanonicalUserRows = true
        fixture.sessions.getValue("chat-b").getJSONArray("messages").put(json("role" to "user", "text" to "Keep this message", "row_id" to 970_003, "display_metadata" to json("submission_id" to "decoy-submission")))
        val receipt = PendingSend.create(scope, Draft("Keep this message", 0, 0, emptyList()))
        fun submits() = fixture.requests.filter { it.string("method") == "prompt.submit" }.map { it.getJSONObject("params") }
        @Suppress("UNCHECKED_CAST")
        val pending = BeaconViewModel::class.java.getDeclaredField("pending").apply { isAccessible = true }.get(vm) as MutableMap<String, PendingSend>
        runBlocking { app.cache.write(scope, "pending", receipt.encode(), protected = true) }
        try {
            compose.runOnIdle {
                pending[scope.key] = receipt
                field(vm, "cachedOwnerAdmission", fixture.client.capturedSignInAdmission())
                field(vm, "client", null); field(vm, "cachedOwnerScope", fixture.scope)
                flow<AppState>(vm, "_ui").value = vm.ui.value.copy(connected = false)
                flow<ChatState>(vm, "_chat").value = vm.chat.value.copy(uncertain = receipt.id)
                vm.composer(TextFieldValue("Keep this message"))
            }
            // Offline: the check (also the old Resend entry point) changes nothing and sends nothing.
            runBlocking { compose.runOnIdle { vm.reviewPendingSend(resend = true) }.join() }
            runBlocking { compose.runOnIdle { vm.reviewPendingSend() }.join() }
            compose.waitForIdle()
            assertEquals("the record is kept", receipt.encode(), runBlocking { app.cache.read(scope, "pending") })
            assertEquals("still unconfirmed", receipt.id, vm.chat.value.uncertain)
            assertEquals("the draft is kept", "Keep this message", vm.composer.value.text)
            assertTrue("nothing was sent", submits().isEmpty())
            capture("audit-offline-send-review")
            // Connected: the same check settles it, once, under its own identity.
            compose.runOnIdle {
                field(vm, "client", fixture.client)
                flow<AppState>(vm, "_ui").value = vm.ui.value.copy(connected = true)
            }
            runBlocking { compose.runOnIdle { vm.reviewPendingSend() }.join() }
            compose.waitUntil(20_000) { vm.chat.value.uncertain.isBlank() && runBlocking { app.cache.read(scope, "pending") } == null }
            Thread.sleep(2_000); compose.waitForIdle()
            assertEquals("asked once", 1, submits().size)
            assertEquals("under its own submission id", receipt.submissionId, submits().single().string("submission_id"))
            assertEquals("with its words", "Keep this message", submits().single().string("text"))
            assertEquals("admitted once", 1, fixture.canonicalAdmissionsFor(receipt.submissionId))
            compose.waitUntil(15_000) { fixture.userRowsIn("chat-a", "Keep this message").isNotEmpty() }
            assertEquals("its one row in this chat, stamped with its submission", listOf(receipt.submissionId), fixture.userRowsIn("chat-a", "Keep this message").map { it.second })
            assertNull("its record goes", runBlocking { app.cache.read(scope, "pending") })
            receipts += "Offline, an unconfirmed send keeps its record and draft and sends nothing; once connected it is asked once under its own id and settles."
        } finally { runBlocking { app.cache.delete(scope, "pending") }; compose.runOnIdle { pending.remove(scope.key) } }
    }

    @Test fun unconfirmedTextSendKeepsItsTextAndLetsBeaconCheckDelivery() = withFixture { vm, fixture ->
        val scope = fixture.scope.session("chat-a")
        val receipt = PendingSend.create(scope, Draft("Keep this message", 0, 0, emptyList()))
        @Suppress("UNCHECKED_CAST")
        val pending = BeaconViewModel::class.java.getDeclaredField("pending").apply { isAccessible = true }.get(vm) as MutableMap<String, PendingSend>
        runBlocking { app.cache.write(scope, "pending", receipt.encode(), protected = true) }
        try {
            compose.runOnIdle {
                pending[scope.key] = receipt
                flow<ChatState>(vm, "_chat").value = vm.chat.value.copy(uncertain = receipt.id)
                vm.composer(TextFieldValue("Keep this message"))
            }
            // eb63be54 (send-129): the unconfirmed send is drawn in its place as the phone's own copy of its pending record (pendingTimelineCopy).
            compose.onNodeWithTag("queued-bubble:${receipt.id}").assertIsDisplayed().performTouchInput { longClick() }
            compose.onNodeWithTag("message-copy:${receipt.id}").assertIsDisplayed()
            compose.onNodeWithTag("message-select:${receipt.id}").assertIsDisplayed()
            compose.onNodeWithTag("message-retry:${receipt.id}").assertDoesNotExist()
            compose.onNodeWithTag("message-delete:${receipt.id}").assertDoesNotExist()
            assertEquals(receipt.id, vm.chat.value.uncertain)
            assertEquals("Keep this message", vm.composer.value.text)
            receipts += "A text-only unconfirmed send can be copied or selected while Beacon checks delivery."
            capture("journey3-unconfirmed-send-row")
            // C22: Beacon checks delivery itself. Once Hermes' saved row carries this send's submission, the check settles the copy into that row and sends nothing again.
            androidx.test.espresso.Espresso.pressBack()
            fixture.sessions.getValue("chat-a").getJSONArray("messages").put(json("role" to "user", "text" to "Keep this message", "row_id" to 12, "display_metadata" to json("submission_id" to receipt.submissionId)))
            compose.runOnIdle { vm.reviewPendingSend() }
            await { vm.chat.value.uncertain.isBlank() && runBlocking { app.cache.read(scope, "pending") } == null }
            compose.onNodeWithTag("queued-message:${receipt.id}").assertDoesNotExist()
            compose.onNode(hasText("Keep this message") and hasAnyAncestor(hasTestTag("message-row:12")), useUnmergedTree = true).assertExists()
            assertTrue("Checking delivery never sends it again", fixture.requests.none { it.string("method") == "prompt.submit" })
            receipts += "Beacon's own delivery check pairs the unconfirmed copy with Hermes' saved row by its submission and sends nothing again."
        } finally { runBlocking { app.cache.delete(scope, "pending") }; compose.runOnIdle { pending.remove(scope.key) } }
    }

    @Test fun historyRowsWithTheSupportedIdAliasOpenTheRightConversation() = withFixture { vm, fixture ->
        compose.runOnIdle {
            val rows = listOf("chat-a", "chat-b").map { fixture.snapshot(it).apply { put("id", getString("session_id")); remove("session_id") } }
            flow<AppState>(vm, "_ui").value = vm.ui.value.copy(sessions = rows)
            vm.toggleSessions(true)
        }
        compose.onNodeWithText("Reading list").performScrollTo().performClick()
        await { vm.chat.value.sessionId == "chat-b" }
        receipts += "Legacy-compatible id-only rows have distinct keys and open their exact native conversation."
        capture("audit-history-id-alias")
    }

    /** A card that takes the front from another card stays unanswerable for a moment (a repeat tap must not answer it); a test that answers such a card waits for it. */
    private fun tapWhenAnswerable(text: String, semantic: Boolean = false) {
        // Enabled, and its buttons have stood still: a card that has just come up scrolls into view and takes no tap until it has (PromptSettle).
        CardMoveProbe.waitToSettle(compose, text)
        // A coordinate tap found the stale call line over the buttons (G3 run 3, round 24), so it stays the way a card is answered; the semantic click is a second check next to it, never instead of it (#276).
        if (semantic) compose.onNodeWithText(text).performScrollTo().performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnClick)
        else compose.onNodeWithText(text).performScrollTo().performClick()
    }

    @Test fun stalePromptButtonsCannotApproveOrAnswerTheNextRequest() = withFixture { vm, fixture ->
        fun approval(id: String) = json("request_id" to "queue-$id", "command" to "Synthetic $id", "choices" to JSONArray().put("once").put("deny"))
        fun shownApproval(id: String) = json("approval_id" to "queue-$id", "command" to "Synthetic $id", "choices" to JSONArray().put("once").put("deny"))
        fun question(id: String) = json("questions" to JSONArray().put(json("qid" to "qid-$id", "question" to "Synthetic $id", "choices" to JSONArray().put("Choose this"))))
        val subscriptionsBeforeSend = fixture.streamSubscriptions.get()
        compose.runOnIdle { vm.composer(TextFieldValue("Ask for permission")); vm.send() }
        await { fixture.requests.any { it.string("method") == "prompt.submit" } && fixture.streamSubscriptions.get() > subscriptionsBeforeSend }

        fixture.emitNativeServerRequest("approval", "wire-old-approval", approval("old-approval"))
        await { vm.chat.value.approval?.string("approval_id") == "queue-old-approval" }
        // The retained click is the one of a settled card (a card that just moved would drop it silently, and this case is about a card that was replaced).
        CardMoveProbe.waitToSettle(compose, "Allow once")
        val staleApproval = requireNotNull(compose.onNodeWithText("Allow once").performScrollTo().fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsActions.OnClick].action)
        // A second request while the first is open waits behind it (Hermes holds both); the first stays on screen until it ends.
        fixture.emitNativeServerRequest("approval", "wire-new-approval", approval("new-approval"))
        await { vm.chat.value.waitingApprovals.size == 1 }
        assertEquals("queue-old-approval", vm.chat.value.approval?.string("approval_id"))
        fixture.emitNativeEvent("request.cancel", json("id" to "wire-old-approval", "method" to "approval", "reason" to "test"))
        await { vm.chat.value.approval?.string("approval_id") == "queue-new-approval" }
        compose.runOnIdle { assertTrue(staleApproval()); assertTrue(vm.ui.value.notice.contains("request changed")) }
        compose.waitForIdle()
        assertTrue(fixture.nativeServerResponses.isEmpty())
        compose.runOnIdle { vm.clearMessage() }
        await { compose.onAllNodesWithText("This request changed. Refresh it before responding.").fetchSemanticsNodes().isEmpty() }
        await { compose.onAllNodesWithText("Synthetic new-approval").fetchSemanticsNodes().isNotEmpty() }
        tapWhenAnswerable("Allow once")
        await { fixture.nativeServerResponses.size == 1 }
        assertEquals("wire-new-approval", fixture.nativeServerResponses.last().getString("id"))
        assertEquals("once", fixture.nativeServerResponses.last().getJSONObject("result").getString("choice"))
        await { vm.chat.value.approval == null }

        compose.runOnIdle {
            fixture.onPromptResponse = { flow<ChatState>(vm, "_chat").value = vm.chat.value.copy(approval = shownApproval("replacement-approval")) }
        }
        fixture.emitNativeServerRequest("approval", "wire-racing-approval", approval("racing-approval"))
        await { vm.chat.value.approval?.string("approval_id") == "queue-racing-approval" }
        tapWhenAnswerable("Allow once")
        await { fixture.nativeServerResponses.size == 2 }
        assertEquals("wire-racing-approval", fixture.nativeServerResponses.last().getString("id"))
        await { vm.chat.value.approval?.string("approval_id") == "queue-replacement-approval" }
        // The injected replacement is not a Hermes request the fixture holds: clear it so the next request is the only open one.
        compose.runOnIdle { flow<ChatState>(vm, "_chat").value = vm.chat.value.copy(approval = null) }

        compose.runOnIdle {
            // ANSWERS (29 Nov) lets one failed send acquire a fresh authenticated link for the same prompt, so the failure the owner sees is a link that fails too.
            fixture.failingPromptResponses.set(2)
        }
        fixture.emitNativeServerRequest("approval", "wire-failed-approval", approval("failed-approval"))
        await { vm.chat.value.approval?.string("approval_id") == "queue-failed-approval" }
        tapWhenAnswerable("Allow once")
        await { vm.ui.value.error == dev.hermes.android.data.APP_CONNECTION_ERROR }
        assertEquals(2, fixture.nativeServerResponses.size)
        assertEquals("A failed socket send retains the displayed prompt", "queue-failed-approval", vm.chat.value.approval?.string("approval_id"))
        compose.runOnIdle {
            vm.clearMessage()
        }
        // The card stayed answerable: the same request answers on the next tap.
        tapWhenAnswerable("Allow once")
        await { fixture.nativeServerResponses.size == 3 }
        assertEquals("wire-failed-approval", fixture.nativeServerResponses.last().getString("id"))
        await { vm.chat.value.approval == null }
        fixture.emitNativeServerRequest("clarify", "wire-old-question", question("old-question"))
        await { vm.chat.value.clarification?.string("clarify_id") == "wire-old-question" }
        compose.onNodeWithText("Your answer").performScrollTo().performTextInput("Old answer")
        CardMoveProbe.waitToSettle(compose, "Continue")
        val staleAnswer = requireNotNull(compose.onNodeWithText("Continue").performScrollTo().fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsActions.OnClick].action)
        fixture.emitNativeServerRequest("clarify", "wire-new-question", question("new-question"))
        await { vm.chat.value.waitingClarifications.size == 1 }
        assertEquals("wire-old-question", vm.chat.value.clarification?.string("clarify_id"))
        fixture.emitNativeEvent("request.cancel", json("id" to "wire-old-question", "method" to "clarify", "reason" to "test"))
        await { vm.chat.value.clarification?.string("clarify_id") == "wire-new-question" }
        compose.runOnIdle { assertTrue(staleAnswer()); assertTrue(vm.ui.value.notice.contains("request changed")) }
        compose.waitForIdle()
        assertEquals(3, fixture.nativeServerResponses.size)
        compose.runOnIdle { vm.clearMessage() }
        await { compose.onAllNodesWithText("This request changed. Refresh it before responding.").fetchSemanticsNodes().isEmpty() }
        await { compose.onAllNodesWithText("Synthetic new-question").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Your answer").performScrollTo().performTextInput("Keep rollback ready")
        tapWhenAnswerable("Continue")
        await { fixture.nativeServerResponses.size == 4 }
        assertEquals("wire-new-question", fixture.nativeServerResponses.last().getString("id"))
        assertEquals("Keep rollback ready", fixture.nativeServerResponses.last().getJSONObject("result").getJSONObject("answers").getString("qid-new-question"))
        assertEquals("submitted", fixture.nativeServerResponses.last().getJSONObject("result").getString("outcome"))
        await { vm.chat.value.clarification == null }
        assertTrue(fixture.requests.none { it.string("method") in setOf("approval.respond", "request.answer") })
        receipts += "A retained click from a replaced approval/question sends nothing; fresh actions carry only their displayed request ID."
        capture("audit-prompt-identity")
    }

    @Test fun twoApprovalsAtOnceShowOneCardAtATimeAndEachIsAnsweredOnItsOwnRequest() = withFixture { vm, fixture ->
        fun approval(id: String) = json("request_id" to "queue-$id", "command" to "Synthetic $id", "choices" to JSONArray().put("once").put("deny"))
        val subscriptionsBeforeSend = fixture.streamSubscriptions.get()
        compose.runOnIdle { vm.composer(TextFieldValue("Ask for two permissions")); vm.send() }
        await { fixture.requests.any { it.string("method") == "prompt.submit" } && fixture.streamSubscriptions.get() > subscriptionsBeforeSend }

        // Hermes holds both at once (parallel tool calls): the phone shows the oldest and keeps the other behind it.
        fixture.emitNativeServerRequest("approval", "wire-first", approval("first"))
        fixture.emitNativeServerRequest("approval", "wire-second", approval("second"))
        await { vm.chat.value.approval?.string("approval_id") == "queue-first" && vm.chat.value.waitingApprovals.size == 1 }
        await { compose.onAllNodesWithText("Synthetic first").fetchSemanticsNodes().isNotEmpty() }
        assertTrue(compose.onAllNodesWithText("Synthetic second").fetchSemanticsNodes().isEmpty())
        tapWhenAnswerable("Allow once")
        await { fixture.nativeServerResponses.size == 1 }
        assertEquals("wire-first", fixture.nativeServerResponses.last().getString("id"))
        assertEquals("once", fixture.nativeServerResponses.last().getJSONObject("result").getString("choice"))

        // Answering the first brings up the second, which is answered on its own request.
        await { vm.chat.value.approval?.string("approval_id") == "queue-second" }
        await { compose.onAllNodesWithText("Synthetic second").fetchSemanticsNodes().isNotEmpty() }
        assertTrue(compose.onAllNodesWithText("Synthetic first").fetchSemanticsNodes().isEmpty())
        tapWhenAnswerable("Deny")
        await { fixture.nativeServerResponses.size == 2 }
        assertEquals("wire-second", fixture.nativeServerResponses.last().getString("id"))
        assertEquals("deny", fixture.nativeServerResponses.last().getJSONObject("result").getString("choice"))
        await { vm.chat.value.approval == null }
        assertTrue(vm.chat.value.waitingApprovals.isEmpty())

        // A request Hermes ended while it waited behind another leaves the queue without ever being shown, and the open one is untouched.
        fixture.emitNativeServerRequest("approval", "wire-third", approval("third"))
        fixture.emitNativeServerRequest("approval", "wire-fourth", approval("fourth"))
        await { vm.chat.value.approval?.string("approval_id") == "queue-third" && vm.chat.value.waitingApprovals.size == 1 }
        fixture.emitNativeEvent("request.cancel", json("id" to "wire-fourth", "method" to "approval", "reason" to "test"))
        await { vm.chat.value.waitingApprovals.isEmpty() }
        assertEquals("queue-third", vm.chat.value.approval?.string("approval_id"))
        tapWhenAnswerable("Allow once")
        await { fixture.nativeServerResponses.size == 3 }
        assertEquals("wire-third", fixture.nativeServerResponses.last().getString("id"))
        await { vm.chat.value.approval == null }
        assertEquals(listOf("wire-first", "wire-second", "wire-third"), fixture.nativeServerResponses.map { it.getString("id") })
        receipts += "Two approvals open at once: one card at a time, oldest first; answering shows the next; each answer carries its own request id; an ended waiting request leaves the queue unseen."
    }

    @Test fun aTapOnACardHermesAlreadyEndedSaysSoAndClosesItWithoutSendingAnything() = withFixture { vm, fixture ->
        // On a Hermes with session authority a card can outlive its prompt (Hermes ends it after its own wait and tells the phone only when a snapshot runs).
        fixture.canonicalAuthority = true
        // The app's gateway socket opened before this flag and learned "no authority" from its ready event; the next one reads the new answer.
        compose.runOnIdle { vm.client?.closeNative() }
        try {
            val ended = json("id" to "ended-prompt", "approval_id" to "ended-prompt", "command" to "Synthetic ended request", "choices" to JSONArray().put("once").put("deny"))
            compose.runOnIdle { flow<ChatState>(vm, "_chat").value = vm.chat.value.copy(approval = ended) }
            await { compose.onAllNodesWithText("Synthetic ended request").fetchSemanticsNodes().isNotEmpty() }
            tapWhenAnswerable("Allow once")
            await { vm.chat.value.approval == null }
            await { vm.ui.value.notice == "This request has ended." }
            assertEquals("A request Hermes ended is not a lost connection", "", vm.ui.value.error)
            assertTrue("Nothing is sent for a prompt Hermes no longer holds", fixture.requests.none { it.string("method") in setOf("approval.respond", "clarify.respond") })
        } finally { fixture.canonicalAuthority = false }
        receipts += "A late tap on an approval card Hermes already ended says the request has ended, closes the card and sends nothing (not \"Can't reach Hermes\")."
    }

    @Test fun theCardThatComesUpAfterAnAnswerCannotBeAnsweredByARepeatTap() = withFixture { vm, fixture ->
        fun approval(id: String) = json("request_id" to "queue-$id", "command" to "Synthetic $id", "choices" to JSONArray().put("once").put("deny"))
        val subscriptionsBeforeSend = fixture.streamSubscriptions.get()
        compose.runOnIdle { vm.composer(TextFieldValue("Ask for two permissions")); vm.send() }
        await { fixture.requests.any { it.string("method") == "prompt.submit" } && fixture.streamSubscriptions.get() > subscriptionsBeforeSend }
        // Wide enough that a slow emulator cannot outrun it; the production value (700 ms) is pinned by the JVM tests.
        val production = PromptGuard.windowMs
        PromptGuard.windowMs = 4_000L
        try {
            fixture.emitNativeServerRequest("approval", "wire-first", approval("first"))
            fixture.emitNativeServerRequest("approval", "wire-second", approval("second"))
            await { vm.chat.value.approval?.string("approval_id") == "queue-first" && vm.chat.value.waitingApprovals.size == 1 }
            await { compose.onAllNodesWithText("Synthetic first").fetchSemanticsNodes().isNotEmpty() }
            // The first card is answerable at once and is not labelled as a next request.
            compose.onNodeWithText("Allow once").assertIsEnabled()
            assertTrue(compose.onAllNodesWithText("Next request").fetchSemanticsNodes().isEmpty())
            // Chat join (rules18): wait for the first card to stand still, as tapWhenAnswerable does; a tap that starts on a card the scroll is still
            // moving is dropped by PromptSettle (CARDS-121), which is right.
            tapWhenAnswerable("Allow once")
            await { fixture.nativeServerResponses.size == 1 && vm.chat.value.approval?.string("approval_id") == "queue-second" }
            await { compose.onAllNodesWithText("Synthetic second").fetchSemanticsNodes().isNotEmpty() }

            // The second card is shown as a new request and its buttons are off; a repeat tap, or a tap on Deny, answers nothing.
            compose.onNodeWithText("Next request").assertIsDisplayed()
            compose.onNodeWithText("Allow once").assertIsNotEnabled()
            compose.onNodeWithText("Deny").assertIsNotEnabled()
            compose.onNodeWithText("Allow once").performScrollTo().performClick()
            compose.onNodeWithText("Deny").performScrollTo().performClick()
            // Even a call that is not a tap on the screen is ignored for the card in that moment.
            compose.runOnIdle { vm.approval("once", vm.chat.value.approval!!, fixture.scope.session("chat-a")) }
            // The semantic click is a second check next to the coordinate tap: a disabled button offers none, and one a test kept from the enabled card answers nothing either.
            compose.onNodeWithText("Allow once").fetchSemanticsNode().config.getOrNull(androidx.compose.ui.semantics.SemanticsActions.OnClick)?.action?.let { click -> compose.runOnIdle { click() } }
            compose.waitForIdle()
            Thread.sleep(500)
            assertEquals("The repeat tap answered nothing: ${waitState()}", 1, fixture.nativeServerResponses.size)
            assertEquals("queue-second", vm.chat.value.approval?.string("approval_id"))

            // Once the moment has passed the card is answered on its own request.
            tapWhenAnswerable("Allow once")
            await { fixture.nativeServerResponses.size == 2 }
            assertEquals(listOf("wire-first", "wire-second"), fixture.nativeServerResponses.map { it.getString("id") })
            await { vm.chat.value.approval == null }

            // The other order: nothing waits behind the card. The owner answered it and a request is asked right afterwards, before the repeat tap lands. It never replaced a card,
            // but it is a new request all the same: labelled, buttons off, and the repeat tap and a direct call answer nothing.
            fixture.emitNativeServerRequest("approval", "wire-third", approval("third"))
            await { vm.chat.value.approval?.string("approval_id") == "queue-third" }
            await { compose.onAllNodesWithText("Synthetic third").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText("Next request").assertIsDisplayed()
            compose.onNodeWithText("Allow once").assertIsNotEnabled()
            compose.onNodeWithText("Deny").assertIsNotEnabled()
            compose.onNodeWithText("Allow once").performScrollTo().performClick()
            compose.onNodeWithText("Deny").performScrollTo().performClick()
            compose.runOnIdle { vm.approval("once", vm.chat.value.approval!!, fixture.scope.session("chat-a")) }
            compose.waitForIdle()
            Thread.sleep(500)
            assertEquals("The repeat tap answered nothing", 2, fixture.nativeServerResponses.size)
            assertEquals("queue-third", vm.chat.value.approval?.string("approval_id"))
            // The last card is answered by its semantic click: the coordinate tap answered the first two, so both ways of answering a card are exercised in this one case.
            tapWhenAnswerable("Deny", semantic = true)
            await { fixture.nativeServerResponses.size == 3 }
            assertEquals(listOf("wire-first", "wire-second", "wire-third"), fixture.nativeServerResponses.map { it.getString("id") })
            assertEquals("deny", fixture.nativeServerResponses.last().getJSONObject("result").getString("choice"))
            await { vm.chat.value.approval == null }
        } finally { PromptGuard.windowMs = production }
        receipts += "The card that comes up after an answer, behind another card or on its own, says Next request, has its buttons off for a moment, and a repeat tap answers nothing; afterwards it is answered on its own request."
    }

    private fun fillTranscript() = CardMoveProbe.fillTranscript(compose, { diagnosticVm!!.chat.value }, { state -> flow<ChatState>(diagnosticVm!!, "_chat").value = state })
    private fun startPromptRun(vm: BeaconViewModel, fixture: NativeExperienceFixture, text: String = "Ask for permission") {
        val subscriptionsBeforeSend = fixture.streamSubscriptions.get()
        compose.runOnIdle { vm.composer(TextFieldValue(text)); vm.send() }
        await { fixture.requests.any { it.string("method") == "prompt.submit" } && fixture.streamSubscriptions.get() > subscriptionsBeforeSend }
    }
    private fun movedApproval(id: String) = json("request_id" to "queue-$id", "command" to "Synthetic $id", "choices" to JSONArray().put("once").put("deny"))

    /**
     * A card never takes a tap that began before, or lands just after, a move of its buttons (backlog 17 and 19: a notice making room, follow-scroll, a row above growing, the keyboard).
     * Each way is shown with a mover that really moves the buttons, and the finger kept on the button it was on, so the tap would have landed on Allow without the guard.
     */
    @Test fun aCardThatMovedTakesNoTapUntilItHasStoodStillAndIsThenAnsweredOnItsOwnRequest() = withFixture { vm, fixture ->
        startPromptRun(vm, fixture)
        CardMoveProbe.withWindow(CardMoveProbe.WIDE_WINDOW_MS) {
            fixture.emitNativeServerRequest("approval", "wire-moved", movedApproval("moved"))
            await { vm.chat.value.approval?.string("approval_id") == "queue-moved" }
            await { compose.onAllNodesWithText("Synthetic moved").fetchSemanticsNodes().isNotEmpty() }
            fillTranscript()
            CardMoveProbe.waitToSettle(compose, "Allow once")

            // 1. A notice shown above the composer makes room for itself (the call notice, a failed answer's notice): the card moves, and a tap right after it, either way, answers nothing.
            assertTrue("the notice moved the buttons", CardMoveProbe.showNotice(compose, "Allow once") { vm.notice("Synthetic notice that makes room") })
            CardMoveProbe.tapBothWays(compose, "Allow once")
            compose.waitForIdle(); Thread.sleep(500)
            assertTrue("A tap right after the card moved answered it: ${waitState()}", fixture.nativeServerResponses.isEmpty())
            assertEquals("queue-moved", vm.chat.value.approval?.string("approval_id"))

            // 2. The finger went down on the button and the card moved under it (the finger is still on the button): the release answers nothing.
            CardMoveProbe.waitToSettle(compose, "Allow once")
            val finger = CardMoveProbe.center(compose, "Allow once")
            compose.onRoot().performTouchInput { down(finger) }
            assertTrue("the transcript moved the buttons", CardMoveProbe.scrollBy(compose, "Allow once", -6f))
            assertTrue("the finger is still on the button, so this release would have been a tap on Allow", CardMoveProbe.contains(compose, "Allow once", finger))
            compose.onRoot().performTouchInput { up() }
            compose.waitForIdle(); Thread.sleep(500)
            assertTrue("A release after the card moved under the finger answered it: ${waitState()}", fixture.nativeServerResponses.isEmpty())

            // 3. Once the buttons have stood still, the same card is answered, once, on its own request.
            CardMoveProbe.waitToSettle(compose, "Allow once")
            CardMoveProbe.answerWhenSettled(compose, "Allow once") { fixture.nativeServerResponses.isNotEmpty() }
            compose.waitForIdle(); Thread.sleep(300)
            assertEquals(listOf("wire-moved"), fixture.nativeServerResponses.map { it.getString("id") })
            assertEquals("once", fixture.nativeServerResponses.single().getJSONObject("result").getString("choice"))
            await { vm.chat.value.approval == null }
        }
        receipts += "A card whose buttons moved (a notice making room, the transcript scrolling) takes no tap, by coordinates or semantics, until they have stood still; a press the card moved under is not a tap; afterwards it is answered once."
        capture("audit-card-moved-tap")
    }

    @Test fun aQuestionCardThatMovedTakesNoTapUntilItHasStoodStill() = withFixture { vm, fixture ->
        startPromptRun(vm, fixture, "Ask me a question")
        CardMoveProbe.withWindow(CardMoveProbe.WIDE_WINDOW_MS) {
            val question = json("questions" to JSONArray().put(json("qid" to "qid-moved", "question" to "Synthetic moved question", "choices" to JSONArray().put("Choose this"))))
            fixture.emitNativeServerRequest("clarify", "wire-moved-question", question)
            await { vm.chat.value.clarification?.string("clarify_id") == "wire-moved-question" }
            await { compose.onAllNodesWithText("Synthetic moved question").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText("Your answer").performScrollTo().performTextInput("Keep rollback ready")
            fillTranscript()
            CardMoveProbe.waitToSettle(compose, "Continue")
            assertTrue("the notice moved the buttons", CardMoveProbe.showNotice(compose, "Continue") { vm.notice("Synthetic notice that makes room") })
            CardMoveProbe.tapBothWays(compose, "Continue")
            compose.waitForIdle(); Thread.sleep(500)
            assertTrue("A tap right after the question moved answered it: ${waitState()}", fixture.nativeServerResponses.isEmpty())
            CardMoveProbe.waitToSettle(compose, "Continue")
            CardMoveProbe.answerWhenSettled(compose, "Continue") { fixture.nativeServerResponses.isNotEmpty() }
            assertEquals(listOf("wire-moved-question"), fixture.nativeServerResponses.map { it.getString("id") })
            await { vm.chat.value.clarification == null }
        }
        receipts += "A question card whose buttons moved takes no tap until they have stood still, then is answered once."
    }

    /** Backlog 18: an answer that failed is never silent, even when the chat was reselected (or a new connection made) while it was in flight, and the card stays to be answered again. */
    @Test fun aFailedAnswerSaysSoEvenWhenTheChatWasReselectedWhileItWasInFlightAndTheCardStaysToAnswerAgain() = withFixture { vm, fixture ->
        startPromptRun(vm, fixture)
        fixture.emitNativeServerRequest("approval", "wire-lost", movedApproval("lost"))
        await { vm.chat.value.approval?.string("approval_id") == "queue-lost" }
        await { compose.onAllNodesWithText("Synthetic lost").fetchSemanticsNodes().isNotEmpty() }
        val generation = BeaconViewModel::class.java.getDeclaredField("sessionGeneration").apply { isAccessible = true }
        fixture.rejectPromptResponse = true
        fixture.beforePromptResponse = { compose.runOnUiThread { generation.set(vm, (generation.get(vm) as Number).let { if (it is Long) it + 1 else it.toInt() + 1 }) } }
        tapWhenAnswerable("Allow once")
        await { vm.ui.value.notice.contains("didn't go") || vm.ui.value.error.isNotBlank() }
        assertTrue("A failed answer says so: notice='${vm.ui.value.notice}' error='${vm.ui.value.error}'", vm.ui.value.notice.contains("didn't go") || vm.ui.value.error.isNotBlank())
        assertEquals("The card stays so it can be answered again", "queue-lost", vm.chat.value.approval?.string("approval_id"))
        assertTrue(fixture.nativeServerResponses.isEmpty())
        compose.runOnIdle { vm.clearMessage() }
        CardMoveProbe.answerWhenSettled(compose, "Allow once") { fixture.nativeServerResponses.isNotEmpty() }
        assertEquals("wire-lost", fixture.nativeServerResponses.single().getString("id"))
        await { vm.chat.value.approval == null }
        receipts += "A failed answer shows that it didn't go, even when the chat was reselected while it was in flight; the card stays and the second answer goes through."
    }

    /** The answer landed while the chat was reselected: the card closes (the answer is Hermes' now) instead of staying up to be answered a second time. */
    @Test fun anAnswerThatLandedWhileTheChatWasReselectedClosesTheCard() = withFixture { vm, fixture ->
        startPromptRun(vm, fixture)
        fixture.emitNativeServerRequest("approval", "wire-landed", movedApproval("landed"))
        await { vm.chat.value.approval?.string("approval_id") == "queue-landed" }
        await { compose.onAllNodesWithText("Synthetic landed").fetchSemanticsNodes().isNotEmpty() }
        val generation = BeaconViewModel::class.java.getDeclaredField("sessionGeneration").apply { isAccessible = true }
        fixture.beforePromptResponse = { compose.runOnUiThread { generation.set(vm, (generation.get(vm) as Number).let { if (it is Long) it + 1 else it.toInt() + 1 }) } }
        tapWhenAnswerable("Allow once")
        await { fixture.nativeServerResponses.size == 1 }
        await { vm.chat.value.approval == null }
        receipts += "An answer Hermes took while the chat was reselected closes the card."
    }

    @Test fun aNamedNewChatRequestedDuringSetupGetsItsOwnConversationAndSend() = withFixture { vm, fixture ->
        val title = "Named synthetic conversation"
        fixture.holdCreateAcknowledgement = true
        try {
            compose.runOnIdle {
                field(vm, "sourceScope", null)
                flow<ChatState>(vm, "_chat").value = ChatState()
                flow<AppState>(vm, "_ui").value = vm.ui.value.copy(tab = "Chat", setupWizard = true, initialChatReady = true)
                vm.finishSetupWizard(keepConnected = false)
            }
            await { fixture.requests.any { it.string("method") == "session.create" } }
            compose.runOnUiThread { vm.newChat(json("title" to title)) }
            fixture.releaseCreateAcknowledgement()
            await { vm.chat.value.title == title && vm.chat.value.projectionReady && !vm.ui.value.newChatOpening }
            val named = vm.chat.value.sessionId
            assertEquals(1, fixture.requests.count { it.string("method") == "session.create" && it.optJSONObject("params")?.string("title") == title })
            compose.runOnIdle { vm.composer(TextFieldValue("Only for the named chat")); vm.send() }
            await { fixture.requests.any { it.string("method") == "prompt.submit" } }
            val runtime = fixture.requests.single { it.string("method") == "prompt.submit" }.getJSONObject("params").getString("session_id")
            assertEquals("The send went to the requested chat", fixture.unseenRuntime(named), runtime)
        } finally { fixture.releaseCreateAcknowledgement() }
    }

    @Test fun aHeldNewChatSaysToWaitAndADroppedAnswerEndsInTheNewChatError() = withFixture { vm, fixture ->
        fixture.holdCreateAcknowledgement = true
        try {
            compose.runOnIdle {
                field(vm, "sourceScope", null)
                flow<ChatState>(vm, "_chat").value = ChatState()
                flow<AppState>(vm, "_ui").value = vm.ui.value.copy(tab = "Chat", setupWizard = true, initialChatReady = true)
                vm.finishSetupWizard(keepConnected = false)
            }
            await { fixture.requests.any { it.string("method") == "session.create" } && vm.ui.value.newChatOpening }
            compose.onNodeWithTag("message-input").performClick()
            val draft = "Keep this synthetic draft\nSecond line\nThird line"
            compose.runOnIdle { vm.composer(TextFieldValue(draft)) }
            val waiting = vm.sendRefusal()
            val heading = SemanticsMatcher.keyIsDefined(androidx.compose.ui.semantics.SemanticsProperties.Heading)
            val title = compose.onNode(hasText(fixUx3bText("Opening chat…")) and heading)
            val refusal = compose.onNodeWithTag("composer-send-refusal").assertIsDisplayed()
            dev.hermes.android.ui.fixUxShot("fixux3b-new-chat-waiting")
            val titleBottom = title.getUnclippedBoundsInRoot().bottom
            val clippedBottom = title.getBoundsInRoot().bottom
            val refusalTop = refusal.getUnclippedBoundsInRoot().top
            fixture.dropHeldAcknowledgements()
            await { !vm.ui.value.newChatOpening }
            dev.hermes.android.ui.fixUxShot("fixux3b-new-chat-error")
            assertEquals("Didn't lose the draft", draft, vm.composer.value.text)
            assertEquals("Couldn't open the chat. Your draft is kept.", vm.ui.value.newChatError)
            assertEquals("Wait for this chat to load.", waiting)
            assertNull("Send can retry a failed first-chat open with its draft", vm.sendRefusal())
            // Compose's clipped and unclipped bounds can round fractional coordinates differently.
            assertTrue("Opening title ends at $titleBottom, visible through $clippedBottom, composer starts at $refusalTop",
                titleBottom <= clippedBottom + 1.dp && titleBottom <= refusalTop)
        } finally { fixture.releaseCreateAcknowledgement() }
    }

    /** Finding 11: the tap's bubble is on the failed first chat's page before the retry create exists, and a refused retry keeps the words. */
    @Test fun aFreshChatTapShowsItsBubbleAndADroppedCreateKeepsTheWords() = withFixture { vm, fixture ->
        fixture.gatewayDown = true
        try {
            compose.runOnIdle {
                field(vm, "sourceScope", null)
                flow<ChatState>(vm, "_chat").value = ChatState()
                flow<AppState>(vm, "_ui").value = vm.ui.value.copy(tab = "Chat", setupWizard = true, initialChatReady = true)
                vm.finishSetupWizard(keepConnected = false)
            }
            await { vm.ui.value.newChatError.isNotBlank() && !vm.ui.value.newChatOpening }
            // The Retry's create is held, so the tap's own frame is observable before the chat exists.
            fixture.gatewayDown = false
            fixture.holdCreateAcknowledgement = true
            val words = "Send this before the chat exists"
            compose.runOnIdle { vm.composer(TextFieldValue(words)); vm.send() }
            // The tap's own frame: the words belong to the failed page's bubble, not to a composer waiting for the retry.
            assertEquals(words, vm.pendingSendText())
            assertTrue("the opening page has the send's id", vm.chat.value.uncertain.isNotBlank())
            assertEquals("Sending", vm.chat.value.status)
            assertTrue("the composer hides the words it handed to the bubble", vm.heldBySend())
            compose.waitUntil(10_000) { compose.onAllNodesWithTag("sending-message").fetchSemanticsNodes().isNotEmpty() }
            dev.hermes.android.ui.fixUxShot("perff-send-bubble-at-tap")
            // The create is refused: the same words come back to the composer with the existing Retry card, and no bubble is left to send them twice.
            fixture.dropHeldAcknowledgements()
            await { !vm.ui.value.newChatOpening && vm.chat.value.uncertain.isBlank() }
            assertEquals("the words survive a refused create", words, vm.composer.value.text)
            assertTrue(vm.ui.value.newChatError.isNotBlank())
            assertTrue("no stale sending bubble", compose.onAllNodesWithTag("sending-message").fetchSemanticsNodes().isEmpty())
            receipts += "A fresh chat's Send shows its bubble on the tap; a refused create returns the words to the composer and its Retry."
        } finally { fixture.releaseCreateAcknowledgement() }
    }

    @Test fun anAnswerShowsOnTapAndASecondTapOnTheOriginalButtonCannotSendAgain() = withFixture { vm, fixture ->
        fixture.canonicalAuthority = true
        compose.runOnIdle { vm.client?.closeNative() }
        val id = "synthetic-canonical-question"
        val prompt = json("prompt_id" to id, "clarify_id" to id, "kind" to "clarify", "execution_generation" to 7,
            "question" to "Which color?", "choices" to JSONArray().put("Amber").put("Blue"))
        fixture.canonicalOpenPrompts += prompt
        fixture.holdAnswerAcknowledgement = true
        try {
            compose.runOnIdle { flow<ChatState>(vm, "_chat").value = vm.chat.value.copy(clarification = prompt) }
            await { compose.onAllNodesWithText("Amber").fetchSemanticsNodes().isNotEmpty() }
            CardMoveProbe.waitToSettle(compose, "Amber")
            val tap = requireNotNull(compose.onNodeWithText("Amber").fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsActions.OnClick].action)
            compose.runOnUiThread { tap(); tap() }
            await { fixture.requests.any { it.string("method") == "clarify.respond" } }
            compose.onNodeWithTag("prompt-answer").assertTextEquals("Amber")
            assertEquals(1, fixture.requests.count { it.string("method") == "clarify.respond" })
            fixture.holdAnswerAcknowledgement = false
            fixture.releaseCreateAcknowledgement()
            await { vm.chat.value.clarification == null }
            assertEquals(listOf(id to "Amber"), fixture.respondedPrompts.toList())
        } finally {
            fixture.holdAnswerAcknowledgement = false
            fixture.releaseCreateAcknowledgement()
            fixture.canonicalAuthority = false
        }
    }

    @Test fun aRefusedQuestionShowsTheErrorAndReopensTheSameAnswer() = withFixture { vm, fixture ->
        fixture.canonicalAuthority = true
        compose.runOnIdle { vm.client?.closeNative() }
        val id = "refused-question"
        val prompt = json("prompt_id" to id, "clarify_id" to id, "kind" to "clarify", "execution_generation" to 7, "question" to "Which name?")
        fixture.canonicalOpenPrompts += prompt
        try {
            compose.runOnIdle { flow<ChatState>(vm, "_chat").value = vm.chat.value.copy(clarification = prompt) }
            compose.onNodeWithText("Your answer").performTextInput("Aster")
            fixture.refuseCanonicalAnswer = true
            CardMoveProbe.waitToSettle(compose, "Continue")
            clickText("Continue")
            await { vm.ui.value.error.isNotBlank() || vm.ui.value.notice.contains("didn't go") }
            assertEquals(id, vm.chat.value.clarification?.string("clarify_id"))
            compose.onNodeWithText("Aster").assertExists()
            compose.onNodeWithText("Continue").assertIsEnabled()
            assertTrue(fixture.respondedPrompts.isEmpty())
            fixture.refuseCanonicalAnswer = false
            compose.runOnIdle { vm.clearMessage() }
            CardMoveProbe.waitToSettle(compose, "Continue")
            clickText("Continue")
            await { fixture.respondedPrompts.singleOrNull() == (id to "Aster") }
            await { vm.chat.value.clarification == null }
        } finally { fixture.refuseCanonicalAnswer = false; fixture.canonicalAuthority = false }
    }

    @Test fun theReplayedBatchIsAnsweredOnAReplacementLinkWhenTheOldStreamDropsAtTheTap() = withFixture { vm, fixture ->
        fixture.canonicalAuthority = true
        compose.runOnIdle { vm.client?.closeNative() }
        try {
            startPromptRun(vm, fixture, "Ask me a question")
            val question = json("questions" to JSONArray().put(json("qid" to "color", "question" to "Which color?", "choices" to JSONArray().put("Amber"))))
            fixture.emitNativeServerRequest("clarify", "wire-reconnect", question)
            await { vm.chat.value.clarification?.string("clarify_id") == "wire-reconnect" }
            clickText("Amber")
            CardMoveProbe.waitToSettle(compose, "Continue")
            val tap = requireNotNull(compose.onNodeWithText("Continue").fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsActions.OnClick].action)
            val old = fixture.activeRuntimeForTest()
            compose.runOnUiThread { fixture.dropActiveNativeStream(); check(tap()) }
            await { fixture.nativeServerResponses.any { it.string("id") == "wire-reconnect" } }
            val only = fixture.nativeServerResponses.single { it.string("id") == "wire-reconnect" }
            assertEquals("Amber", only.getJSONObject("result").getJSONObject("answers").getString("color"))
            assertTrue(fixture.droppedNativeSockets.isNotEmpty())
            assertEquals("chat-a", old)
            await { vm.chat.value.clarification == null }
        } finally { fixture.canonicalAuthority = false }
    }

    @Test fun aPreviousProfileCannotAnswerTheQuestionInTheNewChat() = withFixture { vm, fixture ->
        val question = json("questions" to JSONArray().put(json("qid" to "color", "question" to "Which color?", "choices" to JSONArray().put("Amber"))))
        startPromptRun(vm, fixture, "Ask for a color")
        fixture.emitNativeServerRequest("clarify", "wire-from-default", question)
        await { vm.chat.value.clarification?.string("clarify_id") == "wire-from-default" }
        val oldCard = requireNotNull(vm.chat.value.clarification)
        val oldScope = requireNotNull(vm.authenticatedScope())
        compose.runOnIdle { vm.switchProfile("coder") }
        awaitProfileChat(vm, "coder")
        startPromptRun(vm, fixture, "Ask for a color here too")
        fixture.emitNativeServerRequest("clarify", "wire-from-coder", question)
        await { vm.chat.value.clarification?.string("clarify_id") == "wire-from-coder" }
        compose.runOnIdle { vm.clarifyBatch(json("color" to "Amber"), oldCard, oldScope) }
        assertTrue(fixture.nativeServerResponses.isEmpty())
        assertTrue(vm.ui.value.notice.contains("request changed", ignoreCase = true))
        clickText("Amber")
        CardMoveProbe.waitToSettle(compose, "Continue")
        tapWhenAnswerable("Continue")
        await { fixture.nativeServerResponses.any { it.string("id") == "wire-from-coder" } }
        assertEquals(listOf("wire-from-coder"), fixture.nativeServerResponses.map { it.string("id") })
    }

    @Test fun savingMyMessagePreservesTheSelectedPresentationAndCopiesItsExactSource() = withFixture { vm, _ ->
        val source = "  **Markers** 🌱  \n\n- first\n- عربي  "
        val local = QueuedMessage(source, id = "format-check", state = "accepted", afterRowId = "")
        val saved = Message("9281", "user", source, sessionId = "chat-a", submission = local.submissionId)
        val base = vm.chat.value.copy(messages = emptyList(), queued = listOf(local))
        val state = flow<ChatState>(vm, "_chat")
        val clipboard = app.getSystemService(ClipboardManager::class.java)
        val oldClip = clipboard.primaryClip
        fun displayed(tag: String): List<String> {
            compose.onNodeWithTag(tag, useUnmergedTree = true).performScrollTo()
            return compose.onAllNodes(hasAnyAncestor(hasTestTag(tag)), useUnmergedTree = true).fetchSemanticsNodes()
                .flatMap { it.config.getOrNull(androidx.compose.ui.semantics.SemanticsProperties.Text).orEmpty().map { text -> text.text } }
        }
        try {
            for (format in listOf(false, true)) {
                compose.runOnIdle {
                    vm.storeData("profile-settings", if (format) json("render_user_markdown" to true) else JSONObject())
                    state.value = base
                }
                val before = displayed("queued-bubble:format-check")
                compose.runOnIdle { state.value = base.copy(messages = listOf(saved), queued = emptyList()) }
                val after = displayed("message-bubble:9281")
                assertEquals("Saving changed my message's presentation", before, after)
                if (format) {
                    assertTrue(after.any { it.contains("Markers") })
                    assertFalse(after.any { it.contains("**Markers**") })
                } else assertEquals(listOf(source), after)
                compose.onNodeWithTag("message-bubble:9281").performTouchInput { longClick() }
                compose.onNodeWithTag("message-copy:9281").performClick()
                assertEquals(source, clipboard.primaryClip?.getItemAt(0)?.text?.toString())
            }
        } finally {
            if (oldClip != null) clipboard.setPrimaryClip(oldClip) else clipboard.clearPrimaryClip()
        }
    }

    /** Allow, then Deny, in one breath: the second tap is not a second answer to the same request while the first is in flight. */
    @Test fun aSecondTapWhileTheFirstAnswerIsInFlightIsNotASecondAnswer() = withFixture { vm, fixture ->
        startPromptRun(vm, fixture)
        fixture.emitNativeServerRequest("approval", "wire-double", movedApproval("double"))
        await { vm.chat.value.approval?.string("approval_id") == "queue-double" }
        await { compose.onAllNodesWithText("Synthetic double").fetchSemanticsNodes().isNotEmpty() }
        CardMoveProbe.waitToSettle(compose, "Allow once")
        compose.runOnIdle {
            val shown = vm.chat.value.approval!!
            vm.approval("once", shown, fixture.scope.session("chat-a"))
            vm.approval("deny", shown, fixture.scope.session("chat-a"))
        }
        await { fixture.nativeServerResponses.isNotEmpty() }
        compose.waitForIdle(); Thread.sleep(500)
        assertEquals("Only the first answer went: ${waitState()}", 1, fixture.nativeServerResponses.size)
        assertEquals("once", fixture.nativeServerResponses.single().getJSONObject("result").getString("choice"))
        receipts += "A second tap on the same request while the first answer is in flight is not sent."
    }

    @Test fun aRequestThatRanOutOfTimeLeavesAndTheLiveOneBehindItComesUpWithoutATap() = withFixture { vm, fixture ->
        fun approval(id: String) = json("request_id" to "queue-$id", "command" to "Synthetic $id", "choices" to JSONArray().put("once").put("deny"))
        val subscriptionsBeforeSend = fixture.streamSubscriptions.get()
        compose.runOnIdle { vm.composer(TextFieldValue("Ask for two permissions")); vm.send() }
        await { fixture.requests.any { it.string("method") == "prompt.submit" } && fixture.streamSubscriptions.get() > subscriptionsBeforeSend }
        // Hermes gives the first request 2 s; the owner is away, so nothing settles it, and a second request waits behind it.
        fixture.emitNativeServerRequest("approval", "wire-short", approval("short").put("timeout_s", 2))
        fixture.emitNativeServerRequest("approval", "wire-live", approval("live"))
        await { vm.chat.value.approval?.string("approval_id") == "queue-short" && vm.chat.value.waitingApprovals.size == 1 }
        // No tap and no event: the first one's own wait runs out and the live one is on screen.
        await { vm.chat.value.approval?.string("approval_id") == "queue-live" }
        await { compose.onAllNodesWithText("Synthetic live").fetchSemanticsNodes().isNotEmpty() }
        assertTrue(vm.chat.value.waitingApprovals.isEmpty())
        assertTrue(compose.onAllNodesWithText("Synthetic short").fetchSemanticsNodes().isEmpty())
        assertTrue("Nothing was answered for the request that ran out", fixture.nativeServerResponses.isEmpty())
        // It came up in front of the owner, so it is a next request: shown as one, answerable after a moment, on its own request.
        compose.onNodeWithText("Next request").assertIsDisplayed()
        tapWhenAnswerable("Allow once")
        await { fixture.nativeServerResponses.size == 1 }
        assertEquals("wire-live", fixture.nativeServerResponses.single().getString("id"))
        await { vm.chat.value.approval == null }
        receipts += "A request whose own wait ran out leaves the queue with no tap and no event; the live request behind it comes up and is answered on its own request."
    }

    @Test fun restoringALongComposerIsNotTreatedAsAPaste() = withFixture { vm, fixture ->
        val text = "Retained long draft. ".repeat(600)
        compose.runOnIdle {
            vm.storeData("profile-settings", json("large_text_paste_as_attachment" to true))
            vm.composer(TextFieldValue(text, androidx.compose.ui.text.TextRange(text.length)))
        }
        compose.waitForIdle()
        assertEquals(text, vm.composer.value.text)
        assertTrue(vm.attachments.value.isEmpty())
        assertFalse(fixture.requests.any { it.string("path").contains("upload") })
        compose.runOnIdle { vm.composer(TextFieldValue()) }
        compose.onNodeWithTag("message-input").performTextInput(text)
        // BeaconViewModel.composer stages the file and then, in the next statement of the same main-thread task, puts the composer back (:3808-3809).
        // Waiting on the file alone can read the composer between the two, so the wait is on the end of the staging: file staged AND composer restored.
        await { vm.attachments.value.size == 1 && vm.composer.value.text.isBlank() }
        val staged = vm.attachments.value.single()
        assertEquals("pasted-text.txt", staged.string("name"))
        assertEquals(text, String(android.util.Base64.decode(staged.string("staged_base64"), android.util.Base64.DEFAULT), Charsets.UTF_8))
        assertTrue(vm.composer.value.text.isBlank())
        assertFalse(fixture.requests.any { it.string("path").contains("upload") })
        receipts += "Restored long text stays in the composer; an editor paste stages its exact bytes locally without sending them."

    }

    @Test fun scheduleControlsCreatePauseResumeRunOpenHistoryAndDelete() = withFixture { vm, fixture ->
        compose.runOnIdle { vm.tab("Tasks") }
        await { vm.data.value["crons"] != null }
        scheduleAction("task-a", "pause"); await { fixture.jobs.getValue("task-a").optBoolean("paused") }
        compose.waitForIdle(); scheduleAction("task-a", "pause"); await { !fixture.jobs.getValue("task-a").optBoolean("paused") }
        // The card shows "Running..." on this button for as long as its own pause or resume is in flight (TasksScreen: both set `pending`), which outlasts the fixture's flag.
        await { runCatching { compose.onNodeWithTag("schedule-run:task-a").assertTextContains("Run now") }.isSuccess }
        // The button merges its icon and word, so its text is read from the merged node.
        compose.onNodeWithTag("schedule-run:task-a").assertTextContains("Run now")
        // Owner, 4 Nov 2026: Run now runs at once, with no window to wait in; the card shows the run.
        compose.onNodeWithTag("schedule-run:task-a", useUnmergedTree = true).performScrollTo().performClick()
        await { fixture.requests.any { it.string("path").endsWith("/trigger") } }
        assertTrue(vm.form.value == null)
        scheduleAction("task-a", "history"); await { vm.data.value["cron-history:task-a"] != null }
        clickText("Synthetic completed run"); await { vm.chat.value.sessionId == "chat-b" }
        compose.runOnIdle { vm.tab("Tasks") }
        scheduleAction("task-a", "delete"); await { vm.form.value != null }
        compose.onAllNodesWithText("Delete", useUnmergedTree = true).onLast().performClick()
        await { fixture.jobs.isEmpty() && vm.form.value == null }
        clickText("Create schedule"); await { vm.form.value != null }
        compose.runOnIdle { vm.formValue("name", "Owned schedule fixture"); vm.formValue("prompt", "Summarize the synthetic workspace"); vm.formValue("_schedule_mode", "Every"); vm.formValue("_every_n", "2"); vm.formValue("_every_unit", "hours") }
        compose.onNodeWithText("Save", useUnmergedTree = true).performClick()
        await { fixture.jobs.containsKey("task-new") && vm.form.value == null }
        assertEquals("Owned schedule fixture", fixture.jobs.getValue("task-new").string("name"))
        assertEquals("every 2h", fixture.jobs.getValue("task-new").string("schedule"))
        compose.onNodeWithText("Check-in calls").assertDoesNotExist()
        compose.onNodeWithText("Create vetted mail task").assertDoesNotExist()
        receipts += "Schedule create, pause, resume, run/cancel, history/result and delete use actual controls; check-up creation and the retired mail preset are absent from Schedules."
        capture("audit-schedule-workflow")
    }

    @Test fun stoppedSchedulerIsExplainedOnceAndJobStatusStaysShort() = withFixture { vm, fixture ->
        fixture.jobs.getValue("task-a").put("scheduler_heartbeat_age_s", 200)
        fixture.jobs["task-b"] = JSONObject(fixture.jobs.getValue("task-a").toString()).put("id", "task-b").put("name", "Evening summary")
        compose.runOnIdle { vm.tab("Tasks") }
        await { vm.data.value["crons"]?.rows("jobs")?.size == 2 }
        compose.onNodeWithText("Schedules aren't running. Start Hermes on your computer.").assertExists()
        compose.onAllNodesWithText("Schedules aren't running. Start Hermes on your computer.").assertCountEquals(1)
        compose.onAllNodesWithText("Scheduler needs attention").assertCountEquals(0)
        compose.onAllNodesWithText("Waiting", substring = true).assertCountEquals(2)
    }

    @Test fun schedulesReadInPlainWordsAndFinishedOnesMoveToCompleted() = withFixture { vm, fixture ->
        val hash = "0123456789abcdef".repeat(4)
        val dailyText = if (android.text.format.DateFormat.is24HourFormat(app)) "Every day at 08:00" else "Every day at 8:00 AM"
        fixture.jobs["task-daily"] = json("id" to "task-daily", "name" to "Cybersecurity news", "prompt" to "<!-- hidden note -->Summarize the synthetic security news.", "deliver" to "local", "enabled" to true, "state" to "scheduled",
            "schedule" to json("kind" to "cron", "expr" to "0 8 * * *", "display" to "0 8 * * *"), "schedule_display" to "0 8 * * *", "next_run_at" to "2026-10-29T08:00:00+04:00", "scheduler_heartbeat_age_s" to 8)
        fixture.jobs["task-callback"] = json("id" to "task-callback", "name" to "Beacon callback $hash", "prompt" to "", "script" to "beacon-callback-$hash.py", "no_agent" to true, "deliver" to "local", "enabled" to true, "state" to "scheduled",
            "schedule" to json("kind" to "once", "run_at" to "2026-10-29T19:01:00+04:00", "display" to "once at 2026-10-29 19:01"), "next_run_at" to "2026-10-29T19:01:00+04:00", "scheduler_heartbeat_age_s" to 8)
        fixture.jobs["task-done"] = json("id" to "task-done", "name" to "Dentist reminder", "prompt" to "Remind me about the synthetic appointment.", "deliver" to "local", "enabled" to false, "state" to "completed", "last_status" to "ok", "last_run_at" to "2026-10-14T09:00:05+04:00",
            "schedule" to json("kind" to "once", "run_at" to "2026-10-14T09:00:00+04:00", "display" to "once at 2026-10-14 09:00"), "scheduler_heartbeat_age_s" to 8)
        compose.runOnIdle { vm.tab("Tasks") }
        await { vm.data.value["crons"]?.rows("jobs")?.size == 4 }
        val list = compose.onNodeWithTag("schedules-list")
        // A daily job reads as words, with no cron code and no hidden comment.
        list.performScrollToNode(hasTestTag("schedule-card:task-daily"))
        // The card is written in the phone's clock (UX-38): the expectation is read the same way, never as a fixed Dubai clock.
        val cardText = scheduleCardClock(json("kind" to "cron", "expr" to "0 8 * * *"), "0 8 * * *", "Asia/Dubai", java.time.ZoneId.systemDefault(),
            java.time.Instant.parse("2026-10-29T04:00:00Z"), dev.hermes.android.tasks.ScheduleFormat(android.text.format.DateFormat.is24HourFormat(app))).description
        compose.onNodeWithText(cardText, useUnmergedTree = true).assertExists()
        compose.onAllNodesWithText("0 8 * * *", substring = true, useUnmergedTree = true).assertCountEquals(0)
        compose.onAllNodesWithText("hidden note", substring = true, useUnmergedTree = true).assertCountEquals(0)
        // A callback is titled Callback, shows no hash and has no Edit; Delete stays.
        list.performScrollToNode(hasTestTag("schedule-card:task-callback"))
        val callback = hasAnyAncestor(hasTestTag("schedule-card:task-callback"))
        compose.onNode(hasText("Call back") and callback, useUnmergedTree = true).assertExists()
        compose.onAllNodesWithText(hash.take(12), substring = true, useUnmergedTree = true).assertCountEquals(0)
        compose.onAllNodesWithText("Beacon callback", substring = true, useUnmergedTree = true).assertCountEquals(0)
        compose.onNodeWithTag("schedule-menu:task-callback", useUnmergedTree = true).performScrollTo().performClick()
        compose.onNodeWithTag("schedule-action:task-callback:edit").assertDoesNotExist()
        compose.onNodeWithTag("schedule-action:task-callback:delete").assertExists()
        androidx.test.espresso.Espresso.pressBack()
        // The finished one-time job is only under Completed, which starts closed and counts its rows.
        compose.onAllNodes(hasTestTag("schedule-card:task-done")).assertCountEquals(0)
        compose.onAllNodesWithText("Dentist reminder", useUnmergedTree = true).assertCountEquals(0)
        list.performScrollToNode(hasTestTag("completed-schedules"))
        compose.onNodeWithTag("completed-schedules").assertTextContains("(1)", substring = true).performClick()
        list.performScrollToNode(hasTestTag("completed-schedule:task-done"))
        compose.onNodeWithText("Dentist reminder", useUnmergedTree = true).assertExists()
        compose.onNode(hasText("Ran", substring = true) and hasAnyAncestor(hasTestTag("completed-schedule:task-done")), useUnmergedTree = true).assertExists()
        compose.onAllNodes(hasTestTag("schedule-card:task-done")).assertCountEquals(0)
        // The daily job opens as Daily at 08:00, says so in words, and renaming it leaves its schedule alone.
        list.performScrollToNode(hasTestTag("schedule-card:task-daily"))
        compose.onNodeWithTag("schedule-menu:task-daily", useUnmergedTree = true).performScrollTo().performClick()
        compose.onNodeWithTag("schedule-action:task-daily:edit").performClick()
        await { vm.form.value != null }
        assertEquals("Daily", vm.form.value!!.values["_schedule_mode"]); assertEquals("8", vm.form.value!!.values["_hour"]); assertEquals("0", vm.form.value!!.values["_minute"])
        // 1.1.34 (scheduleSummaryWithZone): the form names the zone in plain words ("Dubai"), never its id ("Asia/Dubai").
        compose.onNodeWithText("$dailyText · Dubai", useUnmergedTree = true).assertExists()
        compose.onNodeWithText("$dailyText · Asia/Dubai", useUnmergedTree = true).assertDoesNotExist()
        compose.onAllNodesWithText("Day of the month", useUnmergedTree = true).assertCountEquals(0)
        compose.runOnIdle { vm.formValue("name", "Security digest") }
        compose.onNodeWithText("Save").assertIsDisplayed().performClick()
        await { vm.form.value == null && fixture.jobs.getValue("task-daily").string("name") == "Security digest" }
        val updates = fixture.requests.last { it.string("method") == "PUT" }.getJSONObject("body").getJSONObject("updates")
        assertEquals(setOf("name"), updates.keys().asSequence().toSet())
        receipts += "Schedules read in words, a callback shows no hash or Edit, finished one-time jobs sit under Completed, and an unchanged schedule is not rewritten."
        capture("schedules-plain-words")
    }

    @Test fun kanbanStartsOnTheFirstColumnWithTasksAndShowsTheBoardNameOnce() = withFixture { vm, fixture ->
        fixture.boardTasks.getValue("t_fixture").put("status", "done")
        compose.runOnIdle { vm.navigate("Kanban") }
        await { compose.onAllNodesWithText("Review travel options").fetchSemanticsNodes().isNotEmpty() }
        // Each tab is its column name plus a count badge where the column has cards.
        compose.onNodeWithTag("kanban-tab:done").assertIsSelected().assertTextEquals("Done", "1")
        compose.onAllNodesWithText("Personal").assertCountEquals(1)
    }

    @Test fun kanbanCompletionSendsResultAndOnlyWarnsForRunningTasks() = withFixture { vm, fixture ->
        fixture.boardTasks["t_claimed"] = json("id" to "t_claimed", "title" to "Claimed task", "body" to "In progress", "status" to "running", "assignee" to "coder", "priority" to 1)
        compose.runOnIdle { vm.navigate("Kanban") }
        await { compose.onAllNodesWithText("Review travel options").fetchSemanticsNodes().isNotEmpty() }
        compose.onAllNodesWithContentDescription("Task actions").onFirst().performClick()
        compose.onNode(hasText("Move to Done") and hasAnyAncestor(isPopup())).performClick()
        compose.onNodeWithTag("kanban-completion-result").assertExists()
        compose.onNodeWithText("A bot is working on this task. Change it anyway?").assertDoesNotExist()
        compose.onNode(hasText("Move") and hasClickAction() and hasAnyAncestor(isDialog())).assertIsNotEnabled()
        compose.onNodeWithTag("kanban-completion-result").performTextInput("Reviewed the work and confirmed the result.")
        compose.onNode(hasText("Move") and hasClickAction() and hasAnyAncestor(isDialog())).performClick()
        await { fixture.boardTasks.getValue("t_fixture").string("status") == "done" }
        val patch = fixture.requests.single { it.string("method") == "PATCH" && it.string("path").endsWith("/tasks/t_fixture") }
        assertEquals("done", patch.getJSONObject("body").string("status"))
        assertEquals("Reviewed the work and confirmed the result.", patch.getJSONObject("body").string("result"))

        compose.onNodeWithTag("kanban-tab:running").assertTextEquals("Running", "1").performClick()
        compose.onAllNodesWithContentDescription("Task actions").onFirst().performClick()
        compose.onNode(hasText("Move to Done") and hasAnyAncestor(isPopup())).performClick()
        compose.onNodeWithText("A bot is working on this task. Change it anyway?").assertExists()
        compose.onNodeWithText("Cancel").performClick()
    }

    @Test fun kanbanMoveEditAndDeletingTheLastArchivedCardKeepAValidColumn() = withFixture { vm, fixture ->
        compose.runOnIdle { vm.navigate("Kanban") }
        await { compose.onAllNodesWithText("Review travel options").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("kanban-edit:t_fixture").performClick()
        compose.onNodeWithTag("kanban-title").performTextReplacement("Review the itinerary")
        compose.onNodeWithText("Save", useUnmergedTree = true).performClick()
        await { fixture.boardTasks.getValue("t_fixture").string("title") == "Review the itinerary" }
        compose.onAllNodesWithContentDescription("Task actions").onFirst().performClick()
        // A move between idle columns applies at once; only Done, Ready, Delete and moves off a running task ask first.
        compose.onNode(hasText("Move to Archived") and hasAnyAncestor(isPopup())).performScrollTo().performClick()
        await { fixture.boardTasks.getValue("t_fixture").string("status") == "archived" }
        compose.onAllNodesWithContentDescription("Task actions").onFirst().performClick()
        compose.onNode(hasText("Delete") and hasAnyAncestor(isPopup())).performClick()
        compose.onNode(hasText("Delete") and hasClickAction() and hasAnyAncestor(isDialog())).performClick()
        await { fixture.boardTasks.isEmpty() }
        // The emptied Archived column is hidden, and the board falls back to an existing column.
        compose.onAllNodes(hasText("Archived", substring = true) and isSelectable()).assertCountEquals(0)
        compose.onAllNodesWithTag("kanban-tab:archived").assertCountEquals(0)
        // With no card left the board is one empty state that adds a task, not a stranded column.
        compose.onNodeWithTag("kanban-empty").assertIsDisplayed()
        compose.onNodeWithText("No tasks yet").assertIsDisplayed()
        compose.onNodeWithText("Add task").assertIsDisplayed()
        receipts += "Kanban edit and archive use native receipts; deleting the final archived card selects an existing column without a stranded page."
        capture("audit-kanban-lifecycle")
    }

    @Test fun kanbanRetryKeepsTheServerSelectedBoard() = withFixture { vm, fixture ->
        fixture.boardFailure = true
        fixture.preferredBoard = "work"
        compose.runOnIdle { vm.navigate("Kanban") }
        await { compose.onAllNodesWithText("Couldn't load boards. Check your connection and try again.").fetchSemanticsNodes().isNotEmpty() }
        fixture.boardFailure = false
        compose.onNodeWithText("Retry", useUnmergedTree = true).assertIsDisplayed().performClick()
        await { compose.onAllNodesWithText("Work").fetchSemanticsNodes().isNotEmpty() }
        compose.onAllNodesWithText("Personal").assertCountEquals(0)
        await { compose.onAllNodesWithText("Review travel options").fetchSemanticsNodes().isNotEmpty() }
        receipts += "Recovering an offline Kanban catalog selects the native current board, with shared retry ownership and error handling."
        capture("audit-kanban-retry")
    }

    @Test fun sharedSpaceCreationSendRetryApprovalAndUnsupportedRecoveryKeepTheirIdentity() = withFixture { vm, fixture ->
        compose.runOnIdle { vm.navigate("Bots") }
        await { vm.ui.value.botModeEnabled && !vm.ui.value.botModeSwitching && vm.botMode.state.value.bots.size == 2 && !vm.botMode.state.value.loading }
        compose.onNodeWithTag("bot-mode-sidebar-new-chat").performClick()
        for (name in listOf("default", "coder")) {
            val choice = compose.onNode(hasText(name) and hasAnyAncestor(hasTestTag("new-chat-sheet"))).assertIsToggleable()
            if (name !in vm.botMode.state.value.selectedBots) choice.performScrollTo().performClick()
            choice.assertIsOn()
        }
        compose.onNodeWithTag("new-chat-start").performScrollTo().performClick()
        await { vm.botMode.state.value.selectedSpace == "fixture-room" && !vm.botMode.state.value.loading }
        fixture.rejectRoomSend = true
        compose.onNodeWithTag("bot-shared-composer").performTextInput("Plan the synthetic review")
        compose.onNodeWithTag("bot-shared-send").performClick()
        await { !vm.botMode.state.value.loading && vm.botMode.state.value.error.isNotBlank() }
        assertEquals("Plan the synthetic review", vm.botMode.state.value.draft)
        fixture.rejectRoomSend = false
        compose.onNodeWithTag("bot-shared-send").performClick()
        await { vm.botMode.state.value.draft.isBlank() && !vm.botMode.state.value.loading }
        // Only shared-space sends: stock history reads also end in /messages.
        val sends = fixture.requests.filter { it.string("path").endsWith("/space/fixture-room/messages") }
        assertEquals(2, sends.size)
        assertEquals(sends[0].getJSONObject("body").string("event_id"), sends[1].getJSONObject("body").string("event_id"))
        assertEquals(1, fixture.roomEvents.size)
        for ((choice, label) in listOf("once" to "Allow once", "deny" to "Deny")) {
            fixture.roomActions += json("kind" to "approval", "task_id" to "task-$choice", "member_id" to "coder", "request_id" to "request-$choice", "execution_generation" to 1,
                "approval" to json("description" to "Inspect a synthetic file", "command" to "echo fixture", "choices" to org.json.JSONArray(listOf("once", "deny"))))
            compose.runOnIdle { vm.botMode.refresh() }
            await { vm.botMode.state.value.actions.isNotEmpty() && !vm.botMode.state.value.loading }
            compose.onNodeWithText(label).performScrollTo().performClick()
            await { fixture.roomActions.isEmpty() && !vm.botMode.state.value.loading }
            assertEquals(choice, fixture.requests.last { it.string("path").endsWith("/action") }.getJSONObject("body").string("choice"))
        }
        fixture.roomActions += json("kind" to "retry", "task_id" to "task-retry")
        compose.runOnIdle { vm.botMode.refresh() }
        await { vm.botMode.state.value.actions.isNotEmpty() && !vm.botMode.state.value.loading }
        compose.onNodeWithText("Finish this in Hermes. It may already have run.", substring = true).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Retry bot task").assertDoesNotExist()
        assertEquals(1, fixture.roomActions.size)
        assertFalse(fixture.requests.any { it.string("path").endsWith("/action") && it.getJSONObject("body").string("kind") == "retry" })
        receipts += "Shared-space send retry keeps its event identity; supported allow/deny bind to the displayed request while ambiguous task recovery remains unavailable without replay."
        capture("audit-shared-space-actions")
    }

    @Test fun messageCopyShareAndBothBranchActionsUseTheSelectedMessage() = withFixture { vm, fixture ->
        // Hermes keeps model-switch steering as a user row: hidden here, but counted by branch keep_count.
        fixture.sessions.getValue("chat-a").put("messages", JSONArray().put(json("role" to "user", "text" to "[System: The active model changed]", "row_id" to 9)).apply { fixture.sessions.getValue("chat-a").rows("messages").forEach { put(it) } })
        compose.runOnIdle { vm.selectSession("chat-a") }
        await { vm.chat.value.sessionId == "chat-a" && vm.chat.value.projectionReady && vm.chat.value.messages.size == 3 }
        val original = vm.chat.value.messages[1]
        val latestAssistant = vm.chat.value.messages.last { it.role == "assistant" && it.text.isNotBlank() }
        // No always-visible row: the actions are in the menu a long-press opens, attached to the bubble.
        compose.onNodeWithTag("message-actions:${latestAssistant.id}").assertDoesNotExist()
        compose.onNodeWithTag("message-actions:${original.id}").assertDoesNotExist()
        fun openMenu() {
            compose.onNodeWithTag("message-bubble:${original.id}").performScrollTo().performTouchInput { longClick() }
            compose.onNodeWithTag("message-actions:${original.id}").assertExists()
        }
        openMenu()
        listOf("Copy", "Select text", "Share", "More").forEach { compose.onNodeWithText(it).assertExists() }
        compose.onNodeWithText("Edit and branch").assertDoesNotExist()
        compose.onNodeWithTag("message-copy:${original.id}").performClick()
        val clipboard = app.getSystemService(android.content.ClipboardManager::class.java)
        assertEquals(original.text, clipboard.primaryClip!!.getItemAt(0).text.toString())
        await { compose.onAllNodesWithTag("message-actions:${original.id}").fetchSemanticsNodes().isEmpty() }
        openMenu()
        compose.onNodeWithText("Share").performClick()
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        await { automation.rootInActiveWindow?.packageName?.toString()?.let { it != app.packageName } == true }
        assertTrue(automation.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK))
        compose.waitForIdle()
        openMenu()
        compose.onNodeWithTag("message-actions-more:${original.id}").performClick()
        compose.onNodeWithText("Branch from here").performClick()
        await { vm.chat.value.sessionId.startsWith("branch-") }
        await { vm.ui.value.notice == "Branched into a new chat" }
        compose.onNodeWithText("Branched into a new chat").assertExists()
        // History lists the new branch without a manual refresh, and the open branch carries its own title, not its parent's.
        await { vm.ui.value.sessions.any { it.string("session_id") == vm.chat.value.sessionId } }
        assertEquals("Branch", vm.chat.value.title)
        assertEquals(2, fixture.requests.last { it.string("method") == "session.branch" }.getJSONObject("params").getInt("count"))
        compose.runOnIdle { vm.selectSession("chat-a") }
        await { vm.chat.value.sessionId == "chat-a" && vm.chat.value.messages.isNotEmpty() }
        openMenu()
        compose.onNodeWithTag("message-actions-more:${original.id}").performClick()
        compose.onNodeWithText("Edit and branch").performClick()
        await { vm.chat.value.sessionId.startsWith("branch-") && vm.composer.value.text == original.text }
        assertEquals(1, fixture.requests.last { it.string("method") == "session.branch" }.getJSONObject("params").getInt("count"))
        assertFalse(fixture.requests.any { it.string("method") == "prompt.submit" })
        receipts += "Copy preserves the selected words. The Android share sheet opens. Both branch actions use the selected native turn boundary."
        capture("audit-message-actions")
    }

    @Test fun editAndBranchOnTheFirstMessageOpensANewChatWithItAsTheDraft() = withFixture { vm, fixture ->
        compose.runOnIdle { vm.newChat() }
        await { vm.chat.value.sessionId.startsWith("new-") && vm.chat.value.projectionReady && !vm.ui.value.newChatOpening }
        val standing = vm.chat.value.sessionId
        val retained = "A separate draft for the market."
        compose.runOnIdle { vm.composer(TextFieldValue(retained)) }
        compose.runOnIdle { vm.selectSession("chat-a") }
        await { vm.chat.value.sessionId == "chat-a" && vm.chat.value.projectionReady && vm.chat.value.messages.isNotEmpty() }
        val first = vm.chat.value.messages.first()
        assertEquals("user", first.role)
        compose.onNodeWithTag("message-bubble:${first.id}").performScrollTo().performTouchInput { longClick() }
        compose.onNodeWithTag("message-actions-more:${first.id}").performClick()
        compose.onNodeWithText("Edit and branch").performClick()
        await { vm.chat.value.sessionId.startsWith("new-") && vm.chat.value.sessionId != standing &&
            vm.chat.value.projectionReady && vm.composer.value.text == editAndBranchDraft(first.text) }
        // Hermes cannot branch an empty chat, so no branch is asked for.
        assertFalse(fixture.requests.any { it.string("method") == "session.branch" })
        assertFalse(fixture.requests.any { it.string("method") == "prompt.submit" })
        val creates = fixture.requests.count { it.string("method") == "session.create" }
        compose.runOnIdle { vm.selectSession("chat-a") }
        await { vm.chat.value.sessionId == "chat-a" && vm.chat.value.projectionReady }
        compose.runOnIdle { vm.newChat() }
        await { vm.chat.value.sessionId == standing && vm.chat.value.projectionReady && vm.composer.value.text == retained }
        assertEquals(creates, fixture.requests.count { it.string("method") == "session.create" })
        receipts += "Edit and branch on a chat's first message opens a new chat with that text as the draft."
        capture("b2-edit-first-message")
    }

    @Test fun editingTheLatestTurnRewindsAndResendsInTheSameChat() = replaceMessageThroughMenu(editing = true)

    @Test fun tryingTheLatestReplyAgainReusesItsSavedPromptInTheSameChat() = replaceMessageThroughMenu(editing = false)

    /** REVIEW-5LANES-129 finding 6: the newest page starts at the prompt and the turn before it is only on Hermes; the new reply must still be asked for. */
    @Test fun editingWhenThePageStartsAtThePromptStillResends() = replaceMessageThroughMenu(editing = true, older = listOf(
        json("row_id" to 31, "role" to "user", "content" to "Plan a quiet Friday."),
        json("row_id" to 32, "role" to "assistant", "content" to "Walk by the river."),
    ))

    @Test fun tryingAgainWhenThePageStartsAtThePromptStillResends() = replaceMessageThroughMenu(editing = false, older = listOf(
        json("row_id" to 31, "role" to "user", "content" to "Plan a quiet Friday."),
        json("row_id" to 32, "role" to "assistant", "content" to "Walk by the river."),
    ))

    /** The page shows the turn before: it and Hermes' snapshot must name the same row, and the earlier turn stays. */
    @Test fun editingALaterTurnKeepsTheTurnBeforeIt() = replaceMessageThroughMenu(editing = true, older = listOf(
        json("row_id" to 31, "role" to "user", "content" to "Plan a quiet Friday."),
        json("row_id" to 32, "role" to "assistant", "content" to "Walk by the river."),
    ), pageShowsOlder = true)

    /** Archived history before the first live prompt: where Hermes would end the chat is unproved, so nothing is rewound. */
    @Test fun editingDeclinesBeforeRewindingWhenTheChatsNewEndIsUnproved() = replaceMessageThroughMenu(editing = true, older = listOf(
        json("row_id" to 31, "role" to "user", "content" to "Plan a quiet Friday.", "archived" to true),
        json("row_id" to 32, "role" to "assistant", "content" to "Walk by the river.", "archived" to true),
    ), declined = true)

    /** The turn before ends with Hermes' untyped "[System:" nudge (a stream-timeout note): its snapshot keeps it live, its dashboard page marks it hidden. */
    private val nudged = listOf(
        json("row_id" to 31, "role" to "user", "content" to "Plan a quiet Friday."),
        json("row_id" to 32, "role" to "assistant", "content" to "Walk by the river."),
        json("row_id" to 33, "role" to "user", "content" to "[System: The tool stream timed out. Continue.]"),
    )

    // The chat's end is decided by row ids (REVIEW-DELTA2-129, Root): Hermes' page keeps the nudge as a hidden row with its id (Hermes 2bd378ed1b), so both lists
    // name it and the replacement goes out; a page that leaves it out names another row, so nothing is rewound.
    @Test fun editingAfterAHiddenSystemNoteWhenThePageStartsAtThePromptStillResends() = replaceMessageThroughMenu(editing = true, older = nudged, scaffold = "hidden")

    @Test fun editingAfterAHiddenSystemNoteShownBeforeThePromptStillResends() = replaceMessageThroughMenu(editing = true, older = nudged, pageShowsOlder = true, scaffold = "hidden")

    @Test fun editingAfterADroppedSystemNoteWhenThePageStartsAtThePromptDeclines() = replaceMessageThroughMenu(editing = true, older = nudged, scaffold = "dropped", declined = true)

    @Test fun editingAfterADroppedSystemNoteShownBeforeThePromptDeclines() = replaceMessageThroughMenu(editing = true, older = nudged, pageShowsOlder = true, scaffold = "dropped", declined = true)

    /** REVIEW-DELTA2-129 finding 8: a text-plus-image row whose text starts "[System: caption]" ends the turn before; Hermes' snapshot keeps the parts as an array. */
    @Test fun editingAfterACaptionedSystemImageWhenThePageStartsAtThePromptStillResends() = replaceMessageThroughMenu(editing = true, older = listOf(
        nudged[0], nudged[1],
        json("row_id" to 33, "role" to "user", "content" to JSONArray().put(json("type" to "text", "text" to "[System: caption] The harbour at dawn."))
            .put(json("type" to "image_url", "image_url" to json("url" to "data:image/png;base64,iVBORw0KGgo=")))),
    ), scaffold = "hidden", resumeKeepsContent = true)

    /** REVIEW-DELTA2-129 finding 11: the first prompt follows only hidden scaffolding. */
    @Test fun editingAFirstPromptAfterOnlyHiddenScaffoldingStillResends() = replaceMessageThroughMenu(editing = true, older = listOf(nudged[2].copy().put("row_id", 30)),
        pageShowsOlder = true, scaffold = "hidden")

    /** A typed model switch (tui_gateway/server.py:1151, :1184: a user row, display_kind model_switch) stays on both lists. */
    @Test fun editingAfterAModelSwitchNoteWhenThePageStartsAtThePromptStillResends() = replaceMessageThroughMenu(editing = true, older = listOf(
        nudged[0], nudged[1],
        json("row_id" to 33, "role" to "user", "display_kind" to "model_switch", "content" to "[System: The active model for this chat has changed to synthetic-model. " +
            "From this point forward, use this runtime metadata when answering questions about what model/provider is active.]"),
    ), scaffold = "hidden")

    /**
     * fixrev-menu part 5 (UX-REVIEW-FINAL-129 P1-3): Replace closes the sheet at once. While Hermes rewinds, the prompt stays with the words that go,
     * the old reply is gone and the Working line stands in its place; the composer is never used. The words go once, from the saved carrier.
     */
    @Test fun editingRewindsInPlaceWithTheSheetClosed() = replaceMessageThroughMenu(editing = true, holdRewind = true)

    @Test fun tryingAgainRewindsInPlaceWithTheSheetClosed() = replaceMessageThroughMenu(editing = false, holdRewind = true)

    /** REVIEW-DELTA4-129 MUST 1: the chat reloads before Hermes' confirmation reaches it (a lost refresh). The rewind Hermes made still gets its send. */
    @Test fun editingWhoseAnswerIsLostStillSends() = replaceMessageThroughMenu(editing = true, holdRewind = true, loseAnswer = true)

    /** REVIEW-DELTA4-129 MUST 1: a notification opens chat B with its own draft before Hermes confirms A's rewind. A's words still go, once, to A. */
    @Test fun aConfirmedEditStillSendsAfterTheOwnerOpensAnotherChat() = replaceMessageThroughMenu(editing = true, holdRewind = true, openOther = true)

    /** REVIEW-DELTA4-129 MUST 1: the app dies after Hermes rewound but before its answer arrived. The words come back in A as a Not sent message. */
    @Test fun aRestartAfterHermesRewindsKeepsTheEditAsNotSent() = replaceMessageThroughMenu(editing = true, holdRewind = true, restartAt = "answer")

    /** A restart right after the carrier was saved, before the rewind: nothing changed on Hermes, so Edit's words are back in the composer. */
    @Test fun aRestartBeforeTheRewindGivesTheEditBack() = replaceMessageThroughMenu(editing = true, restartAt = "prepared")

    /** The same for Try again: its reply stays as it was and nothing waits to go. */
    @Test fun aRestartBeforeTheRewindLeavesTryAgainAsItWas() = replaceMessageThroughMenu(editing = false, restartAt = "prepared")

    /** A restart after the words reached the chat's box, before they went: the reopened chat sends them, once. */
    @Test fun aRestartAfterTheWordsAreQueuedSendsThemOnce() = replaceMessageThroughMenu(editing = true, restartAt = "queued")

    /** Root, P1-3 (c): a Try again refused before anything changed leaves the composer empty and the old reply in place. */
    @Test fun tryingAgainDeclinedLeavesTheComposerEmpty() = replaceMessageThroughMenu(editing = false, older = listOf(
        json("row_id" to 31, "role" to "user", "content" to "Plan a quiet Friday.", "archived" to true),
        json("row_id" to 32, "role" to "assistant", "content" to "Walk by the river.", "archived" to true),
    ), declined = true)

    /** fixrev-menu part 5's own seam (none before it): the replacement waits at [step] until the test cuts the process there; [each] sees every step. */
    private fun stopReplacementAt(vm: BeaconViewModel, step: String, each: (String) -> Unit = {}): kotlinx.coroutines.CompletableDeferred<Unit> {
        val reached = kotlinx.coroutines.CompletableDeferred<Unit>()
        val gate: suspend (String) -> Unit = { at -> each(at); if (at == step) { reached.complete(Unit); kotlinx.coroutines.awaitCancellation() } }
        BeaconViewModel::class.java.getDeclaredField("replaceStepForTest").apply { isAccessible = true }.set(vm, gate)
        return reached
    }

    /** A restart: the view model's work stops where it is (an answer it waits for never arrives), and a fresh one opens [chat] from what is saved. */
    private fun restarted(old: BeaconViewModel, fixture: NativeExperienceFixture, chat: String, block: (BeaconViewModel) -> Unit) {
        compose.runOnUiThread { old.viewModelScope.cancel() }
        val store = ViewModelStore()
        try {
            lateinit var next: BeaconViewModel
            compose.runOnUiThread { next = ViewModelProvider(store, viewModelFactory { initializer { BeaconViewModel(app, SavedStateHandle()) } })[BeaconViewModel::class.java] }
            compose.runOnIdle {
                field(next, "originGeneration", 100)
                field(next, "client", fixture.client)
                flow<AppState>(next, "_ui").value = AppState(origin = fixture.scope.origin, owner = fixture.scope.owner, profile = fixture.scope.profile,
                    authenticated = true, connected = true, restoringSession = false)
                next.selectSession(chat)
            }
            compose.waitUntil(20_000) { next.chat.value.sessionId == chat && next.chat.value.projectionReady }
            block(next)
        } finally { compose.runOnUiThread { store.clear() } }
    }

    private fun replaceMessageThroughMenu(editing: Boolean, older: List<JSONObject> = emptyList(), declined: Boolean = false, pageShowsOlder: Boolean = false, scaffold: String = "",
                                          resumeKeepsContent: Boolean = false, holdRewind: Boolean = false, loseAnswer: Boolean = false, openOther: Boolean = false,
                                          restartAt: String = "") = withFixture(canonical = true) { vm, fixture ->
        val prompt = "Plan a quiet Saturday."
        val edited = "Plan a quiet Sunday."
        val words = if (editing) edited else prompt
        // The in-place look is checked on its own cases; the REVIEW-DELTA4-129 MUST 1 cases go straight to what they prove.
        val inPlaceCase = holdRewind && !openOther && !loseAnswer && restartAt.isEmpty()
        val typed = editing && inPlaceCase
        val scope = fixture.scope.session("chat-a")
        val rows = listOf(
            json("row_id" to 41, "role" to "user", "content" to prompt),
            json("row_id" to 42, "role" to "assistant", "content" to "Visit the market in the morning."),
        )
        // Hermes holds the older rows; the page Beacon shows is the newest window, which here starts at the prompt.
        fixture.sessions.getValue("chat-a").put("messages", JSONArray(older + rows))
        fixture.nativeTurnStatus = "idle"
        fixture.messageMenuRevision = 14
        fixture.scaffoldPage = scaffold
        fixture.resumeKeepsContent = resumeKeepsContent
        fixture.persistCanonicalUserRows = restartAt == "queued"
        // The page Beacon holds shows the older rows the way the stock page projects them (an untyped "[System:" string row).
        val shown = older.mapNotNull { row ->
            if (row.string("display_kind").isNotBlank() || !row.string("content").startsWith("[System:")) row
            else when (scaffold) { "dropped" -> null; "hidden" -> row.copy().put("display_kind", "hidden"); else -> row }
        }
        val page = if (pageShowsOlder) shown + rows else rows
        compose.runOnIdle {
            val snapshot = fixture.snapshot("chat-a").apply { remove("runtime_session_id"); put("messages", JSONArray(page)); if (older.isNotEmpty() && !pageShowsOlder) put("history_truncated", true) }
            flow<ChatState>(vm, "_chat").value = vm.chat.value.copy(raw = snapshot,
                messages = page.mapIndexed { index, row -> Message.from(row, index, "chat-a") })
        }
        fun submits() = fixture.requests.filter { it.string("method") == "prompt.submit" }.map { it.getJSONObject("params") }
        fun carrier() = runBlocking { app.cache.read(scope, "pending") }?.let { PendingSend.decode(scope, it) }?.takeIf { it.replacement != null }
        val id = if (editing) "41" else "42"
        val label = if (editing) "Edit message" else "Try again"
        compose.onNodeWithTag("message-bubble:$id").performScrollTo().performTouchInput { longClick() }
        await { compose.onAllNodesWithText(label).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText(label).performScrollTo().performClick()
        compose.onNodeWithText("This will replace the reply.").assertIsDisplayed()
        if (editing) compose.onNodeWithTag("message-replacement-text").performTextReplacement(edited)
        assertTrue(fixture.requests.none { it.string("method") in setOf("session.mutate", "prompt.submit") })
        // Nothing reloaded the page meanwhile: a page that starts at the prompt still does, so its own rows cannot name the turn before.
        assertEquals(page.first().getLong("row_id"), vm.chat.value.raw.rows("messages").first().getLong("row_id"))
        fixture.holdMutationAcknowledgement = holdRewind
        val cut = if (restartAt in setOf("prepared", "queued")) stopReplacementAt(vm, restartAt) { step ->
            // The chat looks busy once Hermes has rewound, so nothing drains the words before the cut.
            if (step == "rewound" && restartAt == "queued") fixture.nativeTurnStatus = "running"
        } else null
        compose.onNodeWithTag("message-replacement-confirm").performClick()
        if (cut != null) {
            runBlocking { kotlinx.coroutines.withTimeout(15_000) { cut.await() } }
            val queued = if (restartAt == "queued") runBlocking { app.cache.read(scope, "draft") }?.let(Draft::decode)?.queued?.single { it.text == words } else null
            if (restartAt == "queued") assertNotNull("the words wait in A's box", queued)
            fixture.nativeTurnStatus = "idle"
            restarted(vm, fixture, "chat-a") { next ->
                when {
                    restartAt == "queued" -> {
                        // The reopened chat sends the words it holds, once, under their own submission.
                        compose.waitUntil(30_000) { submits().isNotEmpty() && fixture.userRowsIn("chat-a", words).isNotEmpty() }
                        Thread.sleep(1_500)
                        assertEquals(listOf(words), submits().map { it.string("text") })
                        assertEquals(queued!!.submissionId, submits().single().string("submission_id"))
                        assertEquals(1, fixture.userRowsIn("chat-a", words).size)
                    }
                    else -> {
                        // Nothing reached Hermes: the carrier goes, Edit's words are back in the composer, a Try again leaves its reply.
                        compose.waitUntil(20_000) { carrier() == null && (!editing || next.composer.value.text == edited) }
                        assertTrue(fixture.requests.none { it.string("method") in setOf("session.mutate", "prompt.submit") })
                        assertEquals(if (editing) edited else "", next.composer.value.text)
                        assertTrue("nothing waits to go", next.chat.value.queued.none { it.text == words })
                        assertEquals("Hermes' history is untouched", rows.size, fixture.sessions.getValue("chat-a").rows("messages").count { it.opt("archived") != true })
                    }
                }
            }
            return@withFixture
        }
        if (holdRewind) {
            await { fixture.requests.any { it.string("method") == "session.mutate" } }
            if (inPlaceCase) {
                // Hermes has the rewind and its answer is on its way: the sheet is closed, the prompt stays with the words that go, the old reply is gone
                // and the Working line stands in its place. The composer is not used.
                await { compose.onAllNodesWithTag("message-replacement-confirm").fetchSemanticsNodes().isEmpty() }
                compose.onNodeWithTag("message-bubble:41").assertExists()
                assertTrue("the prompt shows the words that go", compose.onAllNodesWithText(words, substring = true).fetchSemanticsNodes().isNotEmpty())
                assertTrue("the old reply is gone", compose.onAllNodesWithTag("message-bubble:42").fetchSemanticsNodes().isEmpty())
                compose.onNodeWithTag("message-activity-status").assertTextEquals("Working")
                assertEquals("", vm.composer.value.text)
                capture("p15-inplace-${if (editing) "edit" else "retry"}")
                // The words are saved as A's replacement carrier; a scroll and going to the background (both save the draft) leave it as it is.
                val saved = carrier()
                assertEquals(words, saved?.draft?.text)
                compose.runOnIdle { vm.anchor(0, 0, "41") }
                Thread.sleep(500)
                runBlocking { vm.checkpointNow() }
                assertEquals("the carrier stays", saved, carrier())
                assertEquals("the draft stays the composer's", "", runBlocking { app.cache.read(scope, "draft") }?.let(Draft::decode)?.text.orEmpty())
                if (typed) {
                    // Send waits until the words have left the box; what the owner types meanwhile stays theirs.
                    compose.onNodeWithTag("message-input").performTextInput("A note typed meanwhile")
                    compose.onNodeWithTag("message-send").assertIsNotEnabled()
                }
            }
            if (restartAt == "answer") {
                // Hermes rewound; the app dies before its answer arrives. Reopened, A shows the words as a Not sent message, never silence.
                restarted(vm, fixture, "chat-a") { next ->
                    fixture.holdMutationAcknowledgement = false
                    compose.waitUntil(20_000) { next.chat.value.queued.any { it.text == words && it.notSent() } }
                    assertTrue("no send without the owner's Retry", submits().isEmpty())
                    assertNull(carrier())
                    assertEquals("", next.composer.value.text)
                }
                return@withFixture
            }
            if (openOther) {
                compose.runOnIdle { vm.selectSession("chat-b") }
                compose.waitUntil(15_000) { vm.chat.value.sessionId == "chat-b" && vm.chat.value.projectionReady }
                compose.runOnIdle { vm.composer(TextFieldValue("Chat B keeps its own draft")) }
            }
            // The chat reloads before Hermes' answer arrives (what a lost refresh or a reconnect does): the answer no longer counts for the screen.
            if (loseAnswer) BeaconViewModel::class.java.getDeclaredField("sessionGeneration").apply { isAccessible = true }.let { it.setInt(vm, it.getInt(vm) + 1) }
            fixture.holdMutationAcknowledgement = false
            fixture.releaseHeldOnly()
            if (openOther) {
                // A's words go to A, once, from the closed chat; B and its draft are untouched.
                compose.waitUntil(30_000) { submits().isNotEmpty() }
                Thread.sleep(1_500)
                assertEquals(listOf("chat-a"), submits().map { it.string("session_id") })
                assertEquals(listOf(words), submits().map { it.string("text") })
                assertEquals("chat-b", vm.chat.value.sessionId)
                assertEquals("Chat B keeps its own draft", vm.composer.value.text)
                return@withFixture
            }
            // Until the words go, the old reply never comes back.
            val until = System.currentTimeMillis() + 15_000
            while (inPlaceCase && submits().isEmpty() && System.currentTimeMillis() < until) {
                assertTrue("the old reply stays gone", compose.onAllNodesWithTag("message-bubble:42").fetchSemanticsNodes().isEmpty())
                Thread.sleep(50)
            }
            if (typed) await { vm.composer.value.text == "A note typed meanwhile" }
        }
        if (declined) {
            val notice = "Can't replace this one. Use Edit and branch."
            await { vm.ui.value.error == notice }
            assertTrue(fixture.requests.none { it.string("method") in setOf("session.mutate", "prompt.submit") })
            assertEquals("Hermes' history is untouched", older.size + rows.size, fixture.sessions.getValue("chat-a").getJSONArray("messages").length())
            // Root, P1-3 (c): Edit's typed words go back to the composer; Try again leaves it empty and the old reply where it was.
            // The carrier clears as the words are handed back in the same step: wait for the hand-back, not just the receipt,
            // or class-order load can read the composer in the gap between them (rootrev-129 flake).
            await { carrier() == null && vm.composer.value.text == (if (editing) edited else "") }
            assertEquals("the owner's words", if (editing) edited else "", vm.composer.value.text)
            if (!editing) compose.onNodeWithTag("message-bubble:42").assertExists()
            capture("b2-replace-declined")
            return@withFixture
        }
        await { fixture.requests.any { it.string("method") == "prompt.submit" } }
        val operations = fixture.requests.filter { it.string("method") in setOf("session.mutate", "prompt.submit") }
        assertEquals(listOf("session.mutate", "prompt.submit"), operations.map { it.string("method") })
        val rewind = operations.first().getJSONObject("params")
        assertEquals(14, rewind.getInt("expected_revision"))
        assertEquals(41, rewind.getJSONObject("payload").getInt("target_message_id"))
        val submission = operations.last().getJSONObject("params")
        assertEquals("chat-a", submission.string("session_id"))
        assertEquals(words, submission.string("text"))
        assertTrue(submission.string("submission_id").isNotBlank())
        assertEquals("chat-a", vm.chat.value.sessionId)
        if (loseAnswer) {
            // The rewind's own refresh never came: the chat reads Hermes again, so the old turn does not come back above the new prompt.
            Thread.sleep(1_500)
            assertTrue("the old prompt stays gone", compose.onAllNodesWithTag("message-bubble:41").fetchSemanticsNodes().isEmpty())
            assertTrue("the old reply stays gone", compose.onAllNodesWithTag("message-bubble:42").fetchSemanticsNodes().isEmpty())
        }
        if (older.isNotEmpty()) assertEquals("the turn before stays", older.first().getLong("row_id"), fixture.sessions.getValue("chat-a").rows("messages").first().getLong("row_id"))
    }

    @Test fun systemSteeringNoteStaysInRawHistoryButIsNotRendered() = withFixture { vm, _ ->
        val before = vm.chat.value
        val note = json("id" to "system-steering", "role" to "user", "text" to "[System: The active model changed]")
        val message = Message.from(note, before.messages.size, before.sessionId)
        val raw = before.raw.copy().put("messages", JSONArray().apply { before.raw.rows("messages").forEach { put(it.copy()) }; put(note.copy()) })
        compose.runOnIdle { flow<ChatState>(vm, "_chat").value = before.copy(messages = before.messages + message, raw = raw) }
        compose.waitForIdle()

        compose.onNodeWithTag("message-row:${message.id}").assertDoesNotExist()
        assertTrue(vm.chat.value.messages.any { it.id == message.id })
        assertTrue(vm.chat.value.raw.rows("messages").any { it.string("text").startsWith("[System:") })
        receipts += "Hermes system steering rows stay in raw history but never become transcript bubbles."
    }

    /**
     * CHATFIX-121 follow-up 1 (B9): still frames for the review of the chat side's request cards and UX-121 item 8 (P3-13 one button pair, the
     * "Can't reach Hermes" and "This request has ended." states, P3-17 lost-reply lines at body size and the wide table). The states are set
     * directly, so every language and size shows the same frames; the paths that reach them are proven by the cards set and CardsLiveTest.
     */
    @Test fun chatfixCardAndChatStatesForTheShots() = withFixture { vm, _ ->
        await { vm.chat.value.messages.isNotEmpty() }
        capture("chatfix-table-fit")
        fun card(command: String) = json("id" to "shot-card", "approval_id" to "shot-card", "command" to command, "choices" to JSONArray().put("once").put("session").put("deny").put("always"))
        compose.runOnIdle { flow<ChatState>(vm, "_chat").value = vm.chat.value.copy(approval = card("ls ~/synthetic-workspace")) }
        await { compose.onAllNodesWithText("ls ~/synthetic-workspace").fetchSemanticsNodes().isNotEmpty() }
        capture("chatfix-card-pair")
        compose.runOnIdle { flow<AppState>(vm, "_ui").value = vm.ui.value.copy(error = dev.hermes.android.data.APP_CONNECTION_ERROR) }
        compose.waitForIdle()
        capture("chatfix-card-cant-reach")
        compose.runOnIdle { vm.clearMessage(); flow<ChatState>(vm, "_chat").value = vm.chat.value.copy(approval = null); vm.notice(PROMPT_ENDED_NOTICE) }
        compose.waitForIdle()
        capture("chatfix-card-ended")
        compose.runOnIdle { vm.notice(""); flow<ChatState>(vm, "_chat").value = vm.chat.value.copy(lostWaiting = true, streamId = "", status = "") }
        await { compose.onAllNodesWithTag("lost-reply-choice").fetchSemanticsNodes().isNotEmpty() }
        capture("chatfix-lost-reply-row")
        compose.runOnIdle { flow<ChatState>(vm, "_chat").value = vm.chat.value.copy(lostWaiting = false, status = LOST_REPLY_STATUS) }
        await { compose.onAllNodesWithTag("transcript-status").fetchSemanticsNodes().isNotEmpty() }
        capture("chatfix-restart-line")
        // With a stream bound, the line is the live status row's.
        compose.runOnIdle { flow<ChatState>(vm, "_chat").value = vm.chat.value.copy(streamId = "shot-stream", status = "Reconnecting…") }
        await { compose.onAllNodesWithTag("message-activity-status").fetchSemanticsNodes().isNotEmpty() }
        capture("chatfix-reconnecting-line")
        compose.runOnIdle { flow<ChatState>(vm, "_chat").value = vm.chat.value.copy(streamId = "", status = "") }
    }

    @Test fun nativePdfPagerAndJsonTreeHaveWorkingBoundaries() = withFixture { vm, fixture ->
        val pdf = android.graphics.pdf.PdfDocument()
        val bytes = java.io.ByteArrayOutputStream()
        try {
            for (number in 1..2) {
                val page = pdf.startPage(android.graphics.pdf.PdfDocument.PageInfo.Builder(320, 240, number).create())
                page.canvas.drawText("Synthetic page $number", 20f, 50f, android.graphics.Paint().apply { textSize = 18f })
                pdf.finishPage(page)
            }
            pdf.writeTo(bytes)
        } finally { pdf.close() }
        fixture.downloads["C:/synthetic-workspace/reader.pdf"] = bytes.toByteArray()
        fun message(text: String) = compose.runOnIdle {
            flow<ChatState>(vm, "_chat").value = vm.chat.value.copy(messages = listOf(Message.from(json("row_id" to 910, "role" to "assistant", "content" to text), 0, "chat-a")))
        }
        message("[Read test PDF](/api/file/raw?path=C:/synthetic-workspace/reader.pdf)")
        val textLayouts = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
        compose.onNode(inConversation(hasText("Read test PDF")), useUnmergedTree = true).performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.GetTextLayoutResult) { it(textLayouts) }
        val linkPosition = textLayouts.single().getBoundingBox(2).center
        compose.onNode(inConversation(hasText("Read test PDF")), useUnmergedTree = true).performTouchInput { click(linkPosition) }
        await { compose.onAllNodesWithContentDescription("PDF page 1").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("pdf-page-count").assertTextEquals("1 / 2")
        compose.onNodeWithContentDescription("Previous PDF page").assertIsNotEnabled()
        // UX-121 P3-9: the page box keeps one height while a page loads and on the next page; the paging row never leaves.
        fun boxHeight() = compose.onNodeWithTag("pdf-page-box").fetchSemanticsNode().boundsInRoot.height
        val firstHeight = boxHeight()
        compose.onNodeWithContentDescription("Next PDF page").performScrollTo().performClick()
        compose.onNodeWithTag("pdf-page-count").assertExists()
        assertEquals("the box keeps its height while the next page loads", firstHeight, boxHeight(), 0.5f)
        await { compose.onAllNodesWithContentDescription("PDF page 2").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("pdf-page-count").assertTextEquals("2 / 2")
        assertEquals("page 2 keeps the first page's box", firstHeight, boxHeight(), 0.5f)
        compose.onNodeWithContentDescription("Next PDF page").assertIsNotEnabled()
        compose.onNodeWithContentDescription("Previous PDF page").performClick()
        await { compose.onAllNodesWithContentDescription("PDF page 1").fetchSemanticsNodes().isNotEmpty() }
        capture("audit-pdf-pager")
        compose.onNodeWithText("Close").performClick()
        message("```json\n{\"plan\": [1, 2]}\n```")
        compose.onNodeWithContentDescription("Tree").performScrollTo().performClick()
        compose.onNodeWithContentDescription("Source").performClick()
        compose.onNodeWithContentDescription("Tree").assertIsDisplayed()
        receipts += "Native PDF page navigation reaches both pages and disables boundaries; its dialog closes, and JSON switches between source and tree."
    }

    @Test fun pcFileCreationAndSystemDownloadKeepTheExactBytes() {
        val picker = PickerRegistry(app)
        withFixture(picker) { vm, fixture ->
            val file = File(app.cacheDir, "exports/audit-downloaded.txt").apply { parentFile!!.mkdirs(); writeText("") }
            try {
                compose.runOnIdle { vm.navigate("Files") }
                await { vm.data.value["files"] != null }
                // Hidden dot folders stay out of the list until asked for.
                await { compose.onAllNodesWithText("research").fetchSemanticsNodes().isNotEmpty() }
                compose.onNodeWithText(".cache").assertDoesNotExist()
                compose.onNodeWithTag("files-menu").performClick()
                compose.onNodeWithTag("files-show-hidden").performClick()
                await { compose.onAllNodesWithText(".cache").fetchSemanticsNodes().isNotEmpty() }
                compose.onNodeWithTag("files-menu").performClick()
                compose.onNodeWithTag("files-show-hidden").performClick()
                compose.onNodeWithTag("files-menu").performClick()
                compose.onNodeWithTag("files-new-file").performClick()
                await { vm.form.value != null }
                compose.runOnIdle { vm.formValue("name", "created-audit.txt"); vm.formValue("content", "Exact synthetic text") }
                compose.onNodeWithText("Save").performClick()
                await { fixture.workspaceFiles.containsKey("created-audit.txt") && vm.form.value == null }
                compose.onNode(hasContentDescription("File actions") and hasAnyAncestor(hasText("created-audit.txt"))).performScrollTo().performClick()
                compose.onNodeWithText("Download").performClick()
                assertEquals(Intent.ACTION_CREATE_DOCUMENT, picker.intent!!.action)
                val uri = androidx.core.content.FileProvider.getUriForFile(app, app.packageName + ".files", file)
                compose.runOnUiThread { picker.deliver(listOf(uri)) }
                await { file.readText() == "Exact synthetic text" }
                receipts += "PC Create file uses the native action; Download opens Android's document destination and writes the exact returned bytes."
            } finally { file.delete() }
        }
    }

    @Test fun searchingWhileHistoryArrivesAndMalformedQuestionsRemainRecoverable() = withFixture { vm, _ ->
        compose.runOnIdle { flow<ChatState>(vm, "_chat").value = vm.chat.value.copy(messages = emptyList(), anchor = 15, anchorId = "row-15") }
        compose.onNodeWithContentDescription("Search in chat").performClick()
        val search = compose.onNode(hasSetTextAction() and hasText("Find in chat"))
        search.performTextInput("needle")
        compose.runOnIdle {
            flow<ChatState>(vm, "_chat").value = vm.chat.value.copy(messages = (0 until 60).map { i ->
                Message.from(json("row_id" to "row-$i", "role" to "assistant", "content" to if (i == 15) "The needle is here" else "History row $i"), i, "chat-a")
            })
        }
        compose.onNodeWithText("The needle is here").assertExists()
        compose.onNode(hasSetTextAction() and hasText("needle")).performTextReplacement("no matching phrase")
        compose.onNodeWithTag("search-count").assertTextEquals("No matches")
        compose.onNodeWithContentDescription("Close search").performClick()
        compose.onNodeWithTag("search-count").assertDoesNotExist()
        compose.runOnIdle { flow<ChatState>(vm, "_chat").value = vm.chat.value.copy(clarification = json("clarify_id" to "broken-question", "questions" to org.json.JSONArray().put(json("question" to "Missing identity")))) }
        compose.onNodeWithText("Refresh question").performScrollTo().performClick()
        await { vm.chat.value.clarification == null && vm.chat.value.messages.size == 2 }
        assertTrue(vm.ui.value.error.isBlank())
        receipts += "Search remains responsive as history arrives, shows an empty result, and closes cleanly. Malformed questions offer recovery and cannot submit a partial answer."
        capture("audit-search-recovery")
    }

    @Test fun attachOnAnOfflineFirstChatWithNoSavedConversationShowsTheReason() {
        withFixture { vm, fixture ->
            saveColdReconnectSignIn(vm)
            fixture.refuseConnection = true
            val reopened = compose.runOnIdle {
                field(vm, "client", null)
                field(vm, "sourceScope", null)
                flow<ChatState>(vm, "_chat").value = ChatState()
                vm.connect(fixture.scope.origin)
            }
            runBlocking { kotlinx.coroutines.withTimeout(15_000) { reopened.join() } }
            assertTrue(vm.canComposeInitialChat())
            assertNull(vm.client)
            assertNull(vm.authenticatedScope())
            compose.onNodeWithTag("composer-attach").assertIsEnabled().performClick()
            val line = "The chat changed. Attach it again."
            await {
                compose.onAllNodes(hasText(shown(line)) and hasAnyAncestor(hasTestTag("native-feedback")),
                    useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
            }
            compose.onAllNodesWithTag("attach-menu").assertCountEquals(0)
        }
    }

    @Test fun aKeptPickerResultAcceptsRenewalButRejectsAReplacementSignIn() {
        val picker = PickerRegistry(app)
        withFixture(picker) { vm, fixture ->
            saveColdReconnectSignIn(vm)
            val origin = fixture.scope.origin
            val saved = BeaconViewModel::class.java.getDeclaredField("saved").apply { isAccessible = true }.get(vm) as SavedStateHandle
            val reopened = compose.runOnIdle {
                fixture.refuseConnection = true
                saved["session:${fixture.scope.key}"] = "chat-a"
                field(vm, "client", null)
                vm.connect(origin)
            }
            runBlocking { kotlinx.coroutines.withTimeout(15_000) { reopened.join() } }
            assertEquals(fixture.scope.session("chat-a"), vm.authenticatedScope())
            assertNull(vm.client)
            val initial = app.auth.read(origin)
            val file = File(File(app.cacheDir, "exports").apply { mkdirs() }, "picker-admission.txt").apply { writeText("Synthetic picker admission") }
            val uri = androidx.core.content.FileProvider.getUriForFile(app, app.packageName + ".files", file)
            fun openFiles() {
                compose.onNodeWithTag("composer-attach").performClick()
                compose.onNodeWithTag("attach-files").performClick()
                await { compose.onAllNodesWithTag("attach-menu").fetchSemanticsNodes().isEmpty() }
            }
            try {
                openFiles()
                val epoch = app.auth.authorityEpoch.readVersion()
                assertTrue(app.auth.replaceCookies(initial, listOf("hermes_session_at=synthetic-renewal; Path=/; Secure"), epoch))
                assertSame(initial.signInAdmission, app.auth.read(origin).signInAdmission)
                val reloaded = dev.hermes.android.data.AuthStore(app, app.cipher)
                assertEquals(initial.signInAdmission?.id, reloaded.read(origin).signInAdmission?.id)
                compose.runOnIdle { picker.deliver(listOf(uri)) }
                await { vm.attachments.value.singleOrNull()?.string("name") == file.name }
                compose.runOnIdle { vm.removeAttachment(0) }

                openFiles()
                runBlocking { app.auth.persist(app.auth.read(origin)) }
                assertNotSame(initial.signInAdmission, app.auth.read(origin).signInAdmission)
                assertNotEquals(initial.signInAdmission?.id, dev.hermes.android.data.AuthStore(app, app.cipher).read(origin).signInAdmission?.id)
                compose.runOnIdle { picker.deliver(listOf(uri)) }
                await { vm.attachments.value.isNotEmpty() || noticeLog.any { "The chat changed. Attach it again." in it } }
                assertTrue("the replacement sign-in must not take the file", vm.attachments.value.isEmpty())
                assertTrue(noticeLog.any { "The chat changed. Attach it again." in it })
            } finally { file.delete() }
        }
    }

    @Test fun multiFilePickerStagesEachFileAndRejectsAChangedConversation() {
        val picker = PickerRegistry(app)
        withFixture(picker) { vm, fixture ->
            val directory = File(app.cacheDir, "exports").apply { mkdirs() }
            val one = File(directory, "picker-first.txt").apply { writeText("First selected file") }
            val two = File(directory, "picker-second.txt").apply { writeText("Second selected file") }
            val staged = mutableListOf<JSONObject>()
            fun uri(file: File) = androidx.core.content.FileProvider.getUriForFile(app, app.packageName + ".files", file)
            // Attach opens a Photos/Files menu; only the chosen entry launches the system picker.
            fun openPicker(entry: String) {
                compose.onNodeWithTag("composer-attach").performClick()
                compose.onNodeWithTag("attach-menu").assertIsDisplayed()
                compose.onNodeWithTag(entry).performClick()
                await { compose.onAllNodesWithTag("attach-menu").fetchSemanticsNodes().isEmpty() }
            }
            fun openFiles() = openPicker("attach-files")
            try {
                compose.onNodeWithTag("composer-attach").performClick()
                compose.onNodeWithTag("attach-photos").assertIsDisplayed()
                compose.onNodeWithTag("attach-files").assertIsDisplayed()
                compose.onAllNodesWithTag("attach-paste-image").assertCountEquals(0)
                compose.onAllNodesWithTag("attach-commands").assertCountEquals(0)
                assertNull("Opening the menu alone launches nothing", picker.intent)
                compose.onNodeWithTag("attach-photos").performClick()
                await { compose.onAllNodesWithTag("attach-menu").fetchSemanticsNodes().isEmpty() }
                assertTrue("Photos uses the system visual media contract", picker.contract is ActivityResultContracts.PickVisualMedia)
                assertNotEquals(Intent.ACTION_OPEN_DOCUMENT, picker.intent?.action)
                compose.runOnUiThread { picker.deliver(emptyList()) }
                assertTrue(vm.attachments.value.isEmpty())
                openFiles()
                assertTrue("Files retains the document picker contract", picker.contract is ActivityResultContracts.OpenMultipleDocuments)
                assertEquals(Intent.ACTION_OPEN_DOCUMENT, picker.intent?.action)
                assertTrue(picker.intent!!.getBooleanExtra(Intent.EXTRA_ALLOW_MULTIPLE, false))
                assertArrayEquals("Files asks the system picker for any document", arrayOf("*/*"), picker.intent!!.getStringArrayExtra(Intent.EXTRA_MIME_TYPES))
                compose.runOnUiThread { picker.deliver(listOf(uri(one), uri(two), uri(one))) }
                await { vm.attachments.value.size == 2 && vm.attachmentPreparation.value.isEmpty() }
                assertEquals(setOf(one.name, two.name), vm.attachments.value.map { it.string("name") }.toSet())
                staged += vm.attachments.value
                val chat = fixture.scope.session("chat-a")
                assertTrue(staged.none { it.has("staged_base64") })
                assertEquals(setOf("First selected file", "Second selected file"), staged.map { requireNotNull(ChatAttachmentStore.file(it, chat)).readText() }.toSet())
                compose.onNodeWithTag("composer-attachments").assertIsDisplayed()
                capture("multiple-attachment-chips")
                compose.onNodeWithContentDescription(shown("Remove") + " " + one.name).performScrollTo().performClick()
                await { vm.attachments.value.size == 1 }
                assertEquals(two.name, vm.attachments.value.single().string("name"))
                openFiles()
                compose.runOnUiThread { picker.deliver(emptyList()) }
                assertEquals(1, vm.attachments.value.size)
                openFiles()
                compose.runOnUiThread { picker.deliver(listOf(uri(one), Uri.parse("content://missing-fixture/not-found"))) }
                await { vm.attachments.value.size == 2 && vm.attachmentPreparation.value.any { it.string("status") == "error" } }
                staged += vm.attachments.value
                // UX-REVIEW2-129 P2-6: a file the phone can't open says so, not "Can't reach Hermes" or "Hermes couldn't do that".
                // The failed file's chip sits after the ready ones in a row that scrolls sideways: bring it into view for the shot.
                val unreadable = vm.attachmentPreparation.value.single { it.string("status") == "error" }
                val readError = "Can't open this file on this phone."
                compose.onNodeWithText("${unreadable.string("name")} · ${shown(readError)}").performScrollTo().assertIsDisplayed()
                capture("unreadable-file-row")
                assertEquals(readError, unreadable.string("error"))
                assertEquals("An unnamed unreadable file uses the localized fallback", dev.hermes.android.push.serviceText(app, "Attachment"), unreadable.string("name"))
                compose.runOnIdle { vm.dismissAttachmentPreparation(unreadable.string("id")) }
                openFiles()
                val namedUnreadable = File(directory, "missing-${java.util.UUID.randomUUID()}/Attachment")
                compose.runOnUiThread { picker.deliver(listOf(uri(namedUnreadable))) }
                await { vm.attachmentPreparation.value.singleOrNull()?.string("status") == "error" }
                val supplied = vm.attachmentPreparation.value.single()
                assertEquals("A provider's actual filename is kept", "Attachment", supplied.string("name"))
                compose.onNodeWithText("Attachment · ${shown(readError)}").performScrollTo().assertIsDisplayed()
                InstrumentationRegistry.getInstrumentation().sendStatus(2, android.os.Bundle().apply {
                    putString("picker_unreadable_names", "fallback=${unreadable.string("name")} supplied=${supplied.string("name")}")
                })
                compose.runOnIdle { vm.dismissAttachmentPreparation(vm.attachmentPreparation.value.single().string("id")) }
                openFiles()
                compose.runOnIdle { vm.selectSession("chat-b") }
                await { vm.chat.value.sessionId == "chat-b" }
                compose.runOnUiThread { picker.deliver(listOf(uri(one), uri(two))) }
                compose.waitForIdle()
                assertTrue(vm.attachments.value.isEmpty())
                assertTrue(vm.attachmentPreparation.value.isEmpty())
                assertFalse(fixture.requests.any { it.string("method") == "prompt.submit" })
                receipts += "Attach opens Photos/Files; Photos requests image/* and Files */*. System multi-document result preserves each file, deduplicates selection, supports removal/cancel/failure and rejects stale conversation results. No prompt sent."
            } finally { ChatAttachmentStore.deleteAll(staged); one.delete(); two.delete() }
        }
    }

    // UX-REVIEW2-129 P0-1: a picked file still being read when the chat changes says so; it never just vanishes. The read is held in a pipe, not timed.
    @Test fun aFileStillReadingWhenTheChatChangesSaysSo() {
        val picker = PickerRegistry(app)
        withFixture(picker) { vm, _ ->
            val held = File(File(app.cacheDir, "exports").apply { mkdirs() }, "picker-held.txt").apply { delete() }
            android.system.Os.mkfifo(held.path, "600".toInt(8))
            val readerOpen = java.util.concurrent.CountDownLatch(1); val release = java.util.concurrent.CountDownLatch(1)
            // The pipe opens for writing only once Beacon has opened it for reading, so the latch says the read is under way.
            val writer = kotlin.concurrent.thread { runCatching { held.outputStream().use { out -> readerOpen.countDown(); release.await(); out.write("late".toByteArray()) } } }
            try {
                compose.onNodeWithTag("composer-attach").performClick()
                compose.onNodeWithTag("attach-files").performClick()
                await { compose.onAllNodesWithTag("attach-menu").fetchSemanticsNodes().isEmpty() }
                compose.runOnUiThread { picker.deliver(listOf(androidx.core.content.FileProvider.getUriForFile(app, app.packageName + ".files", held))) }
                await { readerOpen.count == 0L }
                compose.runOnIdle { vm.selectSession("chat-b") }
                await { vm.chat.value.sessionId == "chat-b" }
                release.countDown()
                val spoke = runCatching { await { vm.ui.value.notice == "The chat changed. Attach it again." } }.isSuccess
                capture("chat-changed-while-reading")
                assertTrue("a file still reading when the chat changed said so", spoke)
                assertTrue(vm.attachments.value.isEmpty())
                assertTrue(vm.attachmentPreparation.value.isEmpty())
            } finally {
                release.countDown()
                // A writer still waiting for a reader is let go by a reader that opens without waiting.
                if (writer.isAlive) runCatching { android.system.Os.close(android.system.Os.open(held.path, android.system.OsConstants.O_RDONLY or android.system.OsConstants.O_NONBLOCK, 0)) }
                writer.join(10_000); held.delete()
            }
        }
    }

    // A large file read across a same-chat reconnect keeps its chip. If setup is still restoring its first chat, a file remains tied
    // to the chat that picked it and a restore past the deadline ends the read.
    @Test fun aLargeFileReadAcrossTheOfflineReopenKeepsItsChipOrSaysTheChatChanged() {
        val picker = PickerRegistry(app)
        withFixture(picker) { vm, fixture ->
            await { vm.ui.value.connected && vm.client != null }
            saveColdReconnectSignIn(vm)
            val origin = vm.ui.value.origin
            val ui = flow<AppState>(vm, "_ui")
            val chat = requireNotNull(vm.authenticatedScope())
            val owner = chat.copy(session = "")
            val saved = BeaconViewModel::class.java.getDeclaredField("saved").apply { isAccessible = true }.get(vm) as androidx.lifecycle.SavedStateHandle
            val generation = BeaconViewModel::class.java.getDeclaredField("originGeneration").apply { isAccessible = true }
            val line = "The chat changed. Attach it again."
            val name = "picker-reopen.txt"
            val extras = listOf("picker-reopen-2.txt", "picker-reopen-3.txt")
            val size = (dev.hermes.android.data.textFrameFileBytes(name, "text/plain") + 65_536).toInt()
            @Suppress("UNCHECKED_CAST") val uploads = BeaconViewModel::class.java.getDeclaredField("uploadJobs").apply { isAccessible = true }.get(vm) as Map<String, *>
            fun chips() = vm.attachments.value.count { it.string("name") == name || it.string("name") in extras }
            fun fullRead() = app.cacheDir.listFiles { f -> f.name.startsWith("upload") && f.name.endsWith(".data") }.orEmpty().any { it.length() == size.toLong() }
            val cacheLock = app.cache.javaClass.getDeclaredField("lock").apply { isAccessible = true }.get(app.cache) as kotlinx.coroutines.sync.Mutex
            fun uri(file: File) = androidx.core.content.FileProvider.getUriForFile(app, app.packageName + ".files", file)
            fun pick(files: List<File>) {
                compose.onNodeWithTag("composer-attach").performClick()
                compose.onNodeWithTag("attach-files").performClick()
                await { compose.onAllNodesWithTag("attach-menu").fetchSemanticsNodes().isEmpty() }
                compose.runOnUiThread { picker.deliver(files.map(::uri)) }
            }
            val problems = mutableListOf<String>()
            // holdRestore: the restore from the phone waits for the cache, taken from the reset that opens the reopen's gap. "read": let go once the whole
            // file is read (Root msg_75cf557c72ef c); "never": only after the case ends, a reopen that doesn't settle within the bound.
            // Root msg_22c3d6485bbc: the line on screen in the feedback bar over the restore logo, not only in the model.
            fun lineSaid() = compose.onAllNodes(hasText(shown(line)) and hasAnyAncestor(hasTestTag("native-feedback")), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
            fun logoShown() = compose.onAllNodesWithTag("session-restore-logo").fetchSemanticsNodes().isNotEmpty()
            // Root, 10 Dec: never a blank screen. While the reopen runs the person has the saved screen the phone could draw, or the logo where
            // it had nothing to draw; the line is read on whichever they have.
            fun neverBlank() = logoShown() || compose.onAllNodesWithTag("conversation-transcript").fetchSemanticsNodes().isNotEmpty()
            fun lineOnScreen() = lineSaid() && neverBlank()
            fun lineOnLogo() = logoShown() && lineSaid()
            val selection = BeaconViewModel::class.java.getDeclaredField("selectionJob").apply { isAccessible = true }
            fun selectionJob() = selection.get(vm) as kotlinx.coroutines.Job?
            // spanReselect: the file is let go only once the bootstrap's reselect of the chat (a new selection job) has finished.
            fun acrossTheReopen(case: String, reopensIn: String, outcome: () -> Boolean, timeoutMs: Long = 15_000, holdRestore: String = "", withExtras: Boolean = false, maxMs: Long = Long.MAX_VALUE, shot: String = "", spanReselect: Boolean = false, deliberate: Boolean = false, beforeReopen: () -> Unit = {}) {
                // An app opened offline: Hermes out of reach, no client, the chat's saved owner known.
                val admission = app.auth.read(origin).signInAdmission
                compose.runOnIdle {
                    fixture.refuseConnection = true
                    field(vm, "cachedOwnerAdmission", admission)
                    field(vm, "client", null); field(vm, "cachedOwnerScope", owner); ui.value = ui.value.copy(connected = false, notice = "", error = "")
                }
                if (holdRestore.isEmpty() && reopensIn == chat.session && !deliberate) seedFailedColdPickerConnect(vm, origin)
                val dir = File(app.cacheDir, "exports").apply { mkdirs() }
                val held = File(dir, name).apply { delete() }
                android.system.Os.mkfifo(held.path, "600".toInt(8))
                val more = if (withExtras) extras.map { File(dir, it).apply { writeText("Synthetic file picked with the held one") } } else emptyList()
                val readerOpen = java.util.concurrent.CountDownLatch(1); val release = java.util.concurrent.CountDownLatch(1)
                val writer = kotlin.concurrent.thread { runCatching { held.outputStream().use { out -> readerOpen.countDown(); release.await(); out.write(ByteArray(size) { 'a'.code.toByte() }) } } }
                val restoreHeld = kotlinx.coroutines.CompletableDeferred<Unit>(); val releaseRestore = kotlinx.coroutines.CompletableDeferred<Unit>()
                val busy = if (holdRestore.isEmpty()) null else kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined).launch {
                    vm.ui.first { it.restoringSession && !it.authenticated }
                    if (holdRestore == "named") { vm.chat.first { it.sessionId.isEmpty() }; vm.chat.first { it.sessionId == reopensIn } }
                    cacheLock.lock()
                    try { restoreHeld.complete(Unit); releaseRestore.await() } finally { cacheLock.unlock() }
                }
                // A chip or a line that comes and goes is what this case reports: the trace says which appeared and when it went.
                val trail = java.util.Collections.synchronizedList(mutableListOf<String>())
                var tracer: Thread? = null
                try {
                    pick(listOf(held))
                    await { readerOpen.count == 0L }
                    // Files picked while the held one reads stage on their own; wait for each to announce itself, not to queue behind the held read.
                    if (withExtras) {
                        more.forEach { file ->
                            pick(listOf(file))
                            await { vm.attachments.value.any { it.string("name") == file.name } || vm.attachmentPreparation.value.any { it.string("name") == file.name } }
                        }
                    }
                    // Back from the picker: the app reopens its saved chat while the file is still being read.
                    val before = generation.getInt(vm)
                    val selectedBefore = selectionJob()
                    compose.runOnIdle {
                        saved["session:${owner.key}"] = reopensIn
                        beforeReopen()
                        if (holdRestore.isNotEmpty() || reopensIn != chat.session) {
                            // Model a first restore without a settled chat on screen, including the attachment's original scope.
                            flow<ChatState>(vm, "_chat").value = ChatState()
                            ui.value = ui.value.copy(restoringSession = true, launchRestore = true)
                            vm.connect(origin)
                        } else if (deliberate) vm.connect(origin) else {
                            vm.foreground(false)
                            vm.foreground(true)
                        }
                    }
                    val reopened = android.os.SystemClock.elapsedRealtime()
                    tracer = kotlin.concurrent.thread(isDaemon = true) {
                        var shown = chips(); var said = vm.ui.value.notice == line
                        while (!Thread.currentThread().isInterrupted) {
                            val nowChips = chips(); val nowSaid = vm.ui.value.notice == line
                            if (nowChips != shown || nowSaid != said) {
                                trail += "+${android.os.SystemClock.elapsedRealtime() - reopened}ms chips=$nowChips line=$nowSaid names=${vm.attachments.value.map { it.string("name") }} links=${fixture.requests.count { it.string("path") == "/api/plugins/beacon/devices/link" }} owner=${vm.client?.scope == owner} scope=${vm.authenticatedScope() == chat} uploading=${uploads.size}"
                                shown = nowChips; said = nowSaid
                            }
                            try { Thread.sleep(20) } catch (e: InterruptedException) { break }
                        }
                    }
                    if (holdRestore.isNotEmpty()) {
                        compose.waitUntil(15_000) { restoreHeld.isCompleted }
                        release.countDown()
                        // The whole file is read inside the gap: the upload has either ended or holds the full copy.
                        compose.waitUntil(15_000) { uploads.isEmpty() || fullRead() }
                        val gap = if (holdRestore == "named") vm.authenticatedScope() == chat.copy(session = reopensIn) else !vm.ui.value.authenticated
                        if (!vm.ui.value.restoringSession || !gap) problems += "$case: the restore was not held across the read"
                        if (holdRestore == "read") releaseRestore.complete(Unit)
                    }
                    if (holdRestore != "never" && holdRestore != "named") compose.waitUntil(15_000) { generation.getInt(vm) != before && !vm.ui.value.loading && !vm.ui.value.restoringSession }
                    if (spanReselect) compose.waitUntil(15_000) { vm.client != null && selectionJob().let { it != null && it !== selectedBefore && it.isCompleted } }
                    release.countDown()
                    val met = runCatching { compose.waitUntil(timeoutMs) { outcome() } }.isSuccess
                    val took = android.os.SystemClock.elapsedRealtime() - reopened
                    if (shot.isNotEmpty()) capture(shot)
                    if (!met) problems += "$case: chips=${chips()} notice='${vm.ui.value.notice}' lineOnLogo=${lineOnLogo()} chat=${vm.authenticatedScope()?.session} signedIn=${vm.ui.value.authenticated} client=${vm.client != null} preparing=${vm.attachmentPreparation.value.size} uploads=${uploads.size} took=$took trail=${trail.joinToString()}"
                    else if (took > maxMs) problems += "$case: ended $took ms after the reopen began, past the $maxMs ms allowance"
                    else if (maxMs != Long.MAX_VALUE) {
                        val duration = "$case: ended $took ms after the reopen began ($maxMs ms allowance)"
                        receipts += duration
                        InstrumentationRegistry.getInstrumentation().sendStatus(2, android.os.Bundle().apply { putString("fix14b_reopen_duration", duration) })
                    }
                } finally {
                    tracer?.interrupt()
                    releaseRestore.complete(Unit); busy?.cancel()
                    runCatching { compose.waitUntil(30_000) { !vm.ui.value.loading && !vm.ui.value.restoringSession } }
                    release.countDown()
                    if (writer.isAlive) runCatching { android.system.Os.close(android.system.Os.open(held.path, android.system.OsConstants.O_RDONLY or android.system.OsConstants.O_NONBLOCK, 0)) }
                    writer.join(10_000); held.delete(); more.forEach { it.delete() }
                    await { uploads.isEmpty() }
                    compose.runOnIdle {
                        while (true) { val i = vm.attachments.value.indexOfFirst { it.string("name") == name || it.string("name") in extras }; if (i < 0) break; vm.removeAttachment(i) }
                    }
                }
            }
            try {
                val keptChip = { chips() == 1 && vm.attachments.value.single { it.string("name") == name }.optBoolean("staged_file") && vm.ui.value.notice != line }
                acrossTheReopen("same-chat", chat.session, keptChip)
                // REVIEW-DELTA13 item 7: Hermes is back by the reopen; the bootstrap reselects the same chat with its new client, and the file keeps its chip.
                acrossTheReopen("reconnects", chat.session, { keptChip() && vm.client != null }, spanReselect = true) { fixture.refuseConnection = false }
                acrossTheReopen("restore-held", chat.session, keptChip, holdRestore = "read")
                acrossTheReopen("other-chat", "chat-b", { vm.ui.value.notice == line && chips() == 0 })
                // Root msg_2d68488dc12c: a reopen that doesn't settle; three files picked together all say so by about 20 s after it began (one deadline per
                // reopen). Root, 10 Dec: on whichever screen the person has (the saved chat still drawn, or the restore logo), never a blank screen.
                acrossTheReopen("never-settles", chat.session, { uploads.isEmpty() && vm.ui.value.notice == line && chips() == 0 && lineOnScreen() }, timeoutMs = 80_000, holdRestore = "never", withExtras = true, maxMs = 30_000, shot = "attachment-line-over-restore-screen")
                // Root msg_733f4026d2c0: the restore has named this chat but is still running at the deadline: the file says so, no chip.
                acrossTheReopen("named-past-deadline", chat.session, { uploads.isEmpty() && vm.ui.value.notice == line && chips() == 0 && lineOnLogo() }, timeoutMs = 40_000, holdRestore = "named")
                acrossTheReopen("replacement-sign-in", chat.session, { uploads.isEmpty() && vm.ui.value.notice == line && chips() == 0 },
                    deliberate = true) { runBlocking { app.auth.persist(app.auth.read(origin)) } }
                // The replacement cleared the old screen. Open the current account before picking again.
                fixture.refuseConnection = false
                compose.runOnIdle { vm.connect(origin) }
                await { vm.ui.value.connected && vm.authenticatedScope() == chat }
                // The reopen fails: no saved sign-in, so it stays signed out; the file says so.
                acrossTheReopen("reopen-fails", chat.session, { vm.ui.value.notice == line && chips() == 0 },
                    timeoutMs = 40_000, deliberate = true) { runBlocking { app.auth.remove(origin) } }
            } finally {
                fixture.refuseConnection = false
            }
            assertTrue("a large file read across the offline reopen: $problems", problems.isEmpty())
            receipts += "A large file still reading while an app opened offline really reopens its saved chat keeps its chip when the same chat comes back, also when Hermes is back and the bootstrap reselects it, and with the restore held until the whole file is read; it says the chat changed when another chat comes back, when the reopen fails, and, on the saved screen or the restore logo with no blank screen, for three files by about 20 s when the reopen doesn't settle and when the restore has named the chat but not finished."
        }
    }

    @Test fun aFileWaitingForAnEarlySignedOutReopenFinishesPromptly() = aFileWaitsForSignedOutReopen(deliberate = false)

    @Test fun deliberateSignOutWhileAFileWaitsForReopenStaysQuiet() = aFileWaitsForSignedOutReopen(deliberate = true)

    private fun aFileWaitsForSignedOutReopen(deliberate: Boolean) {
        val picker = PickerRegistry(app)
        withFixture(picker) { vm, fixture ->
            saveColdReconnectSignIn(vm)
            val origin = fixture.scope.origin
            val admission = app.auth.read(origin).signInAdmission
            val ui = flow<AppState>(vm, "_ui")
            val cacheLock = app.cache.javaClass.getDeclaredField("lock").apply { isAccessible = true }.get(app.cache) as kotlinx.coroutines.sync.Mutex
            val uploadsField = BeaconViewModel::class.java.getDeclaredField("uploadJobs").apply { isAccessible = true }
            fun upload() = (uploadsField.get(vm) as Map<*, *>).values.single() as kotlinx.coroutines.Job
            val held = File(File(app.cacheDir, "exports").apply { mkdirs() }, "picker-waits-for-signed-out.txt").apply { delete() }
            android.system.Os.mkfifo(held.path, "600".toInt(8))
            val readerOpen = java.util.concurrent.CountDownLatch(1)
            val release = java.util.concurrent.CountDownLatch(1)
            val writer = kotlin.concurrent.thread {
                runCatching { held.outputStream().use { out -> readerOpen.countDown(); release.await(); out.write("Synthetic pending file".toByteArray()) } }
            }
            var locked = false
            try {
                compose.runOnIdle {
                    field(vm, "client", null)
                    field(vm, "cachedOwnerScope", fixture.scope)
                    field(vm, "cachedOwnerAdmission", admission)
                    ui.value = ui.value.copy(connected = false)
                }
                compose.onNodeWithTag("composer-attach").performClick()
                compose.onNodeWithTag("attach-files").performClick()
                compose.runOnUiThread { picker.deliver(listOf(androidx.core.content.FileProvider.getUriForFile(app, app.packageName + ".files", held))) }
                await { readerOpen.count == 0L }
                val pending = compose.runOnIdle { upload() }
                fixture.refuseConnection = true
                runBlocking { if (!deliberate) app.auth.remove(origin); cacheLock.lock() }
                locked = true
                val reopened = compose.runOnIdle { vm.connect(origin) }
                compose.waitForIdle()
                assertTrue("the reopen is held in its checkpoint", reopened.isActive && vm.ui.value.restoringSession)
                release.countDown()
                // Root, 10 Dec: the reopen's restored end state by condition - the saved chat still drawn, the restore logo where the phone had nothing
                // to draw, or the sign-in screen it comes back to - with the file's read finished (its writer gone); a subscriber count only moves when
                // the screen happens to swap to one that reads the state again.
                fun shown(tag: String) = compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()
                await { !writer.isAlive && (shown("session-restore-logo") || shown("conversation-transcript") || !vm.ui.value.authenticated) }
                assertTrue("the attachment is waiting on that reopen", pending.isActive)
                val logout = if (deliberate) compose.runOnUiThread { vm.logout() } else null
                cacheLock.unlock()
                locked = false
                runBlocking { kotlinx.coroutines.withTimeout(10_000) { reopened.join(); logout?.join() } }
                assertFalse(vm.ui.value.authenticated)
                assertTrue("the signed-out reopen finished but the attachment still waits for its deadline",
                    runBlocking { kotlinx.coroutines.withTimeoutOrNull(4_000) { pending.join(); true } } == true)
                assertTrue(vm.attachments.value.isEmpty())
                assertEquals(!deliberate, noticeLog.any { "The chat changed. Attach it again." in it })
            } finally {
                fixture.refuseConnection = false
                if (locked) cacheLock.unlock()
                release.countDown()
                if (writer.isAlive) runCatching { android.system.Os.close(android.system.Os.open(held.path, android.system.OsConstants.O_RDONLY or android.system.OsConstants.O_NONBLOCK, 0)) }
                writer.join(10_000)
                held.delete()
            }
        }
    }

    @Test fun automaticFirstChatRetryKeepsTheAttachmentNotice() = withFixture { vm, fixture ->
        val line = "The chat changed. Attach it again."
        val ui = flow<AppState>(vm, "_ui")
        val retry = BeaconViewModel::class.java.getDeclaredMethod("recheckInitialChat", Scope::class.java).apply { isAccessible = true }
        val cleared = kotlinx.coroutines.CompletableDeferred<Boolean>()
        val watch = compose.runOnIdle {
            field(vm, "sourceScope", null)
            flow<ChatState>(vm, "_chat").value = ChatState()
            field(vm, "initialChatGatewayDown", true)
            ui.value = ui.value.copy(initialChatReady = true, newChatError = "Couldn't open the chat. Your draft is kept.", notice = line, error = "Synthetic covering error")
            kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Main.immediate).launch {
                cleared.complete(ui.first { it.newChatError.isEmpty() }.notice != line)
            }.also { retry.invoke(vm, fixture.scope) }
        }
        try {
            await { fixture.sessions.keys.any { it.startsWith("new-") } }
            assertFalse("the timer cleared the attachment notice when it cleared its own error",
                runBlocking { kotlinx.coroutines.withTimeout(5_000) { cleared.await() } })
        } finally { watch.cancel() }
    }

    // Root msg_22c3d6485bbc: an error after "The chat changed" shows first, and the line still shows once the error goes; nothing clears both.
    @Test fun anErrorAfterTheAttachmentLineLeavesTheLineToShow() {
        withFixture { vm, fixture ->
            val destination = "C:/synthetic-workspace/research"
            fixture.projects["p_research"] = json("id" to "p_research", "name" to "Research", "primary_path" to destination,
                "folders" to org.json.JSONArray().put(json("path" to destination, "is_primary" to true)))
            fun headerShows(project: String) = compose.onAllNodes(hasTestTag("chat-header-project") and hasText(project, substring = true),
                useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
            val line = "The chat changed. Attach it again."
            val error = "Couldn't save. Try again."
            fun feedback(text: String) = compose.onAllNodes(hasText(shown(text)) and hasAnyAncestor(hasTestTag("native-feedback")), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
            await { headerShows("Travel") }
            compose.onNodeWithContentDescription(shown("Chat actions")).performClick()
            compose.waitUntil(5_000) { compose.onAllNodesWithTag("conversation-project-move").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("conversation-project-move").performScrollTo().performClick()
            fixture.refuseNextProjectMove.set(true)
            try {
                compose.onNodeWithText("Research").performClick()
                assertTrue(fixture.projectMoveCaptured.await(5, java.util.concurrent.TimeUnit.SECONDS))
                // A file's wait runs out while the move is on its way: its line takes the move's place.
                compose.runOnIdle { vm.notice(line) }
                compose.waitUntil(15_000) { feedback(line) }
            } finally { fixture.releaseProjectMove.countDown() }
            // Hermes refuses the move: the real error path shows its error over the line.
            compose.waitUntil(15_000) { feedback(error) }
            // The error goes by itself, as an unattended bar does; the line comes back.
            val back = runCatching { compose.waitUntil(40_000) { !feedback(error) && feedback(line) } }.isSuccess
            capture("attachment-line-after-error")
            assertTrue("the line shows after the error: notice='${vm.ui.value.notice}' error='${vm.ui.value.error}'", back)
            assertEquals(line, vm.ui.value.notice)
            receipts += "An error after \"The chat changed. Attach it again.\" shows first; once it goes, the line still shows."
        }
    }

    // Root msg_2d68488dc12c and msg_733f4026d2c0: a deliberate sign-out while a file picked offline is still being read, kept across a reopen, ends it
    // without "The chat changed", as for a file picked online.
    @Test fun aDeliberateSignOutWithAnOfflineFileBeingPreparedSaysNothing() {
        val picker = PickerRegistry(app)
        withFixture(picker) { vm, fixture ->
            await { vm.ui.value.connected && vm.client != null }
            saveColdReconnectSignIn(vm)
            val ui = flow<AppState>(vm, "_ui")
            val chat = requireNotNull(vm.authenticatedScope())
            val admission = app.auth.read(chat.origin).signInAdmission
            val line = "The chat changed. Attach it again."
            val name = "picker-signout.txt"
            @Suppress("UNCHECKED_CAST") val uploads = BeaconViewModel::class.java.getDeclaredField("uploadJobs").apply { isAccessible = true }.get(vm) as Map<String, *>
            compose.runOnIdle {
                fixture.refuseConnection = true
                field(vm, "cachedOwnerAdmission", admission)
                field(vm, "client", null); field(vm, "cachedOwnerScope", chat.copy(session = "")); ui.value = ui.value.copy(connected = false, notice = "", error = "")
            }
            seedFailedColdPickerConnect(vm, chat.origin)
            val held = File(File(app.cacheDir, "exports").apply { mkdirs() }, name).apply { delete() }
            android.system.Os.mkfifo(held.path, "600".toInt(8))
            val readerOpen = java.util.concurrent.CountDownLatch(1); val release = java.util.concurrent.CountDownLatch(1)
            val writer = kotlin.concurrent.thread { runCatching { held.outputStream().use { out -> readerOpen.countDown(); release.await(); out.write("Synthetic file read across a sign-out".toByteArray()) } } }
            val notices = java.util.Collections.synchronizedList(mutableListOf<String>())
            val watch = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined).launch { vm.ui.map { it.notice }.distinctUntilChanged().collect { notices += it } }
            try {
                compose.onNodeWithTag("composer-attach").performClick()
                compose.onNodeWithTag("attach-files").performClick()
                await { compose.onAllNodesWithTag("attach-menu").fetchSemanticsNodes().isEmpty() }
                compose.runOnUiThread { picker.deliver(listOf(androidx.core.content.FileProvider.getUriForFile(app, app.packageName + ".files", held))) }
                await { readerOpen.count == 0L }
                // Back from the picker: the real reopen keeps the file still being read.
                val generation = BeaconViewModel::class.java.getDeclaredField("originGeneration").apply { isAccessible = true }
                val before = generation.getInt(vm)
                compose.runOnIdle { vm.foreground(false); vm.foreground(true) }
                compose.waitUntil(15_000) { generation.getInt(vm) != before && !vm.ui.value.loading && !vm.ui.value.restoringSession && vm.ui.value.authenticated }
                assertEquals("the reopen kept the file", 1, uploads.size)
                val out = compose.runOnIdle { vm.logout() }
                runBlocking { kotlinx.coroutines.withTimeout(30_000) { out.join() } }
                compose.waitUntil(15_000) { !vm.ui.value.authenticated }
                release.countDown()
                compose.waitUntil(15_000) { uploads.isEmpty() }
                compose.waitForIdle()
                assertFalse("a deliberate sign-out says nothing about the file: $notices", line in notices)
            } finally {
                watch.cancel()
                fixture.refuseConnection = false
                release.countDown()
                if (writer.isAlive) runCatching { android.system.Os.close(android.system.Os.open(held.path, android.system.OsConstants.O_RDONLY or android.system.OsConstants.O_NONBLOCK, 0)) }
                writer.join(10_000); held.delete()
            }
            receipts += "A deliberate sign-out while a file picked offline is still being read, kept across a reopen, ends it without saying the chat changed."
        }
    }

    private fun seedFailedColdPickerConnect(vm: BeaconViewModel, origin: String) {
        val cold = compose.runOnIdle { vm.connect(origin) }
        runBlocking { withTimeout(12_000) { cold.join() } }
        assertNull(vm.client)
        assertTrue(vm.ui.value.authenticated)
        HermesReach.answered(origin)
    }

    // UX-REVIEW2-129 P1-3 (Root msg_8d085edfe72a): with the offline banner on screen the notice bar doesn't repeat "Can't reach Hermes"; a screen
    // without the banner (the drawer over a phone's screen) keeps the line.
    @Test fun theOfflineBannerIsTheOnlyConnectionLineWhereItShows() = withFixture { vm, _ ->
        val error = dev.hermes.android.data.APP_CONNECTION_ERROR
        val line = shown(error)
        compose.runOnIdle { flow<AppState>(vm, "_ui").value = vm.ui.value.copy(connected = false, loading = false) }
        await { compose.onAllNodesWithTag("beacon-offline-banner").fetchSemanticsNodes().isNotEmpty() }
        compose.runOnIdle { flow<AppState>(vm, "_ui").value = vm.ui.value.copy(error = error) }
        compose.waitForIdle()
        capture("offline-banner-only")
        // Red only for the line under a banner that is on screen: without the banner the line is the right thing to show.
        compose.onNodeWithTag("beacon-offline-banner").assertIsDisplayed()
        compose.onAllNodesWithText(line).assertCountEquals(0)
        await { vm.ui.value.error.isEmpty() }
        compose.onNodeWithTag("beacon-offline-banner").assertIsDisplayed()
        // A phone's drawer covers the banner: there the line still shows. (On a wide screen the drawer sits beside the banner.)
        if (compose.onAllNodesWithTag("beacon-persistent-navigation").fetchSemanticsNodes().isEmpty()) {
            compose.runOnIdle { vm.toggleSessions(true) }
            compose.waitForIdle()
            compose.runOnIdle { flow<AppState>(vm, "_ui").value = vm.ui.value.copy(error = error) }
            await { compose.onAllNodesWithText(line).fetchSemanticsNodes().isNotEmpty() }
            capture("offline-drawer-keeps-line")
            compose.runOnIdle { vm.toggleSessions(false) }
        }
    }

    @OptIn(androidx.compose.ui.test.ExperimentalTestApi::class) @Test fun imageClipboardPasteAttachesToTheComposerAndShowsAThumbnail() = withFixture { vm, fixture ->
        val image = File.createTempFile("clipboard-image-", ".png", File(app.cacheDir, "exports").apply { mkdirs() })
        Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888).apply {
            image.outputStream().use { assertTrue(compress(Bitmap.CompressFormat.PNG, 100, it)) }
            recycle()
        }
        val uri = androidx.core.content.FileProvider.getUriForFile(app, app.packageName + ".files", image)
        try {
            compose.runOnUiThread {
                app.getSystemService(ClipboardManager::class.java).setPrimaryClip(
                    ClipData.newUri(app.contentResolver, "Clipboard image", uri)
                )
            }
            compose.onNodeWithTag("message-input").performClick().performKeyInput {
                keyDown(Key.CtrlLeft); pressKey(Key.V); keyUp(Key.CtrlLeft)
            }
            await { vm.attachments.value.any { it.string("name") == image.name } }
            assertEquals("Image paste attaches without inserting a URI or path into the draft", "", vm.composer.value.text)
            compose.onNodeWithTag("composer-attachments").assertIsDisplayed()
            await { compose.onAllNodesWithTag("pending-attachment-thumbnail", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("pending-attachment-thumbnail", useUnmergedTree = true).assertIsDisplayed()
            val attachment = vm.attachments.value.single()
            assertEquals("image/png", attachment.string("mime"))
            assertEquals(fixture.scope.session("chat-a").key, attachment.string("scope_key"))
            assertFalse(attachment.has("staged_base64"))
            assertArrayEquals(image.readBytes(), requireNotNull(ChatAttachmentStore.file(attachment, fixture.scope.session("chat-a"))).readBytes())
            assertFalse(fixture.requests.any { it.string("path") == "/api/upload" || it.string("method") == "prompt.submit" })
        } finally {
            ChatAttachmentStore.deleteAll(vm.attachments.value.filter { it.string("name") == image.name })
            compose.runOnUiThread { app.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("", "")) }
            image.delete()
        }
    }

    @Test fun historyImageReferenceShowsOnlyItsSafeFilename() = withFixture { vm, _ ->
        val path = "C:\\SyntheticOwner\\Documents\\.beacon-attachments\\123e4567-e89b-12d3-a456-426614174000-private-photo.png"
        compose.runOnIdle {
            flow<ChatState>(vm, "_chat").value = vm.chat.value.copy(messages = listOf(
                Message("history-image", "user", "Please check this image:\n@image:$path\nThanks")
            ))
        }
        await { compose.onAllNodesWithText("private-photo.png").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("private-photo.png").performScrollTo().assertIsDisplayed()
        compose.onAllNodesWithText(path, substring = true).assertCountEquals(0)
        // Long press already opens More; tapping its anchor again would dismiss the popup.
        compose.onNodeWithTag("message-bubble:history-image").performTouchInput { longClick() }
        compose.onNodeWithTag("message-copy:history-image").performClick()
        val copied = requireNotNull(app.getSystemService(ClipboardManager::class.java).primaryClip).getItemAt(0).coerceToText(app).toString()
        assertFalse(copied.contains(path))
    }

    @Test fun interruptedTurnShowsStoppedInsteadOfHermesError() = withFixture { vm, _ ->
        compose.runOnIdle {
            flow<ChatState>(vm, "_chat").value = vm.chat.value.copy(messages = listOf(
                Message("stopped-turn", "assistant", "Operation interrupted: waiting for model response (6.8s elapsed).")
            ))
        }
        await { compose.onAllNodesWithTag("message-stopped:stopped-turn").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("message-stopped:stopped-turn").performScrollTo().assertTextEquals("Stopped")
        compose.onAllNodesWithText("Operation interrupted", substring = true).assertCountEquals(0)
    }

    @Test fun earlierMessageReasoningStaysAboveItsAnswerAndSphereOnlyShowsWhenEmpty() = withFixture { vm, _ ->
        compose.runOnIdle {
            flow<ChatState>(vm, "_chat").value = vm.chat.value.copy(messages = listOf(
                Message("reasoned-answer", "assistant", "The answer is ready.", reasoning = "Reasoning stays with this message.")
            ))
        }
        await { compose.onAllNodesWithTag("message-reasoning:reasoned-answer").fetchSemanticsNodes().isNotEmpty() }
        val reasoning = compose.onNodeWithTag("message-reasoning:reasoned-answer").performScrollTo().fetchSemanticsNode().boundsInRoot
        val answer = compose.onNodeWithTag("message-bubble:reasoned-answer").performScrollTo().fetchSemanticsNode().boundsInRoot
        assertTrue("Reasoning belongs above its answer", reasoning.top < answer.top)
        compose.onNodeWithTag("message-bubble:reasoned-answer").performScrollTo().performTouchInput { longClick() }
        compose.onNodeWithTag("message-actions-more:reasoned-answer").performClick()
        compose.onNodeWithTag("copy-source-action").performScrollTo()
        compose.onNodeWithTag("copy-source-action").performClick()
        compose.onAllNodesWithTag("chat-sphere-background").assertCountEquals(0)
        compose.runOnIdle { flow<ChatState>(vm, "_chat").value = vm.chat.value.copy(messages = emptyList()) }
        await { compose.onAllNodesWithText("Nothing to show here yet").fetchSemanticsNodes().isNotEmpty() }
        compose.onAllNodesWithTag("chat-sphere-empty").assertCountEquals(0)
        compose.runOnIdle {
            val id = vm.chat.value.sessionId
            flow<AppState>(vm, "_ui").value = vm.ui.value.copy(sessions = vm.ui.value.sessions.map { row -> if (sessionRowId(row) == id) JSONObject(row.toString()).put("message_count", 0) else row })
            flow<ChatState>(vm, "_chat").value = vm.chat.value.copy(raw = JSONObject(vm.chat.value.raw.toString()).put("message_count", 0))
        }
        await { compose.onAllNodesWithTag("chat-sphere-empty").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("chat-sphere-empty").assertIsDisplayed()
        compose.onAllNodesWithTag("chat-sphere-background").assertCountEquals(0)
        compose.onAllNodesWithText("Model", substring = false).assertCountEquals(0)
        compose.onAllNodesWithText("Effort", substring = false).assertCountEquals(0)
    }

    private fun launchCamera(picker: PickerRegistry): File {
        picker.intent = null
        compose.onNodeWithTag("composer-attach").performClick()
        compose.onNodeWithTag("attach-camera").performClick()
        if (picker.intent?.action.orEmpty().contains("REQUEST_PERMISSIONS")) compose.runOnIdle { picker.deliver(true) }
        await { picker.intent?.action == android.provider.MediaStore.ACTION_IMAGE_CAPTURE }
        @Suppress("DEPRECATION")
        val output = requireNotNull(picker.intent?.getParcelableExtra<Uri>(android.provider.MediaStore.EXTRA_OUTPUT))
        return File(app.cacheDir, "camera/${requireNotNull(output.lastPathSegment)}").also { assertTrue(it.isFile) }
    }

    @Test fun cancellingCameraDeletesOnlyItsReservation() {
        val picker = PickerRegistry(app)
        withFixture(picker) { vm, _ ->
            val photo = launchCamera(picker)
            val other = File.createTempFile("other-shot-", ".jpg", photo.parentFile).apply { writeText("another reservation") }
            try {
                compose.runOnIdle { picker.deliver(Activity.RESULT_CANCELED) }
                assertFalse("Cancel left its reservation", photo.exists())
                assertEquals("another reservation", other.readText())
                assertTrue(vm.attachments.value.isEmpty())
            } finally {
                photo.delete()
                other.delete()
            }
        }
    }

    // The launching task owns the result until the composer adopts or cancels it (REVIEW-DELTA21 MUST 2).
    @Test fun aCameraReservationKeepsItsPendingMarkerUntilAdoptionAndClearsItOnCancel() {
        val picker = PickerRegistry(app)
        withFixture(picker) { vm, _ ->
            val bytes = byteArrayOf(-1, -40, -1, -39)
            val shot = launchCamera(picker)
            val marker = cameraPendingMarker(shot)
            var cancelled: File? = null
            try {
                assertTrue("the launching task owns the pending result", marker.isFile)
                assertEquals(compose.activity.taskId.toString(), marker.readText())
                shot.writeBytes(bytes)
                compose.runOnIdle { picker.deliver(Activity.RESULT_OK) }
                await { vm.attachments.value.isNotEmpty() && vm.attachmentPreparation.value.isEmpty() }
                val adopted = vm.attachments.value.size
                compose.waitUntil("the adopted result clears its marker", 10_000) { !marker.exists() }
                assertFalse("adoption removes the reservation", shot.exists())

                cancelled = launchCamera(picker)
                val cancelMarker = cameraPendingMarker(cancelled)
                assertTrue("a new reservation gets its own marker", cancelMarker.isFile)
                compose.runOnIdle { picker.deliver(Activity.RESULT_CANCELED) }
                compose.waitUntil("Cancel removes the reservation and its marker", 10_000) { !cancelled.exists() && !cancelMarker.exists() }
                assertEquals("Cancel adds no chip next to the adopted one", adopted, vm.attachments.value.size)
            } finally {
                shot.delete()
                marker.delete()
                cancelled?.let { cameraPendingMarker(it).delete(); it.delete() }
            }
        }
    }

    @Test fun aCameraPhotoFromAnotherChatIsRefusedAndDeletesItsReservation() {
        val picker = PickerRegistry(app)
        withFixture(picker) { vm, fixture ->
            val photo = launchCamera(picker)
            try {
                photo.writeBytes(byteArrayOf(-1, -40, -1, -39))
                compose.runOnIdle {
                    field(vm, "sourceScope", fixture.scope.session("chat-b"))
                    flow<ChatState>(vm, "_chat").value = ChatState(sessionId = "chat-b")
                    picker.deliver(Activity.RESULT_OK)
                }
                assertEquals("The chat changed. Attach it again.", vm.ui.value.notice)
                assertTrue(vm.attachments.value.isEmpty())
                assertFalse("A stale camera result left its reservation", photo.exists())
            } finally { photo.delete() }
        }
    }

    // fix20b item C: a swept reservation must name the phone's read failure, not a chat or connection change.
    @Test fun aSucceededCameraShotWhoseReservationIsGoneSaysTheFileCannotBeOpened() {
        val picker = PickerRegistry(app)
        withFixture(picker) { vm, _ ->
            val photo = launchCamera(picker)
            val words = "Camera result check"
            compose.runOnIdle { vm.composer(TextFieldValue(words)) }
            try {
                assertTrue("the reservation is gone", photo.delete())
                compose.runOnIdle { picker.deliver(Activity.RESULT_OK) }
                compose.waitUntil("the missing reservation reports its error row", 10_000) {
                    vm.attachmentPreparation.value.any { it.string("status") == "error" }
                }
                val row = vm.attachmentPreparation.value.single()
                assertEquals(photo.name, row.string("name"))
                assertEquals("Can't open this file on this phone.", row.string("error"))
                val visible = attachmentPreparationLabel(row.string("name"), row.string("status"), row.string("error"))
                InstrumentationRegistry.getInstrumentation().sendStatus(2, android.os.Bundle().apply {
                    putString("fix20b_camera", "line='$visible' chips=${vm.attachments.value.size} composer='${vm.composer.value.text}' notice='${vm.ui.value.notice}'")
                })
                assertEquals("${photo.name} · Can't open this file on this phone.", visible)
                assertTrue("no photo chip replaced the reservation", vm.attachments.value.isEmpty())
                assertEquals(words, vm.composer.value.text)
                assertEquals("", vm.ui.value.notice)
            } finally { photo.delete() }
        }
    }

    @Test fun cameraResultRestoresItsConversationScopeAfterSavedStateRecreation() {
        val picker = PickerRegistry(app)
        val restoration = StateRestorationTester(compose)
        withFixture(picker, restoration) { vm, fixture ->
            val bytes = byteArrayOf(-1, -40, -1, -39)
            for (deferred in listOf(false, true)) {
                val prior = vm.attachments.value.size
                val photo = launchCamera(picker)
                try {
                    photo.writeBytes(bytes)
                    restoration.emulateSavedInstanceStateRestore()
                    compose.runOnIdle {
                        if (deferred) {
                            field(vm, "client", null)
                            field(vm, "cachedOwnerScope", null)
                            flow<AppState>(vm, "_ui").value = vm.ui.value.copy(connected = false)
                        }
                        picker.deliver(Activity.RESULT_OK)
                    }
                    if (deferred) {
                        // The deferred result keeps its file while the restored chat is still connecting.
                        compose.waitForIdle()
                        assertEquals(prior, vm.attachments.value.size)
                        assertArrayEquals(bytes, photo.readBytes())
                        compose.runOnIdle {
                            field(vm, "client", fixture.client)
                            flow<AppState>(vm, "_ui").value = vm.ui.value.copy(connected = true)
                        }
                    }
                    await { vm.attachments.value.size == prior + 1 && vm.attachmentPreparation.value.isEmpty() }
                    val attachment = vm.attachments.value.last()
                    assertEquals(photo.name, attachment.string("name"))
                    val kept = requireNotNull(dev.hermes.android.data.ChatAttachmentStore.file(attachment, fixture.scope.session("chat-a")))
                    assertArrayEquals(bytes, kept.readBytes())
                    compose.waitUntil("the shot loses its reservation after adoption", 10_000) { !photo.exists() }
                } finally { photo.delete() }
            }
        }
    }

    @Test fun keptPhotoPreviewsApplyTheInlineByteCeilingsBeforeOpeningTheFile() {
        val scope = Scope("https://ui-fixture.invalid", "synthetic-owner", "default", "preview-limit")
        val store = dev.hermes.android.data.ChatAttachmentStore
        for ((maxChars, maxBytes) in listOf(16 * 1024 * 1024 to 12L * 1024 * 1024, 24 * 1024 * 1024 to 18L * 1024 * 1024)) {
            fun keep(size: Long): Pair<JSONObject, File> {
                val png = File.createTempFile("photo-preview-", ".png", app.cacheDir)
                try {
                    val bitmap = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888)
                    try { png.outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) } }
                    finally { bitmap.recycle() }
                    java.io.RandomAccessFile(png, "rw").use { it.setLength(size) }
                    val id = java.util.UUID.randomUUID().toString()
                    val item = json("id" to id, "staged_file" to true, "scope_key" to scope.key, "mime" to "image/png")
                    return item to store.adopt(png, id, scope)
                } finally { png.delete() }
            }
            val (within, allowedFile) = keep(maxBytes)
            val (over, oversizedFile) = keep(maxBytes + 1)
            val openedSmall = java.util.concurrent.CountDownLatch(1)
            val openedOversized = java.util.concurrent.atomic.AtomicBoolean()
            val observer = object : android.os.FileObserver(requireNotNull(allowedFile.parentFile), android.os.FileObserver.OPEN) {
                override fun onEvent(event: Int, path: String?) {
                    if (path == oversizedFile.name) openedOversized.set(true)
                    if (path == allowedFile.name) openedSmall.countDown()
                }
            }
            observer.startWatching()
            try {
                val overPreview = dev.hermes.android.ui.decodeChatAttachmentBitmap(over, scope, 96, maxChars)
                val withinPreview = dev.hermes.android.ui.decodeChatAttachmentBitmap(within, scope, 96, maxChars)
                overPreview?.recycle()
                withinPreview?.recycle()
                assertNotNull("A kept PNG at the ceiling shows a thumbnail", withinPreview)
                assertTrue("The watcher sees the permitted preview open the PNG", openedSmall.await(5, java.util.concurrent.TimeUnit.SECONDS))
                assertNull("A kept PNG above the ceiling uses its filename", overPreview)
                assertFalse("The oversized PNG was opened for preview", openedOversized.get())
            } finally {
                observer.stopWatching()
                allowedFile.delete()
                oversizedFile.delete()
            }
        }
    }

    @Test fun attachmentCheckMeasuresTheRealAndroidSendReceipt() {
        // Android org.json writes '/' as '\/', and the receipt nests the draft as a JSON string, so base64 grows past the 4/3 estimate.
        val scope = Scope("https://ui-fixture.invalid", "synthetic-owner", "default", "attachment-budget")
        val random = java.util.Random(7)
        fun send(fileBytes: Int) = PendingSend.create(scope, dev.hermes.android.core.Draft("A short message", attachments = listOf(json("id" to "id", "name" to "photo.jpg", "mime" to "image/jpeg",
            "staged_base64" to android.util.Base64.encodeToString(ByteArray(fileBytes).also(random::nextBytes), android.util.Base64.NO_WRAP)))))
        try {
            val fits = send(11 * 1024 * 1024)
            assertTrue(attachmentFitsLocalCheckpoint(fits))
            runBlocking { app.cache.write(scope, "pending", fits.encode(), true) }
            // 11.7 MiB passed the old estimate but cannot be saved as a receipt.
            val tooLarge = send(11 * 1024 * 1024 + 700 * 1024)
            assertFalse(attachmentFitsLocalCheckpoint(tooLarge))
            assertTrue(runCatching { runBlocking { app.cache.write(scope, "pending", tooLarge.encode(), true) } }.isFailure)
            receipts += "The attachment limit measures the real encoded send receipt: what it admits can be saved, what it refuses cannot."
        } finally { runBlocking { app.cache.delete(scope, "pending") } }
    }

    @Test fun aKeptPickChargesAndroidsEscapedInlineReceiptBytes() {
        val scope = Scope("https://ui-fixture.invalid", "synthetic-owner", "default", "attachment-budget")
        val bytes = ByteArray(32_770) { if (it % 3 == 0) 0xff.toByte() else it.toByte() }
        val file = File.createTempFile("picked-budget-", ".bin", app.cacheDir)
        try {
            file.writeBytes(bytes)
            val kept = ChatAttachmentStore.picked(file, "picked.bin", "application/octet-stream", scope, null)
            val inline = kept.copy().apply {
                remove(dev.hermes.android.data.INLINE_RECEIPT_BYTES); remove("staged_file"); remove("size")
                put("staged_base64", android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP))
            }
            fun receipt(attachment: JSONObject) = PendingSend("same-send", scope, Draft(attachments = listOf(attachment)), createdAt = 1).encode().toByteArray().size
            val actual = receipt(inline) - receipt(inline.copy().put("staged_base64", ""))
            assertTrue(actual > inline.string("staged_base64").length)
            assertEquals(actual.toLong(), kept.getLong(dev.hermes.android.data.INLINE_RECEIPT_BYTES))
        } finally { file.delete() }
    }

    @Test fun idleSendTooLargeKeepsItsWordsAndPickUntilTheyFit() = withIdleBudgetPick { vm, fixture, file, headroom ->
        val scope = fixture.scope.session("chat-a")
        val projection = app.cache.javaClass.getDeclaredField("db").apply { isAccessible = true }.get(app.cache) as ProjectionDb
        val sql = projection.openHelper.writableDatabase
        val audit = "fix18a_pending_" + java.util.UUID.randomUUID().toString().replace("-", "")
        val key = "${scope.key}:${"pending".digest()}"
        try {
            sql.execSQL("CREATE TABLE $audit (written INTEGER NOT NULL)")
            sql.execSQL("CREATE TRIGGER ${audit}_observe AFTER INSERT ON projections WHEN new.`key` = '$key' " +
                "BEGIN INSERT INTO $audit VALUES (1); END")
            fun pendingWrites() = sql.query("SELECT COUNT(*) FROM $audit").use { check(it.moveToFirst()); it.getInt(0) }
            val oversized = "x".repeat(headroom + 768)
            submitIdleBudgetPick(vm, oversized)
            InstrumentationRegistry.getInstrumentation().sendStatus(2, android.os.Bundle().apply {
                putString("idle_receipt_writes", pendingWrites().toString())
                putString("idle_receipt_submits", fixture.requests.count { it.string("method") == "prompt.submit" }.toString())
            })
            assertEquals("Idle Send accepted the over-budget kept receipt", "Too large to send.", vm.ui.value.notice)
            assertEquals(oversized, vm.composer.value.text)
            assertEquals(file.string("id"), vm.attachments.value.single().string("id"))
            assertEquals(0, pendingWrites())
            assertNull(runBlocking { app.cache.read(scope, "pending") })
            assertTrue(fixture.requests.none { it.string("method") in setOf("image.attach_bytes", "prompt.submit") })

            val fits = "x".repeat(headroom - 768)
            submitIdleBudgetPick(vm, fits)
            val prompt = fixture.requests.single { it.string("method") == "prompt.submit" }
            assertEquals(fits, prompt.getJSONObject("params").string("text"))
            assertTrue(pendingWrites() > 0)
        } finally {
            sql.execSQL("DROP TRIGGER IF EXISTS ${audit}_observe")
            sql.execSQL("DROP TABLE IF EXISTS $audit")
        }
    }

    @Test fun idleSendThatCrossesTheBudgetOnlyAfterStagingKeepsItsRow() = withIdleBudgetPick { vm, fixture, file, headroom ->
        val scope = fixture.scope.session("chat-a")
        // The preparing receipt fits by 32 bytes. The fixture's staged image reference adds more than that.
        val words = "x".repeat(headroom - 32)
        submitIdleBudgetPick(vm, words)
        assertEquals(1, fixture.requests.count { it.string("method") == "image.attach_bytes" })
        InstrumentationRegistry.getInstrumentation().sendStatus(2, android.os.Bundle().apply {
            putString("staged_receipt_submits", fixture.requests.count { it.string("method") == "prompt.submit" }.toString())
        })
        assertEquals("Idle Send accepted the oversized staged receipt", "Too large to send.", vm.ui.value.notice)
        assertTrue(fixture.requests.none { it.string("method") == "prompt.submit" })
        assertNull(runBlocking { app.cache.read(scope, "pending") })
        val saved = runBlocking { app.cache.read(scope, "draft") }?.let(Draft::decodeStored)
        val refused = checkNotNull(saved).queued.single()
        assertTrue(refused.notSent())
        assertEquals(words, refused.text)
        assertEquals(file.string("id"), refused.attachments.single().string("id"))
        assertNotNull(ChatAttachmentStore.file(refused.attachments.single(), scope))
        compose.onNodeWithTag("queue-retry:${refused.id}").assertIsDisplayed()
        compose.onNodeWithTag("queue-remove:${refused.id}").assertIsDisplayed()

        val next = QueuedMessage("Send the row after the staged refusal")
        runBlocking { app.cache.changeBox(scope) { it?.copy(queued = it.queued + next) } }
        val send = compose.runOnIdle {
            flow<ChatState>(vm, "_chat").let { it.value = it.value.copy(queued = it.value.queued + next) }
            vm.send(next)
        }
        runBlocking { withTimeout(30_000) { send.join() } }
        val prompt = fixture.requests.single { it.string("method") == "prompt.submit" }
        assertEquals(next.text, prompt.getJSONObject("params").string("text"))
    }

    private fun submitIdleBudgetPick(vm: BeaconViewModel, words: String) {
        val send = compose.runOnIdle { vm.composer(TextFieldValue(words)); vm.send() }
        runBlocking { withTimeout(45_000) { send.join() } }
    }

    private fun withIdleBudgetPick(block: (BeaconViewModel, NativeExperienceFixture, JSONObject, Int) -> Unit) =
        withFixture(canonical = true) { vm, fixture ->
            val scope = fixture.scope.session("chat-a")
            val source = File.createTempFile("idle-budget-", ".png", File(app.cacheDir, "exports").apply { mkdirs() })
            var kept: File? = null
            try {
                runBlocking {
                    app.cache.delete(scope, "draft")
                    app.cache.delete(scope, "pending")
                }
                val bitmap = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
                try { source.outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) } }
                finally { bitmap.recycle() }
                // Android's escaped base64 of the trailing bytes takes nearly the whole receipt budget.
                source.appendBytes(ByteArray(3 * 1024 * 1024 - 2048 - source.length().toInt()) { 0xff.toByte() })
                val uri = androidx.core.content.FileProvider.getUriForFile(app, "${app.packageName}.files", source)
                val pick = compose.runOnIdle { vm.upload(uri) }
                runBlocking { withTimeout(30_000) { pick.join() } }
                val file = vm.attachments.value.single()
                kept = checkNotNull(ChatAttachmentStore.file(file, scope))
                val chargeKey = dev.hermes.android.data.INLINE_RECEIPT_BYTES
                val inline = file.copy().apply {
                    remove(chargeKey)
                    remove("staged_file")
                    remove("size")
                    put("staged_base64", "")
                }
                val state = vm.chat.value
                val draft = Draft(attachments = listOf(inline), anchor = state.anchor, anchorOffset = state.anchorOffset, anchorId = state.anchorId)
                val preparing = PendingSend.create(scope, draft).copy(state = SEND_PREPARING,
                    afterRowId = pendingSendBoundary(state.messages), model = state.raw.string("model"), provider = state.raw.string("model_provider"))
                val headroom = dev.hermes.android.data.MAX_PROJECTION_BYTES - dev.hermes.android.data.APP_CIPHER_OVERHEAD -
                    preparing.encode().toByteArray().size - file.getInt(chargeKey)
                assertTrue(headroom in 769..49_232)
                block(vm, fixture, file, headroom)
            } finally {
                kept?.delete()
                source.delete()
                runBlocking {
                    app.cache.delete(scope, "draft")
                    app.cache.delete(scope, "pending")
                }
            }
        }

    @Test fun aReopenedFilesPageShowsTheSavedListingAtOnceThenTheFreshOne() {
        val restoration = StateRestorationTester(compose)
        withFixture(restoration = restoration) { vm, fixture ->
            compose.runOnIdle { vm.navigate("Files") }
            await { vm.data.value["files"] != null && "files" !in vm.refreshing.value }
            compose.onNodeWithText("notes.md").assertExists()
            runBlocking { vm.screens.flush(fixture.scope) }
            assertNotNull("the listing is kept on the phone", runBlocking { app.cache.read(fixture.scope.copy(profile = "", session = ""), "screens") })
            compose.runOnIdle { vm.tab("Chat") }
            // A restart keeps only what is saved: nothing in memory, a fresh cache object reading the stored row, a new composition.
            compose.runOnIdle {
                field(vm, "screens", dev.hermes.android.data.ScreenCache(read = { app.cache.read(it, "screens") }, write = { scope, value -> app.cache.write(scope, "screens", value) },
                    drop = { app.cache.delete(it, "screens") }, jobs = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob())))
                flow<Map<String, JSONObject>>(vm, "_data").value = vm.data.value - "files"
                (BeaconViewModel::class.java.getDeclaredField("loadedAt").apply { isAccessible = true }.get(vm) as MutableMap<*, *>).clear()
                BeaconViewModel::class.java.getDeclaredMethod("hydrateScreens", fixture.scope.javaClass).apply { isAccessible = true }.invoke(vm, fixture.scope)
            }
            await { vm.data.value["files"] != null }
            fixture.workspaceFiles["fresh.txt"] = "new on the server"
            fixture.holdNextFileList.set(true)
            try {
                compose.runOnIdle { vm.navigate("Files") }
                restoration.emulateSavedInstanceStateRestore()
                assertTrue("The reopened page asks for a fresh listing",
                    fixture.fileListCaptured.await(5, java.util.concurrent.TimeUnit.SECONDS))
                // The fresh listing is still on its way: the saved one is already on screen, with no skeleton and no spinner,
                // only the 2dp bar a refresh over shown content uses.
                compose.onNodeWithText("notes.md").assertExists()
                compose.onAllNodes(hasTestTag("settings-skeleton") and hasAnyAncestor(hasTestTag("files-content")), useUnmergedTree = true).assertCountEquals(0)
                compose.onAllNodes(hasProgressBarRangeInfo(androidx.compose.ui.semantics.ProgressBarRangeInfo.Indeterminate) and hasAnyAncestor(hasTestTag("files-content")) and !hasTestTag("files-refreshing")).assertCountEquals(0)
                compose.onNodeWithTag("files-refreshing").assertExists()
                compose.onNodeWithText("fresh.txt").assertDoesNotExist()
            } finally { fixture.releaseFileList.countDown() }
            await { vm.data.value["files"]?.rows("entries")?.any { it.string("name") == "fresh.txt" } == true }
            compose.onNodeWithText("fresh.txt").assertExists()
            receipts += "A reopened Files page renders its saved listing at once, then replaces it with the fresh one."
            capture("precache-files-reopen")
        }
    }

    @Test fun workspaceMultiPickerRefreshesAfterAnOlderListingFinishes() {
        val picker = PickerRegistry(app)
        withFixture(picker) { vm, fixture ->
            val directory = File(app.cacheDir, "exports").apply { mkdirs() }
            val files = listOf("workspace-one.txt", "workspace-two.txt").map { File(directory, it).apply { writeText("Synthetic multi-file upload") } }
            try {
                compose.runOnIdle { vm.navigate("Files") }
                val folder = "C:/synthetic-workspace"
                await { vm.data.value["files"]?.string("_requested_path") == folder && "files" !in vm.refreshing.value }
                fixture.holdNextFileList.set(true)
                compose.runOnIdle { vm.load("files", "/api/pc/files", mapOf("path" to folder)) }
                assertTrue(fixture.fileListCaptured.await(5, java.util.concurrent.TimeUnit.SECONDS))
                compose.onNodeWithContentDescription("Upload to this folder").performClick()
                assertTrue(picker.intent!!.getBooleanExtra(Intent.EXTRA_ALLOW_MULTIPLE, false))
                compose.runOnUiThread { picker.deliver(files.map { androidx.core.content.FileProvider.getUriForFile(app, app.packageName + ".files", it) }) }
                await { fixture.workspaceFiles.size == 2 }
                val uploads = fixture.requests.filter { it.string("path") == "/api/files/upload-stream" }
                assertEquals(2, uploads.size)
                assertTrue(uploads.all { it.string("method") == "POST" && it.string("profile") == fixture.scope.profile })
                files.forEach { assertEquals(it.readText(), String(android.util.Base64.decode(fixture.workspaceFiles.getValue(it.name), android.util.Base64.NO_WRAP), Charsets.UTF_8)) }
                fixture.releaseFileList.countDown()
                await { vm.data.value["files"]?.rows("entries")?.map { it.string("name") }?.containsAll(files.map { it.name }) == true }
                files.forEach { compose.onNodeWithText(it.name).assertExists() }
                receipts += "Workspace multi-selection refreshes after both writes, even when an older listing is in flight."
                capture("workspace-multiple-files")
            } finally { fixture.releaseFileList.countDown(); files.forEach { it.delete() } }
        }
    }

    @Test fun chatApprovalsOnlyOfferAskFirstOrConfirmedYolo() = withFixture { vm, fixture ->
        fun open() {
            await { compose.onAllNodes(hasTestTag("composer-approvals") and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("composer-approvals").performClick()
            await { vm.data.value["picker:approvals"]?.string("session_id") == vm.chat.value.sessionId && "picker:approvals" !in vm.refreshing.value }
        }
        open()
        compose.onNodeWithTag("approval-mode-off").assertDoesNotExist()
        compose.onNodeWithTag("approval-mode-smart").assertDoesNotExist()
        compose.onNodeWithTag("approval-yolo").performScrollTo().performClick()
        compose.onNodeWithText("Skip approvals for this chat?").assertIsDisplayed()
        compose.onNodeWithText("Cancel").performClick()
        assertTrue(fixture.requests.none { it.string("method") == "config.set" })
        open(); compose.onNodeWithTag("approval-yolo").performScrollTo().performClick()
        compose.onNode(hasText("Skip approvals") and hasAnyAncestor(isDialog())).performClick()
        await { vm.data.value["picker:approvals"]?.optBoolean("session_bypass") == true }
        open(); compose.onNodeWithTag("approval-ask").performScrollTo().performClick()
        await { vm.data.value["picker:approvals"]?.let { it.optBoolean("session_status_known") && !it.optBoolean("session_bypass") } == true }
        val writes = fixture.requests.filter { it.string("method") == "config.set" }.map { it.getJSONObject("params") }
        assertEquals(listOf("1", "0"), writes.map { it.string("value") })
        assertTrue(writes.all { it.string("key") == "yolo" && it.string("scope") == "session" })
        assertEquals("manual", fixture.approvalMode)
        open(); compose.onNodeWithTag("approval-yolo").performScrollTo().performClick()
        compose.runOnIdle { vm.selectSession("chat-b") }
        await { vm.chat.value.sessionId == "chat-b" }
        compose.onNodeWithText("Skip approvals for this chat?").assertDoesNotExist()
        assertEquals(2, fixture.requests.count { it.string("method") == "config.set" })
        receipts += "Chat approvals only change session YOLO; enabling confirms, Ask first restores the profile policy, and switching chat cancels stale confirmation."
    }

    @Test fun synchronouslyRejectedReadAlwaysSettlesItsLoadingState() = withFixture { vm, _ ->
        compose.runOnIdle { vm.load("rejected-read", "/api/approval/mode", mapOf("profile" to "other")) }
        await { recordError(vm.data.value["rejected-read"]).isNotBlank() }
        assertFalse("A rejected read must not leave an endless loading indicator", "rejected-read" in vm.refreshing.value)
    }

    @Test fun scopedMetadataCacheReusesReadsAndInvalidatesAfterMutation() = withFixture { vm, fixture ->
        val path = "/api/tools/toolsets"
        runBlocking { vm.load("native-tools", path).join() }
        val before = fixture.requests.count { it.string("path") == path }
        val seen = java.util.concurrent.CopyOnWriteArrayList<Set<String>>()
        val observer = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined).launch { vm.refreshing.collect { seen += it } }
        try {
            runBlocking {
                vm.load("tool-alias", path, force = false).join()
                vm.load("native-tools", path, mapOf("profile" to "default"), force = false).join()
            }
            assertEquals(before, fixture.requests.count { it.string("path") == path })
            assertFalse(seen.any { "tool-alias" in it || "native-tools" in it })
            compose.runOnIdle { vm.storeData("tool-alias", vm.data.value.getValue("tool-alias").copy().put("_request_key", "different-resource").put("wrong_resource", true)) }
            runBlocking { vm.load("tool-alias", path, force = false).join() }
            assertFalse(vm.data.value.getValue("tool-alias").has("wrong_resource"))
            assertEquals(before, fixture.requests.count { it.string("path") == path })
            runBlocking {
                vm.action("/api/plugins/kanban/tasks", json("title" to "Synthetic cache invalidation"), refresh = false, successNotice = "").join()
                vm.load("native-tools", path, force = false).join()
            }
            assertEquals(before + 1, fixture.requests.count { it.string("path") == path })
            assertTrue("Still refreshing: ${vm.refreshing.value}", vm.refreshing.value.isEmpty())
            receipts += "Profile-scoped metadata is reused across UI aliases without loading pulses; an actual fixture mutation invalidates it and triggers a new read."
        } finally { observer.cancel() }
    }

    @Test fun backgroundCatalogFailureRetainsSuggestionsWithoutGlobalErrorOrAccidentalSend() = withFixture { vm, fixture ->
        runBlocking {
            vm.loadSlashCatalog(force = true).join()
            vm.action("/api/plugins/kanban/tasks", json("title" to "Synthetic catalog invalidation"), refresh = false, successNotice = "").join()
        }
        fixture.commandCatalogFailure = true
        runBlocking { vm.loadSlashCatalog().join() }
        val record = vm.data.value.getValue("slash:catalog")
        assertTrue(record.has("available"));assertFalse(record.optBoolean("available"))
        assertTrue(record.rows("commands").isNotEmpty())
        assertTrue(recordError(record).isNotBlank())
        assertTrue(vm.ui.value.error.isBlank())
        compose.runOnIdle { vm.composer(TextFieldValue("/help")) }
        compose.onNodeWithTag("message-send").performClick()
        assertFalse(fixture.requests.any { it.string("method") in setOf("command.dispatch", "prompt.submit") })
        assertEquals("/help", vm.composer.value.text)
        fixture.commandCatalogFailure = false
        compose.onNodeWithText("Retry commands").performScrollTo().performClick()
        await { recordError(vm.data.value["slash:catalog"]).isBlank() && vm.data.value["slash:catalog"]?.optBoolean("available") == true }
        receipts += "Background command metadata failures retain scoped suggestions quietly and never turn an unavailable slash command into an ordinary prompt; explicit retry recovers."
    }

    /** Review R25 Nice 1: a command the phone leaves out, typed by hand, is answered on the phone and never reaches the model as a message. */
    @Test fun aComputerOnlyCommandTypedByHandSaysSoAndSendsNothing() = withFixture { vm, fixture ->
        fixture.extraCommands = listOf("/copy" to "Copy the last assistant response to clipboard")
        try {
            runBlocking { vm.loadSlashCatalog(force = true).join() }
            await { vm.data.value["slash:catalog"]?.rows("commands")?.any { it.string("name") == "copy" } == true }
            compose.runOnIdle { vm.composer(TextFieldValue("/copy")) }
            compose.onNodeWithTag("message-send").performClick()
            await { vm.ui.value.notice == "This command works only on a computer." }
            assertEquals("/copy", vm.composer.value.text)
            assertFalse(fixture.requests.any { it.string("method") in setOf("prompt.submit", "slash.exec", "command.dispatch") })
        } finally { fixture.extraCommands = emptyList() }
        receipts += "A computer-only command typed by hand says it works only on a computer, keeps the draft and sends nothing."
    }

    /** Review R25 Should 4: a Hermes with session authority runs only its reviewed built-ins for a phone (gateway/session_commands.py), so only those are offered. */
    @Test fun onASharedGatewayTheCommandListHoldsOnlyWhatHermesRunsForThePhone() = withFixture { vm, fixture ->
        fixture.canonicalAuthority = true
        fixture.extraCommands = listOf("/new" to "Start a new session", "/history" to "Show conversation history", "/usage" to "Show token usage")
        // The app's socket learned "no authority" when it opened; the next one reads the new answer.
        compose.runOnIdle { vm.client?.closeNative() }
        try {
            runBlocking { vm.loadSlashCatalog(force = true).join() }
            await { vm.data.value["slash:catalog"]?.rows("commands")?.any { it.string("name") == "new" && it.has("runs") } == true }
            compose.runOnIdle { vm.composer(TextFieldValue("/")) }
            for (shown in listOf("/help", "/model", "/usage")) await { compose.onAllNodes(hasText(shown, substring = false) and hasAnyAncestor(hasTestTag("slash-suggestions")), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
            for (hidden in listOf("/new", "/history")) assertTrue(hidden, compose.onAllNodes(hasText(hidden, substring = false) and hasAnyAncestor(hasTestTag("slash-suggestions")), useUnmergedTree = true).fetchSemanticsNodes().isEmpty())
            compose.runOnIdle { vm.composer(TextFieldValue("/new")) }
            compose.onNodeWithTag("message-send").performClick()
            await { vm.ui.value.notice == "This command works only on a computer." }
            assertFalse(fixture.requests.any { it.string("method") in setOf("prompt.submit", "slash.exec", "command.dispatch") })
        } finally { fixture.canonicalAuthority = false; fixture.extraCommands = emptyList() }
        receipts += "On a shared gateway the command list holds only what Hermes runs for the phone; a refused built-in typed by hand sends nothing."
    }

    /** Owner-Hermes check of F9, K1: a long report opens whole in a dialog the owner closes, with its Markdown drawn, and the composer empties. */
    @Test fun aLongCommandReportOpensInADialogTheOwnerClosesAndTheComposerEmpties() = withFixture { vm, fixture ->
        fixture.extraCommands = listOf("/context" to "Show context usage")
        fixture.commandDispatchResult = json("type" to "exec", "output" to "**Context Window**\n\n" + (1..40).joinToString("\n") { "- Part $it: `${it * 300}` tokens" })
        try {
            runBlocking { vm.loadSlashCatalog(force = true).join() }
            await { vm.data.value["slash:catalog"]?.rows("commands")?.any { it.string("name") == "context" } == true }
            // As the command list inserts it: the name and a trailing space.
            compose.runOnIdle { vm.composer(TextFieldValue("/context ")) }
            compose.onNodeWithTag("message-send").performClick()
            await { compose.onAllNodesWithTag("command-report").fetchSemanticsNodes().isNotEmpty() }
            assertTrue(fixture.requests.any { it.string("method") == "command.dispatch" && it.getJSONObject("params").string("name") == "context" })
            compose.onNode(hasText("Context Window") and hasAnyAncestor(hasTestTag("command-report")), useUnmergedTree = true).assertExists()
            assertTrue("no raw Markdown is shown", compose.onAllNodes(hasText("**", substring = true) and hasAnyAncestor(hasTestTag("command-report")), useUnmergedTree = true).fetchSemanticsNodes().isEmpty())
            assertEquals("", vm.composer.value.text)
            assertTrue("the report is not also a notice", vm.ui.value.notice.isBlank())
            // It stays until the owner closes it.
            Thread.sleep(1_500)
            compose.onNodeWithTag("command-report").assertExists()
            compose.onNodeWithTag("command-report-close").performClick()
            await { compose.onAllNodesWithTag("command-report").fetchSemanticsNodes().isEmpty() }
        } finally { fixture.extraCommands = emptyList(); fixture.commandDispatchResult = null }
        receipts += "A long command report opens whole in a dialog with its Markdown drawn, stays until closed, and the composer empties."
    }

    @Test fun slashNamePrefixesPrecedeDescriptionsBeforeTheResultLimit() = withFixture { vm, fixture ->
        fixture.commandDistractors = 30
        runBlocking { vm.loadSlashCatalog(force = true).join() }
        compose.runOnIdle { vm.composer(TextFieldValue("/hel")) }
        compose.onNodeWithText("/help", substring = false).assertIsDisplayed()
        val help = compose.onNodeWithText("/help", substring = false).getUnclippedBoundsInRoot()
        val input = compose.onNodeWithTag("message-input").getUnclippedBoundsInRoot()
        assertTrue(help.bottom <= input.top)
        compose.onNodeWithText("/help", substring = false).performClick()
        assertEquals("/help ", vm.composer.value.text)
        assertFalse(fixture.requests.any { it.string("method") in setOf("command.dispatch", "prompt.submit") })
        receipts += "A real command-name prefix outranks more than twenty description matches before truncation; selection only prefills."
    }

    @Test fun botPollingKeepsRosterPositionAndStopsWhenBackgrounded() = withFixture { vm, fixture ->
        compose.runOnIdle { vm.toggleBotMode() }
        await { vm.ui.value.botModeEnabled && !vm.ui.value.botModeSwitching && vm.botMode.state.value.bots.isNotEmpty() }
        compose.runOnIdle { vm.openBotSpace("fixture-room") }
        await { vm.botMode.state.value.selectedSpace == "fixture-room" && !vm.botMode.state.value.loading }
        compose.runOnIdle { vm.toggleSessions(true) }
        compose.onNodeWithTag("bot-mode-sidebar").performScrollToNode(hasTestTag("bot-row-default"))
        val before = compose.onNodeWithTag("bot-row-default").getUnclippedBoundsInRoot()
        fixture.holdNextRoomRead.set(true)
        try {
            compose.runOnIdle { vm.botMode.refresh(silent = true) }
            assertTrue(fixture.roomReadCaptured.await(5, java.util.concurrent.TimeUnit.SECONDS))
            assertFalse(vm.botMode.state.value.loading)
            assertEquals(before, compose.onNodeWithTag("bot-row-default").getUnclippedBoundsInRoot())
            capture("background-refresh-stable")
        } finally { fixture.releaseRoomRead.countDown() }
        compose.activityRule.scenario.moveToState(androidx.lifecycle.Lifecycle.State.CREATED)
        val calls = fixture.requests.count { it.string("path").endsWith("/space/fixture-room") }
        Thread.sleep(3400)
        assertEquals(calls, fixture.requests.count { it.string("path").endsWith("/space/fixture-room") })
        compose.activityRule.scenario.moveToState(androidx.lifecycle.Lifecycle.State.RESUMED)
        await { fixture.requests.count { it.string("path").endsWith("/space/fixture-room") } > calls }
        receipts += "A held background room refresh preserves roster coordinates; polling pauses with Activity stop and resumes on return."
    }

    @Test fun arabicBotChatConflictUsesCatalogCopy() = assertArabicBotChatFailure(
        409 to json("detail" to "Synthetic Bot Chat conflict"),
        "This Bot Chat can't be opened right now.",
        "يتعذّر فتح محادثة الروبوت هذه الآن.",
    )

    @Test fun arabicMalformedBotChatReplyUsesCatalogCopy() = assertArabicBotChatFailure(
        200 to json("profile" to "coder", "title" to "Bot Chat"),
        "Couldn't open this Bot Chat.",
        "تعذّر فتح محادثة الروبوت هذه.",
    )

    private fun assertArabicBotChatFailure(response: Pair<Int, JSONObject>, english: String, arabic: String) {
        app.readTranslations()
        withFixture(language = "ar") { vm, fixture ->
            fixture.botChatResponse = response
            compose.runOnIdle { vm.toggleBotMode() }
            await { vm.ui.value.botModeEnabled && !vm.ui.value.botModeSwitching && vm.botMode.state.value.loaded && !vm.botMode.state.value.loading }
            compose.runOnIdle { vm.openBot(vm.botMode.state.value.bots.first { it.profile == "coder" }) }
            await { vm.botMode.state.value.error == english && !vm.botMode.state.value.loading }
            compose.onNodeWithTag("bot-chat-retry").assertIsDisplayed()
            compose.onNode(hasText(english) or hasText(arabic)).assertTextEquals(arabic)
        }
    }

    @Test fun botModeDrawerLeadsWithNewBotAndNewSpaceStartsFromASuggestedRoleAndLeavesByTheSwitch() = withFixture { vm, _ ->
        compose.runOnIdle { vm.toggleSessions(true) }
        val newChat = compose.onNodeWithTag("navigation-new-chat").getUnclippedBoundsInRoot()
        compose.onNodeWithTag("navigation-menu").performScrollToNode(hasTestTag("navigation-bots"))
        compose.onNodeWithTag("navigation-bots").performClick()
        await { vm.ui.value.botModeEnabled && !vm.ui.value.botModeSwitching && vm.botMode.state.value.bots.size == 2 && !vm.botMode.state.value.loading }
        // The two buttons are the size of New chat and New thread, and sit above the bots.
        val newBot = compose.onNodeWithTag("bot-mode-sidebar-new-bot").assertIsDisplayed().assertHeightIsAtLeast(48.dp).getUnclippedBoundsInRoot()
        val newSpace = compose.onNodeWithTag("bot-mode-sidebar-new-chat").assertIsDisplayed().assertHeightIsAtLeast(48.dp).getUnclippedBoundsInRoot()
        assertEquals((newChat.right - newChat.left).value, (newBot.right - newBot.left).value, 0.5f)
        assertEquals((newChat.bottom - newChat.top).value, (newBot.bottom - newBot.top).value, 0.5f)
        assertEquals(newBot.top.value, newSpace.top.value, 0.5f)
        assertTrue(newSpace.bottom <= compose.onNodeWithTag("bot-row-default").getUnclippedBoundsInRoot().top)
        // Bot Mode keeps the same eight slots as the normal drawer (Memory takes the Projects slot); Bots shows on.
        for (name in navigationTilesFor(true)) compose.onNodeWithTag("navigation-${name.lowercase()}").assertExists()
        compose.onNodeWithTag("navigation-bots").assertIsSelected().assertHeightIsAtLeast(48.dp)
        // A suggested role opens New bot with its name and role filled in; New bot alone opens it empty.
        compose.onNodeWithTag("bot-mode-sidebar").performScrollToNode(hasTestTag("bot-mode-suggested-role:researcher"))
        // The Bot Mode home behind the drawer offers the same starters; this test taps the drawer's one.
        compose.onNode(hasTestTag("bot-mode-suggested-role:researcher") and hasAnyAncestor(hasTestTag("bot-mode-sidebar"))).performClick()
        compose.onNodeWithTag("new-profile-name").assertTextContains("researcher")
        compose.onNodeWithTag("new-profile-role").assertTextContains("Finds sources and sums them up.")
        compose.onNodeWithTag("new-profile-create").assertIsEnabled()
        compose.onNodeWithText("Cancel").performClick()
        compose.onAllNodesWithTag("new-profile-name").assertCountEquals(0)
        compose.onNodeWithTag("bot-mode-sidebar").performScrollToNode(hasTestTag("bot-mode-sidebar-new-bot"))
        compose.onNodeWithTag("bot-mode-sidebar-new-bot").performClick()
        compose.onNodeWithTag("new-profile-name").assertIsDisplayed()
        compose.onNodeWithTag("new-profile-create").assertIsNotEnabled()
        compose.onNodeWithText("Cancel").performClick()
        capture("bot-mode-drawer-top")
        // One tap on the Bots tile leaves Bot Mode and the normal drawer is back.
        compose.onNodeWithTag("navigation-bots").performClick()
        await { !vm.ui.value.botModeEnabled && !vm.ui.value.botModeSwitching }
        compose.onNodeWithTag("navigation-new-chat").assertIsDisplayed()
        compose.onNodeWithTag("navigation-new-thread").assertIsDisplayed()
        for (name in navigationTiles) compose.onNodeWithTag("navigation-${name.lowercase()}").assertExists()
        compose.onAllNodesWithTag("bot-mode-sidebar-new-bot").assertCountEquals(0)
        compose.onNodeWithTag("navigation-bots").assertIsNotSelected()
        receipts += "Bot Mode's drawer leads with New bot and New space, a suggested role fills New bot, and the switch restores the normal drawer."
    }

    @Test fun botModeToggleRestoresProfileChatDraftAndHistory() = withFixture { vm, fixture ->
        saveColdReconnectSignIn(vm)
        fixture.client.markAuthPersisted(app.auth.read(fixture.scope.origin).signInAdmission)
        showProfileDisplayNames(vm, fixture)
        fun toggle() {
            compose.onNodeWithTag(if (vm.ui.value.botModeEnabled) "bot-mode-sidebar" else "navigation-menu").performScrollToNode(hasTestTag("navigation-bots"))
            compose.onNodeWithTag("navigation-bots").performClick()
        }
        fun coder() {
            compose.onNodeWithTag("bot-mode-sidebar").performScrollToNode(hasTestTag("bot-row-coder"))
            compose.onNodeWithTag("bot-row-coder").performClick()
        }
        compose.runOnIdle { vm.composer(TextFieldValue("Normal chat draft")); vm.toggleSessions(true) }
        // While history search has text the destinations fold away, so tiles are read and Bot Mode entered with the search closed.
        val normalTiles = navigationTiles.associateWith { compose.onNodeWithTag("navigation-${it.lowercase()}").getUnclippedBoundsInRoot() }
        toggle()
        await { vm.ui.value.botModeEnabled && !vm.ui.value.botModeSwitching && vm.botMode.state.value.bots.size == 2 }
        // Bot Mode keeps the tiles exactly where they were: New bot and New space take the place of New chat and New thread.
        for ((name, before) in normalTiles) assertEquals("$name moved when Bot Mode opened", before, compose.onNodeWithTag("navigation-${navigationBotTile(name).lowercase()}").getUnclippedBoundsInRoot())
        compose.onNodeWithTag("bot-mode-sidebar-new-bot").assertIsDisplayed()
        compose.onNodeWithTag("bot-mode-sidebar-new-chat").assertIsDisplayed()
        receipts += "Bot Mode's drawer leads with New bot and New space and keeps every tile in place."
        // The switch shows Bot Mode as selected, and no "On" text stretches it.
        compose.onNodeWithTag("navigation-bots").assertIsSelected()
        compose.onNodeWithText("On").assertDoesNotExist()
        compose.onNodeWithTag("navigation-mode-chats").assertDoesNotExist()
        compose.onNodeWithTag("bot-mode-sidebar").performScrollToNode(hasTestTag("bot-row-coder"))
        compose.onNodeWithTag("bot-row-coder").assertTextContains("Code profile")
        compose.onNodeWithText("Search chats").assertDoesNotExist()
        capture("bot-mode-toggle-on")
        coder()
        await { vm.ui.value.profile == "coder" && vm.botMode.state.value.activeBot?.profile == "coder" }
        assertEquals("bot-coder", vm.chat.value.sessionId)
        androidx.test.espresso.Espresso.closeSoftKeyboard()
        androidx.test.espresso.Espresso.pressBack()
        await { vm.botMode.state.value.activeBot == null }
        assertTrue(vm.ui.value.botModeEnabled)
        compose.runOnIdle { vm.toggleSessions(true) }; coder()
        await { vm.botMode.state.value.activeBot?.profile == "coder" }
        compose.runOnIdle { vm.composer(TextFieldValue("Coder bot draft")); vm.toggleSessions(true) }
        toggle()
        await { !vm.ui.value.botModeEnabled && !vm.ui.value.botModeSwitching }
        assertEquals("default", vm.ui.value.profile)
        assertEquals("chat-a", vm.chat.value.sessionId)
        assertEquals("Normal chat draft", vm.composer.value.text)
        compose.onNodeWithTag("navigation-bots").assertIsNotSelected()
        // Leaving Bot Mode brings the tile grid back at the widths it had before.
        for (name in navigationTiles) {
            val bounds = compose.onNodeWithTag("navigation-${name.lowercase()}").getUnclippedBoundsInRoot()
            assertEquals("Menu tile width changed for $name", (normalTiles.getValue(name).right - normalTiles.getValue(name).left).value, (bounds.right - bounds.left).value, 0.5f)
        }
        receipts += "Leaving Bot Mode restores the normal drawer's tile grid at its original widths."
        // History search folds the destinations away, so it is typed here, after leaving Bot Mode.
        compose.onNodeWithTag("history-search-toggle").performClick()
        compose.onNodeWithText("Search chats").performTextInput("Travel")
        await { vm.ui.value.query == "Travel" }
        compose.onNodeWithTag("navigation-menu").performScrollToNode(hasText("Travel"))
        // The chat header now names Travel as chat-a's project too, so look only inside the menu.
        compose.onNode(hasText("Travel", substring = false) and hasAnyAncestor(hasTestTag("navigation-menu"))).assertExists()
        assertEquals(0, fixture.requests.count { it.string("method") == "session.create" })
        capture("bot-mode-toggle-restored")
        compose.onNodeWithTag("history-search-close").performClick()
        toggle()
        await { vm.ui.value.botModeEnabled && !vm.ui.value.botModeSwitching }
        coder()
        await { vm.botMode.state.value.activeBot?.profile == "coder" }
        assertEquals("Coder bot draft", vm.composer.value.text)
        compose.runOnIdle { vm.openBotSpace("fixture-room") }
        await { vm.botMode.state.value.selectedSpace == "fixture-room" && !vm.botMode.state.value.loading }
        compose.onNodeWithTag("bot-shared-composer").performTextInput("Shared room draft")
        capture("bot-mode-shared-space")
        compose.runOnIdle { vm.toggleBotMode() }
        await { !vm.ui.value.botModeEnabled && !vm.ui.value.botModeSwitching }
        assertEquals("Normal chat draft", vm.composer.value.text)
        assertEquals(0, fixture.requests.count { it.string("path").endsWith("/messages") && it.string("method") == "POST" })
        receipts += "Bot Mode visibly toggles, opens a different profile's permanent chat, preserves both unsent drafts, restores normal profile and chat, and never auto-sends or creates a normal session."
    }

    private fun retiredBotExit(switchProfile: Boolean, holdDelete: Boolean) = withFixture { vm, fixture ->
        val owner = fixture.scope
        val original = owner.session("chat-a")
        val cacheOnlyText = "Saved transcript for the held exit"
        val oldAdmission = app.auth.read(owner.origin).signInAdmission
        val open = compose.runOnIdle { vm.toggleBotMode() }
        runBlocking { withTimeout(15_000) { open.join() } }
        if (switchProfile) {
            await { vm.botMode.state.value.bots.any { it.profile == "coder" } }
            compose.runOnIdle { vm.openBot(vm.botMode.state.value.bots.single { it.profile == "coder" }) }
            await { vm.ui.value.profile == "coder" && vm.botMode.state.value.activeBot?.profile == "coder" }
        } else compose.runOnIdle {
            field(vm, "sourceScope", owner.session("chat-b"))
            flow<ChatState>(vm, "_chat").value = ChatState(sessionId = "chat-b")
        }
        val marker = requireNotNull(runBlocking { app.cache.read(owner, "bot-mode-return") })
        runBlocking {
            val cached = fixture.snapshot(original.session).put("messages", JSONArray().put(json("role" to "user", "text" to cacheOnlyText, "row_id" to 81)))
            app.cache.write(original, "session", cached.toString())
        }
        val replacement = JSONObject(marker).put("query", "Replacement search").toString()
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        try {
            if (holdDelete) app.cache.beforeDeleteForTest = { scope, kind ->
                if (scope == owner && kind == "bot-mode-return" && entered.complete(Unit)) release.await()
            }
            else vm.restoreReadGateForTest = { scope -> if (scope == original && entered.complete(Unit)) release.await() }
            val exit = compose.runOnIdle { vm.toggleBotMode() }
            runBlocking {
                withTimeout(15_000) { entered.await() }
                assertEquals("A legitimate profile switch already finished", owner.profile, app.auth.read(owner.origin).profile)
                assertSame(oldAdmission, app.auth.read(owner.origin).signInAdmission)
                app.auth.persist(app.auth.read(owner.origin))
                app.cache.write(owner, "bot-mode-return", replacement, protected = true)
                release.complete(Unit)
                withTimeout(10_000) { exit.join() }
                assertEquals("The replacement marker survives", replacement, app.cache.read(owner, "bot-mode-return"))
            }
            assertTrue("The retired exit does not publish normal mode", vm.ui.value.botModeEnabled)
            assertEquals("More", vm.ui.value.tab)
            if (!holdDelete) assertTrue("The retired read does not paint the old transcript", vm.chat.value.messages.none { it.text == cacheOnlyText })
        } finally {
            release.complete(Unit)
            vm.restoreReadGateForTest = null
            app.cache.beforeDeleteForTest = null
            runBlocking { app.cache.delete(owner, "bot-mode-return") }
        }
    }

    @Test fun botModeSameProfileSelectionCannotPublishAfterReplacement() = retiredBotExit(false, false)
    @Test fun botModeSameProfileDeleteCannotRemoveAReplacementMarker() = retiredBotExit(false, true)
    @Test fun botModeSwitchedProfileSelectionCannotPublishAfterReplacement() = retiredBotExit(true, false)
    @Test fun botModeSwitchedProfileDeleteCannotRemoveAReplacementMarker() = retiredBotExit(true, true)

    @Test fun botModeLeavesWhenHermesDeletedTheOriginalChat() = withFixture { vm, fixture ->
        val original = vm.chat.value.sessionId
        val scope = fixture.scope.session(original)
        runBlocking { listOf("session", "draft", "pending").forEach { app.cache.delete(scope, it) } }
        // Start from the selected chat's loading state with no saved projection.
        compose.runOnIdle {
            flow<ChatState>(vm, "_chat").value = ChatState(sessionId = original, title = vm.chat.value.title, projectionReady = false)
            vm.toggleBotMode()
        }
        await { vm.ui.value.botModeEnabled && !vm.ui.value.botModeSwitching }
        assertEquals("The original chat was still loading when Bot Mode opened", 0, vm.chat.value.raw.length())
        fixture.deleteOnHermes(original)
        compose.runOnIdle { vm.toggleBotMode() }
        await { !vm.ui.value.botModeSwitching }
        assertFalse("Bot Mode stayed on after Hermes deleted the original chat", vm.ui.value.botModeEnabled)
        await { vm.ui.value.showSessions && !vm.ui.value.newChatOpening }
        assertEquals("Chat", vm.ui.value.tab)
        compose.onNodeWithTag("navigation-menu").performScrollToNode(hasTestTag("navigation-new-chat"))
        val newChat = compose.onNodeWithTag("navigation-new-chat").assertIsDisplayed().assertIsEnabled()
        capture("bot-mode-original-chat-gone")
        newChat.performClick()
        await { !vm.ui.value.showSessions && !vm.ui.value.newChatOpening && vm.chat.value.projectionReady && vm.chat.value.sessionId.startsWith("new-") }
        val newChatId = vm.chat.value.sessionId
        val text = "Send after the original chat was deleted"
        compose.onNodeWithTag("message-input").assertIsDisplayed().assertIsEnabled().performTextInput(text)
        compose.onNodeWithTag("message-send").assertIsEnabled().performClick()
        await { fixture.requests.any { it.string("method") == "prompt.submit" } }
        val submit = fixture.requests.single { it.string("method") == "prompt.submit" }.getJSONObject("params")
        assertEquals(text, submit.string("text"))
        assertEquals("runtime-$newChatId", submit.string("session_id"))
    }

    @Test fun historyShowsLoadingInsteadOfEmptyWhileTheListIsFetched() = withFixture { vm, fixture ->
        // Live 2026-10-19: over a slow link the drawer said "No conversations here" for seconds before the list arrived.
        compose.runOnIdle { flow<AppState>(vm, "_ui").value = vm.ui.value.copy(sessions = emptyList()) }
        // History paints this view's saved rows in the tap's frame (8fe28828): this case is the list with nothing saved yet.
        runBlocking { vm.screens.clear(fixture.scope) }
        fixture.holdNextSessionList.set(true)
        try {
            compose.runOnIdle { vm.refreshSessions(""); vm.toggleSessions(true) }
            assertTrue(fixture.sessionListCaptured.await(5, java.util.concurrent.TimeUnit.SECONDS))
            compose.onNodeWithTag("history-loading").performScrollTo().assertIsDisplayed()
            compose.onNodeWithText("No chats here").assertDoesNotExist()
        } finally { fixture.releaseSessionList.countDown() }
        await { !vm.ui.value.historyLoading && vm.ui.value.sessions.isNotEmpty() }
        compose.onNodeWithTag("history-loading").assertDoesNotExist()
        receipts += "While the conversation list is being fetched the drawer shows a loading row, never a false empty state."
    }

    @Test fun initialConversationShellIsUsableBeforeTheDetailReadFinishes() = withFixture { vm, fixture ->
        compose.runOnUiThread {
            field(vm, "sourceScope", null)
            flow<ChatState>(vm, "_chat").value = ChatState()
            flow<AppState>(vm, "_ui").value = vm.ui.value.copy(tab = "Chat", initialChatReady = true, newChatOpening = false, sessions = emptyList())
        }
        compose.runOnIdle { vm.newChat() }
        await { vm.chat.value.sessionId.startsWith("new-") && vm.chat.value.projectionReady && !vm.ui.value.newChatOpening }
        val id = vm.chat.value.sessionId
        // The chat's project lookup reads the stored row once (ChatScreen); opening the shell adds no detail read of its own.
        await { vm.data.value["project-of:$id"]?.has("project") == true }
        assertEquals(1, fixture.requests.count { it.string("path") == "/api/sessions/$id" })
        compose.onNodeWithTag("message-input").performClick().performTextInput("Draft after the shell opens")
        await { vm.composer.value.text == "Draft after the shell opens" }
        receipts += "The acknowledged native shell opens the composer without waiting for a redundant detail read; Hermes-side new-session delay remains."
    }

    @Test fun historySearchShowsProgressAndFiltersStaleRowsImmediately() = withFixture { vm, fixture ->
        compose.runOnIdle { vm.toggleSessions(true) }
        // The drawer reads its list after a short debounce; hold the search that follows, not that first read.
        await { fixture.requests.any { it.string("path") == "/api/sessions" } && vm.ui.value.sessions.isNotEmpty() && !vm.ui.value.historyLoading }
        // Hold the typed search itself; a tray read settling behind the open could take a generic hold and leave this search fast.
        fixture.holdNextSearchList.set(true)
        try {
            compose.onNodeWithTag("history-search-toggle").performClick()
            // The field is composed by the toggle's own frame; type into it, then wait for the debounce to land the words.
            compose.waitUntil(5_000) { compose.onAllNodesWithTag("history-search").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("history-search").performTextReplacement("No matching conversation")
            await { vm.ui.value.query == "No matching conversation" }
            // waitUntil advances the test clock past the search debounce; a blocking latch wait would not.
            compose.waitUntil(5_000) { fixture.sessionListCaptured.count == 0L }
            assertEquals("No matching conversation", vm.ui.value.query)
            compose.onNodeWithTag("history-searching").assertExists()
            // R6M F27 retains the loaded index but filters visible titles before the server responds.
            assertTrue(vm.ui.value.sessions.any { sessionRowId(it) == "chat-a" })
            compose.onNodeWithTag("history-row:chat-a").assertDoesNotExist()
            compose.onNodeWithTag("history-no-matches").assertTextContains("No matching chats")
        } finally { fixture.releaseSessionList.countDown() }
        await { !vm.ui.value.historyLoading }
        compose.onNodeWithTag("history-searching").assertDoesNotExist()
        receipts += "A slow history search shows Searching, retains the loaded index and immediately hides nonmatching titles."
    }

    @Test fun historyAllProfilesShowsDisplayNamesAndSwitchesToTheSelectedProfile() = withFixture { vm, fixture ->
        showProfileDisplayNames(vm, fixture)
        fixture.profileSessionIds = mapOf("default" to setOf("chat-a", "chat-b"))
        fixture.addProfileConversation("coder", "coder-chat", "Coder notes")
        compose.runOnIdle { vm.toggleSessions(true) }
        await { vm.ui.value.sessions.any { sessionRowId(it) == "chat-a" } && !vm.ui.value.historyLoading }
        compose.onNodeWithTag("history-filter").performScrollTo().performClick()
        compose.onNodeWithTag("history-all-profiles").performClick()
        await { vm.data.value["navigation-profiles"]?.rows("profiles")?.any { it.string("name") == "coder" && it.string("display_name") == "Code profile" } == true && vm.ui.value.sessions.any { it.string("profile") == "coder" && sessionRowId(it) == "coder-chat" } && !vm.ui.value.historyLoading }
        compose.onNodeWithTag("history-row:coder:coder-chat").assertTextContains("Code profile", substring = true).performClick()
        await { vm.ui.value.profile == "coder" && vm.chat.value.sessionId == "coder-chat" && vm.chat.value.projectionReady }
        assertTrue(fixture.requests.any { it.string("path") == "/api/sessions" && it.string("profile") == "coder" })
        receipts += "All Profiles labels history rows with Hermes display names and opens a selected row after switching to its authorized profile."
    }

    @Test fun signOutPurgesOnlyItsAccountsKeptAndLegacyFiles() {
        val picker = PickerRegistry(app)
        withFixture(picker, canonical = true) { vm, first ->
            val second = NativeExperienceFixture("sign-out-${java.util.UUID.randomUUID()}")
            val firstChat = first.scope.session("chat-a")
            val secondChat = second.scope.session("chat-a")
            val firstAuth = app.auth.read(first.scope.origin)
            val previousFolder = ChatAttachmentStore.dir
            val folder = File(app.cacheDir, "sign-out-files-${java.util.UUID.randomUUID()}")
            val source = File.createTempFile("sign-out-pick-", ".png", File(app.cacheDir, "exports").apply { mkdirs() })

            fun switchTo(fixture: NativeExperienceFixture, auth: dev.hermes.android.data.AuthContext) {
                runBlocking {
                    app.auth.persist(auth)
                    app.cache.write(fixture.scope, "selected-session", "chat-a", true)
                }
                val connect = compose.runOnIdle {
                    vm.profileSwitchClientFactoryForTest = { fixture.freshClientFor(it, app.auth) }
                    flow<AppState>(vm, "_ui").let { it.value = it.value.copy(setupWizard = false, setupComplete = true) }
                    vm.connect(fixture.scope.origin)
                }
                runBlocking { withTimeout(20_000) { connect.join(); vm.awaitSelection() } }
                assertEquals(fixture.scope.session("chat-a"), vm.authenticatedScope())
                assertTrue(vm.ui.value.connected)
            }

            ChatAttachmentStore.dir = folder
            try {
                runBlocking {
                    app.cache.delete(firstChat, "draft")
                    app.cache.delete(firstChat, "pending")
                }
                val bitmap = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
                try { source.outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) } }
                finally { bitmap.recycle() }
                val bytes = source.readBytes()
                val uri = androidx.core.content.FileProvider.getUriForFile(app, "${app.packageName}.files", source)
                compose.onNodeWithTag("composer-attach").performClick()
                compose.onNodeWithTag("attach-files").performClick()
                compose.runOnIdle { picker.deliver(listOf(uri)) }
                await { vm.attachments.value.singleOrNull()?.string("name") == source.name && vm.attachmentPreparation.value.isEmpty() }
                val item = vm.attachments.value.single()
                assertTrue(item.optBoolean("staged_file"))
                val kept = checkNotNull(ChatAttachmentStore.file(item, firstChat))
                assertArrayEquals(bytes, kept.readBytes())

                val legacyId = java.util.UUID.randomUUID().toString()
                val legacy = ChatAttachmentStore.adopt(File.createTempFile("sign-out-legacy", ".data", app.cacheDir).apply { writeText("Legacy pick from B") }, legacyId)
                val scoped = ChatAttachmentStore.adopt(File.createTempFile("sign-out-owned", ".data", app.cacheDir).apply { writeText("Scoped pick from B") },
                    java.util.UUID.randomUUID().toString(), secondChat)
                val legacyChip = json("id" to legacyId, "name" to "legacy.txt", "mime" to "text/plain", "staged_file" to true, "scope_key" to secondChat.key)
                runBlocking { app.cache.write(secondChat, "draft", Draft(attachments = listOf(legacyChip)).encode(), true) }
                switchTo(second, firstAuth.copy(owner = second.scope.owner))
                assertTrue("Switching accounts kept the first pick", kept.isFile)
                assertTrue(legacy.isFile && scoped.isFile)

                val signOut = compose.runOnIdle { vm.logout() }
                runBlocking { withTimeout(20_000) { signOut.join() } }
                assertFalse(vm.ui.value.authenticated)
                assertFalse("The retiring account's legacy pick was purged", legacy.exists())
                assertFalse("The retiring account's scoped pick was purged", scoped.exists())

                switchTo(first, firstAuth)
                assertEquals(item.string("id"), vm.attachments.value.single().string("id"))
                assertTrue("Signing out B deleted A's kept pick", kept.isFile)
                val words = "Send the pick that stayed with A"
                val send = compose.runOnIdle { vm.composer(TextFieldValue(words)); vm.send() }
                runBlocking { withTimeout(20_000) { send.join() } }
                val stage = first.requests.single { it.string("method") == "image.attach_bytes" }.getJSONObject("params")
                assertArrayEquals(bytes, android.util.Base64.decode(stage.string("content_base64"), android.util.Base64.DEFAULT))
                val prompt = first.requests.single { it.string("method") == "prompt.submit" }.getJSONObject("params")
                assertEquals(words, prompt.string("text"))
            } finally {
                ChatAttachmentStore.dir = previousFolder
                source.delete()
                folder.listFiles()?.forEach { it.delete() }
                folder.delete()
                runBlocking {
                    for (chat in listOf(firstChat, secondChat)) {
                        app.cache.delete(chat, "draft")
                        app.cache.delete(chat, "pending")
                    }
                    app.cache.delete(second.scope, "selected-session")
                }
                second.client.closeNative()
            }
        }
    }

    @Test fun aReplacementSignInKeepsTheFileItAdoptsWhileSignOutIsHeld() = withFixture { vm, fixture ->
        val previousFolder = ChatAttachmentStore.dir
        val folder = File(app.cacheDir, "sign-out-replacement-${java.util.UUID.randomUUID()}")
        val original = app.auth.read(fixture.scope.origin)
        val main = android.os.Looper.getMainLooper()
        val signOut = CompletableDeferred<Job>()
        val words = "Synthetic file adopted after sign-in replacement"
        ChatAttachmentStore.dir = folder
        try {
            // The media clear is after the final retirement check and before the sign-out can dispatch its file cleanup.
            val kept = synchronized(MediaCache.payloads) {
                check(android.os.Handler(main).post { signOut.complete(vm.logout()) })
                runBlocking {
                    withTimeout(20_000) {
                        val job = signOut.await()
                        while (main.thread.state != Thread.State.BLOCKED ||
                            main.thread.stackTrace.none { it.className == MediaCache::class.java.name && it.methodName == "clear" }) {
                            check(job.isActive) { "Sign-out did not reach the held media clear" }
                            kotlinx.coroutines.yield()
                        }
                        assertTrue(app.auth.read(fixture.scope.origin).owner.isBlank())
                        app.auth.persist(original)
                        assertNotSame(original.signInAdmission, app.auth.read(fixture.scope.origin).signInAdmission)
                        val source = File.createTempFile("sign-out-new", ".data", app.cacheDir).apply { writeText(words) }
                        ChatAttachmentStore.adopt(source, java.util.UUID.randomUUID().toString(), fixture.scope)
                    }
                }
            }
            runBlocking { withTimeout(20_000) { signOut.await().join() } }
            assertTrue("Sign-out deleted the replacement's newly adopted file", kept.isFile)
            assertEquals(words, kept.readText())
        } finally {
            ChatAttachmentStore.dir = previousFolder
            folder.listFiles()?.forEach { it.delete() }
            folder.delete()
        }
    }

    @Test fun signOutForgetsChatPreviewsForEveryKnownProfile() = withFixture { vm, fixture ->
        val profiles = listOf("default", "coder").map { fixture.scope.copy(profile = it, session = "") }
        runBlocking { profiles.forEach { app.cache.write(it, "chat-glances", "{}", protected = true); app.cache.write(it, "conversation-index", json("sessions" to org.json.JSONArray()).toString()) } }
        compose.runOnIdle { vm.storeData("navigation-profiles", json("profiles" to org.json.JSONArray().put(json("name" to "default")).put(json("name" to "coder")))) }
        val otherAccount = fixture.scope.copy(owner = "someone-else", profile = "default", session = "")
        runBlocking { app.cache.write(otherAccount, "chat-glances", "{}", protected = true) }
        compose.runOnIdle { vm.forgetScreens() }
        await { runBlocking { profiles.all { app.cache.read(it, "chat-glances") == null && app.cache.read(it, "conversation-index") == null } } }
        assertNotNull("Another account's previews are never touched", runBlocking { app.cache.read(otherAccount, "chat-glances") })
        runBlocking { app.cache.delete(otherAccount, "chat-glances") }
        receipts += "Sign-out and device removal forget the chat list and its previews for every profile the app knows."
    }

    @Test fun signOutForgetsPreviewsOfAProfileOnlyTheAccountRowNames() = withFixture { vm, fixture ->
        val account = fixture.scope.copy(profile = "", session = "")
        val unlisted = fixture.scope.copy(profile = "scratch", session = "")
        runBlocking {
            app.cache.write(unlisted, "chat-glances", "{}", protected = true)
            app.cache.write(unlisted, "conversation-index", json("sessions" to org.json.JSONArray()).toString())
            app.cache.write(account, GLANCE_PROFILES_KIND, glanceProfilesJson(listOf("scratch")), protected = true)
        }
        // The profile list does not name it and this run never opened it: only the account row does.
        compose.runOnIdle { vm.storeData("navigation-profiles", json("profiles" to org.json.JSONArray().put(json("name" to "default")))) }
        compose.runOnIdle { vm.forgetScreens() }
        await { runBlocking { listOf("chat-glances", "conversation-index").all { app.cache.read(unlisted, it) == null } && app.cache.read(account, GLANCE_PROFILES_KIND) == null } }
        receipts += "Sign-out forgets the previews of a profile that only the account row names, then the account row."
    }

    /** What the view model has already put in the account row this run (private state, read to know the first save really recorded it). */
    @Suppress("UNCHECKED_CAST") private fun recordedGlanceProfiles(vm: BeaconViewModel) =
        (BeaconViewModel::class.java.getDeclaredField("glanceRecorded").apply { isAccessible = true }.get(vm) as Set<String>).toSet()

    @Test fun signingInAgainAfterSignOutRecordsTheProfileInTheAccountRowAgainSoTheNextSignOutForgetsItsPreviews() = withFixture { vm, fixture ->
        val account = fixture.scope.copy(profile = "", session = "")
        val chatList = fixture.scope.copy(session = "")
        fun stored(scope: Scope, kind: String) = runBlocking { app.cache.read(scope, kind) }
        fun named() = decodeGlanceProfiles(stored(account, GLANCE_PROFILES_KIND))
        val latest = requireNotNull(vm.chat.value.messages.lastOrNull { (it.role == "user" || it.role == "assistant") && it.text.isNotBlank() })
        // The first sign-in saves a preview; the account row names the profile and this run knows it did.
        compose.runOnIdle { vm.noteChatViewed("chat-a", latest) }
        await { chatList.key in compose.runOnUiThread { recordedGlanceProfiles(vm) } && stored(chatList, "chat-glances") != null && fixture.scope.profile in named() }
        // Sign-out forgets both. The fixture keeps its client, which is all the glance state sees of signing in again to the same account.
        compose.runOnIdle { vm.forgetScreens() }
        await { stored(chatList, "chat-glances") == null && stored(account, GLANCE_PROFILES_KIND) == null }
        // The preview saved after that must name the profile again, or the next sign-out could not find it by the account row.
        compose.runOnIdle { vm.noteChatViewed("chat-a", latest) }
        await { stored(chatList, "chat-glances") != null }
        assertTrue("The account row names the profile again", fixture.scope.profile in named())
        runBlocking { app.cache.write(chatList, "conversation-index", json("sessions" to org.json.JSONArray()).toString()) }
        compose.runOnIdle { vm.forgetScreens() }
        await { listOf("chat-glances", "conversation-index").all { stored(chatList, it) == null } && stored(account, GLANCE_PROFILES_KIND) == null }
        receipts += "Signing in again after a sign-out records the profile's previews in the account row again, and the next sign-out forgets them and the row."
    }

    @Test fun historyAllProfilesListsOtherProfilesWhenTheCurrentOneHasNoStore() = withFixture { vm, fixture ->
        // An earlier test may have cached the profile catalogue (fresh for two minutes) without these names.
        runBlocking { listOf("default", "coder").forEach { app.cache.delete(fixture.scope.copy(profile = it), "read:/api/profiles") } }
        // The chat list opens from cache first: an earlier test's cached coder list would stand in for the empty one.
        runBlocking { listOf("conversation-index", "chat-glances").forEach { app.cache.delete(fixture.scope.copy(profile = "coder", session = ""), it) } }
        fixture.profileDisplayNames = mapOf("default" to "Personal profile", "coder" to "Code profile")
        fixture.profileSessionIds = mapOf("default" to setOf("chat-a", "chat-b"))
        // Real Hermes: a profile whose gateway never ran has no state.db, and its list read answers this 503.
        val noStore = 503 to "Session store is not initialized. Start this profile's gateway to initialize it."
        fixture.sessionListFailures = mapOf("coder" to noStore)
        compose.runOnIdle { vm.switchProfile("coder") }
        await { vm.ui.value.profile == "coder" }
        compose.runOnIdle { vm.toggleSessions(true) }
        await { fixture.requests.any { it.string("path") == "/api/sessions" && it.string("profile") == "coder" } && !vm.ui.value.historyLoading }
        // The drawer's first frame may still be on its way: wait for the empty state itself, then assert it exactly.
        compose.waitUntil(15_000) { compose.onAllNodesWithText("No chats here").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("No chats here").assertExists()
        compose.onNodeWithTag("history-filter").performScrollTo().performClick()
        compose.onNodeWithTag("history-all-profiles").performClick()
        await { vm.ui.value.sessions.count { it.string("profile") == "default" } == 2 && !vm.ui.value.historyLoading }
        compose.onNodeWithTag("history-row:default:chat-a").assertExists()
        assertTrue(vm.ui.value.historyUnreadable.isEmpty())
        // A store Hermes cannot read is named instead of looking like an empty list.
        fixture.sessionListFailures = mapOf("coder" to noStore, "default" to (503 to "Session store is busy (disk I/O or lock). Retry; the list was not cleared."))
        compose.runOnIdle { vm.refreshSessions() }
        await { vm.ui.value.historyUnreadable == listOf("default") && !vm.ui.value.historyLoading && vm.data.value["navigation-profiles"]?.rows("profiles")?.any { it.string("display_name") == "Personal profile" } == true }
        compose.onNodeWithTag("history-unreadable:default").assertTextEquals("Couldn't load chats: Personal profile")
        compose.onNodeWithText("No chats here").assertDoesNotExist()
        receipts += "All Profiles lists another profile's chats when the current profile has no store yet, and names a profile whose chats could not be read."
    }

    @Test fun reasoningDisclosureUsesMarkdownWithOneVisibleToggle() = withFixture { vm, _ ->
        val reasoning = "**Why this follows**\n\n- First step\n- Second step"
        compose.runOnIdle { flow<ChatState>(vm, "_chat").value = vm.chat.value.copy(messages = vm.chat.value.messages + Message("reasoning-disclosure", "assistant", "Answer", reasoning = reasoning, sessionId = vm.chat.value.sessionId)) }
        await { compose.onAllNodesWithTag("disclosure:Reasoning").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("disclosure:Reasoning").performClick()
        compose.onNodeWithText("Details").assertDoesNotExist()
        compose.onNodeWithText("Why this follows").assertExists()
        compose.onNodeWithText("First step").assertExists()
        receipts += "Reasoning uses the native Markdown renderer and one chevron/title disclosure control."
    }

    @Test fun aThreadKeepsItsNameWhenAnotherConversationHoldsIt() = withFixture { vm, fixture ->
        val taken = fixture.sessions.getValue("chat-b").getJSONObject("info").string("title")
        fixture.dropCreateTitle = true
        // The Threads lane lists only threads, so the clash is with a conversation the phone cannot see.
        compose.runOnIdle { flow<AppState>(vm, "_ui").value = vm.ui.value.copy(sessions = emptyList()); vm.tab("Chat"); vm.newThread(taken) }
        await { vm.chat.value.sessionId.startsWith("new-") && vm.chat.value.projectionReady }
        val thread = vm.chat.value.sessionId
        // Fixture ids repeat across runs; a stale stream cursor would skip this run's first event.
        kotlinx.coroutines.runBlocking { app.cache.delete(fixture.scope.session(thread), "live:runtime-$thread") }
        val subscriptionsBefore = fixture.streamSubscriptions.get()
        compose.runOnIdle { fixture.persistTerminalMessages = true; vm.composer(TextFieldValue("First thread message")); vm.send() }
        await { fixture.requests.any { it.string("method") == "prompt.submit" } && vm.chat.value.streamId.isNotBlank() }
        await { fixture.streamSubscriptions.get() > subscriptionsBefore }
        fixture.nativeTurnStatus = "idle"
        fixture.emitNativeEvent("message.complete", json("text" to "Thread reply"))
        await { fixture.sessions.getValue(thread).getJSONObject("info").string("title") == "$taken 2" }
        await { vm.chat.value.title == "$taken 2" }
        receipts += "A thread whose name another conversation holds is renamed with the next free number instead of losing its name."
    }

    /**
     * The finished first turn is read from Hermes before the thread is named; if anything else renders this chat meanwhile (a reopen, a refresh, an
     * action's re-read: each bumps the view model's history revision) the screen steps of the completion stand down, but the thread must still keep its name.
     */
    @Test fun aThreadKeepsItsNameWhenTheChatIsRenderedWhileItsFinishedTurnIsRead() = withFixture { vm, fixture ->
        val taken = fixture.sessions.getValue("chat-b").getJSONObject("info").string("title")
        fixture.dropCreateTitle = true
        compose.runOnIdle { flow<AppState>(vm, "_ui").value = vm.ui.value.copy(sessions = emptyList()); vm.tab("Chat"); vm.newThread(taken) }
        await { vm.chat.value.sessionId.startsWith("new-") && vm.chat.value.projectionReady }
        val thread = vm.chat.value.sessionId
        kotlinx.coroutines.runBlocking { app.cache.delete(fixture.scope.session(thread), "live:runtime-$thread") }
        val subscriptionsBefore = fixture.streamSubscriptions.get()
        compose.runOnIdle { fixture.persistTerminalMessages = true; vm.composer(TextFieldValue("First thread message")); vm.send() }
        await { fixture.requests.any { it.string("method") == "prompt.submit" } && vm.chat.value.streamId.isNotBlank() }
        await { fixture.streamSubscriptions.get() > subscriptionsBefore }
        fixture.holdMessagesOf = thread
        fixture.nativeTurnStatus = "idle"
        fixture.emitNativeEvent("message.complete", json("text" to "Thread reply"))
        try {
            assertTrue("The completion should be reading the saved chat; last calls ${recentCalls(fixture)}", fixture.messagesHeld.await(15, java.util.concurrent.TimeUnit.SECONDS))
            bumpHistoryRevision(vm)
        } finally { fixture.releaseMessages.countDown() }
        await { fixture.sessions.getValue(thread).getJSONObject("info").string("title") == "$taken 2" }
        await { vm.chat.value.title == "$taken 2" }
    }

    // Live 2026-10-27: a thread started from Beacon's chat was made in Hermes, but the screen stayed on the chat open before Beacon,
    // because that chat's return finished opening after the create began and the create took it for the owner moving elsewhere.
    private fun startFromBeaconsChat(vm: BeaconViewModel, fixture: NativeExperienceFixture, start: () -> Unit, expect: (ChatState) -> Boolean) {
        await { vm.chat.value.sessionId == "chat-a" && vm.chat.value.projectionReady }
        compose.runOnIdle { vm.tab("Beacon") }
        await { vm.ui.value.tab == "Beacon" && vm.isBeaconConversation() && vm.chat.value.projectionReady }
        val beacon = vm.chat.value.sessionId // also a new-N id in the fixture, so the check below must rule it out
        try {
            val creates = fixture.requests.count { it.string("method") == "session.create" }
            compose.runOnIdle { vm.tab("Chat"); start() } // what the New thread dialog and the drawer's New chat do
            await { fixture.requests.count { it.string("method") == "session.create" } == creates + 1 }
            await { vm.ui.value.tab == "Chat" && vm.chat.value.sessionId.startsWith("new-") && vm.chat.value.projectionReady }
            Thread.sleep(500); compose.waitForIdle()
            assertTrue("The new chat stays open: ${vm.chat.value.sessionId} ${vm.chat.value.title}",
                vm.chat.value.sessionId.startsWith("new-") && vm.chat.value.sessionId != beacon && expect(vm.chat.value))
        } finally { runBlocking { app.preferences.edit { it.remove(stringPreferencesKey("assistant_return")) } } }
    }

    @Test fun aThreadStartedFromBeaconsChatOpensTheThread() = withFixture { vm, fixture ->
        startFromBeaconsChat(vm, fixture, { vm.newThread("🔒 Security news") }) { it.title == "🔒 Security news" }
    }

    @Test fun aNewChatStartedFromBeaconsChatOpensTheNewChat() = withFixture { vm, fixture ->
        startFromBeaconsChat(vm, fixture, { vm.newChat() }) { it.messages.isEmpty() }
    }

    /**
     * The reply of a first turn has been delivered and the first stream is reading the saved chat to settle it (the fixture holds that read); a second attach to the same turn starts now, as
     * any of the callers that follow a running chat may. The turn is over, so the chat must settle (stream cleared, thread named), not be left on Working.
     */
    @Test fun aSecondAttachWhileTheFinishedTurnIsBeingSettledStillSettlesIt() = withFixture { vm, fixture ->
        val taken = fixture.sessions.getValue("chat-b").getJSONObject("info").string("title")
        fixture.dropCreateTitle = true
        compose.runOnIdle { flow<AppState>(vm, "_ui").value = vm.ui.value.copy(sessions = emptyList()); vm.tab("Chat"); vm.newThread(taken) }
        await { vm.chat.value.sessionId.startsWith("new-") && vm.chat.value.projectionReady }
        val thread = vm.chat.value.sessionId
        kotlinx.coroutines.runBlocking { app.cache.delete(fixture.scope.session(thread), "live:runtime-$thread") }
        val subscriptionsBefore = fixture.streamSubscriptions.get()
        compose.runOnIdle { fixture.persistTerminalMessages = true; vm.composer(TextFieldValue("First thread message")); vm.send() }
        await { fixture.requests.any { it.string("method") == "prompt.submit" } && vm.chat.value.streamId.isNotBlank() }
        await { fixture.streamSubscriptions.get() > subscriptionsBefore }
        fixture.holdMessagesOf = thread
        fixture.nativeTurnStatus = "idle"
        fixture.emitNativeEvent("message.complete", json("text" to "Thread reply"))
        try {
            assertTrue("The first stream should be reading the saved chat; ${waitState()}", fixture.messagesHeld.await(15, java.util.concurrent.TimeUnit.SECONDS))
            val attach = BeaconViewModel::class.java.getDeclaredMethod("attachStream", dev.hermes.android.data.BeaconClient::class.java, dev.hermes.android.core.Scope::class.java, String::class.java, Boolean::class.javaPrimitiveType, Long::class.javaPrimitiveType)
                .apply { isAccessible = true }
            val quiet = BeaconViewModel::class.java.getDeclaredField("streamSilenceMs").apply { isAccessible = true }.getLong(vm)
            compose.runOnUiThread { attach.invoke(vm, requireNotNull(vm.client).detached(), fixture.scope.session(thread), "runtime-$thread", false, quiet) }
        } finally { fixture.releaseMessages.countDown() }
        await { vm.chat.value.streamId.isBlank() && fixture.sessions.getValue(thread).getJSONObject("info").string("title") == "$taken 2" }
    }

    /**
     * R10 Nice 5: a name Hermes keeps refusing (not its duplicate answer) is asked for on the thread's next finished turn too, in case it was a blip, and then dropped: the second failed
     * turn is the last request, and the third turn asks nothing. (A cancelled stream is not a failed turn: [aThreadKeepsItsWantedNameAfterAFailedRenameAndGetsItOnTheNextTurn] covers the retry.)
     */
    @Test fun aThreadStopsRenamingAfterTwoFailedTurnsWithAnUnrelatedHermesError() = withFixture { vm, fixture ->
        val taken = fixture.sessions.getValue("chat-b").getJSONObject("info").string("title")
        fixture.dropCreateTitle = true
        fixture.renameFailure = "Synthetic rename service failure"
        compose.runOnIdle { flow<AppState>(vm, "_ui").value = vm.ui.value.copy(sessions = emptyList()); vm.tab("Chat"); vm.newThread(taken) }
        await { vm.chat.value.sessionId.startsWith("new-") && vm.chat.value.projectionReady }
        val thread = vm.chat.value.sessionId
        kotlinx.coroutines.runBlocking { app.cache.delete(fixture.scope.session(thread), "live:runtime-$thread") }
        val subscriptionsBefore = fixture.streamSubscriptions.get()
        compose.runOnIdle { fixture.persistTerminalMessages = true; vm.composer(TextFieldValue("First thread message")); vm.send() }
        await { fixture.requests.any { it.string("method") == "prompt.submit" } && vm.chat.value.streamId.isNotBlank() }
        await { fixture.streamSubscriptions.get() > subscriptionsBefore }
        fixture.nativeTurnStatus = "idle"
        fixture.emitNativeEvent("message.complete", json("text" to "Thread reply"))

        await { fixture.requests.count { it.string("method") == "session.title" } == 1 && vm.chat.value.streamId.isBlank() }
        assertEquals(1, fixture.requests.count { it.string("method") == "session.title" })
        // The second finished turn asks once more; the third asks nothing and shows no rename error.
        for (turn in 2..3) {
            val before = fixture.streamSubscriptions.get()
            compose.runOnIdle { vm.composer(TextFieldValue("Thread message $turn")); vm.send() }
            await { fixture.requests.count { it.string("method") == "prompt.submit" } == turn && vm.chat.value.streamId.isNotBlank() }
            await { fixture.streamSubscriptions.get() > before }
            fixture.nativeTurnStatus = "idle"
            fixture.emitNativeEvent("message.complete", json("text" to "Thread reply $turn"))
            if (turn == 2) await { fixture.requests.count { it.string("method") == "session.title" } == 2 && vm.chat.value.streamId.isBlank() }
            else { await { vm.chat.value.streamId.isBlank() }; Thread.sleep(1_500) }
        }
        assertEquals("the name was dropped after the second failed turn", 2, fixture.requests.count { it.string("method") == "session.title" })
        receipts += "A non-duplicate Hermes rename failure is asked for on two finished turns and then dropped, instead of cycling numbered titles or repeating for ever."
    }

    /**
     * R9 Should 4: the thread's wanted name leaves the pending list only once the rename worked (or the name already matched). A rename that did not happen (a failed request;
     * a cancelled stream throws from the same call) leaves it for the thread's next finished turn, so the thread is not stuck with Hermes' own title for good.
     */
    @Test fun aThreadKeepsItsWantedNameAfterAFailedRenameAndGetsItOnTheNextTurn() = withFixture { vm, fixture ->
        val taken = fixture.sessions.getValue("chat-b").getJSONObject("info").string("title")
        fixture.dropCreateTitle = true
        fixture.renameFailure = "Synthetic rename service failure"
        compose.runOnIdle { flow<AppState>(vm, "_ui").value = vm.ui.value.copy(sessions = emptyList()); vm.tab("Chat"); vm.newThread(taken) }
        await { vm.chat.value.sessionId.startsWith("new-") && vm.chat.value.projectionReady }
        val thread = vm.chat.value.sessionId
        kotlinx.coroutines.runBlocking { app.cache.delete(fixture.scope.session(thread), "live:runtime-$thread") }
        var subscriptionsBefore = fixture.streamSubscriptions.get()
        compose.runOnIdle { fixture.persistTerminalMessages = true; vm.composer(TextFieldValue("First thread message")); vm.send() }
        await { fixture.requests.any { it.string("method") == "prompt.submit" } && vm.chat.value.streamId.isNotBlank() }
        await { fixture.streamSubscriptions.get() > subscriptionsBefore }
        fixture.nativeTurnStatus = "idle"
        fixture.emitNativeEvent("message.complete", json("text" to "Thread reply"))
        await { fixture.requests.count { it.string("method") == "session.title" } == 1 && vm.chat.value.streamId.isBlank() }
        assertTrue("The failed rename left Hermes' own title", fixture.sessions.getValue(thread).getJSONObject("info").string("title") != "$taken 2")
        // Hermes answers again; the thread's next finished turn gives it the wanted name.
        fixture.renameFailure = null
        subscriptionsBefore = fixture.streamSubscriptions.get()
        compose.runOnIdle { vm.composer(TextFieldValue("Second thread message")); vm.send() }
        await { fixture.requests.count { it.string("method") == "prompt.submit" } == 2 && vm.chat.value.streamId.isNotBlank() }
        await { fixture.streamSubscriptions.get() > subscriptionsBefore }
        fixture.nativeTurnStatus = "idle"
        fixture.emitNativeEvent("message.complete", json("text" to "Second thread reply"))
        await { fixture.sessions.getValue(thread).getJSONObject("info").string("title") == "$taken 2" }
        await { vm.chat.value.title == "$taken 2" }
    }

    @Test fun aThreadOnAHermesWithSessionAuthorityIsStartedOpenedNamedAndListedInTheThreadsLane() = withFixture { vm, fixture ->
        // Hermes' session authority refuses the thread source (the fixture does too), so the app makes a titled chat and marks it as a thread.
        fixture.canonicalAuthority = true
        // The app's gateway socket opened before this flag and learned "no authority" from its ready event; the next one reads the new answer.
        compose.runOnIdle { vm.client?.closeNative() }
        var thread = ""
        try {
            compose.runOnIdle { vm.toggleSessions(true) }
            compose.onNodeWithTag("navigation-new-thread").performScrollTo().performClick()
            compose.onNodeWithTag("new-thread-name").performTextInput("Authority trip")
            compose.onNodeWithTag("new-thread-start").performClick()
            await { fixture.requests.any { it.string("method") == "session.create" && it.getJSONObject("params").string("title") == "Authority trip" } }
            val params = fixture.requests.last { it.string("method") == "session.create" }.getJSONObject("params")
            assertFalse("The authority is not sent the thread source", params.has("source"))
            await { vm.chat.value.sessionId.startsWith("new-") && vm.chat.value.title == "Authority trip" && !vm.ui.value.newChatOpening }
            thread = vm.chat.value.sessionId
            assertEquals("Created once", 1, fixture.requests.count { it.string("method") == "session.create" && it.getJSONObject("params").string("title") == "Authority trip" })
            await { fixture.pluginThreadMarks.contains(thread) }
            // Listed as a thread at once, and the Threads lane (Hermes' thread-source filter finds nothing here) still shows it.
            await { vm.ui.value.sessions.any { it.string("session_id") == thread && it.string("source") == "android_thread" } }
            compose.runOnIdle { vm.toggleSessions(true) }
            compose.onNodeWithTag("history-threads").performScrollTo().performClick()
            compose.waitUntil(5_000) { fixture.sessionListQueries.any { it.string("sources") == "android_thread,phone" } }
            await { vm.ui.value.sessions.any { it.string("session_id") == thread && it.string("source") == "android_thread" } }
            assertTrue("The thread's mark outlives the list refresh", runBlocking { ThreadMarks.ids(fixture.scope).contains(thread) })
        } finally {
            fixture.canonicalAuthority = false
            runBlocking { if (thread.isNotBlank()) ThreadMarks.remove(fixture.scope, thread) }
            fixture.pluginThreadMarks.clear()
        }
        receipts += "On a Hermes with session authority a thread is made as a titled chat without the refused thread source, opened, named, marked in the plugin and listed in the Threads lane."
    }

    @Test fun threadsLaneStartsANamedThreadAndDrawerFiltersRunInHermes() = withFixture { vm, fixture ->
        try {
            compose.runOnIdle { vm.toggleSessions(true) }
            compose.onNodeWithTag("history-threads").performScrollTo().performClick()
            compose.waitUntil(5_000) { fixture.sessionListQueries.any { it.string("sources") == "android_thread,phone" } }
            compose.waitUntil(5_000) { compose.onAllNodesWithText("No threads yet").fetchSemanticsNodes().isNotEmpty() }

            compose.onNodeWithTag("navigation-new-thread").performScrollTo().performClick()
            compose.onNodeWithTag("new-thread-name").performTextInput("Trip planning")
            compose.onNodeWithTag("new-thread-start").performClick()
            await { fixture.requests.any { it.string("method") == "session.create" && it.getJSONObject("params").string("source") == "android_thread" } }
            assertEquals("Trip planning", fixture.requests.last { it.string("method") == "session.create" }.getJSONObject("params").string("title"))
            await { vm.chat.value.sessionId.isNotBlank() && vm.chat.value.title == "Trip planning" }
            // With a thread listed, starting the next one stays in sight instead of only in the filter menu.
            compose.runOnIdle { vm.toggleSessions(true) }
            compose.onNodeWithTag("history-threads").performScrollTo().performClick()
            compose.waitUntil(5_000) { compose.onAllNodesWithTag("navigation-new-thread").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("navigation-new-thread").performScrollTo().performClick()
            compose.onNodeWithTag("new-thread-start").assertExists()
            androidx.test.espresso.Espresso.pressBack()

            compose.runOnIdle { vm.setHistoryFilters(setOf("telegram"), "created") }
            await { vm.preferences.value.historyOrder == "created" && vm.preferences.value.historyHiddenSources == setOf("telegram") }
            compose.runOnIdle { vm.toggleSessions(true) }
            compose.onNodeWithTag("history-view-all").performScrollTo().performClick()
            compose.waitUntil(5_000) { fixture.sessionListQueries.any { it.string("exclude_sources") == "cron,telegram" && it.string("order") == "created" } }
            compose.onNodeWithTag("history-filter").performScrollTo().assertIsSelected()
        } finally {
            compose.runOnIdle { vm.setHistoryFilters(emptySet(), "recent") }
            await { vm.preferences.value.historyOrder == "recent" && vm.preferences.value.historyHiddenSources.isEmpty() }
        }
        receipts += "Threads and New thread sit in the compact history filter row; the lane asks Hermes for Beacon and Relay threads only, creates a named thread natively, and applies source/order filters through Hermes."
    }

    @Test fun unsentChatComposerShowsTheProfileModelAndEffort() = withFixture { vm, fixture ->
        fixture.profileModel = "profile-default-model"; fixture.reasoningEffort = "high"
        compose.runOnIdle {
            field(vm, "sourceScope", null)
            flow<ChatState>(vm, "_chat").value = ChatState()
            flow<AppState>(vm, "_ui").value = vm.ui.value.copy(tab = "Chat", initialChatReady = true)
            // chat-a already loaded the defaults on first composition; read the changed profile again.
            vm.load("profile-defaults", "/api/profile/defaults")
        }
        await { vm.data.value["profile-defaults"]?.string("model") == "profile-default-model" }
        // The chip merges its labels into one Text list.
        compose.onNodeWithTag("composer-model-effort").assert(hasText("Profile Default Model")).assert(hasText("High"))
        receipts += "A chat with no messages shows the model and effort Hermes starts this profile's chats with, not placeholder labels."
    }

    @Test fun chatFollowingItsProfileShowsTheProfileEffort() = withFixture { vm, fixture ->
        // The defaults load on first composition, so the fixture's own profile effort is expected.
        assertTrue(vm.chat.value.messages.isNotEmpty() && vm.chat.value.raw.string("reasoning_effort").isBlank())
        await { vm.data.value["profile-defaults"]?.string("reasoning_effort") == fixture.reasoningEffort }
        compose.onNodeWithTag("composer-model-effort").assert(hasText("Synthetic Model")).assert(hasText(dev.hermes.android.ui.reasoningLevelLabel(fixture.reasoningEffort)))
        receipts += "A chat whose effort Hermes reports blank (it follows the profile) shows the profile's effort."
    }

    @Test fun botModeLeavesToAnUnsentNewChat() = withFixture { vm, fixture ->
        // Live 2026-10-19: entered from an empty new chat, Bot Mode could never be left because that chat has no history to load yet.
        var shellId = ""
        try {
            compose.runOnIdle { vm.newChat() }
            await { vm.chat.value.sessionId.startsWith("new-") && !vm.ui.value.newChatOpening && vm.chat.value.projectionReady }
            shellId = vm.chat.value.sessionId
            // The fixture names the runtime it creates for a chat runtime-<id>; the REST projection carries no runtime id.
            val creatingRuntime = "runtime-" + shellId
            fixture.markUnpromptedShell(shellId)
            runBlocking { app.cache.delete(fixture.scope.session(shellId), "session") }
            compose.runOnIdle { vm.composer(TextFieldValue("Unsent first message")) }
            compose.runOnIdle { vm.toggleBotMode() }
            await { vm.ui.value.botModeEnabled && !vm.ui.value.botModeSwitching }
            compose.runOnIdle { vm.toggleBotMode() }
            await { !vm.ui.value.botModeEnabled && !vm.ui.value.botModeSwitching }
            assertEquals(shellId, vm.chat.value.sessionId)
            assertEquals("Chat", vm.ui.value.tab)
            assertEquals("Unsent first message", vm.composer.value.text)
            assertEquals(0, fixture.requests.count { it.string("method") == "prompt.submit" })
            compose.runOnIdle { vm.send() }
            try { await { fixture.requests.count { it.string("method") == "prompt.submit" } == 1 } }
            catch (error: Throwable) { throw AssertionError("Send blocked: notice=${vm.ui.value.notice} error=${vm.ui.value.error} status=${vm.chat.value.status} raw=${vm.chat.value.raw.length()} ready=${vm.chat.value.projectionReady} stream=${vm.chat.value.streamId} id=${vm.chat.value.sessionId} requests=${recentCalls(fixture)}", error) }
            val submit = fixture.requests.single { it.string("method") == "prompt.submit" }.getJSONObject("params")
            assertEquals("Unsent first message", submit.string("text"))
            assertEquals("The first prompt stays with the runtime that created this chat", creatingRuntime, submit.string("session_id"))
            assertEquals(1, fixture.requests.count { it.string("method") == "prompt.submit" })
            receipts += "Leaving Bot Mode returns to its unsent new chat, preserves the draft, and sends exactly one first prompt to the creating runtime."
        } finally {
            if (shellId.isNotBlank()) runBlocking { listOf("client-created-shell", "session", "draft").forEach { app.cache.delete(fixture.scope.session(shellId), it) } }
        }
    }

    @Test fun missingUnsentShellFallsBackToFreshSendableChatWithDraft() = withFixture { vm, fixture ->
        var shellId = ""
        var freshId = ""
        runBlocking { listOf("selected-session", "new-chat-shell", "new-chat-attempt", "initial-draft").forEach { app.cache.delete(fixture.scope, it) } }
        try {
            compose.runOnIdle { vm.newChat() }
            await { vm.chat.value.sessionId.startsWith("new-") && !vm.ui.value.newChatOpening && vm.chat.value.projectionReady }
            shellId = vm.chat.value.sessionId
            fixture.markUnpromptedShell(shellId)
            fixture.forgetUnpromptedShell(shellId)
            runBlocking { app.cache.delete(fixture.scope.session(shellId), "session") }
            compose.runOnIdle { vm.composer(TextFieldValue("Send after the shell expired")); vm.selectSession(shellId) }

            try { await { vm.chat.value.sessionId.startsWith("new-") && vm.chat.value.sessionId != shellId && !vm.ui.value.newChatOpening && vm.chat.value.projectionReady } }
            catch (timeout: androidx.compose.ui.test.ComposeTimeoutException) {
                // This case only times out under full-suite load; keep the state that shows where the fallback stopped.
                val chat = vm.chat.value; val ui = vm.ui.value
                throw AssertionError("No fresh chat: shell=${chat.sessionId == shellId} session=${chat.sessionId.take(12)} ready=${chat.projectionReady} " +
                    "status=${chat.status} opening=${ui.newChatOpening} newChatError=${ui.newChatError} error=${ui.error} notice=${ui.notice} " +
                    "resumeSent=${fixture.requests.any { it.string("method") == "session.resume" && it.getJSONObject("params").string("session_id") == shellId }} " +
                    "requests=${fixture.requests.takeLast(10).map { it.string("method") + " " + it.string("path") }}", timeout)
            }
            freshId = vm.chat.value.sessionId
            // The fixture names the runtime it creates for a chat runtime-<id>; the REST projection carries no runtime id.
            val freshRuntime = "runtime-" + freshId
            assertEquals("Send after the shell expired", vm.composer.value.text)
            assertTrue("The expired shell was resumed", fixture.requests.any {
                it.string("method") == "session.resume" && it.getJSONObject("params").string("session_id") == shellId
            })
            assertEquals(0, fixture.requests.count { it.string("method") == "prompt.submit" })

            compose.runOnIdle { vm.send() }
            await { fixture.requests.count { it.string("method") == "prompt.submit" } == 1 }
            val submit = fixture.requests.single { it.string("method") == "prompt.submit" }.getJSONObject("params")
            assertEquals("Send after the shell expired", submit.string("text"))
            assertEquals(freshRuntime, submit.string("session_id"))
            assertEquals(1, fixture.requests.count { it.string("method") == "prompt.submit" })
            receipts += "When Hermes has forgotten an unsent shell, Beacon preserves its draft in a fresh sendable chat and submits once to the new creating runtime."
        } finally {
            runBlocking {
                listOf(shellId, freshId).filter(String::isNotBlank).forEach { id ->
                    listOf("client-created-shell", "session", "draft", "pending").forEach { app.cache.delete(fixture.scope.session(id), it) }
                }
                listOf("selected-session", "new-chat-shell", "new-chat-attempt", "initial-draft").forEach { app.cache.delete(fixture.scope, it) }
            }
        }
    }

    @Test fun theBeaconCardKeepsTheSelectedProfilesTranscriptAndHistory() = withFixture { vm, fixture ->
        val academic = fixture.scope.copy(profile = "coder")
        val beacon = "academic-beacon"
        val history = "academic-history"
        val assistantProfile = stringPreferencesKey("assistant_profile")
        fixture.profileDisplayNames = mapOf("default" to "Cypher", "coder" to "Academic")
        fixture.profileSessionIds = mapOf("default" to setOf("chat-a", "chat-b"))
        fixture.addProfileConversation("coder", beacon, "Academic Beacon")
        fixture.addProfileConversation("coder", history, "Academic notes")
        fixture.sessions.getValue(beacon).getJSONObject("info").put("model", "academic-model")
        runBlocking {
            app.preferences.edit { it[assistantProfile] = "default" }
            app.cache.write(fixture.scope, "beacon-session", "chat-a", protected = true)
            app.cache.write(academic, "beacon-session", beacon, protected = true)
            app.cache.write(academic, "selected-session", history, protected = true)
            app.cache.write(academic.session(beacon), "draft", Draft("Academic Beacon draft").encode(), protected = true)
        }
        try {
            compose.runOnIdle { vm.load("navigation-profiles", "/api/profiles", force = true); vm.toggleSessions(true) }
            await { vm.data.value["navigation-profiles"]?.rows("profiles")?.any { it.string("display_name") == "Academic" } == true }
            compose.onNodeWithTag("navigation-profile").performClick()
            compose.onNodeWithTag("navigation-profile-option:coder").performClick()
            await { vm.ui.value.profile == "coder" && vm.chat.value.sessionId == history && vm.chat.value.projectionReady }
            compose.runOnIdle { vm.toggleSessions(true) }
            compose.onNodeWithTag("navigation-profile").assertTextContains("Academic")
            compose.onNodeWithTag("history-beacon-row").performScrollTo().performClick()
            await { vm.ui.value.tab == "Beacon" && vm.isBeaconConversation() && vm.chat.value.projectionReady }
            compose.runOnIdle { vm.toggleSessions(true) }
            val index = compose.runOnIdle { vm.refreshSessions(force = true) }
            runBlocking { index.join() }
            compose.onNodeWithTag("navigation-profile").assertTextContains("Academic")
            assertEquals(
                "Drawer says Academic. Beacon transcript and History must also be Academic.",
                listOf("coder", beacon, "Synthetic conversation for coder.", "coder:$history"),
                listOf(vm.ui.value.profile, vm.chat.value.sessionId, vm.chat.value.messages.firstOrNull()?.text,
                    vm.ui.value.sessions.filter { sessionRowId(it) in setOf(history, "chat-b") }
                        .joinToString { "${it.string("profile")}:${sessionRowId(it)}" }),
            )
            assertEquals("Academic model stays in the composer", "academic-model", vm.chat.value.raw.string("model"))
            assertEquals("Academic keeps its Beacon draft", "Academic Beacon draft", vm.composer.value.text)
            assertEquals("Tapping Beacon does not select another profile", "coder", app.auth.read(fixture.scope.origin).profile)
            val historyRow = hasTestTag("history-row:$history")
            val drawerId = compose.onNode(hasScrollToNodeAction() and hasAnyDescendant(hasTestTag("history-beacon-row"))).fetchSemanticsNode().id
            val drawer = compose.onNode(SemanticsMatcher("History drawer") { it.id == drawerId })
            drawer.performScrollToNode(historyRow)
            compose.onNode(historyRow).assertExists()
            compose.onNodeWithTag("history-row:chat-b").assertDoesNotExist()

            drawer.performScrollToNode(hasTestTag("navigation-profile"))
            compose.onNodeWithTag("navigation-profile").performClick()
            compose.onNodeWithTag("navigation-profile-option:default").performClick()
            await { vm.ui.value.tab == "Chat" && vm.ui.value.profile == "default" && vm.chat.value.projectionReady }
            compose.runOnIdle { vm.toggleSessions(true) }
            compose.onNodeWithTag("history-beacon-row").performScrollTo().performClick()
            await { vm.ui.value.tab == "Beacon" && vm.isBeaconConversation() && vm.chat.value.projectionReady }
            assertEquals("Beacon still opens in the Assistant profile when it is selected", "default", vm.ui.value.profile)
            assertEquals("chat-a", vm.chat.value.sessionId)
            assertEquals("Compare the two plans.", vm.chat.value.messages.firstOrNull()?.text)

            compose.runOnIdle { vm.toggleSessions(true) }
            compose.onNodeWithTag("navigation-profile").performClick()
            compose.onNodeWithTag("navigation-profile-option:coder").performClick()
            await { vm.ui.value.tab == "Chat" && vm.ui.value.profile == "coder" && vm.chat.value.sessionId == history && vm.chat.value.projectionReady }
            compose.runOnIdle { vm.toggleSessions(true) }
            compose.onNodeWithTag("history-beacon-row").performScrollTo().performClick()
            await { vm.ui.value.tab == "Beacon" && vm.isBeaconConversation() && vm.chat.value.projectionReady }
            assertEquals(beacon, vm.chat.value.sessionId)
            assertEquals("Academic Beacon draft", vm.composer.value.text)
        } finally {
            runBlocking {
                app.preferences.edit { it.remove(assistantProfile); it.remove(stringPreferencesKey("assistant_return")) }
                for (key in listOf("beacon-session", "beacon-opening", "selected-session")) app.cache.delete(academic, key)
                for (id in listOf(beacon, history)) app.cache.delete(academic.session(id), "session")
                app.cache.delete(academic.session(beacon), "draft")
            }
        }
    }

    private enum class BeaconTaskRestore { SavedProfile, RemovedProfile, ReplacedAdmission }

    @Test fun aRestoredBeaconTaskKeepsItsProfileWhileAnotherTaskUsesItsOwn() =
        restoredBeaconTask(BeaconTaskRestore.SavedProfile)

    @Test fun aRemovedBeaconTaskProfileUsesTheAuthorizedFallbackWithoutSigningOutTheOtherTask() =
        restoredBeaconTask(BeaconTaskRestore.RemovedProfile)

    @Test fun aRemovedBeaconTaskProfileCannotRestoreThroughAReplacedAdmission() =
        restoredBeaconTask(BeaconTaskRestore.ReplacedAdmission)

    private fun restoredBeaconTask(scenario: BeaconTaskRestore) = withFixture { first, fixture ->
        val default = fixture.scope
        val academic = default.copy(profile = "coder")
        val origin = stringPreferencesKey("origin")
        val secondStore = ViewModelStore()
        val restoredStore = ViewModelStore()
        val clearedAtInstall = CompletableDeferred<Boolean>()
        fun start(store: ViewModelStore, state: SavedStateHandle, restore: Boolean = false): BeaconViewModel {
            runBlocking { app.preferences.edit { it[origin] = "" } }
            val model = compose.runOnUiThread {
                ViewModelProvider(store, viewModelFactory { initializer { BeaconViewModel(app, state) } })[BeaconViewModel::class.java]
                    .also { it.profileSwitchClientFactoryForTest = { auth -> fixture.freshClientFor(auth, app.auth) } }
            }
            await { !model.ui.value.restoringSession }
            val changesCatalog = restore && scenario != BeaconTaskRestore.SavedProfile
            if (changesCatalog) compose.runOnIdle {
                fixture.notificationProfiles = listOf("default")
                fixture.holdNextAuthResponse.set(true)
                model.beforeClientInstallForTest = {
                    clearedAtInstall.complete(model.chat.value.messages.isEmpty() && model.composer.value.text.isEmpty() &&
                        model.ui.value.sessions.isEmpty() && model.authenticatedScope() == null)
                    if (scenario == BeaconTaskRestore.ReplacedAdmission) app.auth.persist(app.auth.read(default.origin))
                }
            }
            val connecting = compose.runOnIdle { model.connect(default.origin) }
            if (changesCatalog) {
                await { fixture.heldAuthRequest.get() != null }
                assertEquals("The task preview is still labeled with the saved profile", "coder", model.ui.value.profile)
                assertEquals("Academic task draft", model.composer.value.text)
                fixture.releaseHeldAuthResponse.set(true)
            }
            runBlocking { withTimeout(15_000) { connecting.join() } }
            if (!restore || scenario != BeaconTaskRestore.ReplacedAdmission) await { model.ui.value.connected }
            return model
        }
        fixture.profileSessionIds = mapOf("default" to setOf("chat-a", "chat-b"))
        fixture.addProfileConversation("coder", "beacon-task-academic", "Academic Beacon task")
        fixture.addProfileConversation("coder", "history-task-academic", "Academic task history")
        saveColdReconnectSignIn(first)
        runBlocking {
            app.preferences.edit { it[stringPreferencesKey("assistant_profile")] = "default" }
            app.cache.write(default, "beacon-session", "chat-a", protected = true)
            app.cache.write(academic, "beacon-session", "beacon-task-academic", protected = true)
            app.cache.write(academic, "selected-session", "history-task-academic", protected = true)
            app.cache.write(academic.session("beacon-task-academic"), "draft", Draft("Academic task draft").encode(), protected = true)
        }
        try {
            compose.runOnIdle { first.switchProfile("coder") }
            await { first.ui.value.profile == "coder" && first.chat.value.projectionReady }
            compose.runOnIdle { first.tab("Beacon") }
            await { first.isBeaconConversation() && first.chat.value.projectionReady }
            val state = compose.runOnIdle {
                val handle = BeaconViewModel::class.java.getDeclaredField("saved").apply { isAccessible = true }.get(first) as SavedStateHandle
                SavedStateHandle(handle.keys().associateWith { handle.get<Any?>(it) })
            }
            val second = start(secondStore, SavedStateHandle())
            compose.runOnIdle { second.switchProfile("default") }
            await { second.ui.value.profile == "default" && second.chat.value.projectionReady }
            compose.runOnIdle { second.tab("Beacon") }
            await { second.isBeaconConversation() && second.chat.value.projectionReady }
            assertEquals("chat-a", second.chat.value.sessionId)
            assertEquals("coder", first.ui.value.profile)
            assertEquals("beacon-task-academic", first.chat.value.sessionId)
            assertEquals("default", app.auth.read(default.origin).profile)

            val admission = app.auth.read(default.origin).signInAdmission
            val kept = runBlocking { app.cache.read(academic.session("beacon-task-academic"), "draft") }
            val restored = start(restoredStore, state, restore = true)
            when (scenario) {
                BeaconTaskRestore.SavedProfile -> {
                    await { restored.isBeaconConversation() && restored.chat.value.projectionReady }
                    assertEquals("A fresh model restores this task's Beacon tab", "Beacon", restored.ui.value.tab)
                    assertEquals("coder", restored.ui.value.profile)
                    assertEquals("beacon-task-academic", restored.chat.value.sessionId)
                    assertEquals("Synthetic conversation for coder.", restored.chat.value.messages.firstOrNull()?.text)
                }
                BeaconTaskRestore.RemovedProfile -> {
                    await { restored.isBeaconConversation() && restored.chat.value.projectionReady }
                    assertEquals("The previous projection was cleared before the new client was installed", true,
                        runBlocking { withTimeout(5_000) { clearedAtInstall.await() } })
                    assertEquals("default", restored.ui.value.profile)
                    assertEquals("chat-a", restored.chat.value.sessionId)
                    assertEquals("Compare the two plans.", restored.chat.value.messages.firstOrNull()?.text)
                    assertNotEquals("The fallback cannot use Academic's draft", "Academic task draft", restored.composer.value.text)
                    assertSame(admission, app.auth.read(default.origin).signInAdmission)
                }
                BeaconTaskRestore.ReplacedAdmission -> {
                    assertNull("A replaced admission cannot install the fallback client", restored.client)
                    assertFalse(restored.ui.value.authenticated)
                    assertTrue(restored.chat.value.messages.isEmpty())
                    assertTrue(restored.composer.value.text.isEmpty())
                    assertEquals("Sign-in changed while reconnecting. Reconnect to use the current account.", restored.ui.value.error)
                    assertNotSame(admission, app.auth.read(default.origin).signInAdmission)
                    assertNotNull(app.auth.read(default.origin).signInAdmission)
                }
            }
            assertEquals("The saved Academic draft stays in Academic", kept, runBlocking { app.cache.read(academic.session("beacon-task-academic"), "draft") })
            assertEquals("Restoring one task leaves the other profile selected for new tasks", "default", app.auth.read(default.origin).profile)
            assertEquals("default", second.ui.value.profile)
            assertEquals("chat-a", second.chat.value.sessionId)
        } finally {
            fixture.releaseHeldAuthResponse.set(true)
            compose.runOnUiThread { restoredStore.clear(); secondStore.clear() }
            runBlocking {
                for (key in listOf("beacon-session", "beacon-opening", "selected-session")) app.cache.delete(academic, key)
                for (id in listOf("beacon-task-academic", "history-task-academic")) app.cache.delete(academic.session(id), "session")
                app.cache.delete(academic.session("beacon-task-academic"), "draft")
            }
        }
    }

    @Test fun theAssistantTabUsesItsOwnProfileAndGivesTheChatsProfileBack() = withFixture { vm, fixture ->
        val coder = fixture.scope.copy(profile = "coder")
        runBlocking { app.preferences.edit { it[stringPreferencesKey("assistant_profile")] = "coder" } }
        try {
            await { vm.preferences.value.assistantProfile == "coder" && vm.chat.value.sessionId == "chat-a" && vm.chat.value.projectionReady }
            compose.runOnIdle { vm.openAssistant() }
            await { vm.ui.value.tab == "Beacon" && vm.ui.value.profile == "coder" && !vm.ui.value.beaconOpening && vm.chat.value.projectionReady && vm.chat.value.sessionId.startsWith("new-") }
            assertTrue("The assistant's conversation is created in its profile", fixture.requests.any { it.string("method") == "session.create" && it.optJSONObject("params")?.string("profile") == "coder" })
            compose.runOnIdle { vm.toggleSessions(true) }
            compose.onNodeWithTag("navigation-profile").assertTextContains("coder")
            assertTrue("The borrowed profile's assistant conversation is usable", vm.isBeaconConversation())
            compose.waitUntil(5_000) { compose.onAllNodesWithTag("composer-attach").fetchSemanticsNodes().isNotEmpty() }

            compose.runOnIdle { vm.tab("Chat") }
            await { vm.ui.value.profile == "default" && vm.chat.value.sessionId == "chat-a" && vm.chat.value.projectionReady }
            assertEquals("", vm.ui.value.chatProfile)
            receipts += "The assistant tab always opens in its own profile; returning to Chat restores the chats' profile and the chat that was open."
        } finally {
            runBlocking {
                app.preferences.edit { it.remove(stringPreferencesKey("assistant_profile")); it.remove(stringPreferencesKey("assistant_return")) }
                listOf("beacon-session", "beacon-opening", "new-chat-shell", "selected-session").forEach { app.cache.delete(coder, it) }
            }
        }
    }

    @Test fun theAssistantTabReadsItsProfileFromSettingsNotTheLoadingFlow() = withFixture { vm, fixture ->
        val coder = fixture.scope.copy(profile = "coder")
        val switchesBefore = fixture.requests.count { it.string("path") == "/api/auth/me" }
        try {
            // Same main-thread step: the preferences flow cannot catch up between the write and the tap.
            compose.runOnUiThread { runBlocking { app.preferences.edit { it[stringPreferencesKey("assistant_profile")] = "coder" } }; vm.openAssistant() }
            await { vm.ui.value.tab == "Beacon" && vm.ui.value.profile == "coder" && !vm.ui.value.beaconOpening && vm.chat.value.projectionReady && vm.chat.value.sessionId.isNotBlank() }
            assertEquals("One switch to the assistant's profile", switchesBefore + 1, fixture.requests.count { it.string("path") == "/api/auth/me" })
            receipts += "The assistant tab opens in the profile just chosen in Settings, through one switch, without waiting for the settings to reload."
        } finally {
            runBlocking {
                app.preferences.edit { it.remove(stringPreferencesKey("assistant_profile")); it.remove(stringPreferencesKey("assistant_return")) }
                listOf("beacon-session", "beacon-opening", "new-chat-shell", "selected-session").forEach { app.cache.delete(coder, it) }
            }
        }
    }

    @Test fun aColdStartKeepsTheSavedAssistantReturn() {
        val key = stringPreferencesKey("assistant_return")
        val saved = json("profile" to "default", "session" to "chat-b").toString()
        runBlocking { app.preferences.edit { it[key] = saved } }
        try {
            withFixture { vm, _ ->
                await { BeaconViewModel::class.java.getDeclaredField("assistantReturnInitialized").apply { isAccessible = true }.getBoolean(vm) }
                compose.runOnIdle { vm.tab("Beacon") }
                await { vm.ui.value.tab == "Beacon" && vm.isBeaconConversation() && vm.chat.value.projectionReady }
                compose.runOnIdle { vm.tab("Chat") }
                await { vm.ui.value.tab == "Chat" && vm.chat.value.sessionId == "chat-b" && vm.chat.value.projectionReady }
                receipts += "A return record saved before a restart is loaded with the settings, so opening the assistant tab early cannot replace it."
            }
        } finally { runBlocking { app.preferences.edit { it.remove(key) } } }
    }

    @Test fun openingANonAssistantCallFromBeaconReturnsToItsProfileAndChatOnce() = withFixture { vm, fixture ->
        val assistantScope = fixture.scope.copy(profile = "coder")
        val callId = "synthetic-return-call"
        runBlocking { app.preferences.edit { it[stringPreferencesKey("assistant_profile")] = "coder" } }
        try {
            await { vm.preferences.value.assistantProfile == "coder" }
            compose.runOnIdle { vm.openAssistant() }
            await { vm.ui.value.tab == "Beacon" && vm.ui.value.profile == "coder" && !vm.ui.value.beaconOpening && vm.chat.value.sessionId.isNotBlank() }
            // Switching is client-side (bindProfile); each switch re-verifies the account with exactly one /api/auth/me.
            val switchesBefore = fixture.requests.count { it.string("path") == "/api/auth/me" }
            val target = fixture.scope.session("chat-b")
            app.calls.update { CallState(active = true, state = "listening", callId = callId, conversationScope = target) }
            lateinit var opening: kotlinx.coroutines.Job
            compose.runOnIdle { opening = vm.openCurrentCall(callId) }
            runBlocking { kotlinx.coroutines.withTimeout(15_000) { opening.join() } }
            await { vm.ui.value.tab == "Chat" && vm.ui.value.profile == target.profile && vm.chat.value.sessionId == target.session && vm.chat.value.projectionReady }
            assertEquals(switchesBefore + 1, fixture.requests.count { it.string("path") == "/api/auth/me" })
            assertTrue(app.calls.state.value.active)
            receipts += "Opening a call from Beacon returns directly to the call's profile and conversation through one profile switch."
        } finally {
            app.calls.update { CallState() }
            runBlocking {
                app.preferences.edit { it.remove(stringPreferencesKey("assistant_profile")); it.remove(stringPreferencesKey("assistant_return")) }
                listOf("beacon-session", "beacon-opening", "selected-session", "new-chat-shell").forEach { app.cache.delete(assistantScope, it) }
            }
        }
    }

    @Test fun openingACallForBeaconsConversationStaysOnBeacon() = withFixture { vm, _ ->
        val callId = "synthetic-beacon-call"
        compose.runOnIdle { vm.tab("Beacon") }
        await { vm.ui.value.tab == "Beacon" && vm.isBeaconConversation() && vm.chat.value.projectionReady }
        val target = (vm.client?.scope ?: error("Beacon client missing")).session(vm.chat.value.sessionId)
        app.calls.update { CallState(active = true, state = "listening", callId = callId, conversationScope = target) }
        try {
            compose.runOnIdle { vm.openCurrentCall(callId) }
            await { vm.ui.value.tab == "Beacon" && vm.chat.value.sessionId == target.session && vm.chat.value.projectionReady }
            assertTrue(app.calls.state.value.active)
            receipts += "Opening a call for Beacon's own conversation keeps the assistant tab selected."
        } finally {
            app.calls.update { CallState() }
            runBlocking { app.preferences.edit { it.remove(stringPreferencesKey("assistant_return")) } }
        }
    }

    @Test fun profileSwitchRefreshesAndRotatesTheStoredBearer() = withFixture { vm, fixture ->
        val now = System.currentTimeMillis() / 1000
        val refreshToken = "lane-r1-refresh"
        // Issued before the refresh, like a real stored sign-in: AuthStore keeps the incoming token when issue seconds tie.
        val bearer = dev.hermes.android.data.NativeBearerRecord("lane-r1-access", refreshToken, now + 3600, fixture.scope.origin, fixture.scope.owner, "default", "fixture", now - 60)
        val auth = dev.hermes.android.data.AuthContext(fixture.scope.origin, emptyList(), fixture.scope.owner, "default", backend = "hermes-dashboard", bearer = bearer)
        fixture.currentRefreshToken = refreshToken
        val savedAuth = runBlocking {
            app.auth.persist(auth)
            app.auth.read(auth.origin)
        }
        compose.runOnUiThread {
            field(vm, "client", fixture.clientFor(savedAuth, app.auth))
        }
        try {
            runBlocking { vm.switchProfile("coder").join() }
            await { vm.ui.value.profile == "coder" && vm.client?.scope?.profile == "coder" }
            fixture.forceExpiredAccessToken = bearer.accessToken
            runBlocking { vm.refreshSessions(force = true).join() }
            await { fixture.refreshTokensUsed.isNotEmpty() && app.auth.read(auth.origin).bearer?.refreshToken == fixture.currentRefreshToken }
            assertEquals(listOf(refreshToken), fixture.refreshTokensUsed.toList())
            assertEquals(fixture.currentRefreshToken, vm.client?.auth?.bearer?.refreshToken)
            assertTrue(vm.ui.value.authenticated)

            val stale = fixture.freshClientFor(auth.copy(profile = "coder", bearer = bearer.copy(profile = "coder")))
            try {
                val failure = runBlocking { runCatching { stale.get("/api/profiles") }.exceptionOrNull() }
                assertTrue(failure is dev.hermes.android.data.NativeAuthExpiredException)
                assertTrue(fixture.rejectedRefreshTokens.contains(refreshToken))
            } finally { stale.closeNative() }
            receipts += "After a profile switch an expired access token refreshes through the active profile client; the store keeps the rotated token, and replaying its predecessor is rejected."
        } finally { app.calls.update { CallState() } }
    }

    @Test fun openingAnUnboundQuestionNoticeSelectsItsChatAndDisplaysTheCurrentPrompt() = withFixture { vm, fixture ->
        val source = "qa-prompt-notice-source"
        val event = "qa-prompt-notice"
        val scope = fixture.scope
        val prefs = app.getSharedPreferences("push-binding", android.content.Context.MODE_PRIVATE)
        val key = "source:${source.digest()}"
        val oldBinding = prefs.getString(key, null)
        val original = dev.hermes.android.push.KeepConnectedService.clientFactoryForTest
        try {
            fixture.canonicalAuthority = true
            dev.hermes.android.push.KeepConnectedService.clientFactoryForTest = { auth, store -> fixture.freshClientFor(auth, store) }
            assertTrue(app.push.bindKeepConnectedSource(scope, source))
            fixture.incomingNotification = json("kind" to "clarify", "event_id" to event, "source_ref" to source, "owner_id" to scope.owner,
                "profile" to scope.profile, "session_id" to "chat-b", "state" to "pending")
            fixture.canonicalOpenPrompts += json("kind" to "clarify", "prompt_id" to "qa-open-question", "execution_generation" to 7,
                "question" to "Which synthetic option?", "choices" to JSONArray().put("Amber"))
            val history = fixture.sessions.getValue("chat-b").getJSONArray("messages")
            repeat(24) { history.put(json("row_id" to (21 + it), "role" to "assistant", "content" to "Earlier synthetic row $it")) }
            runBlocking { app.cache.write(scope.session("chat-b"), "draft", Draft("", anchor = 1, anchorId = "21").encode(), true) }
            compose.runOnIdle { vm.handlePush(source, event) }
            await { vm.authenticatedScope() == scope.session("chat-b") && vm.chat.value.clarification?.string("clarify_id") == "qa-open-question" }
            try {
                compose.waitUntil(15_000) { runCatching { compose.onNodeWithText("Which synthetic option?").assertIsDisplayed() }.isSuccess }
            } catch (error: androidx.compose.ui.test.ComposeTimeoutException) {
                val list = dev.hermes.android.ui.TranscriptScrollProbe.state
                throw AssertionError("Prompt viewport: tab=${vm.ui.value.tab}, focus=${vm.promptFocus.value?.third}, anchor=${vm.chat.value.anchorId}, " +
                    "first=${list?.firstVisibleItemIndex}, count=${list?.layoutInfo?.totalItemsCount}, cardVisible=${list?.layoutInfo?.visibleItemsInfo?.any { it.key == "clarify:qa-open-question" }}", error)
            }
            assertTrue("Opening the chat never answers on the user's behalf", fixture.respondedPrompts.isEmpty())
        } finally {
            fixture.canonicalAuthority = false
            dev.hermes.android.push.KeepConnectedService.clientFactoryForTest = original
            prefs.edit().apply { if (oldBinding == null) remove(key) else putString(key, oldBinding) }.commit()
        }
    }

    @Test fun pushForAnotherProfilePersistsSubsequentBearerRefreshes() = withFixture { vm, fixture ->
        val source = "push-refresh-source"
        val event = "push-refresh-event"
        val scope = fixture.scope.copy(profile = "coder")
        val now = System.currentTimeMillis() / 1000
        val refreshToken = "push-refresh-token"
        val bearer = dev.hermes.android.data.NativeBearerRecord("push-access", refreshToken, now + 3600, fixture.scope.origin, fixture.scope.owner, "default", "fixture", now - 60)
        val auth = dev.hermes.android.data.AuthContext(fixture.scope.origin, emptyList(), fixture.scope.owner, "default", backend = "hermes-dashboard", bearer = bearer)
        val previousFactory = dev.hermes.android.push.KeepConnectedService.clientFactoryForTest
        val pushClients = mutableListOf<dev.hermes.android.data.BeaconClient>()
        val profileClients = mutableListOf<dev.hermes.android.data.BeaconClient>()
        try {
            fixture.currentRefreshToken = refreshToken
            runBlocking { app.auth.persist(auth) }
            assertTrue(app.push.bindKeepConnectedSource(scope, source))
            fixture.incomingNotification = json(
                "seq" to 1,
                "event_id" to event,
                "owner_id" to scope.owner,
                "profile" to scope.profile,
                "kind" to "task_result",
                "state" to "finished",
                "source_ref" to source,
                "session_id" to "chat-b",
                "reason" to "Profile refresh test",
            )
            dev.hermes.android.push.KeepConnectedService.clientFactoryForTest = { current, store -> fixture.freshClientFor(current, store).also(pushClients::add) }
            val profileSwitchClientFactory: (dev.hermes.android.data.AuthContext) -> dev.hermes.android.data.BeaconClient = { current ->
                fixture.freshClientFor(current, app.auth).also(profileClients::add)
            }
            field(vm, "profileSwitchClientFactoryForTest", profileSwitchClientFactory)
            fixture.forceExpiredAccessToken = bearer.accessToken
            vm.handlePush(source, event)
            await { vm.ui.value.tab == "Chat" && vm.ui.value.profile == scope.profile && vm.chat.value.sessionId == "chat-b" && vm.chat.value.projectionReady }
            val firstRefresh = requireNotNull(app.auth.read(auth.origin).bearer)
            assertEquals(scope.profile, firstRefresh.profile)
            assertEquals(fixture.currentRefreshToken, firstRefresh.refreshToken)
            assertEquals(listOf(refreshToken), fixture.refreshTokensUsed.toList())

            fixture.forceExpiredAccessToken = firstRefresh.accessToken
            runBlocking { vm.refreshSessions(force = true).join() }
            await { fixture.refreshTokensUsed.size == 2 && app.auth.read(auth.origin).bearer?.refreshToken == fixture.currentRefreshToken }
            assertEquals(listOf(refreshToken, firstRefresh.refreshToken), fixture.refreshTokensUsed.toList())
            assertEquals(fixture.currentRefreshToken, vm.client?.auth?.bearer?.refreshToken)
            receipts += "Opening a notification for another profile rebuilds the active client from stored auth, so its next bearer rotation is persisted."
        } finally {
            fixture.forceExpiredAccessToken = null
            vm.client?.closeNative()
            profileClients.forEach { it.closeNative() }
            pushClients.forEach { it.closeNative() }
            dev.hermes.android.push.KeepConnectedService.clientFactoryForTest = previousFactory
            app.getSharedPreferences("push-binding", android.content.Context.MODE_PRIVATE).edit().remove("source:" + source.digest()).commit()
        }
    }

    // Owner, 17 Nov: a reply notification of the Beacon chat opened its session as a separate chat (titled "hi") in Chat. It opens the Beacon chat, by the id
    // this phone keeps it under, whether Hermes names the notice's session by that id, by a newer one it continued the chat under, or not at all.
    @Test fun aBeaconChatNoticeOpensTheBeaconChatAndNeverAChatOfItsOwn() = withFixture { vm, fixture ->
        val scope = fixture.scope
        val previousFactory = dev.hermes.android.push.KeepConnectedService.clientFactoryForTest
        val pushClients = mutableListOf<dev.hermes.android.data.BeaconClient>()
        val profileClients = mutableListOf<dev.hermes.android.data.BeaconClient>()
        val sources = mutableListOf<String>()
        var sequence = 100L
        fun tap(kind: String, session: String, assistantChat: Boolean?) {
            val event = java.util.UUID.randomUUID().toString().replace("-", "")
            val source = "beacon-notice-${event.take(12)}"
            assertTrue(app.push.bindKeepConnectedSource(scope, source))
            sources += source
            fixture.incomingNotification = json(
                "seq" to ++sequence, "event_id" to event, "owner_id" to scope.owner, "profile" to scope.profile, "kind" to kind, "state" to "finished",
                "source_ref" to source, "session_id" to session, "reason" to "Beacon chat notice",
            ).apply { assistantChat?.let { put("assistant_chat", it) } }
            vm.handlePush(source, event)
        }
        try {
            dev.hermes.android.push.KeepConnectedService.clientFactoryForTest = { current, store -> fixture.freshClientFor(current, store).also(pushClients::add) }
            val profileSwitchClientFactory: (dev.hermes.android.data.AuthContext) -> dev.hermes.android.data.BeaconClient = { auth ->
                fixture.freshClientFor(auth, app.auth).also(profileClients::add)
            }
            field(vm, "profileSwitchClientFactoryForTest", profileSwitchClientFactory)
            runBlocking { app.cache.write(scope, "beacon-session", "chat-a", protected = true) }
            // Hermes says nothing: the chat the notice names is the one this phone keeps.
            tap("completion", "chat-a", null)
            await { vm.ui.value.tab == "Beacon" && vm.chat.value.sessionId == "chat-a" && vm.chat.value.projectionReady }
            assertTrue(vm.isBeaconConversation())
            // Hermes finished the turn under a session it continued the chat under: still the Beacon chat, opened by the id this phone saved it under.
            tap("completion", "chat-a-2", true)
            await { vm.ui.value.tab == "Beacon" && vm.chat.value.sessionId == "chat-a" && vm.chat.value.projectionReady }
            assertTrue(vm.isBeaconConversation())
            // Another chat's notice opens that chat in Chat, as before.
            tap("completion", "chat-b", null)
            await { vm.ui.value.tab == "Chat" && vm.chat.value.sessionId == "chat-b" && vm.chat.value.projectionReady }
            receipts += "A notification of the Beacon chat opens the Beacon tab on the chat this phone keeps, also after Hermes continued the chat under a new session; another chat's notification still opens that chat."
        } finally {
            dev.hermes.android.push.KeepConnectedService.clientFactoryForTest = previousFactory
            vm.client?.closeNative()
            profileClients.forEach { it.closeNative() }
            pushClients.forEach { it.closeNative() }
            val prefs = app.getSharedPreferences("push-binding", android.content.Context.MODE_PRIVATE).edit()
            sources.forEach { prefs.remove("source:" + it.digest()) }
            prefs.commit()
        }
    }

    // R3-F7: a question alert tapped while a reconnect was on its way (a fresh start, a return with no connection, the network back) opened the last
    // chat: both bump the sign-in generation only after their first suspension, so the open gave up without a word whenever the reconnect bumped later.
    @Test fun aQuestionAlertOpensItsChatAtTheQuestionWhileAReconnectIsOnItsWay() = withFixture { vm, fixture ->
        val scope = fixture.scope
        val previousFactory = dev.hermes.android.push.KeepConnectedService.clientFactoryForTest
        val pushClients = mutableListOf<dev.hermes.android.data.BeaconClient>()
        val profileClients = mutableListOf<dev.hermes.android.data.BeaconClient>()
        val event = java.util.UUID.randomUUID().toString().replace("-", "")
        val source = "question-notice-${event.take(12)}"
        try {
            dev.hermes.android.push.KeepConnectedService.clientFactoryForTest = { current, store -> fixture.freshClientFor(current, store).also(pushClients::add) }
            val profileSwitchClientFactory: (dev.hermes.android.data.AuthContext) -> dev.hermes.android.data.BeaconClient = { auth ->
                fixture.freshClientFor(auth, app.auth).also(profileClients::add)
            }
            field(vm, "profileSwitchClientFactoryForTest", profileSwitchClientFactory)
            assertTrue(app.push.bindKeepConnectedSource(scope, source))
            fixture.incomingNotification = json("seq" to 1, "event_id" to event, "owner_id" to scope.owner, "profile" to scope.profile, "kind" to "clarify",
                "state" to "pending", "source_ref" to source, "session_id" to "chat-b", "reason" to "Question notice")
            compose.runOnIdle { vm.handlePush(source, event); vm.connect(scope.origin) }
            await { vm.chat.value.sessionId == "chat-b" && vm.chat.value.projectionReady && !vm.ui.value.loading }
            // The reconnect that yielded never takes the chat back afterwards.
            repeat(15) { Thread.sleep(200); assertEquals("chat-b", vm.chat.value.sessionId) }
            assertEquals("Chat", vm.ui.value.tab)
            receipts += "A question alert opens its own chat also when a reconnect starts while it opens."
        } finally {
            dev.hermes.android.push.KeepConnectedService.clientFactoryForTest = previousFactory
            vm.client?.closeNative()
            profileClients.forEach { it.closeNative() }
            pushClients.forEach { it.closeNative() }
            app.getSharedPreferences("push-binding", android.content.Context.MODE_PRIVATE).edit().remove("source:" + source.digest()).commit()
        }
    }

    // R3-F7 guard: a reconnect that yielded to a notification open is not lost when the open fails with no connection: it runs after it.
    @Test fun aReconnectThatYieldedToAFailedNotificationOpenRunsAfterIt() = withFixture { vm, fixture ->
        val scope = fixture.scope
        val previousFactory = dev.hermes.android.push.KeepConnectedService.clientFactoryForTest
        val pushClients = mutableListOf<dev.hermes.android.data.BeaconClient>()
        val profileClients = mutableListOf<dev.hermes.android.data.BeaconClient>()
        val source = "gone-notice-" + java.util.UUID.randomUUID().toString().replace("-", "").take(12)
        try {
            dev.hermes.android.push.KeepConnectedService.clientFactoryForTest = { current, store -> fixture.freshClientFor(current, store).also(pushClients::add) }
            val profileSwitchClientFactory: (dev.hermes.android.data.AuthContext) -> dev.hermes.android.data.BeaconClient = { auth ->
                fixture.freshClientFor(auth, app.auth).also(profileClients::add)
            }
            field(vm, "profileSwitchClientFactoryForTest", profileSwitchClientFactory)
            assertTrue(app.push.bindKeepConnectedSource(scope, source))
            fixture.incomingNotification = null
            compose.runOnIdle { field(vm, "client", null); vm.handlePush(source, "notice-gone"); vm.connect(scope.origin) }
            await { vm.client != null && vm.ui.value.connected && !vm.ui.value.loading && !vm.ui.value.restoringSession }
            receipts += "A reconnect that yielded to a notification open that failed still connects afterwards."
        } finally {
            dev.hermes.android.push.KeepConnectedService.clientFactoryForTest = previousFactory
            vm.client?.closeNative()
            profileClients.forEach { it.closeNative() }
            pushClients.forEach { it.closeNative() }
            app.getSharedPreferences("push-binding", android.content.Context.MODE_PRIVATE).edit().remove("source:" + source.digest()).commit()
        }
    }

    @Test fun leavingTheAssistantTabNeverLeavesItsConversationInChat() = withFixture { vm, fixture ->
        // The assistant profile is a saved phone preference another case can change; this case states its own before it opens the tab.
        val assistantKey = stringPreferencesKey("assistant_profile")
        val priorAssistantProfile = runBlocking { app.preferences.data.first()[assistantKey] }
        runBlocking { app.preferences.edit { it[assistantKey] = fixture.scope.profile } }
        try {
            await { vm.preferences.value.assistantProfile == fixture.scope.profile }
            compose.runOnIdle { vm.newChat() }
            // Wait for the new chat to have its id: a blank session here let the assistant switch race the open, and Chat came back as a different new chat.
            await { vm.chat.value.sessionId.startsWith("new-") && !vm.ui.value.newChatOpening }
            val before = vm.chat.value.sessionId
            compose.runOnIdle { vm.tab("Beacon") }
            await { vm.ui.value.tab == "Beacon" && !vm.ui.value.beaconOpening && vm.chat.value.projectionReady && vm.chat.value.sessionId.isNotBlank() && vm.chat.value.sessionId != before }
            val assistant = vm.chat.value.sessionId
            compose.runOnIdle { vm.tab("Chat") }
            // The class-wide wait reports the tab, the assistant session and the saved chat if the switch back stalls.
            await { vm.chat.value.sessionId != assistant }
            assertEquals("Chat returns to the new chat it had", before, vm.chat.value.sessionId)
            receipts += "Leaving the assistant tab returns Chat to its own chat, even a new one, never the assistant's conversation."
        } finally {
            runBlocking { app.preferences.edit { if (priorAssistantProfile == null) it.remove(assistantKey) else it[assistantKey] = priorAssistantProfile } }
        }
    }

    @Test fun leavingAssistantThroughSettingsReturnsToChatsAndReenteringFromMoreStaysOnBeacon() = withFixture { vm, fixture ->
        val assistantScope = fixture.scope.copy(profile = "coder")
        val profileClients = mutableListOf<dev.hermes.android.data.BeaconClient>()
        var assistantSession = ""
        try {
            val profileSwitchClientFactory: (dev.hermes.android.data.AuthContext) -> dev.hermes.android.data.BeaconClient = { auth ->
                fixture.freshClientFor(auth, app.auth).also(profileClients::add)
            }
            field(vm, "profileSwitchClientFactoryForTest", profileSwitchClientFactory)
            runBlocking {
                app.cache.delete(fixture.scope.session("chat-b"), "session")
                listOf("beacon-session", "beacon-opening", "selected-session").forEach { app.cache.delete(assistantScope, it) }
                app.preferences.edit { it[stringPreferencesKey("assistant_profile")] = "coder" }
            }
            await { vm.preferences.value.assistantProfile == "coder" }
            compose.runOnIdle { vm.selectSession("chat-b") }
            await { vm.chat.value.sessionId == "chat-b" && vm.chat.value.projectionReady }
            compose.runOnIdle { vm.openAssistant() }
            await { vm.ui.value.tab == "Beacon" && vm.ui.value.profile == "coder" && !vm.ui.value.beaconOpening && vm.chat.value.projectionReady && vm.isBeaconConversation() }
            assistantSession = vm.chat.value.sessionId

            compose.runOnIdle { vm.more("Settings") }
            await { vm.ui.value.tab == "More" && vm.ui.value.morePage == "Settings" }
            compose.runOnIdle { vm.tab("Chat") }
            await { vm.ui.value.tab == "Chat" && vm.ui.value.profile == fixture.scope.profile && vm.chat.value.sessionId == "chat-b" && vm.chat.value.projectionReady }

            compose.runOnIdle { vm.more("Settings"); vm.openAssistant() }
            await { vm.ui.value.tab == "Beacon" && vm.ui.value.profile == "coder" && !vm.ui.value.beaconOpening && vm.chat.value.sessionId == assistantSession && vm.chat.value.projectionReady }
            receipts += "Leaving Beacon through Settings restores the original chat profile and session once; entering Beacon from More keeps its assistant profile."
        } finally {
            vm.client?.closeNative()
            profileClients.forEach { it.closeNative() }
            runBlocking {
                app.preferences.edit { it.remove(stringPreferencesKey("assistant_profile")); it.remove(stringPreferencesKey("assistant_return")) }
                app.cache.delete(fixture.scope.session("chat-b"), "session")
                app.cache.delete(fixture.scope, "selected-session")
                listOf("beacon-session", "beacon-opening", "selected-session").forEach { app.cache.delete(assistantScope, it) }
                if (assistantSession.isNotBlank()) app.cache.delete(assistantScope.session(assistantSession), "session")
            }
        }
    }

    @Test fun pickingAProfileOnTheAssistantTabIsForTheChats() = withFixture { vm, fixture ->
        compose.runOnIdle { vm.tab("Beacon") }
        await { vm.ui.value.tab == "Beacon" && !vm.ui.value.beaconOpening && vm.chat.value.projectionReady }
        try {
            compose.runOnIdle { vm.chooseProfile("coder") }
            await { vm.ui.value.tab == "Chat" && vm.ui.value.profile == "coder" }
            receipts += "A profile picked while on the assistant tab applies to the chats and opens Chat, leaving the assistant's profile alone."
        } finally {
            runBlocking {
                app.preferences.edit { it.remove(stringPreferencesKey("assistant_return")) }
                listOf("beacon-session", "new-chat-shell", "selected-session").forEach { app.cache.delete(fixture.scope.copy(profile = "coder"), it) }
            }
        }
    }

    @Test fun newChatComposerLoadsProfileDefaultsInsteadOfThePreviousChatsOverrides() = withFixture { vm, fixture ->
        fixture.profileModel = "profile-model"
        fixture.reasoningEffort = "low"
        compose.runOnIdle { vm.pickModel("other-model", "fixture") }
        await { vm.modelSaving.value.isBlank() && vm.chat.value.raw.string("model") == "other-model" }
        compose.runOnIdle { vm.setReasoning("high") }
        await { !vm.reasoningSaving.value && vm.chat.value.sessionReasoningEffort == "high" }
        compose.runOnIdle { vm.newChat() }
        await { vm.chat.value.sessionId.startsWith("new-") && vm.chat.value.projectionReady && vm.data.value["profile-defaults"]?.string("session_id") == vm.chat.value.sessionId }
        compose.onNodeWithTag("composer-model-effort", useUnmergedTree = true).assert(hasAnyDescendant(hasText("Profile Model"))).assert(hasAnyDescendant(hasText("Low")))
        assertEquals("profile-model", fixture.profileModel)
        assertEquals("low", fixture.reasoningEffort)
        receipts += "A new chat displays the profile defaults without inheriting the previous chat's model or reasoning override."
    }

    @Test fun assistantChatModelChoiceKeepsItsSettingsDefaultAndSurvivesReopening() = withFixture { vm, fixture ->
        var assistantScope = fixture.scope
        var assistantChat = ""
        try {
            assistantScope = fixture.scope.copy(profile = runBlocking {
                app.preferences.data.first()[stringPreferencesKey("assistant_profile")].orEmpty().ifBlank { "default" }
            })
            if (assistantScope != fixture.scope) runBlocking {
                listOf("new-chat-shell", "new-chat-attempt", "initial-draft", "selected-session", "beacon-session", "beacon-opening").forEach { app.cache.delete(assistantScope, it) }
                (1..24).forEach { n -> listOf("pending", "draft", "session", "client-created-shell", "side-question").forEach { app.cache.delete(assistantScope.session("new-$n"), it) } }
            }
            compose.runOnIdle { vm.tab("Beacon") }
            await {
                val sessionId = vm.chat.value.sessionId
                vm.ui.value.tab == "Beacon" && !vm.ui.value.beaconOpening && vm.isBeaconConversation() && vm.chat.value.projectionReady &&
                    fixture.sessions[sessionId]?.getJSONObject("info")?.string("model") == vm.chat.value.raw.string("model")
            }
            assistantChat = vm.chat.value.sessionId
            assertEquals(assistantChat, runBlocking { app.cache.read(assistantScope, "beacon-session") })
            compose.runOnIdle { vm.setAssistantModel("other-model", "fixture") }
            await {
                vm.preferences.value.assistantModel == "other-model" && vm.chat.value.sessionId == assistantChat &&
                    vm.chat.value.raw.string("model") == "other-model" && vm.conversationPending.value.isEmpty()
            }
            compose.onNodeWithTag("composer-model-effort").performClick()
            await { vm.data.value["picker:models"]?.rows("groups")?.isNotEmpty() == true && "picker:models" !in vm.refreshing.value }
            compose.onNodeWithTag("model:fixture:synthetic-model").performClick()
            await {
                vm.modelSaving.value.isBlank() && vm.chat.value.sessionId == assistantChat &&
                    vm.chat.value.raw.string("model") == "synthetic-model" && vm.catalog.value.isBlank() && vm.conversationPending.value.isEmpty()
            }
            assertEquals("other-model", vm.preferences.value.assistantModel)
            compose.runOnIdle { vm.tab("Chat") }
            await { vm.ui.value.tab == "Chat" && vm.chat.value.sessionId == "chat-a" && vm.chat.value.projectionReady }
            compose.runOnIdle { vm.tab("Beacon") }
            await {
                vm.ui.value.tab == "Beacon" && !vm.ui.value.beaconOpening && vm.isBeaconConversation() &&
                    vm.chat.value.sessionId == assistantChat && vm.chat.value.projectionReady &&
                    fixture.sessions[assistantChat]?.getJSONObject("info")?.string("model") == vm.chat.value.raw.string("model")
            }
            assertEquals("synthetic-model", vm.chat.value.raw.string("model"))
            assertEquals(assistantChat, runBlocking { app.cache.read(assistantScope, "beacon-session") })
            receipts += "An assistant chat model pick stays in that chat, preserves its Settings default, and survives reopening."
        } finally {
            runBlocking {
                app.preferences.edit { it.remove(stringPreferencesKey("assistant_model")); it.remove(stringPreferencesKey("assistant_provider")) }
                if (assistantScope != fixture.scope) {
                    val watcher = BeaconViewModel::class.java.getDeclaredField("sessionWatch").apply { isAccessible = true }.get(vm) as? kotlinx.coroutines.Job
                    watcher?.cancel()
                    watcher?.join()
                    val id = assistantChat.ifBlank { app.cache.read(assistantScope, "beacon-session").orEmpty() }
                    listOf("new-chat-shell", "new-chat-attempt", "initial-draft", "selected-session", "beacon-session", "beacon-opening").forEach { app.cache.delete(assistantScope, it) }
                    if (id.isNotBlank()) listOf("pending", "draft", "session", "client-created-shell", "side-question").forEach { app.cache.delete(assistantScope.session(id), it) }
                }
            }
        }
    }

    @Test fun theAssistantsNameShowsWhereverTheAssistantIsNamed() = withFixture { vm, fixture ->
        try {
            compose.runOnIdle { vm.more("Assistant") }
            compose.onNodeWithTag("assistant-name").performTextReplacement("Nova")
            compose.onNodeWithTag("assistant-name-save").performClick()
            await { vm.preferences.value.assistantName == "Nova" }
            // The process-wide copy for services follows the saved setting asynchronously.
            await { dev.hermes.android.data.currentAssistantName == "Nova" }

            compose.runOnIdle { vm.tab("Beacon") }
            await { vm.ui.value.tab == "Beacon" && !vm.ui.value.beaconOpening && vm.chat.value.projectionReady }
            compose.waitUntil(5_000) { compose.onAllNodesWithText("Message Nova", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
            compose.runOnIdle { vm.toggleSessions(true) }
            compose.waitUntil(5_000) { compose.onAllNodes(hasTestTag("history-beacon-row") and hasText("Nova", substring = true)).fetchSemanticsNodes().isNotEmpty() }
            receipts += "Renaming the assistant in Settings shows the new name on its tab and composer."
        } finally {
            runBlocking { app.preferences.edit { it.remove(stringPreferencesKey("assistant_name")) } }
        }
    }

    @Test fun forgottenPinnedBeaconConversationIsReplacedInPlaceWithItsDraft() = withFixture { vm, fixture ->
        // Live 2026-10-19: the pinned Beacon chat kept a pointer to a shell Hermes never saved and refused every send.
        var pinnedId = ""
        var freshId = ""
        try {
            compose.runOnIdle { vm.tab("Beacon") }
            await { vm.ui.value.tab == "Beacon" && vm.chat.value.sessionId.startsWith("new-") && !vm.ui.value.beaconOpening && vm.chat.value.projectionReady }
            pinnedId = vm.chat.value.sessionId
            assertEquals(pinnedId, runBlocking { app.cache.read(fixture.scope, "beacon-session") })
            fixture.markUnpromptedShell(pinnedId)
            fixture.forgetUnpromptedShell(pinnedId)
            runBlocking { app.cache.delete(fixture.scope.session(pinnedId), "session") }
            compose.runOnIdle { vm.composer(TextFieldValue("Pinned draft")); vm.selectSession(pinnedId) }

            await { vm.ui.value.tab == "Beacon" && vm.chat.value.sessionId.startsWith("new-") && vm.chat.value.sessionId != pinnedId && !vm.ui.value.beaconOpening && vm.chat.value.projectionReady }
            freshId = vm.chat.value.sessionId
            assertEquals(freshId, runBlocking { app.cache.read(fixture.scope, "beacon-session") })
            assertTrue("The forgotten pinned shell was resumed", fixture.requests.any {
                it.string("method") == "session.resume" && it.getJSONObject("params").string("session_id") == pinnedId
            })
            assertEquals("Pinned draft", vm.composer.value.text)
            compose.runOnIdle { vm.send() }
            await { fixture.requests.count { it.string("method") == "prompt.submit" } == 1 }
            assertEquals("Pinned draft", fixture.requests.single { it.string("method") == "prompt.submit" }.getJSONObject("params").string("text"))
            receipts += "A pinned Beacon conversation Hermes has forgotten is replaced by a fresh pinned one in place, with its draft, and sends once."
        } finally {
            runBlocking {
                listOf(pinnedId, freshId).filter(String::isNotBlank).forEach { id ->
                    listOf("client-created-shell", "session", "draft", "pending").forEach { app.cache.delete(fixture.scope.session(id), it) }
                }
                listOf("beacon-session", "beacon-opening", "selected-session", "initial-draft").forEach { app.cache.delete(fixture.scope, it) }
            }
        }
    }

    /**
     * H1b P0-1 (UX pass, 1.2.3): Beacon's chat, with saved turns, was deleted on Hermes (History, the dashboard). Before, every Beacon open landed on its
     * saved copy with "Chat unavailable" and "This item is no longer available": the tab was stuck. Now the phone forgets it quietly and opens Beacon the
     * normal way, a fresh chat, with no notice. Related: Beacon's chat never becomes the Chat tab's remembered chat (it showed there as an untitled "New chat").
     */
    @Test fun aBeaconChatDeletedOnHermesIsReplacedQuietly_andNeverReopensOnTheChatTab() = withFixture { vm, fixture ->
        var freshId = ""
        try {
            // Beacon's chat has saved turns and the app's own saved copy; the owner left words in it and a message Hermes never took.
            runBlocking { app.cache.write(fixture.scope, "beacon-session", "chat-b", true) }
            compose.runOnIdle { vm.tab("Beacon") }
            await { vm.ui.value.tab == "Beacon" && vm.chat.value.sessionId == "chat-b" && vm.chat.value.projectionReady && vm.chat.value.messages.isNotEmpty() && !vm.ui.value.beaconOpening }
            val box = QueuedMessage("Box words", state = "settled", outcome = "cancelled", id = "box-1", createdAt = 1)
            val waiting = QueuedMessage("Waiting words", state = "queued", id = "wait-1", createdAt = 2)
            val oldBox = fixture.scope.session("chat-b")
            compose.runOnIdle {
                vm.composer(TextFieldValue("Unsent words"))
                showSavedQueue(vm, oldBox, listOf(box, waiting))
                vm.tab("Chat")
            }
            await {
                vm.ui.value.tab == "Chat" && vm.chat.value.sessionId != oldBox.session &&
                    runBlocking { app.cache.read(oldBox, "draft") }?.let(Draft::decode)?.let { saved ->
                        saved.text == "Unsent words" && saved.queued.any { it.id == box.id && it.text == box.text }
                    } == true
            }
            // Deleted on Hermes (History, the dashboard).
            fixture.deleteOnHermes("chat-b")
            compose.runOnIdle { vm.clearMessage(); vm.tab("Beacon") }
            await { vm.ui.value.tab == "Beacon" && vm.chat.value.sessionId.startsWith("new-") && !vm.ui.value.beaconOpening && vm.chat.value.projectionReady }
            freshId = vm.chat.value.sessionId
            assertEquals(freshId, runBlocking { app.cache.read(fixture.scope, "beacon-session") })
            assertEquals("quietly: no notice", "", vm.ui.value.notice)
            assertEquals("quietly: no error", "", vm.ui.value.error)
            assertEquals("", vm.ui.value.beaconError)
            assertFalse(vm.chat.value.status, vm.chat.value.status.contains("unavailable"))
            assertNotEquals("Beacon's chat is not the Chat tab's chat", freshId, runBlocking { app.cache.read(fixture.scope, "selected-session") })
            await { vm.composer.value.text == "Unsent words" && vm.chat.value.queued.map { it.id }.containsAll(listOf("box-1", "wait-1")) }
            // Root msg_f2774c2f5936: both wait as Not sent because their chat was deleted, and nothing goes into the new chat without the owner's Retry.
            assertTrue(vm.chat.value.queued.toString(), vm.chat.value.queued.filter { it.id in setOf("box-1", "wait-1") }.all { it.notSent() && it.outcome == CHAT_GONE_OUTCOME })
            runBlocking { kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) { vm.awaitSelection() } }
            compose.waitForIdle()
            assertTrue("Nothing was sent by itself", fixture.requests.none { it.string("method") == "prompt.submit" })
            receipts += "A Beacon chat deleted on Hermes is forgotten quietly and Beacon opens a fresh chat with the unsent words and box message; the Chat tab never reopens Beacon's chat."
        } finally {
            runBlocking {
                listOf("chat-b", freshId).filter(String::isNotBlank).forEach { id ->
                    listOf("client-created-shell", "session", "draft", "pending").forEach { app.cache.delete(fixture.scope.session(id), it) }
                }
                listOf("beacon-session", "beacon-opening", "selected-session", "initial-draft").forEach { app.cache.delete(fixture.scope, it) }
            }
        }
    }

    private fun showSavedQueue(vm: BeaconViewModel, scope: Scope, rows: List<QueuedMessage>) {
        runBlocking { app.cache.changeBox(scope) { saved -> (saved ?: Draft()).copy(queued = rows) } }
        flow<ChatState>(vm, "_chat").value = vm.chat.value.copy(queued = rows)
    }

    @Test fun transientResumeKeepsTheLiveUnpersistedBeaconChat() = withFixture { vm, fixture ->
        compose.runOnIdle { vm.tab("Beacon") }
        await { vm.isBeaconConversation() && vm.chat.value.projectionReady }
        val id = vm.chat.value.sessionId
        val creates = fixture.requests.count { it.string("method") == "session.create" }
        fixture.assistantLookup = 200 to json("conversation_id" to id)
        fixture.storageUnavailableOnResume = id
        fixture.markUnpromptedShell(id)
        runBlocking {
            fixture.client.nativeSession("chat-a")
            val live = fixture.client.nativeRpc("session.active_list").rows("sessions")
            assertTrue(live.any { it.string("session_key") == id && it.string("id") == fixture.unseenRuntime(id) })
            assertFalse(fixture.client.nativeGet("/api/sessions/$id/mutation-snapshot", mapOf("profile" to fixture.scope.profile)).getBoolean("exists"))
        }
        val beforeFailure = fixture.resumedSessionIds().count { it == id }
        compose.runOnIdle { vm.composer(TextFieldValue("First prompt")); vm.tab("Beacon") }
        await { fixture.resumedSessionIds().count { it == id } > beforeFailure }
        runBlocking { vm.awaitSelection() }
        await { !vm.ui.value.beaconOpening }
        assertEquals("A live first-turn chat must keep its handle", id, runBlocking { app.cache.read(fixture.scope, "beacon-session") })
        assertEquals(id, vm.chat.value.sessionId)
        assertEquals("First prompt", vm.composer.value.text)
        assertEquals(creates, fixture.requests.count { it.string("method") == "session.create" })
        fixture.storageUnavailableOnResume = null
        compose.runOnIdle { vm.tab("Beacon") }
        await { !fixture.isUnpromptedShell(id) && vm.isBeaconConversation() && vm.chat.value.projectionReady }
        compose.runOnIdle { vm.send() }
        await { fixture.requests.any { it.string("method") == "prompt.submit" } }
        val sent = fixture.requests.single { it.string("method") == "prompt.submit" }.getJSONObject("params")
        assertEquals("First prompt", sent.string("text"))
        assertEquals(fixture.unseenRuntime(id), sent.string("session_id"))
        assertEquals(id, vm.chat.value.sessionId)
    }

    @Test fun replacementRetryKeepsTheDeletedChatDraftFilesAndQueue() = withFixture { vm, fixture ->
        compose.runOnIdle { vm.tab("Beacon") }
        await { vm.isBeaconConversation() && vm.chat.value.projectionReady }
        val old = vm.chat.value.sessionId
        val text = "Keep my draft"
        val selection = androidx.compose.ui.text.TextRange(2, 6)
        val file = json("id" to "synthetic-note", "name" to "note.txt", "mime" to "text/plain")
        val row = QueuedMessage("Keep my reply", state = "settled", outcome = "cancelled", id = "retry-row", createdAt = 1)
        compose.runOnIdle {
            vm.composer(TextFieldValue(text, selection))
            flow<List<JSONObject>>(vm, "_attachments").value = listOf(file)
            showSavedQueue(vm, fixture.scope.session(old), listOf(row))
        }
        fixture.markUnpromptedShell(old)
        fixture.forgetUnpromptedShell(old)
        fixture.assistantLookup = 503 to json("detail" to "Synthetic lookup unavailable")
        compose.runOnIdle { vm.tab("Beacon") }
        await { !vm.ui.value.beaconOpening && vm.ui.value.beaconError.isNotBlank() }
        fixture.assistantLookup = 200 to json("conversation_id" to "chat-b")
        compose.onNodeWithText(if (args.getString("native_ui_language") == "ar") "إعادة المحاولة" else "Retry").performClick()
        await { vm.isBeaconConversation() && vm.chat.value.projectionReady && vm.chat.value.sessionId == "chat-b" }
        assertEquals("Retry must restore the deleted chat's composer", text, vm.composer.value.text)
        assertEquals(selection, vm.composer.value.selection)
        assertEquals(listOf(file.toString()), vm.attachments.value.map(JSONObject::toString))
        val restored = vm.chat.value.queued.single { it.id == row.id }
        assertTrue(restored.notSent() && restored.outcome == CHAT_GONE_OUTCOME)
        val saved = runBlocking { Draft.decode(requireNotNull(app.cache.read(fixture.scope.session("chat-b"), "draft"))) }
        assertEquals(text, saved.text)
        assertEquals(listOf(row.id), saved.queued.map { it.id })
        assertEquals(listOf(file.toString()), saved.attachments.map(JSONObject::toString))
        assertTrue(fixture.requests.none { it.string("method") == "prompt.submit" })
    }

    @Test fun reopeningAPendingTransferKeepsTheRegisteredChatsOwnDraft() = withFixture { vm, fixture ->
        val owner = fixture.scope
        val old = "deleted-synthetic-chat"
        val target = owner.session("chat-b")
        val token = "synthetic-handoff"
        val incoming = Draft("Recovered words", attachments = listOf(json("id" to "note", "name" to "note.txt")))
        val record = JSONObject(incoming.encode()).put("from", old).put("transfer_id", token).toString()
        val other = owner.copy(profile = "coder")
        try {
            runBlocking {
                // A new opening sees only the protected rows, including the old handle if the app stopped before clearing it.
                app.cache.write(owner, "beacon-draft-transfer", record, true)
                app.cache.write(other, "beacon-draft-transfer", "other profile's transfer", true)
                app.cache.write(owner, "beacon-session", old, true)
                app.cache.write(target, "draft", Draft("Already here").encode(), true)
            }
            fixture.assistantLookup = 200 to json("conversation_id" to target.session)
            compose.runOnIdle { vm.tab("Beacon") }
            await { vm.isBeaconConversation() && vm.chat.value.sessionId == target.session && vm.chat.value.projectionReady }
            assertEquals("Already here", vm.composer.value.text)
            val row = vm.chat.value.queued.single { it.id == token }
            assertEquals("Recovered words", row.text)
            assertEquals("note.txt", row.attachments.single().string("name"))
            assertTrue(row.notSent() && row.outcome == CHAT_GONE_OUTCOME)
            runBlocking {
                assertNull(app.cache.read(owner, "beacon-draft-transfer"))
                assertEquals("other profile's transfer", app.cache.read(other, "beacon-draft-transfer"))
                // Replay the durable boundary after the target write and before the pending record was retired.
                val disk = JSONObject(requireNotNull(app.cache.read(target, "draft"))).put("beacon_transfer_id", token)
                app.cache.write(target, "draft", disk.toString(), true)
                app.cache.write(owner, "beacon-draft-transfer", record, true)
            }
            val reopen = compose.runOnIdle { vm.openBeacon() }
            runBlocking { reopen.join() }
            assertEquals("Already here", vm.composer.value.text)
            assertEquals(listOf(token), vm.chat.value.queued.map { it.id })
            assertNull(runBlocking { app.cache.read(owner, "beacon-draft-transfer") })
            assertTrue(fixture.requests.none { it.string("method") == "prompt.submit" })
        } finally {
            runBlocking {
                app.cache.delete(owner, "beacon-draft-transfer")
                app.cache.delete(other, "beacon-draft-transfer")
            }
        }
    }

    @Test fun turnlessBeaconChatRecoversFromStorageUnavailable() = withFixture { vm, fixture ->
        compose.runOnIdle { vm.tab("Beacon") }
        await { vm.ui.value.tab == "Beacon" && !vm.ui.value.beaconOpening && vm.chat.value.sessionId.startsWith("new-") && vm.chat.value.projectionReady }
        val old = vm.chat.value.sessionId
        assertTrue(vm.chat.value.messages.isEmpty())
        compose.runOnIdle { vm.composer(TextFieldValue("Unsent draft")) }
        fixture.markUnpromptedShell(old)
        fixture.storageUnavailableOnResume = old
        fixture.forgetUnpromptedShell(old)
        compose.runOnIdle { vm.selectSession(old) }
        await { vm.chat.value.sessionId != old && vm.chat.value.sessionId.startsWith("new-") && vm.chat.value.projectionReady && !vm.ui.value.beaconOpening }
        assertEquals("Unsent draft", vm.composer.value.text)
        assertTrue(fixture.resumedSessionIds().contains(old))
        assertEquals(vm.chat.value.sessionId, runBlocking { app.cache.read(fixture.scope, "beacon-session") })
        capture("turnless-recovered")
        compose.runOnIdle { vm.send() }
        await { fixture.requests.any { it.string("method") == "prompt.submit" && it.getJSONObject("params").string("text") == "Unsent draft" } }
    }

    @Test fun inconclusiveOrDeniedReadsKeepThePinnedBeaconChat() = withFixture { vm, fixture ->
        compose.runOnIdle { vm.tab("Beacon") }
        await { vm.ui.value.tab == "Beacon" && !vm.ui.value.beaconOpening && vm.chat.value.sessionId.startsWith("new-") && vm.chat.value.projectionReady }
        val id = vm.chat.value.sessionId
        fixture.unsavedRows += id
        fixture.storageUnavailableOnResume = id
        runBlocking { fixture.client.nativeSession("chat-a") }
        fun readAgain() {
            compose.runOnIdle { vm.selectSession(id) }
            runBlocking { vm.awaitSelection() }
            assertEquals(id, vm.chat.value.sessionId)
            assertEquals(id, runBlocking { app.cache.read(fixture.scope, "beacon-session") })
        }
        readAgain() // The chat is still listed.
        fixture.sessions.getValue(id).getJSONObject("info").put("hidden", true)
        readAgain() // The same stored id can be absent from the first page.
        fixture.deleteOnHermes(id)
        fixture.sessionListFailures = mapOf(fixture.scope.profile to (503 to "Storage unavailable"))
        readAgain()
        fixture.sessionListFailures = emptyMap()
        fixture.nativeStatusFailure = true
        readAgain() // The stored row is gone but the runtime inventory is unavailable.
        fixture.nativeStatusFailure = false
        fixture.deniedSessionIds = setOf(id)
        val snapshots = fixture.requests.count { it.string("path").endsWith("/mutation-snapshot") }
        readAgain()
        assertEquals("A denied read must never try to replace the chat", snapshots, fixture.requests.count { it.string("path").endsWith("/mutation-snapshot") })
    }

    @Test fun retryInADeletedTurnlessBeaconChatExplainsWhyItWasNotSent() = withFixture { vm, fixture ->
        compose.runOnIdle { vm.tab("Beacon") }
        await { vm.ui.value.tab == "Beacon" && !vm.ui.value.beaconOpening && vm.chat.value.sessionId.startsWith("new-") && vm.chat.value.projectionReady }
        val old = vm.chat.value.sessionId
        val item = QueuedMessage("Keep my reply", state = "settled", outcome = "cancelled", id = "prior-reply", createdAt = 1)
        compose.runOnIdle { showSavedQueue(vm, fixture.scope.session(old), listOf(item)) }
        fixture.markUnpromptedShell(old)
        fixture.storageUnavailableOnResume = old
        fixture.forgetUnpromptedShell(old)
        compose.onNodeWithTag("queue-retry:${item.id}").performClick()
        await { vm.chat.value.sessionId != old && vm.chat.value.queued.any { it.id == item.id && it.notSent() && it.outcome == CHAT_GONE_OUTCOME } }
        assertTrue(fixture.requests.none { it.string("method") == "prompt.submit" })
        assertFalse(noticeLog.toString(), noticeLog.any { it.contains("Reconnect before sending") })
    }

    @Test fun sendingToADeletedTurnlessBeaconChatKeepsTheMessageForExplicitRetry() = withFixture { vm, fixture ->
        compose.runOnIdle { vm.tab("Beacon") }
        await { vm.ui.value.tab == "Beacon" && !vm.ui.value.beaconOpening && vm.chat.value.sessionId.startsWith("new-") && vm.chat.value.projectionReady }
        val old = vm.chat.value.sessionId
        fixture.markUnpromptedShell(old)
        fixture.storageUnavailableOnResume = old
        fixture.forgetUnpromptedShell(old)
        compose.runOnIdle { vm.composer(TextFieldValue("Keep this message")); vm.send() }
        await { vm.chat.value.sessionId != old && vm.chat.value.queued.any { it.text == "Keep this message" && it.notSent() && it.outcome == CHAT_GONE_OUTCOME } }
        await { vm.chat.value.projectionReady && !vm.ui.value.beaconOpening }
        assertTrue(fixture.requests.none { it.string("method") == "prompt.submit" })
        val item = vm.chat.value.queued.single { it.text == "Keep this message" }
        val reason = if (args.getString("native_ui_language") == "ar") "لم تُرسل · حُذفت المحادثة" else "Not sent · Its chat was deleted"
        compose.onNodeWithTag("queue-not-sent:${item.id}", useUnmergedTree = true).assertTextEquals(reason).assertIsDisplayed()
        capture("turnless-not-sent")
        compose.onNodeWithTag("queue-retry:${item.id}").performClick()
        await { fixture.requests.count { it.string("method") == "prompt.submit" } == 1 }
        assertFalse(noticeLog.toString(), noticeLog.any { it.contains("Reconnect before sending") })
    }

    @Test fun fullModelNameFitsBesideTheApprovalShieldOnAPhone() = withFixture { vm, fixture ->
        val name = "Deepseek V4.1 Flash"
        compose.runOnIdle {
            val chat = vm.chat.value
            flow<ChatState>(vm, "_chat").value = chat.copy(raw = chat.raw.copy().put("model", "deepseek-v4.1-flash"))
            vm.storeData("picker:models", json("groups" to JSONArray().put(json("models" to JSONArray().put(json("id" to "deepseek-v4.1-flash", "label" to name))))))
            vm.storeData("picker:approvals", json("scope_key" to fixture.scope.key, "session_id" to chat.sessionId, "profile_mode" to "smart", "session_status_known" to true, "session_bypass" to false))
        }
        val model = compose.onNode(hasAnyAncestor(hasTestTag("composer-model-effort")) and hasText(name), useUnmergedTree = true)
        model.assertIsDisplayed()
        val arabic = args.getString("native_ui_language") == "ar"
        compose.onNodeWithTag("composer-approvals").assertWidthIsEqualTo(48.dp)
            .assertContentDescriptionContains(if (arabic) "يقرّر Hermes" else "Hermes decides", substring = true)
        if (!arabic) {
            val layouts = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
            model.performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.GetTextLayoutResult) { it(layouts) }
            assertFalse("The full model name must fit at standard phone width", layouts.single().isLineEllipsized(0))
        }
        capture("composer-shield")
    }

    /** H1b P1-2: a chat's notice stays with the chat; leaving for Settings or another tab clears it, so it never reads as that page's failure. */
    @Test fun aChatNoticeDoesNotFollowTheOwnerIntoSettings() = withFixture { vm, _ ->
        // Checked at the step itself: a wait would let the snackbar's own timeout clear it (the test clock runs ahead), which is not the navigation.
        compose.runOnIdle {
            vm.tab("Chat"); vm.notice("Open a chat first.")
            assertEquals("Open a chat first.", vm.ui.value.notice)
            vm.more("Appearance")
            assertEquals("Settings opens without the chat's notice", "", vm.ui.value.notice)
        }
        compose.runOnIdle {
            vm.tab("Beacon"); vm.notice("Hermes couldn't do that. Try again.")
            vm.tab("Chat")
            assertEquals("Chat opens without Beacon's notice", "", vm.ui.value.notice)
        }
        receipts += "A chat notice is cleared when the owner leaves the chat."
    }

    @Test fun referenceNavigationAndNativeBoardControls() = withFixture { vm, fixture ->
        runBlocking { app.cache.delete(fixture.scope, "kanban-draft:default") }
        showProfileDisplayNames(vm, fixture)
        compose.runOnIdle { vm.toggleSessions(true) }
        compose.onNodeWithTag("navigation-profile").assertIsDisplayed().assertTextContains("Personal profile").performClick()
        await { vm.data.value["navigation-profiles"] != null }
        compose.onNode(hasText("Personal profile") and hasAnyAncestor(isPopup())).assertExists()
        compose.onNode(hasText("Code profile") and hasAnyAncestor(isPopup())).assertExists()
        capture("reference-profiles")
        androidx.test.espresso.Espresso.pressBack()
        compose.onNodeWithTag("navigation-kanban").performScrollTo().performClick()
        await { compose.onAllNodesWithText("Review travel options").fetchSemanticsNodes().isNotEmpty() }
        capture("reference-kanban")
        compose.onNodeWithTag("kanban-new-task").performClick()
        compose.onNodeWithTag("kanban-title").performTextInput("Prepare the itinerary")
        compose.onNodeWithText("Bot profile: Unassigned").performScrollTo().performClick()
        compose.onNode(hasText("Code profile") and hasAnyAncestor(isPopup())).performClick()
        compose.onNodeWithText("Keep draft").performClick()
        compose.onNodeWithText("Continue saved task draft").performClick()
        compose.onNodeWithTag("kanban-title").assertTextContains("Prepare the itinerary")
        compose.onNodeWithText("Bot profile: Code profile").assertExists()
        compose.onNodeWithText("Save", useUnmergedTree = true).performClick()
        await { fixture.boardTasks["t_new"] != null && compose.onAllNodesWithTag("kanban-title").fetchSemanticsNodes().isEmpty() }
        assertEquals("Prepare the itinerary", fixture.boardTasks.getValue("t_new").string("title"))
        assertEquals("coder", fixture.boardTasks.getValue("t_new").string("assignee"))
        val submit = fixture.requests.single { it.string("path") == "/api/plugins/kanban/tasks" && it.string("method") == "POST" }
        assertTrue(submit.getJSONObject("body").string("idempotency_key").startsWith("beacon-"))
        receipts += "Reference drawer opens native Kanban; task draft survives closing and explicit Save dispatches one native request."
        capture("reference-kanban-saved")
        compose.runOnIdle { vm.navigate("Projects") }
        await { vm.data.value["native-projects"] != null }
        compose.onNodeWithText("Travel", useUnmergedTree = true).performClick()
        await { vm.data.value["native-project:p_project_a"] != null }
        compose.onNode(hasText("Travel planning") and hasAnyAncestor(hasTestTag("projects-screen")), useUnmergedTree = true).performClick()
        await { vm.chat.value.sessionId == "chat-a" && vm.ui.value.tab == "Chat" }
        receipts += "Native project tree and scoped conversation drill-in use their real RPC contracts."
        capture("reference-project-chat")
        compose.runOnIdle { vm.navigate("Files") }
        await { compose.onAllNodesWithText("notes.md").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Terminal").assertDoesNotExist()
        compose.onNodeWithText("notes.md").performClick()
        await { vm.editor.value.path == "C:/synthetic-workspace/notes.md" && !vm.editor.value.loading }
        assertTrue(vm.editor.value.text.text.contains("Travel notes"))
        capture("reference-files")
        compose.runOnIdle { vm.navigate("Skills") }
        await { compose.onAllNodesWithTag("skill-row-travel-planning").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Travel Planning").assertExists()
        capture("reference-skills")
        compose.runOnIdle { vm.navigate("Memory") }
        await { vm.phoneSettings.memory.value.documents.size == 2 && !vm.phoneSettings.memory.value.loading }
        // 8a344aec: Memory is a page under Settings, so its header has Back, not the navigation button.
        compose.onNodeWithContentDescription("Back").assertIsDisplayed()
        compose.onNodeWithText("Agent notes").assertExists()
        capture("reference-memory")
    }

    @Test fun richDocumentHasRealDiagramsAndSafeHtml() = withFixture { vm, fixture ->
        runBlocking { app.cache.delete(fixture.scope.session("chat-a"), "reading-checklist:700") }
        val content = """
            ## Launch plan
            - [ ] Review the itinerary
            - [x] Check the dates

            | Plan | Days |
            |---|---:|
            | City | 3 |
            | Mountain | 5 |

            > [!TIP]
            > Check the forecast before departure.

            ```mermaid
            flowchart TD
              Start[Travel request] --> Check{Ready?}
              Check -->|Yes| Go[Book trip]
              Check -->|No| Edit[Review plan]
            ```

            ```html
            <h2>Trip card</h2><p>Ready for review</p><script>window.unsafeRan=true</script><img src="https://private.invalid/tracker">
            ```

            ```diff
            - old plan
            + reviewed plan
            ```
        """.trimIndent()
        compose.runOnIdle { flow<ChatState>(vm, "_chat").value = vm.chat.value.copy(messages = listOf(Message.from(json("role" to "assistant", "text" to content, "row_id" to 700), 0, "chat-a"))) }
        // The tick box is disabled until the saved ticks have been read (RichContent: enabled = reading.ready); a tap before that does nothing, and one just before the read ends is overwritten by it.
        await { compose.onAllNodes(hasContentDescription("Review the itinerary") and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
        // The box appears with the parsed text, but each preview below it is still a thin progress bar until its page is prepared; then it grows to its 320 dp view under the box (RichSandbox).
        // The tap waits for that, so it does not race the list re-laying out: both previews have their own buttons once prepared.
        await { compose.onAllNodesWithText("Fullscreen diagram").fetchSemanticsNodes().isNotEmpty() && compose.onAllNodesWithText("Fullscreen card").fetchSemanticsNodes().isNotEmpty() }
        // Where the box is (unclipped, and whether any of it shows), what the list has scrolled and what the box shows, so a tap that did not stay shows whether the box was out of view, the list moved under it, or the state went back.
        fun tickState() = runCatching {
            val box = compose.onNodeWithContentDescription("Review the itinerary").fetchSemanticsNode()
            val range = compose.onNodeWithTag("conversation-transcript").fetchSemanticsNode().config.getOrNull(androidx.compose.ui.semantics.SemanticsProperties.VerticalScrollAxisRange)
            "box y=${box.positionInRoot.y.toInt()} shown=${box.boundsInRoot.height > 0} ${box.config.getOrNull(androidx.compose.ui.semantics.SemanticsProperties.ToggleableState)}, list ${range?.value?.invoke()?.toInt()}/${range?.maxValue?.invoke()?.toInt()}"
        }.getOrElse { "gone: $it" }
        val beforeScroll = tickState()
        val tick = compose.onNodeWithContentDescription("Review the itinerary").performScrollTo()
        val tickBefore = tickState()
        tick.performClick()
        val tickAfter = tickState()
        try { tick.assertIsOn() } catch (error: AssertionError) {
            val later = (1..10).map { Thread.sleep(100); tickState() }
            throw AssertionError("The tick did not stay on. Before the scroll: $beforeScroll; before the tap: $tickBefore; right after: $tickAfter; every 100 ms after: $later; saved ticks: ${runBlocking { app.cache.read(fixture.scope.session("chat-a"), "reading-checklist:700") }}", error)
        }
        capture("reference-checklist")
        compose.onNodeWithTag("rich-mermaid").performScrollTo()
        fun web(diagram: Boolean): android.webkit.WebView? {
            fun find(view: android.view.View): android.webkit.WebView? {
                if (view is android.webkit.WebView && view.contentDescription == if (diagram) "Mermaid diagram preview" else "HTML card") return view
                if (view is android.view.ViewGroup) for (i in 0 until view.childCount) find(view.getChildAt(i))?.let { return it }
                return null
            }
            return find(compose.activity.window.decorView)
        }
        var svgCount = 0
        val deadline = System.currentTimeMillis() + 20_000
        while (svgCount == 0 && System.currentTimeMillis() < deadline) {
            val latch = java.util.concurrent.CountDownLatch(1)
            compose.runOnUiThread { requireNotNull(web(true)).evaluateJavascript("document.querySelectorAll('svg').length") { svgCount = it.toIntOrNull() ?: 0; latch.countDown() } }
            // The WebView answers a script from its own renderer process; on a loaded emulator that took more than 3 s (INT r16), so the callback gets up to 10 s.
            assertTrue("The WebView did not answer a script within 10 s", latch.await(10, java.util.concurrent.TimeUnit.SECONDS))
            if (svgCount == 0) Thread.sleep(200)
        }
        assertTrue("Bundled Mermaid must render an actual SVG in Android WebView", svgCount > 0)
        capture("reference-mermaid")
        compose.onNodeWithText("Fullscreen diagram").performScrollTo().performClick()
        compose.onNodeWithText("Close fullscreen").assertIsDisplayed()
        var originalScale = 0f
        val dialogWebView = androidx.test.espresso.Espresso.onView(androidx.test.espresso.matcher.ViewMatchers.isAssignableFrom(android.webkit.WebView::class.java)).inRoot(androidx.test.espresso.matcher.RootMatchers.isDialog())
        dialogWebView.check { view, failure -> if (failure != null) throw failure; @Suppress("DEPRECATION") originalScale = (view as android.webkit.WebView).scale }
        compose.onNodeWithContentDescription("Zoom in preview").performClick()
        var zoomed = false
        // Root ruling (msg_5519ece7aa7c): was 3000. The scale changes after the WebView's next frame; on a loaded emulator that took longer. What is checked is unchanged.
        val zoomDeadline = System.currentTimeMillis() + 10_000
        while (!zoomed && System.currentTimeMillis() < zoomDeadline) {
            dialogWebView.check { view, failure -> if (failure != null) throw failure; @Suppress("DEPRECATION") zoomed = (view as android.webkit.WebView).scale > originalScale }
            if (!zoomed) Thread.sleep(50)
        }
        assertTrue("Accessible zoom control must increase actual WebView scale", zoomed)
        capture("reference-mermaid-fullscreen")
        compose.onNodeWithText("Close fullscreen").performClick()
        compose.onNodeWithTag("rich-html").performScrollTo()
        compose.runOnUiThread { val html = requireNotNull(web(false)); assertFalse(html.settings.javaScriptEnabled); assertFalse(html.settings.allowFileAccess); assertFalse(html.settings.allowContentAccess); assertTrue(html.settings.blockNetworkLoads) }
        capture("reference-html")
        compose.runOnUiThread {
            val html = requireNotNull(web(false))
            assertTrue(html.webViewClient.onRenderProcessGone(html, object : android.webkit.RenderProcessGoneDetail() {
                override fun didCrash() = true
                override fun rendererPriorityAtExit() = android.webkit.WebView.RENDERER_PRIORITY_BOUND
            }))
        }
        compose.onNodeWithText("Preview stopped.").assertIsDisplayed()
        compose.onNodeWithText("Retry preview").performClick()
        compose.waitForIdle()
        compose.runOnUiThread { assertNotNull(web(false)) }
        assertTrue(fixture.requests.none { it.string("path").contains("mermaid") || it.string("path").contains("tracker") })
        receipts += "Android WebView renders local Mermaid SVG and fullscreen; HTML has JavaScript/file/content/network disabled; checklist toggles natively."
    }

    @Test fun deliveredFileReceiptsReplaceTheirHistoryChips() = withFixture { vm, _ ->
        val first = "00000000-0000-0000-0000-000000000001"
        val second = "00000000-0000-0000-0000-000000000002"
        val notes = "attachments/$first-notes.txt"
        val plan = "/synthetic/workspace/attachments/$second-plan.pdf"
        fun file(id: String, name: String, path: String) = json(
            "id" to id, "name" to name, "path" to "/synthetic/workspace/$path",
            "ref_path" to path, "ref_text" to "${'@'}file:$path",
        )
        fun show(text: String, vararg attachments: JSONObject) {
            val row = json("row_id" to 10, "role" to "user", "content" to text, "attachments" to JSONArray(attachments.toList()))
            compose.runOnIdle {
                val chat = flow<ChatState>(vm, "_chat")
                chat.value = chat.value.copy(messages = listOf(Message.from(row, 0, "chat-a")))
            }
        }
        val typedNotes = file(first, "notes.txt", notes)
        val olderPlan = json("id" to second, "name" to "plan.pdf", "path" to plan)
        show("Here are the files.\n${'@'}file:$notes\n${'@'}file:$plan\n${'@'}file:unpaired.txt", typedNotes, olderPlan)
        compose.onNodeWithText("Here are the files.").assertIsDisplayed()
        for (name in listOf("notes.txt", "plan.pdf", "unpaired.txt")) {
            compose.onAllNodesWithText(name, useUnmergedTree = true).assertCountEquals(1)
        }
        show("These files have separate identities.\n${'@'}file:elsewhere/notes.txt\n${'@'}file:pathless.txt",
            typedNotes, json("name" to "pathless.txt"))
        for (name in listOf("notes.txt", "pathless.txt")) {
            compose.onAllNodesWithText(name, useUnmergedTree = true).assertCountEquals(2)
        }
    }

    @Test fun historyComposerAndNavigationKeepTheirMeaning() = withFixture { vm, fixture ->
        assertEquals("Compare the two plans.", vm.chat.value.messages.first().text)
        assertEquals(2, vm.chat.value.messages.size)
        val share = formattedShareIntent(vm.chat.value.messages.last().text)
        assertTrue(share.getStringExtra(android.content.Intent.EXTRA_HTML_TEXT).orEmpty().contains("<table"))
        assertTrue(share.getStringExtra(android.content.Intent.EXTRA_TEXT).orEmpty().contains("Mountains"))
        receipts += "Share payload carries safe HTML and readable plain text; receiving-app formatting remains its responsibility."
        await { compose.onAllNodesWithText("Mountains and the surrounding national park", substring = true).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("message-bubble:11").performScrollTo().performTouchInput { longClick() }
        compose.onNodeWithTag("message-copy:11").assertIsDisplayed().performClick()
        val clipboard = app.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
        compose.waitForIdle()
        await { clipboard.primaryClip?.getItemAt(0)?.htmlText?.contains("<table") == true }
        val copied = requireNotNull(clipboard.primaryClip).getItemAt(0)
        assertTrue("Formatted copy keeps table cells", copied.htmlText.orEmpty().contains("<table"))
        assertTrue("Readable plain-text fallback is retained", copied.text.toString().contains("Mountains"))
        receipts += "Production formatted-copy action publishes HTML table plus readable text fallback."
        capture("chat-table")
        compose.onNodeWithTag("message-input").performClick().performTextInput("Keep this draft during navigation")
        compose.runOnIdle {
            val input = compose.activity.getSystemService(android.content.Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager
            input.showSoftInput(compose.activity.currentFocus, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT)
        }
        await { androidx.core.view.ViewCompat.getRootWindowInsets(compose.activity.window.decorView)?.isVisible(androidx.core.view.WindowInsetsCompat.Type.ime()) == true }
        fun keyboardTop(): Int {
            val decor = compose.activity.window.decorView
            val bottom = androidx.core.view.ViewCompat.getRootWindowInsets(decor)?.getInsets(androidx.core.view.WindowInsetsCompat.Type.ime())?.bottom ?: 0
            return decor.height - bottom
        }
        await {
            compose.onNodeWithTag("message-input").fetchSemanticsNode().boundsInWindow.bottom <= keyboardTop() + 2 &&
                compose.onNodeWithTag("message-send").fetchSemanticsNode().boundsInWindow.bottom <= keyboardTop() + 2
        }
        receipts += "Android reports the software keyboard visible while the composer stays reachable."
        val inputBounds = compose.onNodeWithTag("message-input").fetchSemanticsNode().boundsInWindow
        val sendBounds = compose.onNodeWithTag("message-send").fetchSemanticsNode().boundsInWindow
        // The primary action is a fixed 42dp circle that sits in the control row below the editor, never wider than tall.
        val sendFootprint = compose.onNodeWithTag("message-send").getUnclippedBoundsInRoot()
        assertEquals("Primary action is 42dp wide", 42f, (sendFootprint.right - sendFootprint.left).value, .75f)
        assertEquals("Primary action is 42dp tall", 42f, (sendFootprint.bottom - sendFootprint.top).value, .75f)
        // The 42dp circle keeps a 48dp tap space, so Dictate ends at least 3dp before it and a near miss still sends.
        val dictateFootprint = compose.onNodeWithTag("composer-dictate").getUnclippedBoundsInRoot()
        assertTrue("Dictate leaves the send tap space", (sendFootprint.left - dictateFootprint.right).value >= 2.25f)
        assertTrue("Primary action is below the text area and above the keyboard", sendBounds.top >= inputBounds.bottom && sendBounds.bottom <= keyboardTop() + 2)
        val attachBounds = compose.onNodeWithTag("composer-attach").fetchSemanticsNode().boundsInWindow
        val permissionBounds = compose.onNodeWithTag("composer-approvals").fetchSemanticsNode().boundsInWindow
        val modelBounds = compose.onNodeWithTag("composer-model-effort").fetchSemanticsNode().boundsInWindow
        val dictateBounds = compose.onNodeWithTag("composer-dictate").fetchSemanticsNode().boundsInWindow
        assertTrue("Composer controls retain their requested reading order", attachBounds.right <= permissionBounds.left && permissionBounds.right <= modelBounds.left && modelBounds.right <= dictateBounds.left && dictateBounds.right <= sendBounds.left)
        val composerViewport = compose.onNodeWithTag("experience-viewport").fetchSemanticsNode().boundsInRoot
        listOf("composer-attach", "composer-approvals", "composer-model-effort", "composer-dictate", "message-send").forEach { tag ->
            val control = compose.onNodeWithTag(tag).fetchSemanticsNode().boundsInRoot
            assertTrue("$tag stays inside the usable window", control.left >= composerViewport.left && control.right <= composerViewport.right && control.bottom <= composerViewport.bottom)
        }
        capture("composer-keyboard")
        compose.onNodeWithContentDescription("Chat actions").performClick()
        compose.onNodeWithTag("conversation-actions-menu").assertIsDisplayed()
        compose.onNodeWithText("Delete chat").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Reasoning", useUnmergedTree = true).assertDoesNotExist()
        androidx.test.espresso.Espresso.pressBack()
        compose.onNodeWithTag("navigation-toggle").performClick()
        compose.onNodeWithTag("navigation-hide").assertDoesNotExist()
        compose.onNodeWithTag("navigation-menu").performTouchInput { swipeLeft() }
        await { !vm.ui.value.showSessions }
        assertEquals("Keep this draft during navigation", vm.composer.value.text)
        receipts += "Navigation open/close preserves draft and selected session."
        runBlocking { vm.setBusySendAction("queue").join() }
        compose.runOnIdle { flow<ChatState>(vm, "_chat").value = vm.chat.value.copy(streamId = "runtime-chat-a", liveText = "Preparing the comparison.") }
        compose.onNodeWithTag("message-send").assertIsEnabled().assertIsDisplayed().assertContentDescriptionEquals("Queue")
        val viewport = compose.onNodeWithTag("experience-viewport").fetchSemanticsNode().boundsInRoot
        val send = compose.onNodeWithTag("message-send").fetchSemanticsNode().boundsInRoot
        assertTrue("Queue must stay inside the usable window", send.left >= viewport.left && send.right <= viewport.right && send.bottom <= viewport.bottom)
        compose.onNodeWithTag("message-send").performClick()
        await { vm.chat.value.queued.size == 1 && vm.composer.value.text.isBlank() }
        assertTrue("Queue must not dispatch another prompt", fixture.requests.none { it.string("method") == "prompt.submit" })
        receipts += "Saved Queue preference queues the busy primary locally; no prompt dispatched."
        // With the draft now empty and the turn still streaming, the trailing voice slot becomes Stop, in the same 42dp footprint.
        compose.onNodeWithTag("message-stop").assertIsDisplayed().assertIsEnabled()
        compose.onNodeWithTag("message-send").assertDoesNotExist()
        compose.onNodeWithTag("chat-call-beacon").assertDoesNotExist()
        val stopFootprint = compose.onNodeWithTag("message-stop").getUnclippedBoundsInRoot()
        assertEquals("Stop is 42dp wide", 42f, (stopFootprint.right - stopFootprint.left).value, .75f)
        assertEquals("Stop is 42dp tall", 42f, (stopFootprint.bottom - stopFootprint.top).value, .75f)
        capture("busy-composer")
        compose.onNodeWithTag("message-stop").performClick()
        await { fixture.requests.any { it.string("method") == "session.interrupt" } }
        assertEquals("Stop sends one native interrupt for the displayed runtime stream", listOf("runtime-chat-a"), fixture.requests.filter { it.string("method") == "session.interrupt" }.map { it.getJSONObject("params").string("session_id") })
        assertEquals("Stop is not a send: the queue is untouched", 1, vm.chat.value.queued.size)
        assertTrue("Stop never submits or creates a conversation", fixture.requests.none { it.string("method") in setOf("prompt.submit", "session.create") })
        compose.runOnIdle { vm.clearMessage() }
        receipts += "Stop replaces voice when an empty composer streams, keeps the 42dp footprint, and its existing callback sends exactly one native session.interrupt for the runtime id without touching the queue."
        compose.runOnIdle { flow<ChatState>(vm, "_chat").value = vm.chat.value.copy(streamId = "", liveText = ""); vm.composer(TextFieldValue("/")) }
        await { vm.data.value["slash:catalog"] != null }
        compose.onNodeWithTag("message-input").performClick()
        capture("slash-above-keyboard")
        val suggestions = compose.onNodeWithTag("slash-suggestions").getUnclippedBoundsInRoot()
        val input = compose.onNodeWithTag("message-input").getUnclippedBoundsInRoot()
        assertTrue("Slash suggestions belong above the editor", suggestions.bottom <= input.top)
        assertTrue("Slash suggestions must stay inside the window", suggestions.top >= 0.dp)
        compose.onNodeWithText("/help", substring = true).assertExists()
        assertEquals(0, fixture.requests.count { it.string("method") == "session.create" })
        receipts += "Typing slash discovers commands without creating a conversation."
        capture("slash-commands")
        fixture.holdCreateAcknowledgement = true
        compose.runOnIdle { vm.tab("Beacon") }
        await { fixture.requests.count { it.string("method") == "session.create" } == 1 }
        compose.runOnIdle { repeat(50) { vm.openBeacon() } }
        fixture.releaseCreateAcknowledgement()
        await { !vm.ui.value.beaconOpening && vm.chat.value.sessionId.startsWith("new-") }
        assertEquals(1, fixture.requests.count { it.string("method") == "session.create" })
        assertTrue(vm.ui.value.beaconError.isBlank())
        receipts += "Fifty repeated Beacon opens while create ACK is delayed resolve one durable conversation."
        capture("stable-beacon")
    }

    /** Combined root wiring for the chat reference states: recorded time, tool outcomes, live work and the unchanged Beacon shell. */
    @Test fun migrationChatReferenceStates() = withFixture { vm, fixture ->
        // One fixed instant. The expected label comes from this device's zone and locale, never a hard-coded local clock.
        val known = java.time.Instant.parse("2026-10-14T09:41:00Z").toEpochMilli()
        val zone = java.util.TimeZone.getDefault()
        val locale = java.util.Locale.getDefault()
        val shown = java.text.SimpleDateFormat(dev.hermes.android.ui.nativeClockPattern(locale, false), locale).apply { timeZone = zone }.format(java.util.Date(known))
        assertEquals(shown, messageTimeLabel(known, zone, locale))
        assertEquals("Native seconds and milliseconds name the same instant", shown, messageTimeLabel(known / 1000, zone, locale))
        assertEquals("9:41 AM", messageTimeLabel(known, java.util.TimeZone.getTimeZone("UTC"), java.util.Locale.US)?.replace(' ', ' '))
        assertEquals("09:41", messageTimeLabel(known, java.util.TimeZone.getTimeZone("UTC"), java.util.Locale.GERMANY, is24Hour = true))
        assertNull("An unrecorded time stays unknown", messageTimeLabel(0))
        val passedArguments = "gradle test\n--tests dev.hermes.ChatTest\n--info"
        val passedResult = "> Task :app:test\nBUILD SUCCESSFUL in 4s\n12 tests passed"
        val failedArguments = "path=C:/synthetic-workspace/missing.txt\nencoding=utf-8"
        val failedResult = "Error: file not found\nChecked 2 locations"
        val silentArguments = "query=synthetic release notes\nlimit=3"
        val passed = json("tool_call_id" to "ref-tool-passed", "name" to "run_tests", "args" to passedArguments, "duration_s" to 1.2)
        val failed = json("tool_call_id" to "ref-tool-failed", "name" to "read_file", "args" to failedArguments, "duration_s" to 0.4)
        val silent = json("tool_call_id" to "ref-tool-silent", "name" to "web_search", "args" to silentArguments)
        // Tool lifecycle: a stored call that only ever said "running" has no terminal evidence. Its live sibling below has the same payload.
        val stale = json("tool_call_id" to "ref-tool-stale", "name" to "sync_notes", "args" to "target=notes.md", "status" to "running")
        // The native row key is `timestamp`; a row that has none must stay unrecorded.
        fun row(id: String, role: String, text: String, timestamp: Long? = null, vararg tools: JSONObject) =
            json("row_id" to id, "role" to role, "text" to text, "tool_calls" to JSONArray().apply { tools.forEach { put(it) } }).apply { timestamp?.let { put("timestamp", it) } }
        val passedRow = json("id" to "tool-result-passed", "role" to "tool", "tool_call_id" to "ref-tool-passed", "tool_name" to "run_tests", "content" to passedResult)
        val failedRow = json("id" to "tool-result-failed", "role" to "tool", "tool_call_id" to "ref-tool-failed", "tool_name" to "read_file", "content" to failedResult, "is_error" to true)
        val orphanRow = json("id" to "tool-result-orphan", "role" to "tool", "tool_call_id" to "missing-call", "tool_name" to "read_file", "content" to "orphan output")
        val rows = listOf(
            row("ref-user-known", "user", "Summarize the build log.", known),
            row("ref-assistant-known", "assistant", "The build finished with one failed step.", known / 1000, passed, failed),
            passedRow,
            failedRow,
            row("ref-user-unknown", "user", "Try the follow-up search."),
            row("ref-assistant-unknown", "assistant", "No search completion was recorded.", null, silent, stale),
            orphanRow,
        )
        val messages = rows.mapIndexed { index, row -> Message.from(row, index, "chat-a") }
        // Parser wiring, not a test-side copy: native milliseconds and seconds both reach the same instant, and no timestamp stays 0.
        assertTrue(messages[0].recordedAt > 0 && messages[1].recordedAt > 0)
        assertEquals(shown, messageTimeLabel(messages[0].recordedAt, zone, locale))
        assertEquals(shown, messageTimeLabel(messages[1].recordedAt, zone, locale))
        assertEquals(0L, messages.first { it.id == "ref-user-unknown" }.recordedAt)
        assertEquals(0L, messages.first { it.id == "ref-assistant-unknown" }.recordedAt)
        val raw = JSONObject(vm.chat.value.raw.toString()).put("messages", JSONArray().apply { rows.forEach { put(it) } })
        compose.runOnIdle { flow<ChatState>(vm, "_chat").value = vm.chat.value.copy(messages = messages, raw = raw) }
        fun card(description: String): SemanticsMatcher = hasTestTag("tool-card") and hasContentDescription(description)
        fun part(card: SemanticsMatcher, tag: String) = compose.onNode(hasTestTag(tag) and hasAnyAncestor(card), useUnmergedTree = true)
        fun toggle(card: SemanticsMatcher) = compose.onNode(hasTestTag("tool-card-toggle") and hasAnyAncestor(card), useUnmergedTree = true).performScrollTo().performClick()
        // Click the real toggle only when the card is folded.
        fun ensureExpanded(card: SemanticsMatcher) {
            if (compose.onAllNodes(hasTestTag("tool-card-details") and hasAnyAncestor(card), useUnmergedTree = true).fetchSemanticsNodes().isEmpty()) toggle(card)
            part(card, "tool-card-details").assertExists()
        }
        fun reveal(matcher: SemanticsMatcher, towardOlder: Boolean) {
            val target = compose.onNode(matcher, useUnmergedTree = true)
            val transcript = compose.onNodeWithTag("conversation-transcript")
            repeat(8) {
                if (runCatching { target.assertIsDisplayed() }.isSuccess) return
                transcript.performTouchInput { if (towardOlder) swipeDown() else swipeUp() }
                compose.waitForIdle()
            }
            target.assertIsDisplayed()
        }
        val passedCard = card("Run tests, Completed, 1.2s · $shown")
        val failedCard = card("Read file, Failed, 0.4s · $shown")
        val silentCard = card("Web search, No result recorded")
        val staleCard = card("Sync notes, No result recorded")
        await { compose.onAllNodes(silentCard, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }

        compose.onNodeWithTag("message-row:tool-result-passed", useUnmergedTree = true).assertDoesNotExist()
        compose.onNodeWithTag("message-row:tool-result-failed", useUnmergedTree = true).assertDoesNotExist()
        // The orphan result is the last row; a compact window composes it only once it is scrolled into view.
        compose.onNodeWithTag("conversation-transcript").performScrollToNode(hasTestTag("message-row:tool-result-orphan"))
        compose.onNodeWithTag("message-row:tool-result-orphan", useUnmergedTree = true).assertExists()
        compose.onNodeWithTag("disclosure:Read file result").performClick()
        compose.onNodeWithText("orphan output", useUnmergedTree = true).assertExists()

        // The tail is the unrecorded exchange: no time anywhere, and a tool without a completion is never successful.
        compose.onNodeWithTag("message-row:ref-assistant-unknown", useUnmergedTree = true).assertExists()
        compose.onAllNodesWithTag("message-time:ref-assistant-unknown", useUnmergedTree = true).assertCountEquals(0)
        part(silentCard, "tool-card-meta").assertTextEquals("No result")
        ensureExpanded(silentCard)
        part(silentCard, "tool-card-status").assertContentDescriptionEquals("No result recorded")
        part(silentCard, "tool-card-arguments").assertTextEquals(silentArguments)
        compose.onAllNodes(hasTestTag("tool-card-result") and hasAnyAncestor(silentCard), useUnmergedTree = true).assertCountEquals(0)
        compose.onAllNodes(hasTestTag("tool-card-empty-result") and hasAnyAncestor(silentCard), useUnmergedTree = true).assertCountEquals(0)
        compose.onAllNodes((hasText("Completed", substring = true) or hasContentDescription("Completed", substring = true)) and hasAnyAncestor(silentCard), useUnmergedTree = true).assertCountEquals(0)
        compose.onNode(hasText("No result saved.") and hasAnyAncestor(silentCard), useUnmergedTree = true).assertExists()
        // The stored "running" sibling is also No result: no spinner, no Running label, no Completed.
        part(staleCard, "tool-card-meta").assertTextEquals("No result")
        compose.onAllNodes(hasProgressBarRangeInfo(androidx.compose.ui.semantics.ProgressBarRangeInfo.Indeterminate) and hasAnyAncestor(staleCard), useUnmergedTree = true).assertCountEquals(0)
        ensureExpanded(staleCard)
        part(staleCard, "tool-card-status").assertContentDescriptionEquals("No result recorded")
        part(staleCard, "tool-card-arguments").assertTextEquals("target=notes.md")
        compose.onAllNodes((hasText("Running", substring = true) or hasText("Completed", substring = true) or hasContentDescription("Running", substring = true) or hasContentDescription("Completed", substring = true)) and hasAnyAncestor(staleCard), useUnmergedTree = true).assertCountEquals(0)
        compose.onNode(hasText("No result saved.") and hasAnyAncestor(staleCard), useUnmergedTree = true).assertExists()
        part(staleCard, "tool-card-details").performScrollTo()
        // Cards keep to the 840dp transcript column on every width and font scale; long text wraps or scrolls inside the card.
        val transcriptBounds = compose.onNodeWithTag("conversation-transcript").getUnclippedBoundsInRoot()
        val silentBounds = compose.onNode(silentCard, useUnmergedTree = true).getUnclippedBoundsInRoot()
        assertTrue("Tool cards stay inside the transcript column", silentBounds.left >= transcriptBounds.left && silentBounds.right <= transcriptBounds.right && silentBounds.right - silentBounds.left <= 840.dp)
        receipts += "A stored tool whose only status is running has no terminal evidence, so it reads No result with no spinner; its live twin below stays Running."
        capture("migration-tool-no-result")

        // Expanding a tool stops tail-following, so explicit scrolling to older rows holds.
        reveal(hasTestTag("message-row:ref-user-unknown"), towardOlder = true)
        compose.onNodeWithTag("message-row:ref-user-unknown", useUnmergedTree = true).assertExists()
        compose.onAllNodesWithTag("message-time:ref-user-unknown", useUnmergedTree = true).assertCountEquals(0)
        reveal(hasTestTag("message-row:ref-user-known"), towardOlder = true)
        compose.onNodeWithTag("message-time:ref-user-known", useUnmergedTree = true).assertIsDisplayed().assertTextEquals(shown)
        reveal(hasTestTag("message-time:ref-assistant-known"), towardOlder = false)
        compose.onNodeWithTag("message-time:ref-assistant-known", useUnmergedTree = true).assertIsDisplayed().assertTextEquals(shown)
        part(passedCard, "tool-card-meta").assertTextEquals("1.2s · $shown")
        part(failedCard, "tool-card-meta").assertTextEquals("0.4s · $shown")
        receipts += "A recorded time shows in the device zone and locale on the bubble and on finished tools; an unrecorded message shows none, and a tool with no recorded completion says so and is never Completed."
        capture("migration-chat-recorded-times")

        ensureExpanded(passedCard)
        part(passedCard, "tool-card-status").assertContentDescriptionEquals("Completed")
        compose.onNode(hasText("Result") and hasAnyAncestor(passedCard), useUnmergedTree = true).assertExists()
        part(passedCard, "tool-card-arguments").assertTextEquals(passedArguments)
        part(passedCard, "tool-card-result").assertTextEquals(passedResult)
        compose.onAllNodes(hasTestTag("tool-card-empty-result") and hasAnyAncestor(passedCard), useUnmergedTree = true).assertCountEquals(0)
        part(passedCard, "tool-card-details").performScrollTo()
        capture("migration-tool-completed")
        ensureExpanded(failedCard)
        part(failedCard, "tool-card-status").assertContentDescriptionEquals("Failed")
        compose.onNode(hasContentDescription("Failed") and hasAnyAncestor(failedCard), useUnmergedTree = true).assertExists()
        compose.onNode(hasText("Error") and hasAnyAncestor(failedCard), useUnmergedTree = true).assertExists()
        part(failedCard, "tool-card-arguments").assertTextEquals(failedArguments)
        part(failedCard, "tool-card-result").assertTextEquals(failedResult)
        part(failedCard, "tool-card-details").performScrollTo()
        receipts += "Expanded tools show their full multi-line arguments and result with the recorded status; a failed call is labelled Error, not Result."
        capture("migration-tool-failed")

        // Live work through the real composer and root state: an unfinished tool, a queued message and then a prompt.
        // Same payload as the stored `stale` call, but live: it stays Running. The finished sibling's result beats its stale status.
        val running = json("tool_call_id" to "ref-live-build", "name" to "build_project", "args" to "gradle assembleDebug\n--console=plain", "status" to "running")
        val listed = json("tool_call_id" to "ref-live-list", "name" to "list_files", "args" to "path=C:/synthetic-workspace", "status" to "running", "result" to "notes.md\nresearch", "duration_s" to 0.3)
        fun assertBackgroundStripExcludesReplyActivity() {
            val inStrip = hasAnyAncestor(hasTestTag("chat-activity-strip"))
            listOf("Build project", "List files", "queued", "Waiting for you").forEach { text ->
                compose.onAllNodes(hasText(text, substring = true, ignoreCase = true) and inStrip, useUnmergedTree = true).assertCountEquals(0)
            }
        }
        compose.runOnIdle { flow<ChatState>(vm, "_chat").value = vm.chat.value.copy(streamId = "runtime-chat-a", liveText = "Checking the build log.", liveTools = listOf(running, listed)) }
        compose.waitForIdle()
        assertBackgroundStripExcludesReplyActivity()
        reveal(hasTestTag("message-activity-status"), towardOlder = false)
        compose.onNodeWithTag("message-activity-status", useUnmergedTree = true).assertTextEquals("Working")
        val buildCard = card("Build project, Running")
        // Live steps sit behind one current-step row; opening it shows each folded card, opened with its real toggle.
        compose.onAllNodesWithTag("tool-steps", useUnmergedTree = true).onLast().performScrollTo().performClick()
        ensureExpanded(buildCard)
        part(buildCard, "tool-card-status").assertContentDescriptionEquals("Running")
        part(buildCard, "tool-card-arguments").assertTextEquals("gradle assembleDebug\n--console=plain")
        compose.onAllNodes(hasProgressBarRangeInfo(androidx.compose.ui.semantics.ProgressBarRangeInfo.Indeterminate) and hasAnyAncestor(buildCard), useUnmergedTree = true).assertCountEquals(1)
        // Live tool events carry no clock time, so none is invented for them. A terminal result beats the sibling's stale running status.
        compose.onNode(card("List files, Completed, 0.3s"), useUnmergedTree = true).assertExists()
        receipts += "A live running preview keeps its spinner and Status: Running, while a live tool with a result is Completed even if its status still says running."
        runBlocking { vm.setBusySendAction("queue").join() }
        compose.runOnIdle { vm.composer(TextFieldValue("Then update the notes.")) }
        compose.onNodeWithTag("message-send").assertIsEnabled().assertContentDescriptionEquals("Queue").performClick()
        await { vm.chat.value.queued.size == 1 }
        val queuedId = vm.chat.value.queued.single().id
        // A queued message waits in the box above the composer; it is not a bubble in the chat.
        compose.onNodeWithTag("queue-row:$queuedId").assertExists()
        compose.onAllNodesWithTag("queued-message:$queuedId").assertCountEquals(0)
        compose.onNodeWithTag("message-stop").assertIsDisplayed().assertIsEnabled()
        assertBackgroundStripExcludesReplyActivity()
        compose.onNodeWithTag("composer-queue").assertDoesNotExist()
        closeKeyboard()
        compose.onNodeWithContentDescription("Chat actions").performClick()
        compose.onNodeWithText("Message queue", useUnmergedTree = true).assertExists()
        androidx.test.espresso.Espresso.pressBack()
        await { compose.onAllNodesWithTag("conversation-actions-menu").fetchSemanticsNodes().isEmpty() }
        compose.onNodeWithTag("queue-remove:$queuedId").performClick()
        await { vm.chat.value.queued.isEmpty() }
        compose.runOnIdle {
            flow<ChatState>(vm, "_chat").value = vm.chat.value.copy(approval = json("approval_id" to "ref-approval", "description" to "Run the synthetic build task", "command" to "gradle assembleDebug", "choices" to JSONArray().put("once").put("deny")))
        }
        assertBackgroundStripExcludesReplyActivity()
        reveal(hasText("Approval needed"), towardOlder = false)
        compose.onNodeWithText("Allow once").performScrollTo().assertIsDisplayed()
        capture("migration-chat-pending")

        // The unchanged Beacon shell stays functional with work pending: top-right actions, then the left navigation.
        closeKeyboard()
        compose.onNodeWithContentDescription("Chat actions").performClick()
        compose.onNodeWithTag("conversation-actions-menu").assertIsDisplayed()
        compose.onNodeWithText("Message queue", useUnmergedTree = true).assertDoesNotExist()
        compose.onNodeWithText("Delete chat").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Reasoning", useUnmergedTree = true).assertDoesNotExist()
        capture("migration-chat-actions-menu")
        androidx.test.espresso.Espresso.pressBack()
        await { compose.onAllNodesWithTag("conversation-actions-menu").fetchSemanticsNodes().isEmpty() }
        compose.onNodeWithTag("navigation-toggle").performClick()
        compose.onNodeWithTag("navigation-menu").assertIsDisplayed()
        capture("migration-chat-navigation")
        compose.onNodeWithTag("navigation-menu").performTouchInput { swipeLeft() }
        await { !vm.ui.value.showSessions }
        assertEquals("chat-a", vm.chat.value.sessionId)

        // The transcript's folded row owns the current reply's tools; queue and prompt remain in their own composer/transcript surfaces.
        assertBackgroundStripExcludesReplyActivity()

        // A clarification replaces the approval; the strip still waits for the user and nothing was answered.
        compose.runOnIdle {
            flow<ChatState>(vm, "_chat").value = vm.chat.value.copy(approval = null, clarification = json("clarify_id" to "ref-question", "question" to "Which notes file should be updated?", "choices" to JSONArray().put("notes.md")))
        }
        reveal(hasText("Which notes file should be updated?"), towardOlder = false)
        compose.onNodeWithText("notes.md").performScrollTo().assertIsDisplayed()
        compose.onAllNodesWithText("Approval needed").assertCountEquals(0)
        assertBackgroundStripExcludesReplyActivity()
        capture("migration-chat-question")

        // When the turn ends the strip leaves with it and the voice slot returns, unavailable here because the fixture has no voice.
        compose.runOnIdle { flow<ChatState>(vm, "_chat").value = vm.chat.value.copy(clarification = null, streamId = "", liveText = "", liveTools = emptyList()) }
        compose.onAllNodesWithTag("chat-activity-strip", useUnmergedTree = true).assertCountEquals(0)
        compose.onNodeWithTag("message-stop").assertDoesNotExist()
        compose.onNodeWithTag("chat-call-beacon").assertIsNotEnabled()
        assertTrue(vm.chat.value.queued.isEmpty())
        assertTrue("Reference states never send or stop anything", fixture.requests.none { it.string("method") in setOf("prompt.submit", "session.create", "session.interrupt") })
        assertTrue("Reference states never answer a native server request", fixture.nativeServerResponses.isEmpty())
        receipts += "The current reply's folded tools stay in its transcript; foreground tools, queue and prompts do not appear as background activity. The Beacon shell menus keep working, and nothing was sent."
        capture("migration-chat-settled")
    }

    @Test fun deletedInitialConversationKeepsDraftAndNewChatRecovers() = withFixture { vm, fixture ->
        @Suppress("UNCHECKED_CAST")
        val shells = BeaconViewModel::class.java.getDeclaredField("initialShells").apply { isAccessible = true }.get(vm) as MutableMap<String, String>
        @Suppress("UNCHECKED_CAST")
        val attempts = BeaconViewModel::class.java.getDeclaredField("initialCreateAttempts").apply { isAccessible = true }.get(vm) as MutableMap<String, String>
        val staleScope = fixture.scope.session("deleted-shell")
        runBlocking { app.cache.delete(staleScope, "client-created-shell"); app.cache.delete(staleScope, "session") }
        runBlocking { app.cache.write(staleScope, "client-created-shell", "1", protected = true) }
        var createdId = ""
        try {
            compose.runOnIdle {
                field(vm, "sourceScope", null)
                flow<ChatState>(vm, "_chat").value = ChatState()
                flow<AppState>(vm, "_ui").value = vm.ui.value.copy(tab = "More", morePage = "Beacon", initialChatReady = true)
                flow<TextFieldValue>(vm, "_composer").value = TextFieldValue("Retain my unfinished draft")
                shells[fixture.scope.key] = "deleted-shell"
                attempts[fixture.scope.key] = "prior-read-failure"
                vm.newChat(json("title" to "Recovered draft"))
            }
            try { await { vm.chat.value.sessionId.startsWith("new-") && !vm.ui.value.newChatOpening } }
            catch (error: Throwable) {
                val calls = recentCalls(fixture)
                throw AssertionError("Deleted-shell recovery: tab=${vm.ui.value.tab} ready=${vm.ui.value.initialChatReady} opening=${vm.ui.value.newChatOpening} id=${vm.chat.value.sessionId} error=${vm.ui.value.error} newChatError=${vm.ui.value.newChatError} notice=${vm.ui.value.notice} requests=$calls", error)
            }
            assertEquals("Retain my unfinished draft", vm.composer.value.text)
            createdId = vm.chat.value.sessionId
            val calls = recentCalls(fixture)
            assertEquals("Expected one native session.create; requests=$calls", 1, fixture.requests.count { it.string("method") == "session.create" })
            assertEquals(vm.chat.value.sessionId, shells[fixture.scope.key])
            assertFalse(attempts.containsKey(fixture.scope.key))
            assertNull(runBlocking { app.cache.read(staleScope, "client-created-shell") })
            assertTrue(vm.ui.value.newChatError.isBlank())
            receipts += "A legacy client-created marker is cleared only after native resume confirms the shell is missing; explicit New retains the draft and creates once."
        } finally {
            runBlocking {
                app.cache.delete(fixture.scope, "new-chat-shell"); app.cache.delete(fixture.scope, "new-chat-attempt"); app.cache.delete(fixture.scope, "initial-draft")
                app.cache.delete(fixture.scope, "selected-session"); app.cache.delete(fixture.scope, "conversation-index")
                app.cache.delete(staleScope, "client-created-shell"); app.cache.delete(staleScope, "session")
                if (createdId.isNotBlank()) {
                    val createdScope = fixture.scope.session(createdId)
                    app.cache.delete(createdScope, "client-created-shell"); app.cache.delete(createdScope, "session"); app.cache.delete(createdScope, "draft")
                }
            }
        }
    }

    @Test fun retryFromTheDeadFirstChatOpensAnotherChat() = deletedFirstChatAction("Retry")

    @Test fun drawerNewFromTheDeadFirstChatOpensAnotherChat() = deletedFirstChatAction("New chat")

    @Test fun sendFromTheDeadFirstChatOpensAndSendsOnce() = deletedFirstChatAction("Send")

    @Test fun aDeletedFirstChatRestampsThePickedFileOnRetry() = deletedFirstChatAction("Retry", pickFile = true)

    @Test fun aDeletedFirstChatRestampsThePickedFileOnSend() = deletedFirstChatAction("Send", pickFile = true)

    @Test fun aDeletedFirstChatRestampsThePickedFileOnWarmReconnect() = deletedFirstChatAction("Reconnect", pickFile = true)

    @Test fun firstChatCleanupFailureWithNoDraftOffersRefresh() = deletedFirstChatAction("Retry", cleanupFailure = true)

    @Test fun firstChatCleanupFailureWithAFileKeepsTheDraftNotice() =
        deletedFirstChatAction("Retry", pickFile = true, cleanupFailure = true)

    @Test fun aHeldFirstChatDraftCommitCannotOverwriteAReplacementSignIn() = heldFirstChatRecovery(holdDraft = true)

    @Test fun aHeldFirstChatSelectionDeleteCannotRemoveAReplacementPointer() = heldFirstChatRecovery(holdDraft = false)

    private fun heldFirstChatRecovery(holdDraft: Boolean) = withFixture(canonical = true) { vm, fixture ->
        val owner = fixture.scope
        val old = openFixtureFirstChat(vm)
        compose.runOnIdle {
            fixture.historyRefusalCode = 503
            field(vm, "sourceScope", null)
            flow<ChatState>(vm, "_chat").value = ChatState(projectionReady = false)
            vm.retryInitialChat()
        }
        await { vm.ui.value.newChatError.isNotBlank() && !vm.ui.value.newChatOpening }
        val oldAdmission = app.auth.read(owner.origin).signInAdmission
        assertNotNull(runBlocking { app.cache.read(owner, "new-chat-attempt") })
        val draftLock = BeaconViewModel::class.java.getDeclaredField("draftWriteLock").apply { isAccessible = true }
            .get(vm) as kotlinx.coroutines.sync.Mutex
        val enteredDelete = CompletableDeferred<Unit>()
        val resumeDelete = CompletableDeferred<Unit>()
        var draftLocked = holdDraft
        if (holdDraft) runBlocking { withTimeout(5_000) { draftLock.lock() } }
        else app.cache.beforeDeleteForTest = { scope, kind ->
            if (scope == owner && kind == "selected-session" && enteredDelete.complete(Unit)) resumeDelete.await()
        }
        val creates = fixture.requests.count { it.string("method") == "session.create" }
        val replacementDraft = Draft("The replacement owner's draft").encode()
        val replacementSelection = "chat-b"
        val replacementShell = if (holdDraft) old else "new-shell-for-replacement"
        val replacementAttempt = "replacement-attempt"
        try {
            val recovery = compose.runOnIdle {
                fixture.historyRefusalCode = null
                fixture.deleteOnHermes(old)
                fixture.storageUnavailableOnResume = old
                vm.client?.closeNative()
                flow<ChatState>(vm, "_chat").value = ChatState(projectionReady = false)
                flow<TextFieldValue>(vm, "_composer").value = TextFieldValue("Old sign-in words")
                vm.retryInitialChat()
            }
            if (holdDraft) await { vm.chat.value.projectionReady && vm.ui.value.newChatOpening }
            else runBlocking { withTimeout(10_000) { enteredDelete.await() } }
            runBlocking {
                if (holdDraft) app.auth.persist(app.auth.read(owner.origin))
                app.cache.write(owner, "initial-draft", replacementDraft, protected = true)
                app.cache.write(owner, "selected-session", replacementSelection, protected = true)
                app.cache.write(owner, "new-chat-shell", replacementShell, protected = true)
                app.cache.write(owner, "new-chat-attempt", replacementAttempt, protected = true)
            }
            if (holdDraft) {
                assertNotSame(oldAdmission, app.auth.read(owner.origin).signInAdmission)
                draftLock.unlock()
                draftLocked = false
            } else resumeDelete.complete(Unit)
            runBlocking { withTimeout(15_000) { recovery.join(); vm.awaitSelection() } }
            assertEquals("Recovery cleared a newer selection", replacementSelection, runBlocking { app.cache.read(owner, "selected-session") })
            if (holdDraft) {
                assertEquals("Recovery overwrote the replacement draft", replacementDraft, runBlocking { app.cache.read(owner, "initial-draft") })
                assertEquals(replacementShell, runBlocking { app.cache.read(owner, "new-chat-shell") })
                assertEquals(replacementAttempt, runBlocking { app.cache.read(owner, "new-chat-attempt") })
                assertEquals("The retired recovery must not open a replacement chat", creates, fixture.requests.count { it.string("method") == "session.create" })
            }
        } finally {
            if (draftLocked) draftLock.unlock()
            resumeDelete.complete(Unit)
            app.cache.beforeDeleteForTest = null
        }
    }

    @Test fun aHeldFirstChatTransferCannotGiveTheChipToAReplacementSignIn() =
        deletedFirstChatAction("Retry", pickFile = true, replaceAdmission = true)

    @Test fun aHeldFirstChatTransferCannotGiveTheChipToAReplacementLink() =
        deletedFirstChatAction("Retry", pickFile = true, replaceLink = true)

    @Test fun aPersistedFirstChatChipSurvivesAnInterruptedSelection() = withFixture(canonical = true) { vm, fixture ->
        val chat = openFixtureFirstChat(vm)
        val scope = fixture.scope.session(chat)
        val chip = pickFirstChatImage(vm)
        runBlocking { kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) { vm.checkpointNow() } }
        assertEquals(chip.string("id"), Draft.decodeStored(checkNotNull(runBlocking { app.cache.read(scope, "draft") })).attachments.single().string("id"))
        runBlocking { app.cache.write(fixture.scope, "initial-draft", Draft("An interrupted transfer").encode(), protected = true) }
        val retry = compose.runOnIdle {
            field(vm, "sourceScope", null)
            flow<ChatState>(vm, "_chat").value = ChatState()
            flow<List<JSONObject>>(vm, "_attachments").value = emptyList()
            flow<TextFieldValue>(vm, "_composer").value = TextFieldValue("An interrupted transfer")
            flow<AppState>(vm, "_ui").value = vm.ui.value.copy(initialChatReady = true)
            vm.retryInitialChat()
        }
        runBlocking { kotlinx.coroutines.withTimeout(15_000) { retry.join(); kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) { vm.awaitSelection() } } }
        assertEquals(chat, vm.chat.value.sessionId)
        assertEquals("the scoped file survives the leftover owner draft", chip.string("id"), vm.attachments.value.singleOrNull()?.string("id"))
    }

    @Test fun removalPurgesTheLiveLegacyChipEvenBeforeItsCheckpoint() = withFixture(canonical = true) { vm, fixture ->
        val owner = fixture.scope
        val scope = owner.session("chat-a")
        val id = java.util.UUID.randomUUID().toString()
        val source = File(app.cacheDir, "picked-$id").apply { writeBytes(ByteArray(1024) { 7 }) }
        val file = ChatAttachmentStore.adopt(source, id)
        val item = json("id" to id, "name" to "legacy.png", "mime" to "image/png", "size" to file.length(),
            "staged_file" to true, "scope_key" to scope.key)
        withStallLink(fixture.client) {
            try {
                runBlocking { app.cache.write(owner, "chat-glances", json("rows" to JSONObject()).toString(), protected = true) }
                compose.runOnIdle { flow<List<JSONObject>>(vm, "_attachments").value = listOf(item) }
                assertNull(runBlocking { app.cache.read(scope, "draft") })
                val removal = DeviceRemovalAuthority(owner, NativePairing.capture(owner).removalPermit())
                assertTrue(removal.ifCurrent { NativePairing.clearDeviceId(app, owner) })
                compose.runOnIdle { vm.forgetScreens(removal) }
                await { runBlocking { app.cache.read(owner, "chat-glances") } == null }
                assertFalse("live legacy chip's local bytes are purged without a saved reference", file.exists())
                val send = compose.runOnIdle { vm.send() }
                runBlocking { kotlinx.coroutines.withTimeout(12_000) { send.join() } }
                assertTrue("the removed legacy chip did not stage or submit", fixture.requests.none {
                    it.string("method") in setOf("image.attach_bytes", "prompt.submit")
                })
                assertTrue("the missing file stays on a Not sent row", vm.chat.value.queued.any { row ->
                    row.notSent() && row.attachments.any { it.string("id") == id }
                })
                assertTrue(noticeLog.any { "Review it and try again." in it })
            } finally { file.delete() }
        }
    }

    private fun openFixtureFirstChat(vm: BeaconViewModel): String {
        val owner = checkNotNull(vm.client).scope
        saveColdReconnectSignIn(vm)
        compose.runOnIdle {
            field(vm, "sourceScope", null)
            flow<ChatState>(vm, "_chat").value = ChatState()
            flow<AppState>(vm, "_ui").value = vm.ui.value.copy(tab = "Chat", initialChatReady = false, setupComplete = true)
            vm.connect(owner.origin)
        }
        await { vm.chat.value.sessionId.startsWith("new-") && vm.chat.value.projectionReady && !vm.ui.value.newChatOpening }
        runBlocking { kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) { vm.awaitSelection() } }
        return vm.chat.value.sessionId.also { assertEquals(it, runBlocking { app.cache.read(owner, "new-chat-shell") }) }
    }

    private fun pickFirstChatImage(vm: BeaconViewModel): JSONObject {
        val image = File.createTempFile("first-chat-", ".png", File(app.cacheDir, "exports").apply { mkdirs() })
        try {
            Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888).apply {
                image.outputStream().use { assertTrue(compress(Bitmap.CompressFormat.PNG, 100, it)) }
                recycle()
            }
            val uri = androidx.core.content.FileProvider.getUriForFile(app, app.packageName + ".files", image)
            val upload = compose.runOnIdle { vm.upload(uri) }
            runBlocking { kotlinx.coroutines.withTimeout(10_000) { upload.join() } }
            return vm.attachments.value.single().also {
                assertEquals("image/png", it.string("mime"))
                assertFalse(it.has("staged_base64"))
                assertArrayEquals(image.readBytes(), requireNotNull(ChatAttachmentStore.file(it, vm.authenticatedScope())).readBytes())
            }
        } finally { image.delete() }
    }

    private fun deletedFirstChatAction(action: String, pickFile: Boolean = false, cleanupFailure: Boolean = false,
        replaceAdmission: Boolean = false, replaceLink: Boolean = false) = withFixture(canonical = true) { vm, fixture ->
        val owner = fixture.scope
        val old = openFixtureFirstChat(vm)
        val oldScope = owner.session(old)
        val chip = if (pickFile) pickFirstChatImage(vm) else null
        val pickedBytes = chip?.let { requireNotNull(ChatAttachmentStore.file(it, oldScope)).readBytes() }
        val oldRow = chip?.let { item ->
            assertEquals(oldScope.key, item.string("scope_key"))
            QueuedMessage("Unsent from the old chat", state = "settled", outcome = CHAT_GONE_OUTCOME,
                attachments = listOf(item.copy().put("id", java.util.UUID.randomUUID().toString())))
        }
        if (oldRow != null) runBlocking { app.cache.changeBox(oldScope) { (it ?: Draft()).copy(queued = listOf(oldRow)) } }
        // Reopen the persistent first-chat pointer on an empty landing. The first read fails while
        // the row still exists, so the recovery actions start from the visible Retry card.
        if (action != "Reconnect") {
            compose.runOnIdle {
                fixture.historyRefusalCode = 503
                field(vm, "sourceScope", null)
                flow<ChatState>(vm, "_chat").value = ChatState()
                vm.retryInitialChat()
            }
            await { vm.ui.value.newChatError.isNotBlank() && !vm.ui.value.newChatOpening }
            assertNotNull(runBlocking { app.cache.read(owner, "new-chat-attempt") })
        }
        if (cleanupFailure) runBlocking { app.cache.write(owner, "new-chat-shell", "changed-marker", protected = true) }
        compose.runOnIdle {
            vm.client?.closeNative()
            fixture.historyRefusalCode = null
            fixture.deleteOnHermes(old)
            fixture.storageUnavailableOnResume = old
            fixture.holdCreateAcknowledgement = replaceAdmission || replaceLink
        }
        if (replaceAdmission || replaceLink) {
            val pairing = app.getSharedPreferences("native-pairing", Context.MODE_PRIVATE)
            val deviceKey = NativePairing.accountKey(owner)
            val originalDeviceId = pairing.getString(deviceKey, null)
            try {
                val retry = compose.runOnIdle { vm.retryInitialChat() }
                await { fixture.hasHeldAcknowledgement() }
                if (replaceAdmission) {
                    val replacement = app.auth.read(owner.origin)
                    runBlocking { app.auth.persist(replacement) }
                    assertNotEquals(replacement.signInAdmission, app.auth.read(owner.origin).signInAdmission)
                } else {
                    val oldLink = NativePairing.capture(owner)
                    val active = checkNotNull(vm.client).detachedForLogout()
                    try {
                        NativePairing.clearDeviceId(app, owner)
                        runBlocking { NativePairing.link(app, active) }
                        assertFalse("the link that confirmed the deletion is retired", oldLink.isCurrent())
                    } finally { active.closeNative() }
                }
                fixture.releaseCreateAcknowledgement()
                runBlocking { kotlinx.coroutines.withTimeout(10_000) { retry.join() } }
                val waiting = runBlocking { app.cache.read(owner, "initial-draft") }?.let(Draft::decodeStored)
                assertFalse("retired recovery cannot leave its chip in the next sign-in's initial draft",
                    waiting?.attachments?.any { it.string("id") == chip!!.string("id") } == true)
                val retiredRetry = compose.runOnIdle { vm.retryInitialChat() }
                runBlocking { kotlinx.coroutines.withTimeout(10_000) { retiredRetry.join(); kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) { vm.awaitSelection() } } }
                assertFalse("retired recovery cannot paint its chip on a replacement chat",
                    vm.chat.value.sessionId.isNotBlank() && vm.chat.value.sessionId != old && vm.attachments.value.any { it.string("id") == chip!!.string("id") })
                val send = compose.runOnIdle { vm.send() }
                runBlocking { kotlinx.coroutines.withTimeout(10_000) { send.join() } }
                assertTrue(fixture.requests.none { it.string("method") in setOf("prompt.submit", "image.attach_bytes") })
                return@withFixture
            } finally {
                fixture.releaseCreateAcknowledgement()
                if (replaceLink) pairing.edit().putString(deviceKey, originalDeviceId)
                    .remove("unlinked:${deviceKey.removePrefix("device:")}").commit()
            }
        }

        when (action) {
            "Reconnect" -> {
                val reconnect = compose.runOnIdle {
                    flow<AppState>(vm, "_ui").value = vm.ui.value.copy(connected = false)
                    vm.connect(owner.origin)
                }
                runBlocking { kotlinx.coroutines.withTimeout(25_000) { reconnect.join() } }
            }
            "Retry" -> compose.onNodeWithText(shown("Retry")).performClick()
            "New chat" -> {
                compose.onNodeWithTag("navigation-toggle").performClick()
                compose.onNodeWithTag("navigation-new-chat").performClick()
            }
            "Send" -> {
                compose.onNodeWithTag("message-input").performTextReplacement("Send from the first chat")
                compose.onNodeWithTag("message-send").assertIsEnabled().performClick()
            }
        }
        await { vm.chat.value.sessionId.startsWith("new-") && vm.chat.value.sessionId != old && vm.chat.value.projectionReady }
        runBlocking { kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) { vm.awaitSelection() } }
        if (cleanupFailure) {
            val notice = if (chip == null) "Refresh to finish." else "Your draft is safe. Refresh to finish."
            assertTrue("cleanup shows '$notice', notices=$noticeLog", noticeLog.any { it.endsWith("'$notice'") })
            if (chip == null) assertTrue(noticeLog.none { "Your draft is safe" in it })
            return@withFixture
        }
        assertNull(runBlocking { app.cache.read(owner, "new-chat-attempt") })
        assertEquals("", vm.ui.value.newChatError)
        assertFalse(vm.ui.value.showSessions)
        if (action != "Send") {
            if (chip != null) {
                val transferred = vm.attachments.value.single()
                assertEquals("only the replacement chat can stage the transferred chip", owner.session(vm.chat.value.sessionId).key, transferred.string("scope_key"))
                assertEquals(chip.string("id"), transferred.string("id"))
            }
            compose.onNodeWithTag("message-input").performTextReplacement("Send from the first chat")
            compose.onNodeWithTag("message-send").assertIsEnabled().performClick()
        }
        await { fixture.requests.any { it.string("method") == "prompt.submit" } }
        assertEquals(listOf("Send from the first chat"), fixture.requests.filter { it.string("method") == "prompt.submit" }
            .map { it.getJSONObject("params").string("text") })
        if (chip != null) {
            val fileFrame = fixture.requests.single { it.string("method") == "image.attach_bytes" }.getJSONObject("params")
            assertEquals(vm.chat.value.sessionId, fileFrame.string("session_id"))
            assertArrayEquals(pickedBytes, android.util.Base64.decode(fileFrame.string("content_base64"), android.util.Base64.NO_WRAP))
            val oldSaved = runBlocking { Draft.decodeStored(checkNotNull(app.cache.read(oldScope, "draft"))) }.queued.single()
            assertEquals(oldRow?.id, oldSaved.id)
            assertEquals(oldScope.key, oldSaved.attachments.single().string("scope_key"))
        }
    }

    @Test fun aDashboardStyleDeletionStillOpensANewChatOnColdConnect() = withFixture(canonical = true) { vm, fixture ->
        val old = openFixtureFirstChat(vm)
        val owner = fixture.scope
        runBlocking { app.cache.delete(owner, "selected-session") }
        compose.runOnIdle {
            vm.client?.closeNative()
            fixture.deleteOnHermes(old)
            val saved = BeaconViewModel::class.java.getDeclaredField("saved").apply { isAccessible = true }.get(vm) as SavedStateHandle
            saved.remove<String>("session:${owner.key}")
            field(vm, "sourceScope", null)
            flow<ChatState>(vm, "_chat").value = ChatState()
            vm.connect(owner.origin)
        }
        await { vm.chat.value.sessionId.startsWith("new-") && vm.chat.value.sessionId != old &&
            vm.chat.value.projectionReady && !vm.ui.value.loading && !vm.ui.value.restoringSession && !vm.ui.value.newChatOpening }
        runBlocking { kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) { vm.awaitSelection() } }
        assertEquals("", vm.ui.value.newChatError)
        compose.onNodeWithTag("message-input").performClick().performTextInput("Send after dashboard deletion")
        await { vm.composer.value.text == "Send after dashboard deletion" && vm.sendRefusal() == null }
        compose.onNodeWithTag("message-send").assertIsEnabled().performClick()
        await { fixture.requests.count { it.string("method") == "prompt.submit" } == 1 }
        assertEquals("Send after dashboard deletion", fixture.requests.single { it.string("method") == "prompt.submit" }.getJSONObject("params").string("text"))
    }

    @Test fun aDeletedHistoryChatRefusesTheSendAndOffersAUsableNewChat() = historyChatResumeRefused(deleted = true)

    @Test fun aColdKeptCreateOpensByItselfWithTheSameIdentity() = coldKeptCreate(refused = false)

    @Test fun aRefusedColdKeptCreateWaitsForManualRetry() = coldKeptCreate(refused = true)

    @Test fun aLegacyColdKeptCreateWaitsForManualRetry() = coldKeptCreate(refused = false, canonical = false)

    private fun coldKeptCreate(refused: Boolean, canonical: Boolean = true) = withFixture(canonical = canonical) { vm, fixture ->
        val owner = fixture.scope
        saveColdReconnectSignIn(vm)
        fixture.canonicalTicketAdmission = canonical
        val active = if (canonical) {
            val auth = runBlocking { app.auth.read(owner.origin) }
            fixture.freshClientFor(auth, app.auth).also { it.markAuthPersisted(auth.signInAdmission) }
        } else fixture.client
        runBlocking { assertNotNull(NativePairing.link(app, active)) }
        val creating = compose.runOnIdle {
            if (vm.client !== active) { vm.client?.closeNative(); field(vm, "client", active) }
            field(vm, "sourceScope", null)
            flow<ChatState>(vm, "_chat").value = ChatState()
            flow<AppState>(vm, "_ui").value = vm.ui.value.copy(initialChatReady = true, setupComplete = true)
            fixture.holdCreateAcknowledgement = true
            checkNotNull(vm.openInitialChat())
        }
        val identity: String
        val session: String?
        try {
            await { fixture.hasHeldAcknowledgement() }
            identity = checkNotNull(runBlocking { app.cache.read(owner, "new-chat-attempt") })
            session = if (canonical) checkNotNull(fixture.createdByRequest[identity]) else null
            assertEquals(canonical, app.auth.canonicalRequired(owner))
            assertNull(runBlocking { app.cache.read(owner, "new-chat-shell") })
            assertNull(runBlocking { app.cache.read(owner, "selected-session") })
        } finally {
            compose.runOnIdle { vm.viewModelScope.cancel(); active.closeNative() }
            runBlocking { withTimeout(15_000) { creating.join() } }
            fixture.releaseCreateAcknowledgement()
        }
        val store = ViewModelStore()
        val cold = compose.runOnIdle {
            ViewModelProvider(store, viewModelFactory { initializer { BeaconViewModel(app, SavedStateHandle()) } })[BeaconViewModel::class.java].also {
                it.profileSwitchClientFactoryForTest = { auth -> fixture.freshClientFor(auth, app.auth) }
            }
        }
        diagnosticVm = cold
        fun ids() = fixture.requests.filter { it.string("method") == "session.create" }
            .map { it.getJSONObject("params").string("request_id") }
        try {
            if (refused) fixture.failNextCreate = 4001 to "invalid_params"
            else fixture.holdCreateAcknowledgement = true
            await { !cold.ui.value.restoringSession }
            val connect = compose.runOnIdle {
                flow<AppState>(cold, "_ui").value = cold.ui.value.copy(setupWizard = false, setupComplete = true, setupStep = "done")
                cold.connect(owner.origin)
            }
            runBlocking { withTimeout(25_000) { connect.join() } }
            if (!canonical) {
                await { cold.ui.value.newChatError.isNotBlank() && !cold.ui.value.newChatOpening }
                compose.runOnIdle { repeat(4) { assertNull(cold.openInitialChat()) } }
                assertEquals("A legacy create cannot replay its request ID", listOf(""), ids())
                assertEquals(identity, runBlocking { app.cache.read(owner, "new-chat-attempt") })
                return@withFixture
            }
            await { if (refused) cold.ui.value.newChatError.isNotBlank() && !cold.ui.value.newChatOpening
                else fixture.hasHeldAcknowledgement() || cold.ui.value.newChatError.isNotBlank() }
            val state = cold.ui.value
            assertEquals("Cold start must resend the kept request once. Card='${state.newChatError}', error='${state.error}'",
                listOf(identity, identity), ids())
            if (refused) {
                assertEquals("Couldn't open the chat.", cold.ui.value.newChatError)
                assertEquals(identity, runBlocking { app.cache.read(owner, "new-chat-attempt") })
                compose.runOnIdle { repeat(4) { assertNull(cold.openInitialChat()) } }
                assertEquals("Repeated triggers wait for the owner after the refusal", listOf(identity, identity), ids())
                compose.runOnIdle { cold.retryInitialChat() }
            } else {
                assertTrue(cold.ui.value.newChatOpening)
                assertEquals("", cold.ui.value.newChatError)
                compose.runOnIdle { repeat(4) { assertNull(cold.openInitialChat()) } }
                assertEquals(listOf(identity, identity), ids())
                fixture.releaseCreateAcknowledgement()
            }
            await { cold.chat.value.sessionId == session && cold.chat.value.projectionReady && !cold.ui.value.newChatOpening }
            assertEquals(List(if (refused) 3 else 2) { identity }, ids())
            assertEquals(mapOf(identity to session), fixture.createdByRequest.toMap())
            assertNull(runBlocking { app.cache.read(owner, "new-chat-attempt") })
        } finally {
            fixture.releaseCreateAcknowledgement()
            compose.runOnIdle { cold.client?.closeNative(); store.clear() }
        }
    }

    @Test fun aMissingNativeResumeOffersRetryInANewChat() = historyChatResumeRefused(deleted = true, resumeNotFound = true)

    @Test fun retryAfterColdOpenOfADeletedSavedChat() = deletedSavedChatAction("Retry")

    @Test fun sendAfterColdOpenOfADeletedSavedChat() = deletedSavedChatAction("Send")

    @Test fun drawerNewAfterColdOpenOfADeletedSavedChat() = deletedSavedChatAction("New chat")

    @Test fun retryAfterColdOpenOfADeletedChatWithAnUnconfirmedCreate() = deletedSavedChatAction("Retry", lostCreate = true)

    @Test fun sendAfterColdOpenOfADeletedChatWithAnUnconfirmedCreate() = deletedSavedChatAction("Send", lostCreate = true)

    @Test fun drawerNewAfterColdOpenOfADeletedChatWithAnUnconfirmedCreate() = deletedSavedChatAction("New chat", lostCreate = true)

    @Test fun drawerNewAfterDeletingAChatWithAnAcceptedReceipt() = deletedSavedChatAction("New chat", acceptedReceipt = true)

    @Test fun sendAfterDeletingAChatWithAnAcceptedReceiptOffersAUsableRetry() = deletedSavedChatAction("Send", acceptedReceipt = true)

    private fun deletedSavedChatAction(action: String, lostCreate: Boolean = false, acceptedReceipt: Boolean = false) =
        withFixture(canonical = true) { vm, fixture ->
        val owner = fixture.scope
        if (lostCreate || acceptedReceipt) {
            saveColdReconnectSignIn(vm)
            runBlocking { assertNotNull(NativePairing.link(app, checkNotNull(vm.client))) }
        }
        val old = if (lostCreate) {
            compose.runOnIdle {
                field(vm, "sourceScope", null)
                flow<ChatState>(vm, "_chat").value = ChatState()
                flow<AppState>(vm, "_ui").value = vm.ui.value.copy(initialChatReady = true, setupComplete = true)
                fixture.loseNextCreateAnswer = true
                vm.newChat()
            }
            await { vm.ui.value.newChatError.isNotBlank() && !vm.ui.value.newChatOpening }
            fixture.createdByRequest.values.single()
        } else openFixtureFirstChat(vm)
        if (acceptedReceipt) {
            fixture.persistCanonicalUserRows = true
            fixture.persistTerminalMessages = true
            val subscriptions = fixture.streamSubscriptions.get()
            compose.runOnIdle { vm.composer(TextFieldValue("Saved first prompt")); vm.send() }
            await { vm.chat.value.streamId.isNotBlank() && fixture.streamSubscriptions.get() > subscriptions &&
                fixture.snapshot(old).rows("messages").any { it.string("role") == "user" } }
            fixture.nativeTurnStatus = "idle"
            fixture.emitNativeEvent("message.complete", json("text" to "Saved first reply"))
        } else {
            fixture.sessions.getValue(old).getJSONArray("messages")
                .put(json("role" to "user", "text" to "Saved first prompt", "id" to 1))
                .put(json("role" to "assistant", "text" to "Saved first reply", "id" to 2))
            compose.runOnIdle { vm.selectSession(old, reopen = true) }
            runBlocking { withTimeout(20_000) { kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) { vm.awaitSelection() } } }
        }
        await { vm.chat.value.streamId.isBlank() && vm.chat.value.messages.any { it.text == "Saved first reply" } }
        if (acceptedReceipt) {
            assertTrue("the old chat has a saved reply", fixture.snapshot(old).rows("messages").any { it.string("role") == "assistant" })
            await { vm.chat.value.queued.any { it.text == "Saved first prompt" && it.state == "accepted" } }
        }
        val requestId = fixture.createdByRequest.entries.single { it.value == old }.key
        val path = "/api/sessions/$old"
        runBlocking {
            assertEquals(old, app.cache.read(owner, "selected-session"))
            if (lostCreate) assertEquals(requestId, app.cache.read(owner, "new-chat-attempt"))
            val revision = fixture.client.nativeGet("$path/mutation-snapshot").getInt("runtime_revision")
            val delete = okhttp3.Request.Builder()
                .url(fixture.client.url(path, mapOf("expected_revision" to revision.toString())))
                .method("DELETE", null)
                .build()
            fixture.client.http.newCall(delete).execute().use { assertEquals(200, it.code) }
            fixture.client.http.newCall(fixture.client.request(path).build()).execute().use { assertEquals(404, it.code) }
            assertTrue(requestId in fixture.retiredRequests)
            assertEquals(old, app.cache.read(owner, "selected-session"))
        }

        // Drop the connection and visible chat, keeping its saved selection so connect must reopen the deleted id.
        val oldRequests = fixture.requests.size
        val oldNotices = noticeLog.size
        val opening = compose.runOnIdle {
            vm.client?.closeNative()
            field(vm, "client", null)
            field(vm, "sourceScope", null)
            flow<ChatState>(vm, "_chat").value = ChatState()
            flow<AppState>(vm, "_ui").value = vm.ui.value.copy(connected = false, initialChatReady = false)
            vm.connect(owner.origin)
        }
        runBlocking { withTimeout(25_000) { opening.join(); kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) { vm.awaitSelection() } } }
        assertTrue("cold connect reads the deleted selection", fixture.requests.drop(oldRequests).any { it.string("path") == path })
        fun replacementReady() = vm.chat.value.sessionId.startsWith("new-") && vm.chat.value.sessionId != old &&
            vm.chat.value.projectionReady && !vm.ui.value.newChatOpening && vm.ui.value.newChatError.isBlank()
        await { replacementReady() || vm.canComposeInitialChat() && vm.ui.value.newChatError.isNotBlank() && !vm.ui.value.newChatOpening ||
            acceptedReceipt && vm.chat.value.sessionId == old && vm.chat.value.status.startsWith("Chat unavailable") }
        val cardBeforeAction = vm.ui.value.newChatError
        if (cardBeforeAction.isNotBlank()) capture("cold-deleted-saved-before-" + action.lowercase().replace(' ', '-'))

        val words = "Kept words after deletion"
        if (vm.ui.value.showSessions) compose.runOnIdle { vm.toggleSessions(false) }
        if (!acceptedReceipt || action == "Send") compose.onNodeWithTag("message-input").performTextReplacement(words)
        if (action == "Retry" && cardBeforeAction.isNotBlank()) compose.onNodeWithText(shown("Retry")).performClick()
        if (action == "New chat") {
            compose.onNodeWithTag("navigation-toggle").performClick()
            compose.onNodeWithTag("navigation-new-chat").performClick()
        }
        fun awaitRecovery(condition: () -> Boolean) {
            try {
                await(condition)
            } catch (error: AssertionError) {
                capture("cold-deleted-saved-after-" + action.lowercase().replace(' ', '-'))
                throw AssertionError("Deleted saved chat stranded $action. Card before='$cardBeforeAction', " +
                    "after='${vm.ui.value.newChatError}', refusal='${vm.sendRefusal()}', draft='${vm.composer.value.text}', notices=$noticeLog", error)
            }
        }
        if (action != "Send") {
            awaitRecovery { replacementReady() }
            if (acceptedReceipt) compose.onNodeWithTag("message-input").performTextReplacement(words)
            else assertEquals(words, vm.composer.value.text)
        }
        compose.onNodeWithTag("message-send").assertIsEnabled().performClick()
        fun sends() = fixture.requests.drop(oldRequests).filter { it.string("method") == "prompt.submit" }
        if (acceptedReceipt && action == "Send") {
            awaitRecovery { sends().isNotEmpty() || vm.chat.value.queued.any { it.text == words && it.notSent() } }
            if (sends().isEmpty()) {
                val kept = vm.chat.value.queued.single { it.text == words && it.notSent() }
                assertEquals(CHAT_GONE_OUTCOME, kept.outcome)
                // Send publishes the row before refreshing History and opening its drawer.
                awaitRecovery { vm.ui.value.showSessions }
                compose.runOnIdle { vm.toggleSessions(false) }
                compose.onNodeWithTag("queue-retry:${kept.id}").assertIsDisplayed().performClick()
            }
        }
        awaitRecovery { replacementReady() && sends().isNotEmpty() }
        compose.waitForIdle()
        val sent = sends().single().getJSONObject("params")
        assertEquals(words, sent.string("text"))
        assertEquals(vm.chat.value.sessionId, sent.string("session_id"))
        if (lostCreate) {
            val attempts = fixture.requests.drop(oldRequests).filter { it.string("method") == "session.create" }
                .map { it.getJSONObject("params").string("request_id") }
            assertEquals(2, attempts.size)
            assertEquals(requestId, attempts.first())
            assertTrue(attempts.last().isNotBlank() && attempts.last() != requestId)
        }
        val notices = noticeLog.drop(oldNotices)
        assertFalse("deleted chats never show the generic failure: $notices",
            notices.any { "Hermes couldn't do that" in it })
    }

    @Test fun aStorageRefusalForAChatStillInHistoryKeepsTheChatAndTheWords() = historyChatResumeRefused(deleted = false)

    @Test fun aDeletedHistoryChatSettlesItsWaitingRowsBeforeSendRecovers() = waitingHistoryRows(sendBeforeProof = false)
    @Test fun sendJoinsTheHeldHistoryLookupBeforeRecoveringADeletedChat() = waitingHistoryRows(sendBeforeProof = true)
    @Test fun aReplacementAdmissionRejectsTheHeldHistoryLookupAndSend() = waitingHistoryRows(sendBeforeProof = true, replaceAdmission = true)
    @Test fun waitingHistoryRowsStayQueuedWhenTheirChatIsPresent() = waitingHistoryRows(sendBeforeProof = true, deleted = false)
    @Test fun waitingHistoryRowsStayQueuedWhenHistoryReadFails() = waitingHistoryRows(sendBeforeProof = true, deleted = false, readFailure = 503)

    @Test fun sendOnAReselectedDeletedChatKeepsItsOwnNotSentRows() = withFixture(canonical = true) { vm, fixture ->
        val scope = fixture.scope.session("chat-b")
        val waiting = QueuedMessage("Waiting in the reselected chat")
        val freshWords = "The new words on reselection"
        compose.runOnIdle { vm.selectSession(scope.session) }
        runBlocking { withTimeout(10_000) { vm.awaitSelection() } }
        compose.runOnIdle { vm.selectSession("chat-a") }
        runBlocking { withTimeout(10_000) { vm.awaitSelection() } }
        runBlocking { app.cache.write(scope, "draft", Draft(queued = listOf(waiting)).encode(), protected = true) }
        compose.runOnIdle {
            fixture.deleteOnHermes(scope.session)
            vm.selectSession(scope.session)
        }
        runBlocking { withTimeout(10_000) { vm.awaitSelection() } }
        assertEquals("Chat unavailable · draft kept", vm.chat.value.status)
        assertTrue(vm.chat.value.raw.length() == 0)
        assertTrue("The original waiting row settled in place: ${vm.chat.value.queued.single().encode()}", vm.chat.value.queued.single().notSent())
        compose.onNodeWithTag("message-input").performTextReplacement(freshWords)
        compose.onNodeWithTag("message-send").assertIsEnabled().performClick()
        await { vm.ui.value.showSessions && vm.chat.value.queued.size == 2 }
        val rows = runBlocking { Draft.decodeStored(checkNotNull(app.cache.read(scope, "draft"))).queued }
        assertEquals(waiting.id, rows.first().id)
        assertEquals(listOf(waiting.text, freshWords), rows.map { it.text })
        assertTrue(rows.all { it.notSent() && it.outcome == CHAT_GONE_OUTCOME })
        assertTrue(fixture.requests.none { it.string("method") == "prompt.submit" })
    }

    @Test fun aFailedDeletedHistorySettlementKeepsTheBoxAndOffersRetry() = withFixture(canonical = true) { vm, fixture ->
        val scope = fixture.scope.session("chat-b")
        val waiting = QueuedMessage("Waiting when the checkpoint write fails")
        val original = Draft(queued = listOf(waiting)).encode()
        runBlocking { app.cache.write(scope, "draft", original, protected = true) }
        val projection = app.cache.javaClass.getDeclaredField("db").apply { isAccessible = true }.get(app.cache) as ProjectionDb
        val key = "${scope.key}:${"draft".digest()}"
        val trigger = "fail_fix17i_box_write"
        fixture.holdHistoryFor = scope.session
        fixture.deleteOnHermes(scope.session)
        compose.runOnIdle { vm.selectSession(scope.session) }
        try {
            await { fixture.historyReadHeld.count == 0L }
            projection.openHelper.writableDatabase.execSQL(
                "CREATE TRIGGER $trigger BEFORE INSERT ON projections WHEN new.`key` = '$key' " +
                    "BEGIN SELECT RAISE(ABORT, 'synthetic box write failed'); END"
            )
            fixture.releaseHeldHistory.countDown()
            runBlocking { withTimeout(10_000) { vm.awaitSelection() } }
            assertEquals(original, runBlocking { app.cache.read(scope, "draft") })
            assertEquals(listOf(waiting), vm.chat.value.queued)
            assertEquals("Couldn't load this chat · retry", vm.chat.value.status)
        } finally {
            fixture.releaseHeldHistory.countDown()
            projection.openHelper.writableDatabase.execSQL("DROP TRIGGER IF EXISTS $trigger")
        }
        compose.onNodeWithTag("retry-history-settlement").assertIsDisplayed().performClick()
        runBlocking { withTimeout(10_000) { vm.awaitSelection() } }
        assertTrue(vm.chat.value.queued.single().notSent())
        assertEquals(waiting.id, vm.chat.value.queued.single().id)
    }

    @Test fun retrySendsOnlyTheChosenDeletedHistoryRowWithItsFile() = deletedHistoryRetry(refused = false, offline = false)

    @Test fun retryOfTheLastDeletedHistoryRowRemovesItsEntry() = deletedHistoryRetry(refused = false, offline = false, last = true)

    @Test fun aRefusedDeletedHistoryRetryKeepsTheOriginalFileAndWords() = deletedHistoryRetry(refused = true, offline = false)

    @Test fun anOfflineDeletedHistoryRetryKeepsTheOriginalFileAndWords() = deletedHistoryRetry(refused = false, offline = true)

    @Test fun oneDeletedHistoryRetrySendsAfterSameAccountSignInReplacement() =
        retryAfterDeletedHistoryStage()

    @Test fun anotherAccountCannotSendAStagedDeletedHistoryRetry() =
        retryAfterDeletedHistoryStage(replaceAccount = true)

    @Test fun aRetiredLinkCannotSendAStagedDeletedHistoryRetry() =
        retryAfterDeletedHistoryStage(retireLink = true)

    @Test fun aPendingDeletedHistoryRetryChecksAndSettlesWithoutSubmittingAgain() =
        retryAfterDeletedHistoryStage(pendingReceipt = true)

    @Test fun aKeptDeletedHistoryRetrySendsWhenOnlyItsRetryFieldsExceedTheOldBudget() =
        deletedHistoryRetryAtTheLimit(kept = true)

    @Test fun anOversizedInlineDeletedHistoryRetryRefusesBeforeCreatingAChat() =
        deletedHistoryRetryAtTheLimit(kept = false, refuse = true)

    @Test fun anInlineDeletedHistoryRetryBelowTheRealCapSendsOnce() =
        withIsolatedProjectionCache { deletedHistoryRetryAtTheLimit(kept = false) }

    @Test fun aDeletedHistoryRetryThatWouldOverflowTheSourceBoxCreatesNoChat() =
        withIsolatedProjectionCache { checkDeletedHistoryRetrySourceOverflow() }

    private fun withIsolatedProjectionCache(block: () -> Unit) {
        val cache = BeaconApplication::class.java.getDeclaredField("cache\$delegate").apply { isAccessible = true }
        val original = cache.get(app)
        val database = Room.inMemoryDatabaseBuilder(app, ProjectionDb::class.java).build()
        try {
            compose.runOnUiThread { cache.set(app, lazyOf(ProjectionCache(database, app.cipher))) }
            block()
        } finally {
            try { compose.runOnUiThread { cache.set(app, original) } }
            finally { database.close() }
        }
    }

    private fun checkDeletedHistoryRetrySourceOverflow() = withFixture(canonical = true) { vm, fixture ->
        val owner = fixture.scope
        val scope = owner.session("chat-b")
        val row = QueuedMessage("Retry this small row")
        openDeletedRetrySource(vm, fixture, scope, row)
        val retained = runBlocking { Draft.decodeStored(checkNotNull(app.cache.read(scope, "draft"))) }
        val file = json("name" to "another-inline.txt", "scope_key" to scope.key, "staged_base64" to "")
        val other = QueuedMessage("Keep this other row", attachments = listOf(file), state = "settled", outcome = CHAT_GONE_OUTCOME)
        val draft = retained.copy(queued = retained.queued + other)
        val room = MAX_PROJECTION_BYTES - APP_CIPHER_OVERHEAD - draft.encode().toByteArray().size - 1
        file.put("staged_base64", "A".repeat(room / 4 * 4))
        val full = draft.encode()
        assertTrue(MAX_PROJECTION_BYTES - APP_CIPHER_OVERHEAD - full.toByteArray().size in 1..4)
        try {
            runBlocking { app.cache.write(scope, "draft", full, protected = true) }
            val history = runBlocking { app.cache.read(owner, DELETED_HISTORY_KIND) }
            val start = fixture.requests.size
            val retry = checkNotNull(compose.runOnIdle { vm.retryQueued(row.id) })
            runBlocking { withTimeout(90_000) { retry.join() } }
            val methods = fixture.requests.drop(start).map { it.string("method") }
            InstrumentationRegistry.getInstrumentation().sendStatus(2, android.os.Bundle().apply {
                putString("retry_source_limit", "creates=${methods.count { it == "session.create" }} " +
                    "submits=${methods.count { it == "prompt.submit" }} chat=${vm.chat.value.sessionId} notice=${vm.ui.value.notice}")
            })
            assertEquals("The source box needs room for its Retry target marker", "Too large to send.", vm.ui.value.notice)
            assertEquals(scope.session, vm.chat.value.sessionId)
            assertFalse("No target was created", "session.create" in methods)
            assertFalse("Nothing was submitted", "prompt.submit" in methods)
            assertEquals(full, runBlocking { app.cache.read(scope, "draft") })
            assertEquals(history, runBlocking { app.cache.read(owner, DELETED_HISTORY_KIND) })
            compose.onNodeWithTag("queue-retry:${row.id}").assertExists()
        } finally {
            runBlocking { app.cache.delete(scope, "draft") }
        }
    }

    @Test fun aHeldCanonicalRetryCreateWhoseSourceBoxFillsKeepsTheSourceAndReusesItsTarget() =
        withIsolatedProjectionCache { heldRetryCreateWithFullSource(canonical = true) }

    @Test fun aHeldLegacyRetryCreateWhoseSourceBoxFillsKeepsTheSourceAndReusesItsTarget() =
        withIsolatedProjectionCache { heldRetryCreateWithFullSource(canonical = false) }

    /**
     * REVIEW-DELTA21 SHOULD 3: Retry's create is held while another window fills the source box's headroom, so staging
     * refuses for size. The source must stay visible, and the one empty target must serve the next Retry on both sockets.
     */
    private fun heldRetryCreateWithFullSource(canonical: Boolean) = withFixture(canonical = canonical) { vm, fixture ->
        val owner = fixture.scope
        val scope = owner.session("chat-b")
        val source = File.createTempFile("retry-headroom-", ".png", app.cacheDir)
        val bitmap = Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888)
        try { source.outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) } }
        finally { bitmap.recycle() }
        val bytes = source.readBytes()
        val id = java.util.UUID.randomUUID().toString()
        val kept = ChatAttachmentStore.adopt(source, id, owner = scope)
        val attachment = json("id" to id, "scope_key" to scope.key, "name" to "retry.png", "mime" to "image/png",
            "size" to bytes.size, "staged_file" to true)
        val row = QueuedMessage("Retry while the source box fills", attachments = listOf(attachment))
        fixture.stagedFileRelay = true
        var replacement: dev.hermes.android.data.BeaconClient? = null
        try {
            openDeletedRetrySource(vm, fixture, scope, row)
            fun size(draft: Draft) = draft.encode().toByteArray().size + APP_CIPHER_OVERHEAD
            fun hash(value: String) = java.security.MessageDigest.getInstance("SHA-256")
                .digest(value.toByteArray()).joinToString("") { "%02x".format(it) }
            fun box(fillerChars: Int, secondChars: Int? = null): Draft {
                val filler = QueuedMessage("Saved filler", id = "filler", createdAt = 0, state = "settled", rowId = "filler", outcome = CHAT_GONE_OUTCOME, attachments = listOf(
                    json("name" to "filler.bin", "scope_key" to scope.key, "staged_base64" to "A".repeat(fillerChars))))
                val rows = mutableListOf(row, filler)
                secondChars?.let { rows += QueuedMessage("Second window row " + "y".repeat(it), id = "second", createdAt = 0, state = "settled", rowId = "second", outcome = CHAT_GONE_OUTCOME) }
                return Draft(queued = rows)
            }
            // Leave 4 KiB, enough for the Retry marker and one ordinary row; the second window fills it exactly.
            var fillerChars = MAX_PROJECTION_BYTES - 4096
            while (size(box(fillerChars)) > MAX_PROJECTION_BYTES - 4096) fillerChars -= (size(box(fillerChars)) - (MAX_PROJECTION_BYTES - 4096)).coerceAtLeast(1)
            while (size(box(fillerChars + 1)) <= MAX_PROJECTION_BYTES - 4096) fillerChars++
            assertTrue("the padded source box leaves room for the marker and the second window", size(box(fillerChars)) in MAX_PROJECTION_BYTES - 4096..MAX_PROJECTION_BYTES - 3000)
            runBlocking { app.cache.write(scope, "draft", box(fillerChars).encode(), protected = true) }
            val admission = checkNotNull(app.auth.read(owner.origin).signInAdmission)
            // The prepare step sizes the source with the 256-byte placeholder target id and passes.
            assertTrue("the prepare step fits", run {
                val placeholder = box(fillerChars).copy(queued = box(fillerChars).queued.map {
                    if (it.id == row.id) it.copy(submissionId = "s".repeat(36),
                        deletedRetryChat = "0".repeat(dev.hermes.android.data.MAX_NATIVE_SESSION_ID_LENGTH),
                        deletedRetryAdmission = admission.id) else it
                })
                size(placeholder) <= MAX_PROJECTION_BYTES
            })
            System.gc()
            heapStep("before-retry")

            val createsBefore = fixture.requests.count { it.string("method") == "session.create" }
            val sessionsBefore = fixture.sessions.keys.toSet()
            fixture.holdCreateAcknowledgement = true
            val retry = checkNotNull(compose.runOnIdle { vm.retryQueued(row.id) })
            val holdDeadline = android.os.SystemClock.elapsedRealtime() + 90_000
            while (!fixture.hasHeldAcknowledgement() && !retry.isCompleted && android.os.SystemClock.elapsedRealtime() < holdDeadline) Thread.sleep(200)
            InstrumentationRegistry.getInstrumentation().sendStatus(2, android.os.Bundle().apply {
                putString("retry_headroom_hold", "held=${fixture.hasHeldAcknowledgement()} done=${retry.isCompleted} " +
                    "notice=${vm.ui.value.notice} error=${vm.ui.value.error} chat=${vm.chat.value.sessionId} " +
                    "methods=${fixture.requests.takeLast(6).map { it.string("method") }}")
            })
            assertTrue("The harness holds the Retry create", fixture.hasHeldAcknowledgement())
            // The second window's checkpoint uses the remaining headroom while the create is held.
            var extra = MAX_PROJECTION_BYTES - size(box(fillerChars)) - 128
            while (extra > 0 && size(box(fillerChars, extra)) > MAX_PROJECTION_BYTES - 4) extra -= 32
            while (size(box(fillerChars, extra + 1)) <= MAX_PROJECTION_BYTES - 4) extra++
            val secondRow = QueuedMessage("Second window row " + "y".repeat(extra), id = "second", createdAt = 0, state = "settled", rowId = "second", outcome = CHAT_GONE_OUTCOME)
            runBlocking { app.cache.changeBox(scope) { it?.copy(queued = it.queued + secondRow) } }
            heapStep("after-change-box")
            var fullRaw: String? = checkNotNull(runBlocking { app.cache.read(scope, "draft") })
            assertEquals("the second window fills the box", MAX_PROJECTION_BYTES - 4, checkNotNull(fullRaw).toByteArray().size + APP_CIPHER_OVERHEAD)
            val fullHash = hash(checkNotNull(fullRaw))
            fullRaw = null
            System.gc()
            fixture.releaseCreateAcknowledgement()
            runBlocking { withTimeout(180_000) { retry.join() } }
            heapStep("after-retry")

            assertEquals("A size refusal uses the existing line", "Too large to send.", vm.ui.value.notice)
            assertTrue("the source file stays", kept.isFile)
            assertArrayEquals(bytes, kept.readBytes())
            assertEquals("the source box and its rows stay", fullHash,
                hash(checkNotNull(runBlocking { app.cache.read(scope, "draft") })))
            val firstTarget = vm.chat.value.sessionId
            val firstConfirmedDeleted = vm.chat.value.confirmedDeleted
            assertTrue("the source row is still waiting in the box",
                Draft.decodeStored(checkNotNull(runBlocking { app.cache.read(scope, "draft") })).queued.any { it.id == row.id && it.inBox() })
            val firstTargets = fixture.sessions.keys - sessionsBefore
            assertEquals("The first Retry made one target", 1, fixture.requests.count { it.string("method") == "session.create" } - createsBefore)
            assertEquals("One target chat exists", 1, firstTargets.size)

            // The other window's row goes; Retry again without a saved target.
            runBlocking { app.cache.write(scope, "draft", box(fillerChars).encode(), protected = true) }
            val savedAuth = app.auth.read(owner.origin)
            replacement = fixture.freshClientFor(savedAuth).also { it.markAuthPersisted(checkNotNull(savedAuth.signInAdmission)) }
            compose.runOnIdle { field(vm, "client", replacement) }
            System.gc()
            compose.runOnIdle { vm.selectSession(scope.session, reopen = true, localOnly = true) }
            runBlocking { withTimeout(120_000) { vm.awaitSelection() } }
            assertTrue(vm.chat.value.confirmedDeleted)
            val second = checkNotNull(compose.runOnIdle { vm.retryQueued(row.id) })
            runBlocking { withTimeout(180_000) { second.join() } }

            val creates = fixture.requests.count { it.string("method") == "session.create" } - createsBefore
            val newTargets = fixture.sessions.keys - sessionsBefore
            val prompts = fixture.requests.filter { it.string("method") == "prompt.submit" }
            InstrumentationRegistry.getInstrumentation().sendStatus(2, android.os.Bundle().apply {
                putString("retry_headroom", "canonical=$canonical creates=$creates targets=${newTargets.size} prompts=${prompts.size} " +
                    "chat=${vm.chat.value.sessionId} notice=${vm.ui.value.notice}")
            })
            if (!canonical) assertEquals("One Retry gives at most one chat", 1, creates)
            assertEquals("The source stays visible after the refusal", scope.session, firstTarget)
            assertTrue("the source is still the confirmed deleted chat", firstConfirmedDeleted)
            if (canonical) assertEquals("One Retry gives at most one chat", 1, creates)
            assertEquals("Only one target chat exists", 1, newTargets.size)
        } finally {
            fixture.releaseCreateAcknowledgement()
            replacement?.closeNative()
            kept.delete()
            source.delete()
            runBlocking { app.cache.delete(scope, "draft") }
        }
    }

    private fun deletedHistoryRetryAtTheLimit(kept: Boolean, refuse: Boolean = false) =
        withFixture(canonical = !kept) { vm, fixture ->
            val scope = fixture.scope.session("chat-b")
            val pick = File.createTempFile("retry-at-limit-", ".png", app.cacheDir)
            var adopted: File? = null
            try {
                val bitmap = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
                try { pick.outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) } }
                finally { bitmap.recycle() }
                // Slash-heavy base64 nears the local receipt cap while the original upload fits the wire limit.
                pick.appendBytes(ByteArray(3 * 1024 * 1024 - 2048) { 0xff.toByte() })
                val bytes = pick.readBytes()
                val base64 = android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP)
                val currentFile = ChatAttachmentStore.picked(pick, "retry.png", "image/png", scope, false to AttachmentLimits())
                assertTrue(currentFile.getLong(INLINE_RECEIPT_BYTES) > 0)
                val inline = currentFile.copy().apply {
                    remove(INLINE_RECEIPT_BYTES)
                    remove("staged_file")
                    remove("size")
                    put("staged_base64", base64)
                }
                // Legacy wire staging saves no extra attachment references in the receipt for the kept case.
                fixture.answerLegacyImageAttach = kept
                fixture.stagedFileRelay = !kept
                fixture.client.closeNative()
                if (kept) adopted = ChatAttachmentStore.adopt(pick, currentFile.getString("id"), scope)
                val file = if (kept) currentFile else inline
                val row = QueuedMessage("Retry at the local size limit", attachments = listOf(file))
                val admission = checkNotNull(app.auth.read(scope.origin).signInAdmission)
                fun receipt(text: String, attachment: JSONObject, retry: Boolean) =
                    PendingSend.create(scope, Draft(text, attachments = listOf(attachment)), row).copy(
                        state = SEND_PREPARING, deletedRetryChat = scope.session.takeIf { retry }.orEmpty(),
                        deletedRetryAdmission = admission.id.takeIf { retry }.orEmpty(),
                    )
                fun size(send: PendingSend) = send.encode().toByteArray().size + APP_CIPHER_OVERHEAD
                val measured = size(receipt(row.text, inline, retry = !kept))
                val headroom = if (refuse) -1 else if (kept) 1 else 384
                val padded = row.copy(text = row.text + "x".repeat(MAX_PROJECTION_BYTES - measured - headroom))
                receipt(padded.text, file, retry = false).requireQueueReceiptFits()
                assertEquals(MAX_PROJECTION_BYTES - headroom, size(receipt(padded.text, inline, retry = !kept)))
                if (kept) assertTrue(size(receipt(padded.text, inline, retry = true)) > MAX_PROJECTION_BYTES)
                openDeletedRetrySource(vm, fixture, scope, padded)
                val retryTag = "queue-retry:${row.id}"
                compose.onNodeWithTag(retryTag).assertExists()
                val sourceBefore = runBlocking { app.cache.read(scope, "draft") }
                val historyBefore = runBlocking { app.cache.read(fixture.scope, DELETED_HISTORY_KIND) }
                val target = fixture.scope.session("new-2")
                val targetBefore = runBlocking { app.cache.readMany(target, listOf("draft", "pending")) }
                val probeField = BeaconViewModel::class.java.getDeclaredField("connectionProbe").apply { isAccessible = true }
                val probeBefore = compose.runOnIdle { probeField.get(vm) }
                val firstRequest = fixture.requests.size
                val submissions = { fixture.requests.filter { it.string("method") == "prompt.submit" } }
                fun retry() {
                    val action = checkNotNull(compose.runOnIdle { vm.retryQueued(row.id) })
                    runBlocking { withTimeout(90_000) { action.join() } }
                }
                retry()
                val creates = fixture.requests.drop(firstRequest).count { it.string("method") == "session.create" }
                InstrumentationRegistry.getInstrumentation().sendStatus(2, android.os.Bundle().apply {
                    putString("retry_limit", "kept=$kept headroom=$headroom creates=$creates submits=${submissions().size} " +
                        "probe=${compose.runOnIdle { probeField.get(vm) !== probeBefore }} chat=${vm.chat.value.sessionId} " +
                        "notice=${vm.ui.value.notice} error=${vm.ui.value.error}")
                })
                if (refuse) {
                    repeat(2) { tap ->
                        if (tap > 0) retry()
                        assertEquals("The real size refusal uses the existing notice", "Too large to send.", vm.ui.value.notice)
                        assertEquals(scope.session, vm.chat.value.sessionId)
                        assertTrue(vm.chat.value.confirmedDeleted)
                        assertTrue(vm.ui.value.connected)
                        assertSame(probeBefore, compose.runOnIdle { probeField.get(vm) })
                        assertTrue(fixture.requests.drop(firstRequest).none {
                            it.string("method") == "session.create" || it.string("path") == "/api/auth/me"
                        })
                        assertTrue(submissions().isEmpty())
                        assertEquals(sourceBefore, runBlocking { app.cache.read(scope, "draft") })
                        assertEquals(targetBefore, runBlocking { app.cache.readMany(target, listOf("draft", "pending")) })
                        assertEquals(historyBefore, runBlocking { app.cache.read(fixture.scope, DELETED_HISTORY_KIND) })
                        compose.onNodeWithTag(retryTag).assertExists()
                    }
                } else {
                    assertEquals("Retry submits the original message once", 1, submissions().size)
                    assertEquals(padded.text, submissions().single().getJSONObject("params").string("text"))
                    val attachment = if (kept) fixture.requests.single { it.string("path") == "/api/files/upload" }
                        .getJSONObject("body").string("data_url").substringAfter(',')
                    else fixture.requests.single { it.string("method") == "image.attach_bytes" }
                        .getJSONObject("params").string("content_base64")
                    assertArrayEquals(bytes, android.util.Base64.decode(attachment, android.util.Base64.DEFAULT))
                    assertNull(runBlocking { app.cache.read(fixture.scope, DELETED_HISTORY_KIND) })
                }
            } finally {
                adopted?.delete()
                pick.delete()
                runBlocking { app.cache.delete(scope, "draft") }
            }
        }

    @Test fun aClosedDeletedHistoryRetryChecksItsLostReceiptAfterSameAccountReplacement() =
        closedDeletedHistoryRetryReceipt()

    @Test fun aClosedDeletedHistoryRetryDoesNotCheckItsReceiptForAnotherAccount() =
        closedDeletedHistoryRetryReceipt(replaceAccount = true)

    @Test fun aClosedDeletedHistoryRetryDoesNotCheckItsReceiptAfterLinkRetirement() =
        closedDeletedHistoryRetryReceipt(retireLink = true)

    private fun closedDeletedHistoryRetryReceipt(replaceAccount: Boolean = false, retireLink: Boolean = false) =
        withFixture(canonical = true) { vm, fixture -> withStallLink(fixture.client) {
            val owner = fixture.scope
            val scope = owner.session("chat-b")
            val row = QueuedMessage("First Retry answer is lost")
            val next = QueuedMessage("Next row in the closed target")
            fun submits() = fixture.requests.filter { it.string("method") == "prompt.submit" }.map { it.getJSONObject("params") }
            openDeletedRetrySource(vm, fixture, scope, row)
            fixture.holdPromptAcknowledgement = true
            try {
                val retry = checkNotNull(compose.runOnIdle { vm.retryQueued(row.id) })
                compose.waitUntil(20_000) { fixture.hasHeldAcknowledgement() }
                val first = submits().single()
                val target = owner.session(first.getString("session_id"))
                val submission = first.getString("submission_id")
                val admissionId = fixture.canonicalAdmissions.keys.single()
                assertEquals(1, fixture.canonicalAdmissionsFor(submission))
                val receipt = checkNotNull(runBlocking { app.cache.read(target, "pending") })
                assertEquals("canonical", PendingSend.decode(target, receipt).state)
                // A resume can recover the input-to-admission identity from Hermes' retained events.
                val beforeTerminal = fixture.canonicalAdmissions.getValue(admissionId).copy().put("input_id", submission)
                fixture.retainNativeEvent(target.session, "session.info", json("pending" to JSONArray().put(beforeTerminal)))
                fixture.persistCanonicalUserRow(admissionId)
                fixture.setCanonicalAdmission(admissionId, "terminal", "completed")
                compose.runOnIdle { vm.selectSession("chat-a") }
                runBlocking { withTimeout(20_000) { vm.awaitSelection() } }
                compose.runOnIdle { field(vm, "client", null) }
                assertEquals("chat-a", vm.chat.value.sessionId)
                fixture.dropHeldAcknowledgements()
                runBlocking { withTimeout(20_000) { retry.join() } }
                HermesReach.answered(owner.origin)
                assertEquals(receipt, runBlocking { app.cache.read(target, "pending") })
                val oldAdmission = checkNotNull(fixture.client.capturedSignInAdmission())
                val auth = app.auth.read(owner.origin)
                runBlocking {
                    app.cache.changeBox(target) { checkNotNull(it).copy(queued = it.queued + next) }
                    app.auth.persist(if (replaceAccount) auth.copy(owner = "different-ui-fixture-owner") else auth)
                }
                val saved = app.auth.read(owner.origin)
                val currentAdmission = checkNotNull(saved.signInAdmission)
                assertNotSame(oldAdmission, currentAdmission)
                val replacement = fixture.freshClientFor(saved).also { it.markAuthPersisted(currentAdmission) }
                try {
                    if (retireLink) NativePairing.clearDeviceId(app, owner)
                    val maySettle = !replaceAccount && !retireLink
                    fixture.holdPromptAcknowledgement = maySettle
                    val from = fixture.requests.size
                    compose.runOnIdle { field(vm, "client", replacement) }
                    val drain = closedDeletedRetryDrain(vm, target)
                    if (maySettle) {
                        compose.waitUntil(20_000) { fixture.hasHeldAcknowledgement() || drain?.isActive != true }
                        if (fixture.hasHeldAcknowledgement()) {
                            val nextAdmission = fixture.canonicalAdmissions.keys.single { it != admissionId }
                            fixture.setCanonicalAdmission(nextAdmission, "terminal", "completed")
                            fixture.releasePromptAcknowledgement()
                        }
                    }
                    runBlocking { withTimeout(20_000) { drain?.join() } }
                    val checks = fixture.requests.drop(from).count {
                        it.string("method") == "prompt.receipt" && it.optJSONObject("params")?.string("admission_id") == admissionId
                    }
                    InstrumentationRegistry.getInstrumentation().sendStatus(2, android.os.Bundle().apply {
                        putString("closed_retry", "maySettle=$maySettle receipts=$checks submits=${submits().size} chat=${vm.chat.value.sessionId}")
                    })
                    assertEquals("Only the current same-account and link may reconcile the closed receipt", if (maySettle) 1 else 0, checks)
                    assertEquals(if (maySettle) listOf(row.text, next.text) else listOf(row.text), submits().map { it.string("text") })
                    assertEquals("chat-a", vm.chat.value.sessionId)
                    if (maySettle) {
                        assertNull(runBlocking { app.cache.read(target, "pending") })
                        assertNull(runBlocking { app.cache.read(owner, DELETED_HISTORY_KIND) })
                        assertEquals(1, fixture.userRowsIn(target.session, row.text).size)
                    } else {
                        assertEquals(receipt, runBlocking { app.cache.read(target, "pending") })
                        assertNotNull(runBlocking { app.cache.read(owner, DELETED_HISTORY_KIND) })
                    }
                } finally { replacement.closeNative() }
            } finally { fixture.releasePromptAcknowledgement() }
        } }

    @Test fun aClosedUnsentDeletedHistoryRetryWaitsForTheOwnersTapAfterReplacement() =
        withFixture(canonical = true) { vm, fixture -> withStallLink(fixture.client) {
            val owner = fixture.scope
            val scope = owner.session("chat-b")
            val row = QueuedMessage("The closed staged row waits for Retry")
            val staged = CompletableDeferred<Scope>()
            val release = CompletableDeferred<Unit>()
            fun submits() = fixture.requests.filter { it.string("method") == "prompt.submit" }
            openDeletedRetrySource(vm, fixture, scope, row)
            compose.runOnIdle { vm.afterDeletedHistoryRetryStageForTest = { scope -> staged.complete(scope); release.await() } }
            try {
                val retry = checkNotNull(compose.runOnIdle { vm.retryQueued(row.id) })
                val target = runBlocking { withTimeout(20_000) { staged.await() } }
                val before = checkNotNull(runBlocking { app.cache.read(target, "draft") })
                assertNull(runBlocking { app.cache.read(target, "pending") })
                val auth = app.auth.read(owner.origin)
                runBlocking { app.auth.persist(auth) }
                val saved = app.auth.read(owner.origin)
                val admission = checkNotNull(saved.signInAdmission)
                assertNotSame(auth.signInAdmission, admission)
                val replacement = fixture.freshClientFor(saved).also { it.markAuthPersisted(admission) }
                try {
                    compose.runOnIdle {
                        field(vm, "client", replacement)
                        vm.selectSession("chat-a")
                        vm.afterDeletedHistoryRetryStageForTest = null
                    }
                    release.complete(Unit)
                    runBlocking { withTimeout(20_000) { retry.join(); vm.awaitSelection() } }
                    val drain = closedDeletedRetryDrain(vm, target)
                    runBlocking { withTimeout(20_000) { drain?.join() } }
                    assertTrue(submits().isEmpty())
                    assertNull(runBlocking { app.cache.read(target, "pending") })
                    assertEquals(before, runBlocking { app.cache.read(target, "draft") })
                    compose.runOnIdle { vm.selectSession(scope.session, reopen = true, localOnly = true) }
                    runBlocking { withTimeout(20_000) { vm.awaitSelection() } }
                    compose.onNodeWithTag("queue-retry:${row.id}").assertExists()
                    val tapped = checkNotNull(compose.runOnIdle { vm.retryQueued(row.id) })
                    runBlocking { withTimeout(20_000) { tapped.join() } }
                    assertEquals(row.text, submits().single().getJSONObject("params").string("text"))
                    assertNull(runBlocking { app.cache.read(owner, DELETED_HISTORY_KIND) })
                } finally { replacement.closeNative() }
            } finally {
                release.complete(Unit)
                compose.runOnIdle { vm.afterDeletedHistoryRetryStageForTest = null }
            }
        } }

    private fun closedDeletedRetryDrain(vm: BeaconViewModel, target: Scope): Job? {
        val listing = checkNotNull(compose.runOnIdle { vm.drainOfflineOutbox(openQueue = false) })
        runBlocking { withTimeout(20_000) { listing.join() } }
        return compose.runOnIdle {
            val jobs = BeaconViewModel::class.java.getDeclaredField("outboxSends").apply { isAccessible = true }.get(vm) as Map<*, *>
            jobs[target.key] as? Job
        }
    }

    private fun retryAfterDeletedHistoryStage(replaceAccount: Boolean = false, retireLink: Boolean = false,
        pendingReceipt: Boolean = false) =
        withFixture(canonical = true) { vm, fixture -> withStallLink(fixture.client) {
            val owner = fixture.scope
            val scope = owner.session("chat-b")
            var replacement: dev.hermes.android.data.BeaconClient? = null
            val source = File.createTempFile("held-deleted-retry-", ".png", app.cacheDir)
            val bitmap = Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888)
            try { source.outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) } }
            finally { bitmap.recycle() }
            val bytes = source.readBytes()
            val id = java.util.UUID.randomUUID().toString()
            val kept = ChatAttachmentStore.adopt(source, id, owner = scope)
            val file = json("id" to id, "scope_key" to scope.key, "name" to "retry.png", "mime" to "image/png",
                "size" to bytes.size, "staged_file" to true)
            val row = QueuedMessage("Send this row after sign-in", attachments = listOf(file))
            val staged = CompletableDeferred<Scope>()
            val release = CompletableDeferred<Unit>()
            fun prompts() = fixture.requests.filter { it.string("method") == "prompt.submit" }
            try {
                fixture.stagedFileRelay = true
                fixture.client.closeNative()
                val oldLink = checkNotNull(NativePairing.capture(owner).deviceId)
                openDeletedRetrySource(vm, fixture, scope, row)
                val oldAdmission = checkNotNull(app.auth.read(owner.origin).signInAdmission)
                compose.runOnIdle {
                    vm.afterDeletedHistoryRetryStageForTest = { target -> staged.complete(target); release.await() }
                }
                val original = checkNotNull(compose.runOnIdle { vm.retryQueued(row.id) })
                val target = runBlocking { withTimeout(15_000) { staged.await() } }
                val originalSource = checkNotNull(runBlocking { app.cache.read(scope, "draft") })
                val originalTarget = checkNotNull(runBlocking { app.cache.read(target, "draft") })
                val originalAttempt = Draft.decodeStored(originalTarget).queued.single()
                assertEquals(oldAdmission.id, originalAttempt.deletedRetryAdmission)
                assertNull(runBlocking { app.cache.read(target, "pending") })
                assertTrue(prompts().isEmpty())
                val pending = if (pendingReceipt) {
                    fixture.receiptsOnlyForAdmissions = true
                    PendingSend.create(target, Draft(originalAttempt.text, attachments = originalAttempt.attachments), originalAttempt)
                        .copy(state = "canonical", admissionId = "retained-retry-admission", staged = "[]").also { send ->
                            assertTrue(runBlocking { app.cache.claimQueued(send)?.ready == true })
                        }
                } else null

                val auth = app.auth.read(owner.origin)
                runBlocking { app.auth.persist(if (replaceAccount) auth.copy(owner = "different-ui-fixture-owner") else auth) }
                val saved = app.auth.read(owner.origin)
                val admission = checkNotNull(saved.signInAdmission)
                assertNotSame(oldAdmission, admission)
                val active = fixture.freshClientFor(saved).also { it.markAuthPersisted(admission) }
                replacement = active
                if (retireLink) {
                    NativePairing.clearDeviceId(app, owner)
                    assertTrue(NativePairing.capture(owner).unlinked)
                } else assertEquals(oldLink, NativePairing.capture(owner).deviceId)
                release.complete(Unit)
                runBlocking { withTimeout(15_000) { original.join() } }
                assertTrue(prompts().isEmpty())

                compose.runOnIdle {
                    vm.afterDeletedHistoryRetryStageForTest = null
                    field(vm, "client", active)
                    vm.selectSession(scope.session, reopen = true, localOnly = true)
                }
                runBlocking { withTimeout(15_000) { vm.awaitSelection() } }
                if (replaceAccount || retireLink) {
                    assertFalse(vm.chat.value.confirmedDeleted)
                    compose.onNodeWithTag("queue-retry:${row.id}").assertDoesNotExist()
                    assertTrue(prompts().isEmpty())
                    assertEquals(originalSource, runBlocking { app.cache.read(scope, "draft") })
                    assertEquals(originalTarget, runBlocking { app.cache.read(target, "draft") })
                    assertEquals("The replacement identity is on screen", saved.scope().owner, vm.client?.scope?.owner)
                    assertEquals("The invalidated authority leaves no source on screen", "", vm.chat.value.sessionId)
                } else if (pending != null) {
                    assertTrue(vm.chat.value.confirmedDeleted)
                    val retry = checkNotNull(compose.runOnIdle { vm.retryQueued(row.id) })
                    runBlocking { withTimeout(20_000) { retry.join(); vm.awaitSelection() } }
                    assertTrue("The pending submission is checked by its receipt", fixture.requests.any {
                        it.string("method") == "prompt.receipt" && it.optJSONObject("params")?.string("admission_id") == pending.admissionId
                    })
                    assertEquals(pending.encode(), runBlocking { app.cache.read(target, "pending") })
                    assertEquals(originalSource, runBlocking { app.cache.read(scope, "draft") })
                    assertTrue(prompts().isEmpty())
                    fixture.localAdmissionReceipts[pending.admissionId] =
                        fixture.settledAdmissionReceipt(pending.admissionId, target.session, "completed").put("user_row_id", "9001").apply {
                            getJSONObject("ref").put("profile_id", "synthetic-authority-alpha")
                        }
                    runBlocking { withTimeout(20_000) { compose.runOnIdle { vm.reconcileSend() }.join() } }
                    assertNull(runBlocking { app.cache.read(target, "pending") })
                    assertNull(runBlocking { app.cache.read(owner, DELETED_HISTORY_KIND) })
                    assertTrue(prompts().isEmpty())
                } else {
                    assertTrue(vm.chat.value.confirmedDeleted)
                    compose.onNodeWithTag("queue-retry:${row.id}").assertExists()
                    fixture.holdPromptAcknowledgement = true
                    val retry = checkNotNull(compose.runOnIdle { vm.retryQueued(row.id) })
                    try {
                        compose.waitUntil(20_000) { fixture.hasHeldAcknowledgement() || retry.isCompleted }
                        assertEquals("One Retry after replacement must submit the staged row", listOf(row.text),
                            prompts().map { it.getJSONObject("params").string("text") })
                        val won = PendingSend.decode(target, checkNotNull(runBlocking { app.cache.read(target, "pending") }))
                        assertEquals(admission.id, won.deletedRetryAdmission)
                        assertNotEquals(originalAttempt.submissionId, won.submissionId)
                    } finally { fixture.releasePromptAcknowledgement() }
                    runBlocking { withTimeout(20_000) { retry.join(); vm.awaitSelection() } }
                    assertEquals(1, prompts().size)
                    val attachment = fixture.requests.single { it.string("method") == "image.attach_bytes" }.getJSONObject("params")
                    assertArrayEquals(bytes, android.util.Base64.decode(attachment.string("content_base64"), android.util.Base64.DEFAULT))
                    assertNull(runBlocking { app.cache.read(target, "pending") })
                    assertTrue(Draft.decodeStored(checkNotNull(runBlocking { app.cache.read(scope, "draft") })).queued.isEmpty())
                    assertNull(runBlocking { app.cache.read(owner, DELETED_HISTORY_KIND) })
                }
            } finally {
                release.complete(Unit)
                compose.runOnIdle { vm.afterDeletedHistoryRetryStageForTest = null }
                replacement?.closeNative()
                kept.delete()
                source.delete()
            }
        } }

    @Test fun aLegacyInlineAttachmentRetriesOnceFromDeletedHistory() =
        withIsolatedProjectionCache { checkLegacyInlineDeletedHistoryRetry() }

    private fun checkLegacyInlineDeletedHistoryRetry() = withFixture(canonical = true) { vm, fixture ->
        val scope = fixture.scope.session("chat-b")
        val bytes = ByteArray(5 * 1024 * 1024) { (it % 127).toByte() }
        val inline = json("id" to java.util.UUID.randomUUID().toString(), "state" to "ready", "scope_key" to scope.key,
            "name" to "legacy-inline.png", "mime" to "image/png", "staged_base64" to android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP))
        val row = QueuedMessage("Retry the 1.2.8 inline attachment", attachments = listOf(inline))
        fixture.stagedFileRelay = true
        fixture.client.closeNative()
        openDeletedRetrySource(vm, fixture, scope, row)
        val retry = checkNotNull(compose.runOnIdle { vm.retryQueued(row.id) })
        runBlocking { withTimeout(90_000) { retry.join() } }
        val submissions = fixture.requests.filter { it.string("method") == "prompt.submit" }
        assertEquals("Inline Retry must submit the kept message once. Notice='${vm.ui.value.notice}', error='${vm.ui.value.error}'", 1, submissions.size)
        val prompt = submissions.single().getJSONObject("params")
        assertEquals(row.text, prompt.string("text"))
        val attachment = fixture.requests.single { it.string("method") == "image.attach_bytes" }.getJSONObject("params")
        assertArrayEquals(bytes, android.util.Base64.decode(attachment.string("content_base64"), android.util.Base64.DEFAULT))
        assertNull(runBlocking { app.cache.read(fixture.scope, DELETED_HISTORY_KIND) })
    }

    @Test fun removedPhoneDropsItsDeletedRowFromTheOpenHistory() = withFixture(canonical = true) { vm, fixture ->
        val owner = fixture.scope
        val scope = owner.session("chat-b")
        val row = QueuedMessage("Keep until this phone is removed")
        withStallLink(fixture.client) {
            openDeletedRetrySource(vm, fixture, scope, row)
            compose.onNodeWithTag("navigation-toggle").performClick()
            runBlocking { withTimeout(15_000) { compose.runOnIdle { vm.refreshSessions() }.join() } }
            compose.onNodeWithTag("history-row:${scope.session}").assertIsDisplayed()
            val otherProfile = json("session_id" to "other-profile", "_local_deleted" to true,
                "_scope_key" to owner.copy(profile = "coder").key)
            val otherAccount = json("session_id" to "other-account", "_local_deleted" to true,
                "_scope_key" to owner.copy(owner = "different-ui-fixture-owner").key)
            val signIn = checkNotNull(app.auth.read(owner.origin).signInAdmission)
            val removed = compose.runOnIdle {
                flow<AppState>(vm, "_ui").value = vm.ui.value.copy(localDeletedChats = vm.ui.value.localDeletedChats + listOf(otherProfile, otherAccount))
                vm.viewModelScope.async { vm.markRemovedDevice(fixture.client, fixture.client.stallPermit()) }
            }
            assertTrue(runBlocking { withTimeout(15_000) { removed.await() } })
            assertTrue(vm.ui.value.showSessions)
            assertTrue(vm.ui.value.authenticated)
            assertSame(signIn, app.auth.read(owner.origin).signInAdmission)
            assertEquals("Removal must immediately drop just the matching projected History row", listOf(otherProfile, otherAccount),
                vm.ui.value.localDeletedChats)
            compose.onNodeWithTag("history-row:${scope.session}").assertDoesNotExist()
        }
    }

    @Test fun removedPhoneDropsItsDeletedRowFromBothOpenHistories() = withFixture(canonical = true) { first, fixture ->
        val owner = fixture.scope
        val scope = owner.session("chat-b")
        val controls = listOf(
            json("session_id" to "other-profile", "_local_deleted" to true, "_scope_key" to owner.copy(profile = "coder").key),
            json("session_id" to "other-account", "_local_deleted" to true, "_scope_key" to owner.copy(owner = "different-ui-fixture-owner").key)
        )
        withStallLink(fixture.client) {
            openDeletedRetrySource(first, fixture, scope, QueuedMessage("Keep while both windows are open"))
            compose.onNodeWithTag("navigation-toggle").performClick()
            runBlocking { withTimeout(15_000) { compose.runOnIdle { first.refreshSessions() }.join() } }
            compose.onNodeWithTag("history-row:${scope.session}").assertIsDisplayed()

            val auth = app.auth.read(owner.origin)
            val signIn = checkNotNull(auth.signInAdmission)
            val secondClient = fixture.freshClientFor(auth, app.auth)
            val secondStore = ViewModelStore()
            try {
                val second = compose.runOnIdle {
                    ViewModelProvider(secondStore, viewModelFactory { initializer { BeaconViewModel(app, SavedStateHandle()) } })[BeaconViewModel::class.java].also {
                        field(it, "originGeneration", 100)
                        field(it, "client", secondClient)
                        flow<AppState>(it, "_ui").value = first.ui.value.copy(localDeletedChats = emptyList())
                        it.toggleSessions(show = true)
                    }
                }
                runBlocking { withTimeout(15_000) { compose.runOnIdle { second.refreshSessions() }.join() } }
                val removed = compose.runOnIdle {
                    listOf(first, second).forEach { model ->
                        val state = model.ui.value
                        assertTrue(state.showSessions)
                        assertEquals(scope.session, state.localDeletedChats.single().string("session_id"))
                        flow<AppState>(model, "_ui").value = state.copy(localDeletedChats = state.localDeletedChats + controls)
                    }
                    second.viewModelScope.async { second.markRemovedDevice(secondClient, secondClient.stallPermit()) }
                }
                assertTrue(runBlocking { withTimeout(15_000) { removed.await() } })
                assertTrue(NativePairing.capture(owner).unlinked)
                assertSame(signIn, app.auth.read(owner.origin).signInAdmission)
                compose.runOnIdle {
                    assertTrue(second.ui.value.showSessions && second.ui.value.authenticated)
                    assertTrue(first.ui.value.showSessions && first.ui.value.authenticated)
                    assertEquals("The removing window must keep only the unrelated projected rows", controls, second.ui.value.localDeletedChats)
                    assertEquals("The first live History must drop only the retired row", controls, first.ui.value.localDeletedChats)
                }
                compose.onNodeWithTag("history-row:${scope.session}").assertDoesNotExist()
            } finally {
                compose.runOnIdle { secondStore.clear(); secondClient.closeNative() }
            }
        }
    }

    @Test fun relinkingBeforeRemovalNotificationKeepsTheNewHistoryRow() = withFixture(canonical = true) { vm, fixture ->
        val owner = fixture.scope
        val scope = owner.session("chat-b")
        val pairing = app.getSharedPreferences("native-pairing", Context.MODE_PRIVATE)
        val removalKey = NativePairing.unlinkedKey(owner)
        val delivered = CompletableDeferred<Unit>()
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key -> if (key == removalKey) delivered.complete(Unit) }
        val refresh = BeaconViewModel::class.java.getDeclaredMethod("refreshLocalDeletedHistory", Continuation::class.java)
            .apply { isAccessible = true }
        val title = "Saved after linking again"
        withStallLink(fixture.client) {
            openDeletedRetrySource(vm, fixture, scope, QueuedMessage("Keep a local History row"))
            compose.onNodeWithTag("navigation-toggle").performClick()
            runBlocking { withTimeout(15_000) { compose.runOnIdle { vm.refreshSessions() }.join() } }
            compose.onNodeWithTag("history-row:${scope.session}").assertIsDisplayed()
            val original = NativePairing.capture(owner)
            pairing.registerOnSharedPreferenceChangeListener(listener)
            try {
                compose.runOnIdle {
                    // The IO retirement posts to the main looper. Publish the relinked row before returning to it.
                    runBlocking {
                        withTimeout(15_000) {
                            withContext(Dispatchers.IO) { NativePairing.clearDeviceId(app, owner) }
                            assertTrue(NativePairing.capture(owner).unlinked)
                            val linkOnly = fixture.client.detachedForLogout()
                            try { assertNotNull(NativePairing.link(app, linkOnly)) } finally { linkOnly.closeNative() }
                            val relinked = NativePairing.capture(owner)
                            assertFalse(original.isCurrent())
                            assertEquals(original.deviceId, relinked.deviceId)
                            app.cache.edit { rememberDeletedHistoryChat(scope, title, relinked) }
                            suspendCoroutineUninterceptedOrReturn<Unit> { refresh.invoke(vm, it) }
                        }
                    }
                    assertFalse("The retirement notification is still queued", delivered.isCompleted)
                    assertEquals(listOf(title), vm.ui.value.localDeletedChats.map { it.string("title") })
                }
                runBlocking { withTimeout(15_000) { delivered.await() } }
                compose.runOnIdle {
                    assertEquals("The late notification must keep the relinked projection", listOf(title),
                        vm.ui.value.localDeletedChats.map { it.string("title") })
                }
                compose.onNodeWithTag("history-row:${scope.session}").assertIsDisplayed()
            } finally {
                pairing.unregisterOnSharedPreferenceChangeListener(listener)
            }
        }
    }

    @Test fun changingTheSourceAfterRetryPreparationLeavesBothBoxesAlone() = withFixture(canonical = true) { vm, fixture ->
        val owner = fixture.scope
        val source = owner.session("chat-b")
        val target = owner.session("chat-a")
        val row = QueuedMessage("Preserve the updated box")
        openDeletedRetrySource(vm, fixture, source, row)
        val admission = checkNotNull(app.auth.read(owner.origin).signInAdmission)
        val link = NativePairing.capture(owner)
        runBlocking {
            val original = Draft.decodeStored(checkNotNull(app.cache.read(source, "draft")))
            val newer = original.copy(text = "Draft changed during preparation").encode()
            val targetBox = Draft("The target's draft").encode()
            app.cache.write(target, "draft", targetBox, protected = true)
            assertNull(app.cache.stageDeletedHistoryRetry(source, target, original.queued.single(), admission, link,
                beforeCommitForTest = { app.cache.write(source, "draft", newer, protected = true) }) {
                app.auth.signInCurrent(owner.origin, admission) && link.isCurrent()
            })
            assertEquals(newer, app.cache.read(source, "draft"))
            assertEquals(targetBox, app.cache.read(target, "draft"))
            assertNull(app.cache.read(target, "pending"))
        }
    }

    private fun openDeletedRetrySource(vm: BeaconViewModel, fixture: NativeExperienceFixture, scope: Scope, row: QueuedMessage) {
        runBlocking { app.cache.write(scope, "draft", Draft(queued = listOf(row)).encode(), protected = true) }
        compose.runOnIdle {
            fixture.deleteOnHermes(scope.session)
            vm.selectSession(scope.session, reopen = true)
        }
        runBlocking { withTimeout(45_000) { vm.awaitSelection() } }
        assertTrue(vm.chat.value.confirmedDeleted)
        assertEquals(row.id, vm.chat.value.queued.single().id)
    }

    private fun deletedHistoryRetry(refused: Boolean, offline: Boolean, last: Boolean = false) = withFixture(canonical = true) { vm, fixture ->
        val scope = fixture.scope.session("chat-b")
        compose.runOnIdle {
            fixture.stagedFileRelay = true
            fixture.client.closeNative()
            vm.selectSession(scope.session)
        }
        runBlocking { withTimeout(10_000) { vm.awaitSelection() } }
        val png = File.createTempFile("retry-file-", ".png", app.cacheDir)
        val bitmap = Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888)
        try { png.outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) } }
        finally { bitmap.recycle() }
        val bytes = png.readBytes()
        val attachmentId = java.util.UUID.randomUUID().toString()
        val file = json("id" to attachmentId, "scope_key" to scope.key, "name" to "kept-retry.png",
            "mime" to "image/png", "size" to bytes.size, "staged_file" to true)
        val kept = ChatAttachmentStore.adopt(png, attachmentId, owner = scope)
        try { checkDeletedHistoryRetry(vm, fixture, scope, file, bytes, refused, offline, last) }
        finally { kept.delete(); png.delete() }
    }

    private fun checkDeletedHistoryRetry(vm: BeaconViewModel, fixture: NativeExperienceFixture, scope: Scope,
        file: JSONObject, bytes: ByteArray, refused: Boolean, offline: Boolean, last: Boolean) {
        val chosen = QueuedMessage("Retry just these words", attachments = listOf(file))
        val other = QueuedMessage("Leave these other words behind")
        compose.runOnIdle {
            showSavedQueue(vm, scope, if (last) listOf(chosen) else listOf(chosen, other))
            flow<List<JSONObject>>(vm, "_attachments").value = emptyList()
            fixture.deleteOnHermes(scope.session)
            vm.selectSession(scope.session, reopen = true)
        }
        runBlocking { withTimeout(10_000) { vm.awaitSelection() } }
        assertEquals("Chat unavailable · draft kept", vm.chat.value.status)
        fun sourceRows() = runBlocking { Draft.decodeStored(checkNotNull(app.cache.read(scope, "draft"))).queued }
        fun prompts() = fixture.requests.filter { it.string("method") == "prompt.submit" }
        val afterProof = fixture.requests.size
        if (refused) fixture.refusePromptText = chosen.text
        else if (!offline) fixture.holdPromptAcknowledgement = true
        val retry = checkNotNull(compose.runOnIdle {
            if (offline) {
                fixture.silentHermes = true
                HermesReach.failed(scope.origin, java.net.ConnectException("Synthetic outage"))
                flow<AppState>(vm, "_ui").value = vm.ui.value.copy(connected = false)
            }
            vm.retryQueued(chosen.id)
        })
        try {
            if (!refused && !offline) {
                await { fixture.hasHeldAcknowledgement() }
                assertEquals(if (last) listOf(chosen.id) else listOf(chosen.id, other.id), sourceRows().map { it.id })
            }
        } finally { fixture.releaseCreateAcknowledgement() }
        try { runBlocking { withTimeout(15_000) { retry.join() } } }
        finally {
            if (offline) {
                fixture.silentHermes = false
                HermesReach.answered(scope.origin)
            }
        }
        if (refused || offline) {
            val retained = sourceRows().first()
            assertEquals(chosen.id, retained.id)
            assertEquals(chosen.text, retained.text)
            assertEquals(file.toString(), retained.attachments.single().toString())
            assertArrayEquals(bytes, checkNotNull(ChatAttachmentStore.file(retained.attachments.single(), scope)).readBytes())
            assertTrue(retained.notSent())
            assertEquals("", retained.deletedRetryChat)
            if (offline) assertEquals(0, prompts().size)
            else assertEquals(listOf(chosen.text), prompts().map { it.getJSONObject("params").string("text") })
            assertTrue(vm.ui.value.localDeletedChats.any { sessionRowId(it) == scope.session })
        } else {
            await { sourceRows().map { it.id } == if (last) emptyList() else listOf(other.id) }
            val fresh = vm.chat.value.sessionId
            assertNotEquals(scope.session, fresh)
            assertEquals(chosen.text, prompts().single().getJSONObject("params").string("text"))
            assertEquals(fresh, prompts().single().getJSONObject("params").string("session_id"))
            val image = fixture.requests.single { it.string("method") == "image.attach_bytes" }.getJSONObject("params")
            assertEquals(fresh, image.string("session_id"))
            assertArrayEquals(bytes, android.util.Base64.decode(image.string("content_base64"), android.util.Base64.DEFAULT))
            if (last) {
                runBlocking { withTimeout(10_000) { compose.runOnIdle { vm.refreshSessions() }.join() } }
                assertTrue(vm.ui.value.localDeletedChats.none { sessionRowId(it) == scope.session })
                assertNull(runBlocking { app.cache.read(fixture.scope, DELETED_HISTORY_KIND) })
            } else {
                compose.onNodeWithTag("navigation-toggle").performClick()
                compose.onNodeWithTag("history-row:${scope.session}").performClick()
                runBlocking { withTimeout(10_000) { vm.awaitSelection() } }
                assertTrue(vm.chat.value.messages.isEmpty())
                compose.onNodeWithTag("queue-retry:${other.id}").assertIsDisplayed()
            }
        }
        val oldReads = fixture.requests.drop(afterProof).filter {
            it.string("path") == "/api/sessions/${scope.session}" ||
                it.optJSONObject("params")?.string("session_id") == scope.session
        }.map { "${it.string("method")} ${it.string("path")}" }
        assertEquals("Retry and reconnect leave the deleted runtime alone", emptyList<String>(), oldReads)
    }

    private fun waitingHistoryRows(sendBeforeProof: Boolean, deleted: Boolean = true,
        replaceAdmission: Boolean = false, readFailure: Int? = null) = withFixture(canonical = true) { vm, fixture ->
        compose.runOnIdle { field(vm, "streamWatchMs", 150L) }
        compose.onNodeWithTag("navigation-toggle").performClick()
        compose.onNodeWithTag("history-row:chat-b").performClick()
        await { vm.chat.value.sessionId == "chat-b" && vm.chat.value.projectionReady }
        runBlocking { kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) { vm.awaitSelection() } }
        val scope = fixture.scope.session("chat-b")
        val first = QueuedMessage("First waiting History words", createdAt = 1)
        val second = QueuedMessage("Second waiting History words", createdAt = 2, outcome = OFFLINE_OUTCOME)
        val words = "Keep this new History message too"
        val initial = listOf(first, second)
        val path = "/api/sessions/${scope.session}"
        fun historyReads() = fixture.requests.count { it.string("path") == path && it.string("method") == "GET" }
        compose.runOnIdle {
            fixture.holdHistoryFor = scope.session
            fixture.storageUnavailableOnResume = scope.session
            fixture.client.closeNative()
            showSavedQueue(vm, scope, initial)
        }
        var send: Job? = null
        val heldReads: Int
        try {
            await { fixture.historyReadHeld.count == 0L }
            heldReads = historyReads()
            if (deleted) fixture.deleteOnHermes(scope.session)
            fixture.historyRefusalCode = readFailure
            if (sendBeforeProof) {
                compose.onNodeWithTag("message-input").performTextReplacement(words)
                send = compose.runOnIdle { vm.send() }
            }
            if (replaceAdmission) {
                val admission = app.auth.read(scope.origin).signInAdmission
                runBlocking { app.auth.persist(app.auth.read(scope.origin)) }
                assertNotSame(admission, app.auth.read(scope.origin).signInAdmission)
            }
        } finally { fixture.releaseHeldHistory.countDown() }
        send?.let { runBlocking { kotlinx.coroutines.withTimeout(20_000) { it.join() } } }
        fun savedRows() = runBlocking { Draft.decodeStored(checkNotNull(app.cache.read(scope, "draft"))).queued }
        if (replaceAdmission || !deleted) {
            if (!replaceAdmission) await { vm.chat.value.queued.any { it.text == words } }
            val saved = savedRows()
            assertEquals(initial, saved.take(2))
            assertEquals(if (replaceAdmission) emptyList() else listOf(words), saved.drop(2).map { it.text })
            assertTrue(fixture.requests.none { it.string("method") == "prompt.submit" })
            return@withFixture
        }
        if (!sendBeforeProof) {
            await { vm.chat.value.status == "Chat unavailable · draft kept" }
            assertTrue("A confirmed History deletion clears the visible transcript", vm.chat.value.messages.isEmpty())
            assertNull("The deleted transcript cannot be restored from disk", runBlocking { app.cache.read(scope, "session") })
            assertEquals(listOf(first.id, second.id), savedRows().map { it.id })
            assertTrue(savedRows().all { it.notSent() && it.outcome == CHAT_GONE_OUTCOME })
            assertFalse(vm.ui.value.showSessions)
            compose.onNodeWithTag("message-input").performTextReplacement(words)
            compose.onNodeWithTag("message-send").assertIsEnabled().performClick()
        }
        await { vm.ui.value.showSessions && vm.chat.value.queued.size == 3 }
        val saved = savedRows()
        assertEquals(initial.map { it.id }, saved.take(2).map { it.id })
        assertEquals(initial.map { it.text } + words, saved.map { it.text })
        assertTrue(saved.all { it.notSent() && it.outcome == CHAT_GONE_OUTCOME })
        assertTrue(vm.chat.value.queued.all { it.notSent() })
        assertEquals("Watcher and Send share one History lookup", heldReads, historyReads())
        assertTrue(fixture.requests.none { it.string("method") == "prompt.submit" })
        assertNull(runBlocking { app.cache.read(scope, "pending") })
    }

    private fun historyChatResumeRefused(deleted: Boolean, resumeNotFound: Boolean = false) = withFixture(canonical = true) { vm, fixture ->
        compose.onNodeWithTag("navigation-toggle").performClick()
        compose.onNodeWithTag("history-row:chat-b").performClick()
        await { vm.chat.value.sessionId == "chat-b" && vm.chat.value.projectionReady }
        runBlocking { kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) { vm.awaitSelection() } }
        compose.runOnIdle {
            val watch = BeaconViewModel::class.java.getDeclaredField("sessionWatch").apply { isAccessible = true }
            (watch.get(vm) as? Job)?.cancel()
            fixture.client.closeNative()
            if (deleted) fixture.deleteOnHermes("chat-b")
            if (!resumeNotFound) fixture.storageUnavailableOnResume = "chat-b"
        }
        compose.onNodeWithTag("message-input").performTextReplacement("Keep the History draft")
        compose.onNodeWithTag("message-send").assertIsEnabled().performClick()
        if (resumeNotFound) {
            await { vm.chat.value.queued.any { it.notSent() && it.text == "Keep the History draft" } }
            val kept = vm.chat.value.queued.single { it.notSent() && it.text == "Keep the History draft" }
            if (vm.ui.value.showSessions) compose.runOnIdle { vm.toggleSessions(false) }
            compose.onNodeWithTag("queue-retry:${kept.id}").assertIsDisplayed().performClick()
            await { fixture.requests.any { it.string("method") == "prompt.submit" } }
            val sent = fixture.requests.single { it.string("method") == "prompt.submit" }.getJSONObject("params")
            assertEquals("Keep the History draft", sent.string("text"))
            assertNotEquals("chat-b", sent.string("session_id"))
            assertEquals(vm.chat.value.sessionId, sent.string("session_id"))
            return@withFixture
        }
        if (!deleted) {
            await { vm.chat.value.queued.any { it.notSent() && it.text == "Keep the History draft" } }
            assertEquals("chat-b", vm.chat.value.sessionId)
            await { noticeLog.any { it.contains("Couldn't send the message.") } }
            assertTrue(fixture.requests.none { it.string("method") in setOf("session.create", "prompt.submit") })
            return@withFixture
        }
        await { vm.ui.value.showSessions && vm.chat.value.status == "Chat unavailable · draft kept" }
        assertTrue(fixture.requests.any { it.string("method") == "session.resume" && it.getJSONObject("params").string("session_id") == "chat-b" })
        assertTrue(fixture.requests.none { it.string("method") == "prompt.submit" })
        val refused = vm.chat.value.queued.single { it.text == "Keep the History draft" }
        assertTrue(refused.notSent())
        assertEquals(CHAT_GONE_OUTCOME, refused.outcome)
        assertTrue(runBlocking { app.cache.read(fixture.scope.session("chat-b"), "draft") }.orEmpty().contains(refused.id))
        compose.onNodeWithTag("navigation-new-chat").performClick()
        await { vm.chat.value.sessionId.startsWith("new-") && vm.chat.value.projectionReady }
        compose.onNodeWithTag("message-input").performTextReplacement("Send in the new History chat")
        compose.onNodeWithTag("message-send").assertIsEnabled().performClick()
        await { fixture.requests.count { it.string("method") == "prompt.submit" } == 1 }
        assertEquals("Send in the new History chat", fixture.requests.single { it.string("method") == "prompt.submit" }.getJSONObject("params").string("text"))
    }

    @Test fun scheduleEditUsesOnlyEditableFieldsAndPreservesFailedDraft() = withFixture { vm, fixture ->
        compose.runOnIdle { vm.tab("Tasks") }
        await { vm.data.value["crons"] != null }
        compose.onNodeWithText("Morning summary").assertExists()
        capture("tasks")
        scheduleAction("task-a", "edit")
        await { vm.form.value != null }
        fixture.cronFailure = "Choose a single interval or a cron expression for this schedule."
        compose.runOnIdle { vm.formValue("name", "A revised summary"); vm.formValue("_schedule_mode", "Custom schedule"); vm.formValue("schedule", "every hour to two hours") }
        compose.onNodeWithText("Save").assertIsDisplayed().performClick()
        await { vm.submittingForm.value.isBlank() }
        assertNotNull("Validation must retain the editor", vm.form.value)
        assertEquals("A revised summary", vm.form.value!!.values["name"])
        assertTrue(vm.form.value!!.error.isNotBlank())
        capture("schedule-validation")
        fixture.cronFailure = null
        compose.runOnIdle { vm.formValue("schedule", "0 10-22/2 * * *") }
        compose.onNodeWithText("Save").assertIsDisplayed().performClick()
        await { vm.form.value == null }
        assertEquals("A revised summary", fixture.jobs.getValue("task-a").string("name"))
        val payload = fixture.requests.last { it.string("method") == "PUT" }.getJSONObject("body").getJSONObject("updates")
        assertFalse(payload.has("id")); assertFalse(payload.has("next_run_at")); assertFalse(payload.has("last_status"))
        receipts += "Production task form keeps validation draft; native update excludes immutable/runtime fields."
        capture("schedule-saved")
        scheduleAction("task-a", "edit")
        await { vm.form.value != null }
        compose.runOnIdle { vm.formValue("name", "An unsaved draft"); vm.dismissForm() }
        scheduleAction("task-a", "edit")
        await { vm.form.value?.values?.get("name") == "An unsaved draft" }
        compose.onNodeWithContentDescription("Discard draft").performClick()
        compose.onNodeWithText("Discard", useUnmergedTree = true).performClick()
        await { vm.form.value == null }
        assertNull(runBlocking { app.cache.read(fixture.scope, "schedule-form:/api/crons/update:task-a") })
        assertEquals("A revised summary", fixture.jobs.getValue("task-a").string("name"))
        receipts += "Closing keeps a scoped draft; explicit discard clears it without changing the saved task."
        capture("schedule-draft-discarded")
    }

    @Test fun settingsAndMenusExposeHonestState() = withFixture { vm, fixture ->
        compose.runOnIdle { vm.tab("More"); vm.more("") }
        await { vm.data.value["navigation-profiles"]?.rows("profiles")?.isNotEmpty() == true }
        fun summary(route: String, text: String, substring: Boolean = false) =
            compose.onNode(hasText(text, substring = substring) and hasAnyAncestor(hasTestTag("settings-row:$route")), useUnmergedTree = true)
        // The overview reports only local state it actually holds; the Beacon left menu is still the way into navigation.
        compose.onNodeWithTag("settings-overview").assertIsDisplayed()
        compose.onNodeWithTag("navigation-toggle").assertIsDisplayed()
        compose.onNode(hasText("default", substring = true) and hasAnyAncestor(hasTestTag("settings-connection")), useUnmergedTree = true).assertExists()
        compose.onNode(hasText("Connected") and hasAnyAncestor(hasTestTag("settings-connection")), useUnmergedTree = true).assertExists()
        summary("Settings", "Enter sends · Thinking shown").assertExists()
        summary("Profiles", "default", substring = true).assertExists()
        summary("Appearance", settingsThemeLabels.getValue(vm.preferences.value.theme), substring = true).assertExists()
        val voiceStore = VoiceKeyStore(app)
        val localProvider = voiceStore.settings().provider
        val localProviderLabel = when (localProvider) {
            "gemini" -> "Gemini Live"
            "grok" -> "Grok"
            "openai" -> "OpenAI Realtime"
            else -> error("Unsupported phone voice provider")
        }
        val localKeyStatus = if (voiceStore.maskedKey(localProvider) != null) "Key saved" else "Add key"
        await { compose.onAllNodes(hasText(localProviderLabel) and hasAnyAncestor(hasTestTag("settings-row:Beacon")), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
        await { compose.onAllNodes(hasText(localKeyStatus) and hasAnyAncestor(hasTestTag("settings-row:Beacon")), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
        val keepConnectedEnabled = dev.hermes.android.push.KeepConnectedService.isEnabled(app)
        val keepConnectedSummary = if (keepConnectedEnabled) "Keep connected is on" else "Keep connected is off"
        val keepConnectedStatus = if (keepConnectedEnabled) "Keep connected is on" else "Keep connected is off"
        await { compose.onAllNodes(hasText(keepConnectedSummary) and hasAnyAncestor(hasTestTag("settings-row:Notifications")), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
        capture("settings")
        compose.runOnIdle { vm.load("voice-settings", "/api/plugins/beacon/mobile/voice-settings") }
        await { vm.data.value["voice-settings"]?.has("providers") == true }
        // Loading server voice capabilities must leave the phone-local provider and key summary unchanged.
        summary("Beacon", localProviderLabel).assertExists()
        summary("Beacon", localKeyStatus).assertExists()
        // A real preference write moves its summary, the row opens the page that holds the saved value, and Back returns to the overview.
        compose.runOnIdle { vm.nativePreferences(json("send_key" to "ctrl_enter", "show_thinking" to false)) }
        await { vm.data.value["profile-settings"]?.let { it.string("send_key") == "ctrl_enter" && !it.optBoolean("show_thinking", true) } == true }
        await { compose.onAllNodes(hasText("Enter adds a line · Thinking hidden") and hasAnyAncestor(hasTestTag("settings-row:Settings")), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
        capture("settings-summaries-updated")
        compose.onNodeWithTag("settings-row:Settings").performScrollTo().performClick()
        await { vm.ui.value.tab == "More" && vm.ui.value.morePage == "Settings" }
        compose.onNodeWithText("Enter key").assertExists()
        compose.onNodeWithTag("choice-option:Send shortcut:ctrl_enter").assertIsSelected().assertTextContains("New line")
        compose.onNodeWithTag("choice-option:Send shortcut:enter").assertIsNotSelected()
        compose.onNode(hasText("Show thinking") and isToggleable()).performScrollTo().assertIsOff()
        compose.onNode(hasText("Format your messages") and isToggleable()).performScrollTo().assertIsOn()
        compose.onNodeWithTag("choice-option:Send shortcut:ctrl_enter").performScrollTo()
        capture("settings-detail-saved")
        compose.onNodeWithContentDescription("Back").performClick()
        await { vm.ui.value.tab == "More" && vm.ui.value.morePage.isBlank() }
        summary("Settings", "Enter adds a line · Thinking hidden").assertExists()
        compose.onNodeWithTag("navigation-toggle").performClick()
        compose.onNodeWithTag("navigation-menu").assertIsDisplayed()
        capture("settings-navigation-open")
        compose.onNodeWithTag("navigation-menu").performTouchInput { swipeLeft() }
        await { !vm.ui.value.showSessions }
        // Restore the fixture's own values, so the page captures below keep showing the defaults.
        compose.runOnIdle { vm.nativePreferences(json("send_key" to "enter", "show_thinking" to true)) }
        await { vm.data.value["profile-settings"]?.let { it.string("send_key") == "enter" && it.optBoolean("show_thinking", false) } == true }
        summary("Settings", "Enter sends · Thinking shown").assertExists()
        receipts += "Settings overview summarizes local state, including the phone-selected voice provider and key presence; loading server voice capabilities leaves that summary unchanged; native chat preference writes update their row, the row opens the saved page, Back returns to the overview, and the left navigation still opens and closes."
        compose.runOnIdle { vm.more("Settings") }
        compose.onNodeWithText("Unavailable in native Hermes").assertDoesNotExist()
        capture("chat-preferences")
        compose.runOnIdle { vm.more("Notifications") }
        assertFalse("The preview build does not configure Firebase push", app.firebaseConfigured)
        compose.onNodeWithText(keepConnectedStatus).assertIsDisplayed()
        compose.onNodeWithText(if (keepConnectedEnabled) "Even when Beacon is closed" else "Turn it on to get calls and alerts while Beacon is closed.").assertIsDisplayed()
        compose.onNodeWithText("Notifications for this profile").assertDoesNotExist()
        compose.onNodeWithText("Send a test notification").assertDoesNotExist()
        compose.onNodeWithText("Proactive calls").assertDoesNotExist()
        val notifications = app.getSystemService(android.app.NotificationManager::class.java)
        listOf("hermes-messages-v2", "hermes-tasks-v2", "hermes-approvals", "hermes-updates-v2").forEach { assertNotNull("Advertised notification category exists: $it", notifications.getNotificationChannel(it)) }
        // The quiet first version of the update category is gone; its replacement pops up (UpdatePolicyTest pins the importance it is made with).
        assertNull(notifications.getNotificationChannel("hermes-updates"))
        assertTrue(fixture.requests.none { it.string("path") == "/api/mobile/proactive" })
        receipts += "Local chat preferences are reachable; Keep connected state leads Notifications, Firebase-only controls stay hidden in this build, and no proactive calls are scheduled."
        capture("notification-categories")
    }

    @Test fun callControlsExposeStateWithoutStartingMedia() {
        check(args.getString("native_ui_probe") == "1")
        prepareWindow()
        var call by mutableStateOf(CallState(active = true, state = "listening", routes = listOf(AudioRoute("speaker", "Speaker")), route = "speaker"))
        var ended = false
        compose.setContent { BeaconTheme(dark = args.getString("native_ui_theme") != "light") {
            LiveCallSurface(call, CallUiActions(mute = { call = call.copy(muted = !call.muted) }, camera = {}, flip = {}, allowBubble = {}, end = { ended = true }, route = {}, screen = {}), false, Modifier.fillMaxSize(), onConversation = {}) { Box(it) }
        } }
        compose.onNodeWithTag("beacon-mute").assertIsDisplayed().performClick()
        assertTrue(call.muted)
        compose.onNodeWithTag("beacon-mute").assertContentDescriptionEquals("Unmute")
        receipts += "Actual call control toggles synthetic mute; no sensor, service or provider."
        capture("call-muted")
        compose.runOnIdle { call=call.copy(state="connecting",held=true) }
        compose.onNodeWithTag("beacon-camera").assertIsNotEnabled()
        compose.onNodeWithTag("beacon-share-screen").assertIsNotEnabled()
        compose.runOnIdle { call=call.copy(state="listening", held=false, cameraStopPending=true) }
        compose.onNodeWithTag("beacon-share-screen").assertIsNotEnabled()
        compose.onNodeWithTag("beacon-camera").assertIsEnabled()
        compose.runOnIdle { call=call.copy(cameraStopPending=false,screenStopPending=true) }
        compose.onNodeWithTag("beacon-share-screen").assertIsEnabled()
        compose.onNodeWithTag("beacon-hang-up").performClick(); assertTrue(ended)
    }
    @Test fun fileDraftNeverOverwritesNewerFileAndDiscardCannotResurrect() = withFixture { vm, fixture ->
        compose.runOnIdle { vm.navigate("Files") }
        await { compose.onAllNodesWithText("notes.md").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("research").assertExists()
        compose.onNodeWithText("Folder").assertDoesNotExist()
        compose.onNodeWithText("28 B").assertExists()
        compose.onNodeWithText("notes.md").performClick()
        await { vm.editor.value.path == "C:/synthetic-workspace/notes.md" && !vm.editor.value.loading }
        compose.runOnIdle { vm.closeEditor() }
        await { vm.editor.value.path.isBlank() }
        fixture.fileText = "First newer file"
        compose.onNodeWithText("notes.md").performClick()
        await { !vm.editor.value.loading && vm.editor.value.text.text == fixture.fileText }
        assertFalse(vm.editor.value.dirty)
        compose.onNode(hasSetTextAction() and hasText("First newer file")).performTextReplacement("My local draft")
        compose.runOnIdle { vm.closeEditor() }
        await { vm.editor.value.path.isBlank() }
        val cached = runBlocking { app.cache.read(fixture.scope, "editor:C:/synthetic-workspace/notes.md") }!!
        assertEquals("First newer file", JSONObject(cached).getString("base"))
        fixture.fileText = "Second newer file"
        compose.onNodeWithText("notes.md").performClick()
        await { !vm.editor.value.loading && vm.editor.value.reviewRequired }
        assertEquals("My local draft", vm.editor.value.text.text)
        assertEquals("First newer file", vm.editor.value.serverText)
        compose.onNodeWithText("Save").assertIsNotEnabled()
        compose.onNodeWithText("Review changes").performClick()
        compose.onNodeWithText("Your draft").assertExists()
        compose.onNodeWithText("Use my draft").performClick()
        assertEquals("Second newer file", vm.editor.value.serverText)
        compose.onNodeWithText("Save", useUnmergedTree = true).performClick()
        await { fixture.fileWrites == 1 && !vm.editor.value.saving }
        assertEquals("My local draft", fixture.fileText)
        compose.onNode(hasSetTextAction() and hasText("My local draft")).performTextReplacement("Discard this immediate edit")
        compose.runOnIdle { vm.discardEditor() }
        await { !vm.editor.value.dirty }
        runBlocking { kotlinx.coroutines.delay(350) }
        assertNull(runBlocking { app.cache.read(fixture.scope, "editor:C:/synthetic-workspace/notes.md") })
        assertEquals("My local draft", vm.editor.value.text.text)
        assertEquals(1, fixture.fileWrites)
        receipts += "Clean files refresh; dirty drafts retain their base; explicit review precedes save; discard cancels old checkpoints."
        capture("file-draft-reviewed")
    }

    @Test fun heldSettingsDraftCannotPaintAfterReplacementSignIn() = withFixture { vm, fixture ->
        val owner = fixture.scope
        val active = checkNotNull(vm.client)
        val draft = json("version" to 1, "scope" to owner.key, "memory" to json(
            "target" to "memory", "draft" to "Synthetic held settings note", "base" to "Previous note",
            "revision" to "a".repeat(64), "enabled" to true, "limit" to 1000, "provider" to "native", "providerReady" to true))
        val lock = app.cache.javaClass.getDeclaredField("lock").apply { isAccessible = true }.get(app.cache) as kotlinx.coroutines.sync.Mutex
        val lockOwner = Any()
        runBlocking {
            app.cache.write(owner, "phone-editors", draft.toString(), protected = true)
            lock.lock(lockOwner)
        }
        try {
            val restoring = compose.runOnIdle {
                vm.viewModelScope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { vm.restorePhoneSettings(active) }
            }
            runBlocking { app.auth.persist(app.auth.read(owner.origin)) }
            lock.unlock(lockOwner)
            runBlocking { withTimeout(10_000) { restoring.join() } }
            assertTrue("The retired client does not publish a settings draft", vm.phoneSettings.memory.value.draft.isBlank())
        } finally {
            if (lock.holdsLock(lockOwner)) lock.unlock(lockOwner)
        }
    }

    @Test fun heldAgentPhoneStatusCannotReplaceTheSavedCardAfterSignInChanges() = heldAgentPhoneStatusAcrossReplacement(bearerSignIn = false)
    @Test fun heldAgentPhoneBearerStatusCannotReplaceTheSavedCardAfterSignInChanges() = heldAgentPhoneStatusAcrossReplacement(bearerSignIn = true)

    private fun heldAgentPhoneStatusAcrossReplacement(bearerSignIn: Boolean) = withFixture { vm, fixture ->
        val owner = fixture.scope
        if (bearerSignIn) {
            val bearer = dev.hermes.android.data.NativeBearerRecord("fixture-status-access", "fixture-status-refresh", 4_000_000_000L,
                owner.origin, owner.owner, owner.profile, owner.nativeProvider)
            runBlocking { app.auth.persist(app.auth.read(owner.origin).copy(bearer = bearer)) }
        }
        val auth = app.auth.read(owner.origin)
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val profile = vm.preferences.value.assistantProfile
        val key = agentPhoneCacheKey(profile)
        val cached = json("phone" to "off", "installed" to false)
        val source = dev.hermes.android.data.BeaconClient(auth, app.auth, fixture, persistContext = false) { builder ->
            builder.addInterceptor { chain ->
                val request = chain.request()
                if (request.url.encodedPath != dev.hermes.android.data.AGENT_PHONE_PATH) return@addInterceptor chain.proceed(request)
                entered.countDown()
                check(release.await(8, java.util.concurrent.TimeUnit.SECONDS))
                okhttp3.Response.Builder().request(request).protocol(okhttp3.Protocol.HTTP_1_1).code(200).message("Fixture")
                    .body("""{"phone":"on","installed":false}""".toResponseBody()).build()
            }
            fixture.configureHttp(builder)
        }
        val scoped = source.forAuthorizedProfile(profile)
        try {
            compose.runOnIdle {
                field(vm, "client", source)
                vm.storeData(key, cached)
            }
            val permit = scoped.signInPermit()
            val current: () -> Boolean = { vm.client === source && permit {} }
            val keep = BeaconViewModel::class.java.declaredMethods.single { it.name == "keepScreen" }
            val onStatus: (JSONObject) -> Unit = { body ->
                val args = mutableListOf<Any>(owner, key, body)
                if (keep.parameterCount == 4) args.add(current)
                keep.invoke(vm, *args.toTypedArray())
            }
            val constructor = dev.hermes.android.ui.AgentPhoneController::class.java.declaredConstructors.single { !it.isSynthetic }
            val args = mutableListOf<Any?>(dev.hermes.android.data.AgentPhoneApi(dev.hermes.android.data.ClientAgentPhoneEndpoint(scoped)),
                vm.viewModelScope, null, cached, onStatus, System::currentTimeMillis)
            if (constructor.parameterCount >= 7) args.add(current)
            if (constructor.parameterCount >= 8) args.add({ NativePairing.capture(scoped.scope) })
            val controller = constructor.newInstance(*args.toTypedArray()) as dev.hermes.android.ui.AgentPhoneController
            runBlocking {
                withTimeout(12_000) {
                    val read = async(kotlinx.coroutines.Dispatchers.Main) { runCatching { controller.refresh() } }
                    assertTrue(kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                        entered.await(8, java.util.concurrent.TimeUnit.SECONDS)
                    })
                    app.auth.persist(auth)
                    release.countDown()
                    read.await().getOrThrow()
                }
            }
            assertEquals("The saved phone card belongs to the replacement's current screen", "off", vm.data.value[key]?.string("phone"))
        } finally {
            release.countDown()
            scoped.closeNative()
            source.closeNative()
        }
    }

    @Test fun viewerCallPreparesAgainRatherThanUsingARetiredConversation() = withFixture(canonical = true) { _, fixture ->
        val owner = fixture.scope
        val callsBefore = app.calls.state.value
        fun viewerClient() = dev.hermes.android.data.BeaconClient(app.auth.read(owner.origin), app.auth, fixture, persistContext = false) { builder ->
            builder.addInterceptor { chain ->
                val request = chain.request()
                val id = request.url.encodedPath.removePrefix("/api/sessions/")
                // The viewer's only creates in this fixture are hidden. Expose that flag in their stock History reads.
                if (request.method == "GET" && request.url.encodedPath == "/api/sessions/$id" && id.startsWith("new-"))
                    fixture.sessions[id]?.getJSONObject("info")?.put("hidden", true)
                chain.proceed(request)
            }
            fixture.configureHttp(builder)
        }
        val first = viewerClient()
        val old = runBlocking { withTimeout(12_000) { app.calls.prepareFreshConversation(first) } }
        val second = runBlocking {
            app.auth.persist(first.auth)
            app.preferences.edit { it[stringPreferencesKey("origin")] = owner.origin }
            viewerClient()
        }
        assertNotSame(first.capturedSignInAdmission(), second.capturedSignInAdmission())
        val store = ViewModelStore()
        try {
            // Exercise preparation and the tap, and refuse the call before any media or grant.
            app.calls.update { it.copy(audioStopPending = true) }
            val viewer = compose.runOnIdle {
                val view = ViewModelProvider(store, viewModelFactory { initializer {
                    dev.hermes.android.agentphone.AgentPhoneViewModel(app, SavedStateHandle(mapOf(
                        dev.hermes.android.agentphone.AgentPhoneActivity.EXTRA_CONTROL to true)))
                } })[dev.hermes.android.agentphone.AgentPhoneViewModel::class.java]
                view.session.dispose()
                val model = view.javaClass
                model.getDeclaredField("signedIn").apply { isAccessible = true }.set(view, second)
                model.getDeclaredField("freshConversation").apply { isAccessible = true }.set(view, old)
                // Base builds hold the same prepared binding with no issuing-admission field.
                model.declaredFields.find { it.name == "freshConversationAdmission" }?.apply { isAccessible = true }
                    ?.set(view, first.capturedSignInAdmission())
                view.call()
                view
            }
            await { !viewer.callStarting }
            val used = viewer.javaClass.getDeclaredField("usedConversation").apply { isAccessible = true }.get(viewer)
                as? dev.hermes.android.data.NativeSessionBinding
            assertTrue("The next tap must prepare a different chat under the current sign-in", used != null && used.storedSessionId != old.storedSessionId)
            assertEquals(2, fixture.requests.count { it.string("method") == "session.create" })
            assertFalse(app.calls.state.value.active)
        } finally {
            compose.runOnIdle { store.clear() }
            app.calls.update { callsBefore }
            first.closeNative()
            second.closeNative()
        }
    }

    @Test fun settingsSearchUsesVisibleNamesAndDirtyNotesRecoverFromEncryptedCache() = withFixture { vm, fixture ->
        compose.runOnIdle { vm.navigate("Settings") }
        compose.onNodeWithText("Search settings").performTextInput("Chat display")
        compose.onNodeWithTag("settings-row:Chat").assertExists()
        compose.onNode(hasSetTextAction() and hasText("Chat display")).performTextReplacement("Tools & MCP")
        androidx.test.espresso.Espresso.closeSoftKeyboard()
        compose.onNodeWithTag("settings-row:Tools & MCP").performClick()
        await { vm.ui.value.morePage == "category:Tools & MCP" }
        capture("settings-category-search")
        compose.onNodeWithText("MCP servers",ignoreCase=true).assertIsDisplayed()
        compose.runOnIdle { vm.navigate("Memory") }
        await { vm.phoneSettings.memory.value.documents.size == 2 && !vm.phoneSettings.memory.value.loading }
        val base = vm.phoneSettings.memory.value.documents.first { it.target == "memory" }
        clickText("Edit agent notes")
        compose.onNode(hasSetTextAction() and hasText(base.content)).performTextReplacement("Retained local notes draft")
        runBlocking { kotlinx.coroutines.withTimeout(5000) {
            while (app.cache.read(fixture.scope, "phone-editors") == null) kotlinx.coroutines.delay(20)
        } }
        val savedDraft = JSONObject(runBlocking { app.cache.read(fixture.scope, "phone-editors") }!!)
        val recreatedStore = ViewModelStore()
        try {
            lateinit var recreated: BeaconViewModel
            compose.runOnUiThread { recreated=ViewModelProvider(recreatedStore,viewModelFactory { initializer { BeaconViewModel(app,SavedStateHandle()) } })[BeaconViewModel::class.java];field(recreated,"client",fixture.client) }
            runBlocking { kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) { recreated.restorePhoneSettings(fixture.client) } }
            assertEquals("Retained local notes draft", recreated.phoneSettings.memory.value.draft)
            assertEquals(base.content, recreated.phoneSettings.memory.value.documents.single().content)
            assertEquals(base.revision, recreated.phoneSettings.memory.value.documents.single().revision)
            assertTrue(fixture.requests.none { it.string("method") != "GET" && it.string("path").contains("memory/documents") })
        } finally { compose.runOnUiThread { recreatedStore.clear() } }
        androidx.test.espresso.Espresso.closeSoftKeyboard()
        clickText("Cancel edit")
        clickDiscardChanges()
        await { vm.phoneSettings.memory.value.editing.isBlank() }
        runBlocking { kotlinx.coroutines.withTimeout(5000) {
            while (app.cache.read(fixture.scope, "phone-editors") != null) kotlinx.coroutines.delay(20)
        } }
        receipts += "Visible settings/category search works; encrypted notes draft restores its original revision without writing the server; explicit discard clears it."
        capture("settings-draft-recovery")
    }

    @Test fun settingsBackOfflineRoutesAndInstallGuardHaveRealOutcomes() = withFixture { vm, fixture ->
        compose.runOnIdle { vm.navigate("Settings") }
        androidx.test.espresso.Espresso.pressBack()
        await { vm.ui.value.tab == "Chat" }
        compose.runOnIdle { vm.navigate("Files") }
        await { compose.onAllNodesWithText("notes.md").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("notes.md").performClick()
        await { vm.editor.value.path.isNotBlank() && !vm.editor.value.loading }
        compose.onNodeWithContentDescription("Back").performClick()
        await { vm.editor.value.path.isBlank() }
        compose.onNodeWithText("notes.md").assertExists()
        compose.runOnIdle { field(vm, "client", null); flow<AppState>(vm,"_ui").value=vm.ui.value.copy(connected=false,loading=false) }
        assertTrue(app.packageName.endsWith(".debug"))
        val voiceStore = VoiceKeyStore(app)
        val provider = voiceStore.settings().provider
        val previousKey = voiceStore.key(provider)
        voiceStore.removeKey(provider)
        try {
            compose.runOnIdle { vm.more("Beacon") }
            // Without a key the page offers "Add key"; the key page opens from there.
            compose.onNodeWithTag("voice-add-key").performClick()
            compose.onNodeWithTag("voice-provider-key").performTextInput("not-a-real-provider-key")
            compose.onNodeWithText("Test key").assertIsEnabled()
            compose.runOnIdle { vm.more("App updates") }
            compose.onNodeWithText("Preview build").assertIsDisplayed()
            compose.onNodeWithText("Installed manually").assertIsDisplayed()
            compose.onNodeWithText("Check for updates").assertDoesNotExist()
            compose.onNodeWithText("Reconnect to Hermes").assertDoesNotExist()
        } finally { previousKey?.let { voiceStore.saveKey(provider, it) } ?: voiceStore.removeKey(provider) }
        for (page in listOf("Skills", "Memory", "Bots", "Files", "Cron", "Projects", "Kanban")) {
            compose.runOnIdle { vm.navigate(page) }
            compose.onNodeWithText("Reconnect to Hermes").assertIsDisplayed()
            compose.onAllNodesWithText("Reconnect").fetchSemanticsNodes().also { assertTrue(it.isNotEmpty()) }
        }
        compose.runOnIdle { field(vm,"client",fixture.client) }
        receipts += "Settings Back returns to chat; file Back closes the editor; seven offline destinations explain reconnect."
    }

    @Test fun readAloudStopsAndSystemDictationCancelsWithoutSending() = withFixture { vm, _ ->
        org.junit.Assume.assumeTrue(args.getString("beaconNoHostAudio")=="1")
        val automation=InstrumentationRegistry.getInstrumentation().uiAutomation
        val audio=app.getSystemService(android.media.AudioManager::class.java)
        try {
            val reply = vm.chat.value.messages.last { it.role == "assistant" && it.text.isNotBlank() }
            compose.onNodeWithTag("message-bubble:${reply.id}").performScrollTo().performTouchInput { longClick() }
            compose.onNodeWithTag("message-read-aloud:${reply.id}").performClick()
            await { vm.readingAloud.value && audio.activePlaybackConfigurations.isNotEmpty() }
            compose.onNodeWithTag("message-bubble:${reply.id}").performScrollTo().performTouchInput { longClick() }
            compose.onNodeWithTag("message-read-aloud:${reply.id}").performClick()
            await { !vm.readingAloud.value && audio.activePlaybackConfigurations.isEmpty() }
            val draft=vm.composer.value.text
            compose.onNodeWithTag("composer-dictate").performClick()
            val end=android.os.SystemClock.elapsedRealtime()+10_000
            while(automation.rootInActiveWindow?.packageName?.toString()==app.packageName && android.os.SystemClock.elapsedRealtime()<end) Thread.sleep(50)
            val speechPackage=automation.rootInActiveWindow?.packageName?.toString().orEmpty()
            assertTrue("System speech UI must open",speechPackage.isNotBlank() && speechPackage!=app.packageName)
            android.os.ParcelFileDescriptor.AutoCloseInputStream(automation.executeShellCommand("input keyevent 4")).use { it.readBytes() }
            await { automation.rootInActiveWindow?.packageName?.toString()==app.packageName }
            assertEquals(draft,vm.composer.value.text)
            await { audio.activeRecordingConfigurations.isEmpty() }
            receipts += "Read-aloud button starts real Android playback and Stop ends it. Android dictation opens, cancellation returns unchanged draft and no recorder remains. Spoken recognition quality is not tested."
            capture("dictation-cancelled")
        } finally { compose.runOnIdle { vm.stopReadAloud() } }
    }

    @Test fun structuredSourceChoiceSurvivesIncomingText() {
        var source by mutableStateOf("{\n\"answer\":1\n}")
        compose.setContent { BeaconTheme(dark=true) {
            CompositionLocalProvider(LocalBeaconSettings provides json("structured_code_default_view" to "on")) { CodeBlock("json",source) }
        } }
        await { compose.onAllNodesWithContentDescription("Source").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithContentDescription("Source").performClick()
        compose.onNodeWithContentDescription("Tree").assertExists()
        compose.runOnIdle { source="{\n\"answer\":2,\n\"status\":\"streaming\"\n}" }
        compose.onNodeWithContentDescription("Tree").assertExists()
        compose.onNodeWithContentDescription("Source").assertDoesNotExist()
        receipts += "Manual Source mode survives changing streamed JSON; automatic Tree mode waits for valid parsing."
    }

    // G3F: the final G3 runs found "Open Beacon to finish answering Beacon." over the approval buttons of test 276, from the first frame of its screen. A call test earlier in the
    // same process had left that line on the call state, which outlives every screen; each chat that opened afterwards showed it again, for about ten seconds, over the card.
    @Test fun aCallLineAnEarlierCallLeftIsGoneBeforeTheChatOpensAndNeverComesOverIt() = withFixture { vm, _ ->
        val before = app.calls.state.value
        val line = "Open Beacon to finish answering Beacon."
        CallLine.lifetimeForTest(1_500)
        try {
            // Left while another screen is open, as a call refused in the background leaves it.
            compose.runOnIdle { vm.tab("More") }
            await { vm.ui.value.tab == "More" }
            compose.runOnIdle { app.calls.update { CallState(error = line) } }
            await { app.calls.state.value.error.isBlank() }
            compose.runOnIdle { vm.tab("Chat") }
            await { vm.ui.value.tab == "Chat" && compose.onAllNodesWithTag("conversation-transcript").fetchSemanticsNodes().isNotEmpty() }
            compose.waitForIdle(); Thread.sleep(300); compose.waitForIdle()
            assertEquals("The line of a call that is over is not shown over the chat", "", vm.ui.value.notice)
            assertEquals("", vm.ui.value.error)
            assertTrue(compose.onAllNodesWithText(line).fetchSemanticsNodes().isEmpty())
        } finally { CallLine.lifetimeForTest(null); compose.runOnIdle { app.calls.update { before }; vm.clearMessage() } }
        receipts += "A line a call leaves behind fades with its ring window and does not come over a chat opened later."
    }

    @Test fun aCallLineIsShownOnceAndDoesNotReturnWhenTheChatIsOpenedAgain() = withFixture { vm, _ ->
        val before = app.calls.state.value
        // Its own words: the controller remembers which line was shown, and another case may have shown a real one.
        val line = "A call line that is shown once"
        try {
            // The fixture opens on a settings page: the chat has to be on screen for it to show the line.
            compose.runOnIdle { vm.tab("Chat") }
            await { vm.ui.value.tab == "Chat" && compose.onAllNodesWithTag("conversation-transcript").fetchSemanticsNodes().isNotEmpty() }
            compose.runOnIdle { app.calls.update { CallState(error = line) } }
            await { vm.ui.value.notice == line }
            compose.runOnIdle { vm.clearMessage() }
            // Another screen and back: the chat is composed again with nothing remembered by the old screen.
            compose.runOnIdle { vm.tab("More") }
            await { vm.ui.value.tab == "More" }
            compose.runOnIdle { vm.tab("Chat") }
            await { vm.ui.value.tab == "Chat" && compose.onAllNodesWithTag("conversation-transcript").fetchSemanticsNodes().isNotEmpty() }
            compose.waitForIdle(); Thread.sleep(300); compose.waitForIdle()
            assertEquals("A line the owner already saw is not shown again", "", vm.ui.value.notice)
        } finally { compose.runOnIdle { app.calls.update { before }; vm.clearMessage() } }
        receipts += "A call's line is shown once; going to another screen and back does not show it again."
    }

    @Test fun aNoticeNeverCoversTheApprovalButtonsAndTheTapStillReachesThem() = withFixture { vm, fixture ->
        fun approval(id: String) = json("request_id" to "queue-$id", "command" to "Synthetic $id", "choices" to JSONArray().put("once").put("deny"))
        val subscriptionsBeforeSend = fixture.streamSubscriptions.get()
        compose.runOnIdle { vm.composer(TextFieldValue("Ask for a permission")); vm.send() }
        await { fixture.requests.any { it.string("method") == "prompt.submit" } && fixture.streamSubscriptions.get() > subscriptionsBeforeSend }
        fixture.emitNativeServerRequest("approval", "wire-only", approval("only"))
        await { vm.chat.value.approval?.string("approval_id") == "queue-only" }
        await { compose.onAllNodesWithText("Synthetic only").fetchSemanticsNodes().isNotEmpty() }
        val notice = "Open Beacon to finish answering Beacon."
        compose.runOnIdle { vm.notice(notice) }
        await { compose.onAllNodesWithText(notice).fetchSemanticsNodes().isNotEmpty() }
        compose.waitForIdle()
        // The card's buttons have to stay clear of the notice, as the call controls do; the list moves up for it (a frame or two), so this is waited for.
        fun apart(): Boolean {
            val feedback = compose.onNodeWithTag("native-feedback").fetchSemanticsNode().boundsInRoot
            return listOf("Allow once", "Deny").all { label ->
                val button = compose.onNodeWithText(label).fetchSemanticsNode().boundsInRoot
                button.bottom <= feedback.top || button.top >= feedback.bottom
            }
        }
        try { await { apart() } }
        catch (error: Throwable) {
            val feedback = compose.onNodeWithTag("native-feedback").fetchSemanticsNode().boundsInRoot
            val buttons = listOf("Allow once", "Deny").map { it to compose.onNodeWithText(it).fetchSemanticsNode().boundsInRoot }
            throw AssertionError("The notice covers the approval buttons: notice=$feedback buttons=$buttons", error)
        }
        // The tap that found the bug: a finger on the button, by its place on the screen, while the notice is up.
        // The notice made room, which moved the card: it takes no tap until its buttons have stood still (PromptSettle), so the tap waits for that. The coordinate tap stays the check
        // that found the stale call line (round 24); the semantic click is a second check beside it: the button offers a click action while the notice is up.
        CardMoveProbe.waitToSettle(compose, "Allow once")
        compose.onNodeWithText("Allow once").assertHasClickAction()
        compose.onNodeWithText("Allow once").performScrollTo().performClick()
        await { fixture.nativeServerResponses.size == 1 }
        assertEquals("wire-only", fixture.nativeServerResponses.last().getString("id"))
        assertEquals("once", fixture.nativeServerResponses.last().getJSONObject("result").getString("choice"))
        receipts += "A notice above the composer never covers the approval card's buttons, and a tap on Allow once reaches the card while it is up."
    }

    @Test fun aCaseStartsWithoutTheCachedChatsAnEarlierCaseLeftOnAnIdTheFixtureReuses() = withFixture { _, fixture ->
        // #292: #275 renamed branch-1 to "Renamed branch" and the app cached that session; the next case's branch-1 opened with it.
        val stale = fixture.scope.session("branch-1")
        runBlocking { app.cache.write(stale, "session", json("session_id" to "branch-1", "title" to "Renamed branch").toString()) }
        assertNotNull("The leftover is written", runBlocking { app.cache.read(stale, "session") })
        dropReusedChatCaches(listOf(fixture.scope), fixture)
        assertNull("A branch the fixture makes starts without an earlier case's cached title", runBlocking { app.cache.read(stale, "session") })
        receipts += "The fixture clears cached sessions on the branch ids it reuses, not only on new-chat ids."
    }

    @Test fun callFeedbackDoesNotCoverControlsAndHangupRemainsTappable() = withFixture { vm, fixture ->
        val before=app.calls.state.value
        try {
            compose.runOnIdle { app.calls.update { CallState(active=true,state="listening",callId="synthetic-feedback",conversationScope=fixture.scope.session("chat-a")) };vm.notice("A previous action finished. This feedback must not block your call controls.") }
            await { compose.onAllNodesWithText("A previous action finished. This feedback must not block your call controls.").fetchSemanticsNodes().isNotEmpty() }
            compose.waitForIdle()
            val feedback=compose.onNodeWithTag("native-feedback").fetchSemanticsNode().boundsInRoot
            for(tag in listOf("beacon-camera","beacon-hang-up","beacon-share-screen")) {
                val control=compose.onNodeWithTag(tag).fetchSemanticsNode().boundsInRoot
                assertTrue("Feedback overlaps $tag",control.bottom<=feedback.top || control.top>=feedback.bottom)
            }
            capture("call-feedback-clear-controls")
            compose.runOnIdle {
                vm.tab("More"); vm.more("Bots")
                @Suppress("UNCHECKED_CAST")
                val botState = dev.hermes.android.data.NativeBotModeController::class.java.getDeclaredField("mutable").apply { isAccessible=true }.get(vm.botMode) as MutableStateFlow<dev.hermes.android.data.NativeBotModeState>
                botState.value = dev.hermes.android.data.NativeBotModeState(activeBot=dev.hermes.android.data.BotModeBot("default","Beacon",""),sessionId="chat-a")
            }
            compose.onNodeWithContentDescription("Show navigation").assertIsDisplayed()
            compose.onNodeWithContentDescription("Back to bots").assertDoesNotExist()
            compose.onNodeWithText("Open call").assertDoesNotExist()
            compose.onAllNodesWithTag("beacon-hang-up").assertCountEquals(1)
            compose.onNodeWithTag("beacon-hang-up").performClick()
            await { !app.calls.state.value.active }
            receipts += "Feedback reserves actual call space; camera, sharing and hangup targets are unobscured, and tapping Hang up reaches the controller."
        } finally { compose.runOnIdle { app.calls.update { before };vm.clearMessage() } }
    }

    @Test fun disconnectedSettingsAndProjectPickerExplainHowToRecover() = withFixture { vm, _ ->
        compose.runOnIdle { field(vm, "client", null); vm.more("Memory") }
        compose.onNodeWithText("Reconnect to Hermes").assertIsDisplayed()
        // 8a344aec: Memory is a page under Settings, so its header has Back, not the navigation button.
        compose.onNodeWithContentDescription("Back").assertIsDisplayed()
        compose.onNodeWithText("Reconnect").assertIsEnabled()
        compose.runOnIdle { vm.more("Connection") }
        assertEquals("Connection", vm.ui.value.morePage)
        compose.runOnIdle { vm.loadNativeProjects(); vm.load("navigation-profiles", "/api/profiles") }
        await { vm.data.value["native-projects"]?.has("_error") == true && vm.data.value["navigation-profiles"]?.has("_error") == true }
        assertFalse(vm.data.value.getValue("native-projects").optBoolean("_loading"))
        receipts += "Disconnected settings and project/profile reads expose recovery instead of an endless loading indicator."
    }

    @Test fun settingsReturnToEntryAndChatMenuHasOnePlaceForEachAction() = withFixture { vm, _ ->
        compose.runOnIdle { vm.composer(TextFieldValue("Keep this draft")) }
        compose.onNodeWithContentDescription("Chat actions").performClick()
        compose.onNodeWithText("Profiles", useUnmergedTree = true).assertDoesNotExist()
        compose.onNodeWithText("Spaces", useUnmergedTree = true).assertDoesNotExist()
        compose.onNodeWithText("Attachments, queue & status", useUnmergedTree = true).assertDoesNotExist()
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("conversation-project-remove").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("conversation-project-move").assertExists()
        compose.onNodeWithText("Chat preferences", useUnmergedTree = true).performScrollTo().performClick()
        compose.onNodeWithContentDescription("Back").performClick()
        await { vm.ui.value.tab == "Chat" }
        assertEquals("Keep this draft", vm.composer.value.text)
        assertEquals("chat-a", vm.chat.value.sessionId)
        compose.runOnIdle { vm.navigate("Files"); vm.navigate("Settings"); vm.more("Appearance") }
        compose.onNodeWithContentDescription("Back").performClick()
        await { vm.ui.value.tab == "More" && vm.ui.value.morePage.isBlank() }
        androidx.test.espresso.Espresso.pressBack()
        await { vm.ui.value.tab == "Spaces" }
        compose.runOnIdle { vm.more("Connection") }
        androidx.test.espresso.Espresso.pressBack()
        await { vm.ui.value.tab == "Spaces" }
        receipts += "Chat preferences returns to the original chat/draft; nested Settings returns to its origin; redundant profile/attachment/space menu entries are absent."
        capture("settings-origin-return")
    }

    @Test fun sharedSpaceNameEditUsesExistingRoomAndRetainsDraft() = withFixture { vm, fixture ->
        compose.runOnIdle { vm.navigate("Bots") }
        await { vm.ui.value.botModeEnabled && vm.botMode.state.value.spaces.isNotEmpty() }
        compose.runOnIdle { vm.openBotSpace("fixture-room") }
        await { vm.botMode.state.value.selectedSpace == "fixture-room" && !vm.botMode.state.value.loading }
        compose.runOnIdle { vm.botMode.draft("Unsent team note") }
        compose.onNodeWithContentDescription("Shared-space actions").performClick()
        compose.onNodeWithText("Edit shared space").performClick()
        compose.onNodeWithTag("shared-space-name").performTextReplacement("Research group")
        compose.onNodeWithText("Save").performClick()
        await { fixture.roomName == "Research group" && !vm.botMode.state.value.loading }
        assertEquals("Unsent team note", vm.botMode.state.value.draft)
        assertEquals("fixture-room", vm.botMode.state.value.selectedSpace)
        assertEquals(1, fixture.requests.count { it.string("path").endsWith("/space/fixture-room/rename") })
        assertFalse(fixture.requests.any { it.string("method") == "POST" && it.string("path").endsWith("/bot-mode/space") })
        receipts += "Shared-space rename updates the existing room and sidebar title, with original draft and history identity retained."
        capture("shared-space-renamed")
    }

    @Test fun relayChatExtrasQuoteCommandsAndConversationId() = withFixture { vm, fixture ->
        val message = vm.chat.value.messages.last { it.role == "assistant" && it.text.isNotBlank() }
        compose.onNodeWithTag("message-bubble:${message.id}").performScrollTo().performTouchInput { longClick() }
        // 969b84c5: Quote sits under the menu's More (MessageMenuUiTest.copyQuoteAndSelectActOnThePressedMessage).
        compose.onNodeWithTag("message-actions-more:${message.id}").performScrollTo().performClick()
        compose.onNodeWithTag("message-quote:${message.id}", useUnmergedTree = true).performScrollTo().performClick()
        await { vm.composer.value.text.startsWith("> " + dev.hermes.android.ui.quoteExcerpt(message.text).take(12)) && vm.composer.value.text.endsWith("\n\n") }

        compose.runOnIdle { vm.composer(TextFieldValue("")) }
        compose.onNodeWithContentDescription("Chat actions").performClick()
        compose.onNodeWithTag("conversation-more").performScrollTo().performClick()
        compose.onNodeWithText("Copy conversation ID").performScrollTo().performClick()
        compose.runOnIdle {
            val clip = (app.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager).primaryClip
            assertEquals("chat-a", clip?.getItemAt(0)?.text?.toString())
        }

        compose.onNodeWithTag("composer-attach").performClick()
        compose.onNodeWithTag("attach-camera").assertExists()
        // R6C OWNER-5 removed these duplicate entries; paste uses the field menu and commands use '/'.
        compose.onNodeWithTag("attach-paste-image").assertDoesNotExist()
        compose.onNodeWithTag("attach-commands").assertDoesNotExist()
        androidx.test.espresso.Espresso.pressBack()
        compose.onNodeWithTag("message-input").performClick().performTextInput("/")
        await { vm.composer.value.text == "/" }
        compose.onNodeWithTag("slash-suggestions").assertIsDisplayed()
        receipts += "Quote in reply, Copy conversation ID and Camera remain reachable; commands use '/' and image paste uses the field menu."
    }

    @Test fun bubblesSitOnTheirSideGroupedWithATimeAndTickAndNoNameLabels() = withFixture { vm, _ ->
        val now = System.currentTimeMillis()
        val chatId = vm.chat.value.sessionId
        val messages = listOf(
            Message("tg-old", "user", "From two days ago", sessionId = chatId, recordedAt = now - 2 * 24 * 60 * 60 * 1000L),
            Message("tg-u1", "user", "Short question", sessionId = chatId, recordedAt = now),
            Message("tg-a1", "assistant", "First part.", sessionId = chatId, recordedAt = now),
            Message("tg-a2", "assistant", "Second part.", sessionId = chatId, recordedAt = now),
            Message("tg-long", "assistant", "A **long** answer " + "with many words ".repeat(60), sessionId = chatId, recordedAt = now),
            Message("tg-post", "user", "[Cron delivery: Cyber news]\nTop story: patch Tuesday.", sessionId = chatId, recordedAt = now, displayKind = "cron_delivery"),
        )
        compose.runOnIdle { flow<ChatState>(vm, "_chat").value = vm.chat.value.copy(messages = messages) }
        val transcript = compose.onNodeWithTag("conversation-transcript")
        await { compose.onAllNodesWithTag("message-bubble:tg-post").fetchSemanticsNodes().isNotEmpty() }
        fun bounds(id: String) = compose.onNodeWithTag("message-bubble:$id").getUnclippedBoundsInRoot()
        val layer = compose.onNodeWithTag("transcript-layer").getUnclippedBoundsInRoot()

        // The transcript follows the newest message until the owner drags it, so reveal older bubbles with a real swipe.
        repeat(8) {
            if (compose.onAllNodesWithTag("message-bubble:tg-a2").fetchSemanticsNodes().isNotEmpty() && compose.onAllNodesWithTag("message-bubble:tg-u1").fetchSemanticsNodes().isNotEmpty()) return@repeat
            transcript.performTouchInput { swipeDown() }
            compose.waitForIdle()
        }
        val own = bounds("tg-u1"); val first = bounds("tg-a1"); val second = bounds("tg-a2")
        assertTrue("Own messages sit on the right", layer.right - own.right < 24.dp)
        assertTrue("The assistant's sit on the left", first.left - layer.left < 24.dp)
        assertEquals("One sender's bubbles are tight", 3f, (second.top - first.bottom).value, 1f)
        assertEquals("Groups sit further apart", 10f, (first.top - own.bottom).value, 1f)
        val limit = minOf((layer.right - layer.left).value * .8f, 560f)
        assertTrue("A short plain message shrinks to its words", (own.right - own.left).value < limit / 2)
        // No name above a message; the time sits inside the bubble and only the owner's own message carries the sent tick.
        compose.onAllNodes(hasText("You") and hasAnyAncestor(hasTestTag("conversation-transcript"))).assertCountEquals(0)
        compose.onAllNodes(hasText(dev.hermes.android.data.currentAssistantName) and hasAnyAncestor(hasTestTag("conversation-transcript"))).assertCountEquals(0)
        compose.onNodeWithTag("message-time:tg-u1", useUnmergedTree = true).assertIsDisplayed()
        // tg-u1 has a reply after it, so its two ticks are blue; no assistant message carries a tick.
        compose.onNode(hasTestTag("send-tick:answered") and hasAnyAncestor(hasTestTag("message-row:tg-u1")), useUnmergedTree = true).assertExists()
        listOf("pending", "delivered", "answered").forEach { compose.onAllNodes(hasTestTag("send-tick:$it") and hasAnyAncestor(hasTestTag("message-row:tg-a1")), useUnmergedTree = true).assertCountEquals(0) }
        // TalkBack gets each action by name.
        compose.onNodeWithTag("message-bubble:tg-a1").assert(SemanticsMatcher.keyIsDefined(androidx.compose.ui.semantics.SemanticsActions.CustomActions))
        // The day between messages is a centred chip.
        compose.onNode(hasText("Today") and hasAnyAncestor(hasTestTag("date-chip"))).assertExists()
        assertTrue(compose.onAllNodes(hasTestTag("date-chip")).fetchSemanticsNodes().isNotEmpty())

        transcript.performScrollToNode(hasTestTag("message-bubble:tg-long"))
        val long = bounds("tg-long")
        assertTrue("A wide bubble stops near 80% of the width, never past 560dp", (long.right - long.left).value <= limit + 1f)
        // A scheduled result filed in the thread is a post: on the assistant's side, headed by its job, without Hermes' label or a tick.
        transcript.performScrollToNode(hasTestTag("message-bubble:tg-post"))
        compose.onNode(hasText("Cyber news") and hasAnyAncestor(hasTestTag("channel-post:tg-post"))).assertExists()
        compose.onNode(inConversation(hasText("Top story: patch Tuesday.", substring = true))).assertExists()
        compose.onAllNodesWithText("[Cron delivery", substring = true).assertCountEquals(0)
        assertTrue("A post sits on the assistant's side", bounds("tg-post").left - layer.left < 24.dp)
        listOf("pending", "delivered", "answered").forEach { compose.onAllNodes(hasTestTag("send-tick:$it") and hasAnyAncestor(hasTestTag("message-row:tg-post")), useUnmergedTree = true).assertCountEquals(0) }
        receipts += "Bubbles: own on the right, the assistant's on the left, grouped 3dp apart and groups 10dp apart; no name labels, the time and sent tick inside the bubble, date chips between days, width capped at 80% or 560dp."
        capture("telegram-bubbles")
    }

    @Test fun theSlashButtonOpensTheCommandListFromAnEmptyComposer() = withFixture { vm, fixture ->
        compose.runOnIdle { vm.composer(TextFieldValue("")) }
        compose.onNodeWithTag("composer-commands").assertIsDisplayed().assertWidthIsAtLeast(48.dp).assertHeightIsAtLeast(48.dp).performClick()
        await { vm.composer.value.text == "/" }
        await { vm.data.value["slash:catalog"] != null }
        compose.onNodeWithTag("slash-suggestions").assertIsDisplayed()
        compose.onNodeWithText("/help", substring = true).assertExists()
        // The button gives way to the text; the list filters as the command is typed and stays above the field.
        compose.onNodeWithTag("composer-commands").assertDoesNotExist()
        compose.onNodeWithTag("message-input").performTextInput("he")
        await { vm.composer.value.text == "/he" }
        compose.onNodeWithText("/help", substring = true).assertExists()
        // Both boxes are measured at one settled layout: the list shrinks as the command is filtered, so two reads a frame apart can straddle the change.
        compose.waitForIdle()
        val suggestions = compose.onNodeWithTag("slash-suggestions").getUnclippedBoundsInRoot()
        val input = compose.onNodeWithTag("message-input").getUnclippedBoundsInRoot()
        assertTrue("The list sits above the field: list ${suggestions.top}..${suggestions.bottom}, field ${input.top}..${input.bottom}", suggestions.bottom <= input.top)
        assertEquals("Opening the list creates nothing", 0, fixture.requests.count { it.string("method") == "session.create" })
        compose.runOnIdle { vm.composer(TextFieldValue("")) }
        compose.onNodeWithTag("composer-commands").assertIsDisplayed()
        receipts += "The slash button starts the command list from an empty composer; the list filters as you type and the button returns when the draft is empty."
        capture("telegram-slash-button")
    }

    @Test fun theHeaderNamesWhatTheAssistantIsDoingAndItsTitleOpensTheChatMenu() = withFixture { vm, _ ->
        compose.runOnIdle { flow<ChatState>(vm, "_chat").value = vm.chat.value.copy(streamId = "runtime-chat-a", liveText = "") }
        compose.onNodeWithTag("chat-header-subtitle", useUnmergedTree = true).assertTextEquals("thinking…")
        compose.runOnIdle { flow<ChatState>(vm, "_chat").value = vm.chat.value.copy(streamId = "runtime-chat-a", liveText = "Working on it") }
        compose.onNodeWithTag("chat-header-subtitle", useUnmergedTree = true).assertTextEquals("typing…")
        compose.runOnIdle { flow<ChatState>(vm, "_chat").value = vm.chat.value.copy(streamId = "", liveText = "") }
        compose.onNodeWithTag("chat-header-title").assertHeightIsAtLeast(48.dp).performClick()
        compose.onNodeWithTag("conversation-actions-menu").assertIsDisplayed()
        androidx.test.espresso.Espresso.pressBack()
        receipts += "The header shows an avatar, thinking or typing while a turn streams, and its title opens the chat menu."
    }

    @Test fun aNewThreadAsksForANameWithAnOptionalEmojiStoredAsTheHermesTitle() = withFixture { vm, fixture ->
        compose.runOnIdle { vm.toggleSessions(true) }
        compose.onNodeWithTag("navigation-new-thread").performScrollTo().performClick()
        val emoji = threadEmojis.first()
        compose.onNodeWithTag("new-thread-emoji:$emoji").assertWidthIsAtLeast(48.dp).assertHeightIsAtLeast(48.dp).performClick()
        compose.onNodeWithTag("new-thread-name").performTextInput("Cyber news")
        compose.onNodeWithTag("new-thread-start").performClick()
        await { fixture.requests.any { it.string("method") == "session.create" && it.getJSONObject("params").string("source") == "android_thread" } }
        assertEquals("The emoji is only the start of the Hermes title", "$emoji Cyber news", fixture.requests.last { it.string("method") == "session.create" }.getJSONObject("params").string("title"))
        await { vm.chat.value.sessionId.isNotBlank() && vm.chat.value.title == "$emoji Cyber news" }
        // Saved in Hermes at once, so a scheduled post can land before the first message (live 26 Oct: an empty thread refused posts).
        val threadId = vm.chat.value.sessionId
        await { fixture.requests.any { it.string("path") == "/api/plugins/beacon/mobile/sessions/$threadId/reserve" } }
        // The emoji is the avatar, so the header text is the name alone.
        compose.onNode(hasText("Cyber news") and hasAnyAncestor(hasTestTag("chat-header-title")), useUnmergedTree = true).assertExists()
        receipts += "New thread takes a name and an optional emoji; both become the Hermes title and the thread's avatar and header show them."
    }

    @Test fun theBeaconChatIsAPresenceCardAboveHistoryAndOpensItsTab() = withFixture { vm, _ ->
        compose.runOnIdle { vm.toggleSessions(true) }
        await { vm.ui.value.sessions.any { sessionRowId(it) == "chat-b" } && !vm.ui.value.historyLoading }
        val name = vm.preferences.value.assistantName
        val card = compose.onNodeWithTag("history-beacon-row").performScrollTo()
        card.assertHeightIsAtLeast(72.dp).assert(hasContentDescription(name, substring = true))
            .assert(SemanticsMatcher.expectValue(androidx.compose.ui.semantics.SemanticsProperties.Role, androidx.compose.ui.semantics.Role.Button))
        // The assistant's name and one status line: no time, and no pin.
        card.assertTextContains(name).assert(SemanticsMatcher("a name and a status line") { (it.config.getOrNull(androidx.compose.ui.semantics.SemanticsProperties.Text)?.size ?: 0) == 2 })
        compose.onAllNodes(hasContentDescription("Pinned") and hasAnyAncestor(hasTestTag("history-beacon-row")), useUnmergedTree = true).assertCountEquals(0)
        // Above the History header and its filters, not a row among the chats.
        val bounds = card.getUnclippedBoundsInRoot()
        assertTrue("The card sits above the History header", bounds.bottom <= compose.onNodeWithTag("history-search-toggle").getUnclippedBoundsInRoot().top)
        assertTrue("The card sits above the filters", bounds.bottom <= compose.onNodeWithTag("history-view-all").getUnclippedBoundsInRoot().top)
        // Telegram rows: a title, then one line with what Hermes knows of the chat.
        compose.onNodeWithTag("history-row:chat-b").assert(SemanticsMatcher("a title and a preview line") { (it.config.getOrNull(androidx.compose.ui.semantics.SemanticsProperties.Text)?.size ?: 0) >= 2 })
        card.performClick()
        await { vm.ui.value.tab == "Beacon" }
        receipts += "The Beacon chat is a presence card above History with the assistant's name and a status line, no pin or time, and opens the Beacon tab."
    }

    @Test fun theBeaconCardAndHeaderSayWhenTheAssistantIsWorking() = withFixture { vm, _ ->
        assertEquals(BeaconPresence.OnCall, beaconPresence(onCall = true, working = true))
        assertEquals(BeaconPresence.Working, beaconPresence(onCall = false, working = true))
        assertEquals(BeaconPresence.Idle, beaconPresence(onCall = false, working = false))
        compose.runOnIdle { vm.tab("Beacon") }
        await { vm.ui.value.tab == "Beacon" && !vm.ui.value.beaconOpening && vm.chat.value.projectionReady }
        compose.runOnIdle { vm.toggleSessions(true) }
        // History learns the Beacon conversation's id, which is how the card tells its stream from another chat's.
        await { vm.chat.value.sessionId.isNotBlank() && vm.ui.value.assistantSessionId == vm.chat.value.sessionId }
        compose.onNodeWithTag("beacon-header-status", useUnmergedTree = true).assertDoesNotExist()
        // The card and the header take "streaming" from a flow of the chat (BeaconPresenceCard: map, distinctUntilChanged, collectAsState), so they follow a change of the chat a moment later, off the compose clock:
        // each assertion below waits for its node to show the change first, and is the same assertion.
        compose.runOnIdle { flow<ChatState>(vm, "_chat").value = vm.chat.value.copy(streamId = "runtime-beacon", liveText = "") }
        await { compose.onAllNodesWithTag("beacon-header-status", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("beacon-header-status", useUnmergedTree = true).assertTextEquals("Working…")
        await { compose.onAllNodes(hasText("Working…") and hasAnyAncestor(hasTestTag("history-beacon-row")), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("history-beacon-row").performScrollTo().assertTextContains("Working…")
        compose.runOnIdle { flow<ChatState>(vm, "_chat").value = vm.chat.value.copy(streamId = "", liveText = "") }
        await { compose.onAllNodesWithTag("beacon-header-status", useUnmergedTree = true).fetchSemanticsNodes().isEmpty() }
        compose.onNodeWithTag("beacon-header-status", useUnmergedTree = true).assertDoesNotExist()
        compose.onNode(hasText("Working…") and hasAnyAncestor(hasTestTag("history-beacon-row")), useUnmergedTree = true).assertDoesNotExist()
        receipts += "The Beacon card and the Beacon chat header both say Working… while the assistant's chat streams, and return to the last message or tagline when it stops."
    }

    /**
     * The card names the assistant's conversation from assistantSessionId, which a history read copies from the saved handle when the read starts. A read that ran before the conversation
     * existed leaves it blank, and the drawer's own read is skipped while the last one is fresh, so the card (and its "Working…") did not know its conversation until some later read.
     */
    @Test fun theBeaconCardKnowsItsConversationAsSoonAsItExists() = withFixture { vm, _ ->
        val read = compose.runOnIdle { vm.refreshSessions() }
        runBlocking { read.join() }
        assertEquals("", vm.ui.value.assistantSessionId)
        compose.runOnIdle { vm.tab("Beacon") }
        await { vm.ui.value.tab == "Beacon" && !vm.ui.value.beaconOpening && vm.chat.value.projectionReady }
        compose.runOnIdle { vm.toggleSessions(true) }
        await { vm.chat.value.sessionId.isNotBlank() && vm.ui.value.assistantSessionId == vm.chat.value.sessionId }
    }

    @Test fun aNewChatOffersStarterPromptsThatFillTheComposer() = withFixture { vm, fixture ->
        compose.runOnIdle { vm.newChat() }
        // Root, 13 Nov 2026 (slop list, finding 1): a new chat has no generic chips ("What can you do?", "Plan my day"); the composer stays the person's own.
        compose.waitUntil(10_000) { compose.onAllNodesWithTag("message-input").fetchSemanticsNodes().isNotEmpty() }
        compose.waitForIdle()
        compose.onAllNodesWithTag("starter-prompts").assertCountEquals(0)
        for (chip in listOf("What can you do?", "Plan my day", "Explain something simply")) compose.onAllNodesWithText(chip).assertCountEquals(0)
        compose.onAllNodesWithText("Where shall we begin?").assertCountEquals(0)
        // UX re-check of F9, NEW-P1-2: Hermes has no display name for this profile, so the empty chat is titled with the assistant's name, never "default".
        await { compose.onAllNodes(isHeading() and hasText("Beacon"), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
        compose.onAllNodes(isHeading() and hasText("default"), useUnmergedTree = true).assertCountEquals(0)
        assertEquals("", vm.composer.value.text)
        receipts += "A new chat shows no starter chips and no chatbot hero; the composer stays empty."
    }

    @Test fun historyRowsHaveALongPressMenuForAnyConversation() = withFixture { vm, fixture ->
        compose.runOnIdle { vm.toggleSessions(true) }
        await { vm.ui.value.sessions.any { sessionRowId(it) == "chat-b" } }
        fun menu() {
            compose.onNodeWithTag("history-row:chat-b").performScrollTo().performTouchInput { longClick() }
            compose.waitUntil(5_000) { compose.onAllNodesWithTag("history-row-menu").fetchSemanticsNodes().isNotEmpty() }
        }
        menu()
        // Project membership loads for the long-pressed chat, not only the open one (the fixture files it under Travel).
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("conversation-project-remove").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("conversation-project-remove").assertTextContains("Remove from Travel")
        compose.onNodeWithTag("conversation-pin").performClick()
        await { fixture.sessions.getValue("chat-b").getJSONObject("info").optBoolean("pinned") }
        assertTrue("Pinning is Hermes' own revision-checked PATCH", fixture.requests.any { it.string("method") == "PATCH" && it.string("path") == "/api/sessions/chat-b" && it.getJSONObject("body").getBoolean("pinned") })
        assertTrue(fixture.requests.none { it.string("path") == "/api/plugins/beacon/sessions/pin" })
        await { vm.ui.value.sessions.single { sessionRowId(it) == "chat-b" }.optBoolean("pinned") }

        menu()
        compose.onNodeWithText("Unpin").assertExists()
        compose.onNodeWithText("Rename").performClick()
        compose.onNodeWithTag("conversation-rename-field").performTextReplacement("Renamed from history")
        fixture.holdNextSessionList.set(true)
        try {
            compose.onNodeWithText("Save").performClick()
            assertTrue(fixture.sessionListCaptured.await(5, java.util.concurrent.TimeUnit.SECONDS))
            await { vm.ui.value.sessions.single { sessionRowId(it) == "chat-b" }.string("title") == "Renamed from history" }
            compose.onNodeWithTag("history-row:chat-b").assertTextContains("Renamed from history")
        } finally { fixture.releaseSessionList.countDown() }
        await { fixture.sessions.getValue("chat-b").getJSONObject("info").string("title") == "Renamed from history" }
        assertEquals("Acting on another conversation leaves the open chat in place", "chat-a", vm.chat.value.sessionId)

        menu()
        compose.onNodeWithTag("conversation-delete").performClick()
        compose.onNodeWithTag("conversation-delete-confirm").performClick()
        await { !fixture.sessions.containsKey("chat-b") }
        assertEquals("chat-a", vm.chat.value.sessionId)
        receipts += "Every history row has a long-press menu: pin, rename, project, archive and delete act on that conversation without opening it."
    }

    @Test fun theChatMenuRemovesTheChatFromItsProjectAndAddsItToAnother() = withFixture { vm, fixture ->
        fixture.projects["p_research"] = json("id" to "p_research", "name" to "Research", "archived" to false, "primary_path" to "C:/synthetic-workspace/research",
            "folders" to org.json.JSONArray().put(json("path" to "C:/synthetic-workspace/research", "label" to "research", "is_primary" to true)))
        fun menuShows(tag: String) {
            compose.onNodeWithContentDescription("Chat actions").performClick()
            compose.waitUntil(5_000) { compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }
        }
        fun headerShows(project: String) = compose.onAllNodes(hasTestTag("chat-header-project") and hasText(project, substring = true), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        // The fixture files chat-a under Travel by its folder, and the header says so.
        await { headerShows("Travel") }
        menuShows("conversation-project-remove")
        compose.onNodeWithTag("conversation-project-open").assertTextContains("Open Travel")
        compose.onNodeWithTag("conversation-project-remove").performScrollTo().assertTextContains("Remove from Travel").performClick()
        await { fixture.sessions.getValue("chat-a").getJSONObject("info").string("cwd") == "C:/synthetic-home" }
        await { vm.data.value["project-of:chat-a"]?.let { it.has("project") && it.optJSONObject("project") == null } == true }
        // The header follows without a refresh: a chat in no project shows nothing.
        await { compose.onAllNodesWithTag("chat-header-project", useUnmergedTree = true).fetchSemanticsNodes().isEmpty() }

        menuShows("conversation-project-add")
        compose.onNodeWithTag("conversation-project-add").performScrollTo().performClick()
        compose.onNodeWithText("Add to project").assertExists()
        // A project with one folder takes the chat at once.
        compose.onNodeWithText("Research", useUnmergedTree = true).performClick()
        await { fixture.sessions.getValue("chat-a").getJSONObject("info").string("cwd") == "C:/synthetic-workspace/research" }
        await { vm.data.value["project-of:chat-a"]?.optJSONObject("project")?.string("id") == "p_research" }
        await { headerShows("Research") }
        menuShows("conversation-project-remove")
        compose.onNodeWithTag("conversation-project-remove").assertTextContains("Remove from Research")
        receipts += "The chat menu removes a chat from its project and adds it to another, from Hermes's own filing, and the chat header follows each change."
    }

    @Test fun aRefusedProjectMoveRestoresThePreviousProjectAndShowsAShortError() = withFixture { vm, fixture ->
        val destination = "C:/synthetic-workspace/research"
        fixture.projects["p_research"] = json("id" to "p_research", "name" to "Research", "primary_path" to destination,
            "folders" to org.json.JSONArray().put(json("path" to destination, "is_primary" to true)))
        fun headerShows(project: String) = compose.onAllNodes(hasTestTag("chat-header-project") and hasText(project, substring = true),
            useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        await { headerShows("Travel") }
        compose.onNodeWithContentDescription("Chat actions").performClick()
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("conversation-project-move").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("conversation-project-move").performScrollTo().performClick()
        fixture.refuseNextProjectMove.set(true)
        try {
            compose.onNodeWithText("Research").performClick()
            assertTrue(fixture.projectMoveCaptured.await(5, java.util.concurrent.TimeUnit.SECONDS))
            await { headerShows("Research") }
            assertEquals("C:/synthetic-workspace", fixture.sessions.getValue("chat-a").getJSONObject("info").string("cwd"))
            capture("project-move-pending")
        } finally { fixture.releaseProjectMove.countDown() }
        await { headerShows("Travel") && vm.ui.value.error.isNotBlank() }
        assertEquals("Couldn't save. Try again.", vm.ui.value.error)
        capture("project-move-refused")
    }

    @Test fun theProjectPickerOffersNewAndNamesTheCurrentProject() = withFixture { vm, _ ->
        val arabic = args.getString("native_ui_language") == "ar"
        val newProject = if (arabic) "مشروع جديد" else "New project"
        val currentProject = if (arabic) "المشروع الحالي" else "Current project"
        val chatActions = if (arabic) "إجراءات المحادثة" else "Chat actions"
        compose.onNodeWithContentDescription(chatActions).performClick()
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("conversation-project-move").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("conversation-project-move").performScrollTo().performClick()
        await { compose.onAllNodesWithText(currentProject).fetchSemanticsNodes().isNotEmpty() }
        compose.onNode(hasText(newProject) and hasAnyAncestor(isDialog())).assertHasClickAction().assertIsDisplayed()
        compose.onNode(hasText(currentProject) and hasAnyAncestor(isDialog())).assertHasClickAction()
        assertEquals("p_project_a", vm.data.value["project-of:chat-a"]?.optJSONObject("project")?.string("id"))
        capture("project-picker-available")
    }

    @Test fun aChatReadsItsProjectAgainAfterItsFirstSendButNotOnEveryOpen() = withFixture { vm, fixture ->
        // Every fixture chat shares one folder, so a chat's own reads are told apart by its answer's load time.
        fun loadedAt() = vm.data.value["project-of:chat-a"]?.optLong("_cached_at") ?: 0L
        await { vm.data.value["project-of:chat-a"]?.has("project") == true && loadedAt() > 0 }
        compose.waitForIdle()
        val first = loadedAt()
        // Opening a saved chat again uses the answer it has.
        compose.runOnIdle { vm.selectSession("chat-b") }
        await { vm.chat.value.sessionId == "chat-b" && vm.chat.value.projectionReady }
        compose.runOnIdle { vm.selectSession("chat-a") }
        await { vm.chat.value.sessionId == "chat-a" && vm.chat.value.projectionReady }
        Thread.sleep(1_000); compose.waitForIdle()
        assertEquals("A saved chat is not read again on every open", first, loadedAt())
        // A new chat's answer is read again once its first message is in.
        compose.runOnIdle { vm.newChat() }
        await { vm.chat.value.sessionId.startsWith("new-") && vm.chat.value.projectionReady && !vm.ui.value.newChatOpening }
        val fresh = vm.chat.value.sessionId
        compose.waitForIdle()
        val beforeSend = fixture.requests.count { it.string("method") == "projects.for_cwd" }
        compose.runOnIdle { fixture.persistTerminalMessages = true; vm.composer(TextFieldValue("Hello")); vm.send() }
        await { vm.chat.value.sessionId == fresh && vm.chat.value.messages.isNotEmpty() }
        await { fixture.requests.count { it.string("method") == "projects.for_cwd" } == beforeSend + 1 }
        Thread.sleep(500); compose.waitForIdle()
        assertEquals("One read after the first send, not one per update", beforeSend + 1, fixture.requests.count { it.string("method") == "projects.for_cwd" })
        receipts += "A saved chat keeps its project answer when reopened; a new chat reads its project once after its first message."
    }

    @Test fun aProjectThatCouldNotBeReadOffersAnotherTry() = withFixture { vm, fixture ->
        await { vm.data.value["project-of:chat-a"]?.has("project") == true }
        // A failed refresh keeps a known answer on screen (memory and the phone's cache); the retry is for a chat whose project was never read.
        compose.runOnIdle { vm.screens.invalidate(fixture.scope, "/api/projects/for-session"); vm.storeData("project-of:chat-a", JSONObject()) }
        fixture.projectLookupFailure = true
        compose.runOnIdle { vm.loadConversationProject("chat-a") }
        await { vm.data.value["project-of:chat-a"]?.has("_error") == true }
        compose.onNodeWithContentDescription("Chat actions").performClick()
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("conversation-project-retry").fetchSemanticsNodes().isNotEmpty() }
        fixture.projectLookupFailure = false
        compose.onNodeWithTag("conversation-project-retry").performScrollTo().performClick()
        // The answer comes back, so the item becomes the chat's own project actions.
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("conversation-project-remove").fetchSemanticsNodes().isNotEmpty() }
        receipts += "A project read that failed offers Try again in the chat menu, and a retry brings the project actions back."
    }

    @Test fun theChatHeaderShowsItsProjectAndTheMenuOpensThatProject() = withFixture { vm, _ ->
        // The fixture files chat-a under Travel by its folder.
        await { compose.onAllNodes(hasTestTag("chat-header-project") and hasText("Travel", substring = true), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
        // Thinking and typing take the line over from the project.
        compose.runOnIdle { flow<ChatState>(vm, "_chat").value = vm.chat.value.copy(streamId = "runtime-chat-a", liveText = "") }
        compose.onNodeWithTag("chat-header-project", useUnmergedTree = true).assertDoesNotExist()
        compose.onNodeWithTag("chat-header-subtitle", useUnmergedTree = true).assertTextEquals("thinking…")
        compose.runOnIdle { flow<ChatState>(vm, "_chat").value = vm.chat.value.copy(streamId = "", liveText = "") }
        await { compose.onAllNodesWithTag("chat-header-project", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithContentDescription("Chat actions").performClick()
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("conversation-project-open").fetchSemanticsNodes().isNotEmpty() }
        // The chat menu is height-capped, so the item is scrolled into view before the tap.
        compose.onNodeWithTag("conversation-project-open").performScrollTo().assertHeightIsAtLeast(48.dp).performClick()
        await { vm.ui.value.tab == "Projects" }
        // The project's own page opens, not the list of projects.
        await { vm.data.value["native-project:p_project_a"]?.optJSONObject("project") != null }
        compose.onNodeWithText("Linked folders").assertExists()
        receipts += "The chat header names the chat's project beside the model, Thinking or Typing takes the line over, and the menu's Open <project> opens the Projects tab on that project."
    }

    @Test fun aProjectWithoutAFolderOffersLinkingOneAndThenTakesTheChat() = withFixture { vm, fixture ->
        fixture.projects["p_fresh"] = json("id" to "p_fresh", "name" to "Fresh start", "archived" to false, "folders" to org.json.JSONArray())
        compose.runOnIdle { vm.loadNativeProjects(force = true) }
        await { vm.data.value["native-projects"]?.rows("projects")?.any { it.string("id") == "p_fresh" } == true }
        compose.onNodeWithContentDescription("Chat actions").performClick()
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("conversation-project-move").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("conversation-project-move").performScrollTo().performClick()
        compose.onNodeWithText("Move to project").assertExists()
        compose.onNodeWithText("No folder yet").assertExists()
        compose.onNodeWithText("Fresh start", useUnmergedTree = true).performClick()
        // Nothing to choose from, so the sheet offers to link a folder here instead of ending.
        compose.onNodeWithTag("project-link-folder").assertHeightIsAtLeast(48.dp).performClick()
        await { compose.onAllNodesWithText("research", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("research", useUnmergedTree = true).performClick()
        await { vm.data.value["project-folder"]?.string("path") == "C:/synthetic-workspace/research" }
        compose.onNodeWithText("Use this folder").performClick()
        await { fixture.sessions.getValue("chat-a").getJSONObject("info").string("cwd") == "C:/synthetic-workspace/research" }
        assertEquals("The folder is linked to the project", 1, fixture.projects.getValue("p_fresh").rows("folders").size)
        await { vm.data.value["project-of:chat-a"]?.optJSONObject("project")?.string("id") == "p_fresh" }
        await { compose.onAllNodes(hasTestTag("chat-header-project") and hasText("Fresh start", substring = true), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
        receipts += "A project made on the phone has no folder: the chat sheet links a PC folder right there, then moves the chat into it and the header shows the project."
    }

    @Test fun theHistoryMenuAddsAChatToAProjectAndRemovesItAgain() = withFixture { vm, fixture ->
        fixture.projects["p_research"] = json("id" to "p_research", "name" to "Research", "archived" to false, "primary_path" to "C:/synthetic-workspace/research",
            "folders" to org.json.JSONArray().put(json("path" to "C:/synthetic-workspace/research", "label" to "research", "is_primary" to true)))
        compose.runOnIdle { vm.loadNativeProjects(force = true); vm.toggleSessions(true) }
        await { vm.data.value["native-projects"]?.rows("projects")?.any { it.string("id") == "p_research" } == true }
        await { vm.ui.value.sessions.any { sessionRowId(it) == "chat-b" } }
        fun menuShows(tag: String) {
            compose.onNodeWithTag("history-row:chat-b").performScrollTo().performTouchInput { longClick() }
            compose.waitUntil(5_000) { compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }
        }
        // The fixture files chat-b under Travel by its folder.
        menuShows("conversation-project-remove")
        compose.onNodeWithTag("conversation-project-remove").assertTextContains("Remove from Travel").performClick()
        await { fixture.sessions.getValue("chat-b").getJSONObject("info").string("cwd") == "C:/synthetic-home" }
        await { vm.data.value["project-of:chat-b"]?.let { it.has("project") && it.optJSONObject("project") == null } == true }
        assertEquals("Acting on another conversation leaves the open chat in place", "chat-a", vm.chat.value.sessionId)

        menuShows("conversation-project-add")
        compose.onNodeWithTag("conversation-project-add").performClick()
        compose.onNodeWithText("Add to project").assertExists()
        compose.onNodeWithText("Research", useUnmergedTree = true).performClick()
        await { fixture.sessions.getValue("chat-b").getJSONObject("info").string("cwd") == "C:/synthetic-workspace/research" }
        await { vm.data.value["project-of:chat-b"]?.optJSONObject("project")?.string("id") == "p_research" }
        assertEquals("chat-a", vm.chat.value.sessionId)
        receipts += "The history long-press menu adds a chat to a project and removes it again without opening the chat."
    }

    @Test fun nativeProjectManagementAssignsFolderWithoutDeletingChatsOrFiles() = withFixture { vm, fixture ->
        compose.runOnIdle { vm.navigate("Projects") }
        await { vm.data.value["native-projects"]?.rows("projects")?.isNotEmpty() == true }
        compose.onNodeWithContentDescription("New project").performClick()
        compose.onNode(hasSetTextAction() and hasText("Name *")).performTextInput("Research")
        compose.onNodeWithText("Save", useUnmergedTree = true).performClick()
        await { fixture.projects.values.any { it.string("name") == "Research" } }
        val project = fixture.projects.values.single { it.string("name") == "Research" }
        val id = project.getString("id")
        await { vm.data.value["native-project:$id"] != null }
        compose.onNodeWithText("Link computer folder").performScrollTo().performClick()
        await { compose.onAllNodesWithText("research", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithContentDescription("Show hidden folders").assertIsDisplayed()
        compose.onNodeWithText(".cache", useUnmergedTree = true).assertDoesNotExist()
        compose.onNodeWithContentDescription("Show hidden folders").performClick()
        compose.onNodeWithText(".cache", useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithContentDescription("Hide hidden folders").performClick()
        compose.onNodeWithTag("pc-folder-address").performClick()
        compose.onNodeWithTag("pc-folder-address").assertIsFocused()
        var sheetDecor: android.view.View? = null
        androidx.test.espresso.Espresso.onView(androidx.test.espresso.matcher.ViewMatchers.isRoot())
            .inRoot(androidx.test.espresso.matcher.RootMatchers.isDialog()).check { view, missing ->
                if (missing != null) throw missing
                sheetDecor = view
            }
        await { androidx.core.view.ViewCompat.getRootWindowInsets(requireNotNull(sheetDecor))?.isVisible(androidx.core.view.WindowInsetsCompat.Type.ime()) == true }
        fun keyboardTop(): Int {
            val decor = requireNotNull(sheetDecor)
            val bottom = androidx.core.view.ViewCompat.getRootWindowInsets(decor)?.getInsets(androidx.core.view.WindowInsetsCompat.Type.ime())?.bottom ?: 0
            return decor.height - bottom
        }
        await {
            val buttons = compose.onAllNodesWithText("Use this folder").fetchSemanticsNodes()
            buttons.isNotEmpty() && buttons.first().boundsInWindow.bottom <= keyboardTop() + 2
        }
        compose.onNodeWithText("Use this folder").assertIsDisplayed()
        androidx.test.espresso.Espresso.pressBack()
        compose.onNodeWithText("research", useUnmergedTree = true).performClick()
        await { vm.data.value["project-folder"]?.string("path") == "C:/synthetic-workspace/research" }
        compose.onNodeWithText("Use this folder").performClick()
        await { project.rows("folders").size == 1 }
        compose.runOnIdle { vm.tab("Chat"); vm.composer(TextFieldValue("Retain during project move")) }
        compose.onNodeWithContentDescription("Chat actions").performClick()
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("conversation-project-move").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("conversation-project-move").performScrollTo().performClick()
        compose.onNodeWithText("Move to project").assertExists()
        compose.onNodeWithText("Research", useUnmergedTree = true).performClick()
        await { vm.chat.value.raw.string("workspace") == "C:/synthetic-workspace/research" }
        assertEquals("Retain during project move", vm.composer.value.text)
        assertEquals("chat-a", vm.chat.value.sessionId)
        await { compose.onAllNodes(hasTestTag("chat-header-project") and hasText("Research", substring = true), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
        compose.runOnIdle { vm.navigate("Projects") }
        await { vm.data.value["native-projects"]?.rows("projects")?.any { it.string("id") == id } == true }
        compose.onNodeWithText("Research", useUnmergedTree = true).performClick()
        await { compose.onAllNodesWithContentDescription("Project actions").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithContentDescription("Project actions").performClick()
        compose.onNodeWithText("Delete project", useUnmergedTree = true).performClick()
        compose.onNodeWithText("Delete project", useUnmergedTree = true).performClick()
        await { !fixture.projects.containsKey(id) }
        assertTrue("Conversations remain", fixture.sessions.keys.containsAll(listOf("chat-a", "chat-b")))
        assertEquals("# Travel notes\nCheck the weather.", fixture.fileText)
        receipts += "Native create/link/assign/delete preserves conversation identity, draft and PC file content."
        capture("native-projects-managed")
    }

    @Test fun projectEditUpdatesItsHeaderBeforeRefreshAndAsksBeforeDiscarding() = withFixture { vm, fixture ->
        compose.runOnIdle { vm.navigate("Projects") }
        await { vm.data.value["native-projects"]?.rows("projects")?.isNotEmpty() == true }
        compose.onNodeWithText("Travel", useUnmergedTree = true).performClick()
        await { vm.data.value["native-project:p_project_a"]?.optJSONObject("project") != null }
        compose.onNodeWithContentDescription("Project actions").performClick()
        compose.onNodeWithText("Edit project", useUnmergedTree = true).performClick()
        compose.onNodeWithTag("project-edit-name").performTextReplacement("Trip plans")

        fixture.holdNextProjectDetail = true
        compose.onNodeWithTag("project-edit-save").performClick()
        val detailHeld = fixture.projectDetailCaptured.await(5, java.util.concurrent.TimeUnit.SECONDS)
        try {
            assertTrue("Project detail refresh should be held after Save", detailHeld)
            compose.onNodeWithText("Trip plans", useUnmergedTree = true).assertIsDisplayed()
        } finally {
            fixture.releaseProjectDetail.countDown()
        }
        await { vm.data.value["native-project:p_project_a"]?.optJSONObject("project")?.string("name") == "Trip plans" }

        compose.onNodeWithContentDescription("Project actions").performClick()
        compose.onNodeWithText("Edit project", useUnmergedTree = true).performClick()
        compose.onNodeWithTag("project-edit-description").performTextInput("Unsaved description")
        androidx.test.espresso.Espresso.pressBack()
        compose.waitForIdle()
        if (compose.onAllNodesWithText("Discard changes?").fetchSemanticsNodes().isEmpty()) {
            androidx.test.espresso.Espresso.pressBack()
        }
        compose.onNodeWithText("Discard changes?").assertIsDisplayed()
        compose.onNodeWithText("Discard").performClick()
        compose.onNodeWithTag("project-edit-name").assertDoesNotExist()
        assertEquals("Trip plans", fixture.projects.getValue("p_project_a").string("name"))
    }

    @Test fun pcFilesOpenWithoutAnyConversationAndKeepAccountScope() = withFixture { vm, fixture ->
        compose.runOnIdle {
            flow<ChatState>(vm, "_chat").value = ChatState()
            field(vm, "sourceScope", null)
            vm.navigate("Files")
        }
        await { compose.onAllNodesWithText("notes.md").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("notes.md").performClick()
        await { !vm.editor.value.loading && vm.editor.value.path.endsWith("notes.md") }
        assertEquals(fixture.scope, vm.editor.value.scope)
        assertEquals(fixture.fileText, vm.editor.value.text.text)
        assertFalse(fixture.requests.any { it.string("method") == "session.create" })
        receipts += "PC file browsing and reading work with no selected or newly created conversation."
        capture("pc-files-without-chat")
    }

    @Test fun chatFileReferencesOpenInPcBrowserWithPinnedAbsolutePath() = withFixture { vm, fixture ->
        compose.runOnIdle { vm.tab("Spaces"); vm.openFile("notes.md") }
        await { vm.editor.value.path == "C:/synthetic-workspace/notes.md" && !vm.editor.value.loading }
        compose.onNode(hasSetTextAction() and hasText(fixture.fileText)).assertIsDisplayed()
        assertEquals(fixture.scope.session("chat-a"), vm.editor.value.scope)
        fixture.sessions.getValue("chat-a").getJSONObject("info").put("cwd", "C:/another-folder")
        assertEquals("C:/synthetic-workspace/notes.md", vm.editor.value.path)
        compose.onNodeWithContentDescription("Back").performClick()
        await { vm.editor.value.path.isBlank() }
        receipts += "Chat file references retain their absolute PC path and original scope when the chat working folder changes."
        capture("chat-file-reference")
    }

    @Test fun projectCreationRetryUsesTheSameNativeRecord() = withFixture { _, fixture ->
        val request = json("request_id" to java.util.UUID.randomUUID().toString(), "name" to "Retry-safe project", "description" to "Retain one intent")
        runBlocking {
            val first = fixture.client.post("/api/projects/create", request).getJSONObject("project")
            val again = fixture.client.post("/api/projects/create", request).getJSONObject("project")
            assertEquals(first.getString("id"), again.getString("id"))
            assertEquals(1, fixture.projects.values.count { it.string("name") == "Retry-safe project" })
            assertTrue(runCatching { fixture.client.post("/api/projects/create", request.copy().put("name", "Changed after uncertain save")) }.isFailure)
            assertEquals(2, fixture.projects.size)
        }
        receipts += "A repeated creation intent returns its native project; changing a possibly committed intent fails without creating another record."
    }

    @Test fun unfinishedChecklistsStayStableAndFinalChecksSurviveLeavingTheMessage() = withFixture { vm, fixture ->
        val id = "audit-checklist-" + java.util.UUID.randomUUID()
        val scope = fixture.scope.session("chat-a")
        val original = vm.chat.value
        val text = "- [ ] Review the audit checklist"
        try {
            compose.runOnIdle { flow<ChatState>(vm, "_chat").value = original.copy(messages = emptyList(), streamId = "runtime-chat-a", liveText = text) }
            await { compose.onAllNodesWithContentDescription("Review the audit checklist").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithContentDescription("Review the audit checklist").assertIsNotEnabled()
            compose.runOnIdle { flow<ChatState>(vm, "_chat").value = vm.chat.value.copy(liveText = text + "\n- [ ] Another task") }
            compose.onNodeWithContentDescription("Review the audit checklist").assertIsNotEnabled()
            val finished = original.copy(messages = listOf(Message(id, "assistant", text, sessionId = "chat-a")))
            compose.runOnIdle { flow<ChatState>(vm, "_chat").value = finished }
            await { compose.onAllNodes(hasContentDescription("Review the audit checklist") and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithContentDescription("Review the audit checklist").performClick().assertIsOn()
            compose.runOnIdle { flow<ChatState>(vm, "_chat").value = original.copy(messages = emptyList()) }
            runBlocking { kotlinx.coroutines.withTimeout(5000) {
                while (app.cache.read(scope, "reading-checklist:$id")?.let(::JSONObject)?.let { saved -> saved.keys().asSequence().any { saved.optBoolean(it) } } != true) kotlinx.coroutines.delay(25)
            } }
            compose.runOnIdle { flow<ChatState>(vm, "_chat").value = finished }
            await { compose.onAllNodes(hasContentDescription("Review the audit checklist") and isOn()).fetchSemanticsNodes().isNotEmpty() }
            capture("audit-checklist-recovery")
        } finally { runBlocking { app.cache.delete(scope, "reading-checklist:$id") } }
    }

    private val rawTextProbe = "java.lang.IllegalStateException: boom"
    private val rawTextBefore get() = args.getString("rawtext_before") == "1"
    private fun rawTextLabel(key: String) =
        translateUi(app.readTranslations().optJSONObject(args.getString("native_ui_language", "en")) ?: EmptyUiStrings, key)

    private fun checkRawTextProbe(name: String, expected: String) {
        val shown = if (rawTextBefore) rawTextProbe else expected
        await { compose.onAllNodesWithText(shown, substring = true).fetchSemanticsNodes().isNotEmpty() }
        compose.onAllNodesWithText(shown, substring = true).onFirst().assertIsDisplayed()
        if (!rawTextBefore) compose.onNodeWithText(rawTextProbe, substring = true).assertDoesNotExist()
        capture("rawtext-$name")
    }

    @Test fun rawTextProactiveLoadFailure() = withFixture { vm, fixture ->
        fixture.proactiveFailureDetail = rawTextProbe
        fixture.proactiveStatusCode = 503
        compose.runOnIdle { vm.more("Assistant") }
        val expected = if (rawTextBefore) rawTextProbe else rawTextLabel("Couldn't load What needs you. Try again.")
        compose.onNodeWithTag("assistant-settings").performScrollToNode(hasText(expected))
        checkRawTextProbe("proactive", expected)
    }

    @Test fun rawTextCanonicalModelConfirmation() = withFixture(canonical = true) { vm, fixture ->
        fixture.messageMenuRevision = 14
        fixture.modelConfirmationDetail = rawTextProbe
        fixture.modelConfirmationWarnings = JSONArray(listOf("cost", "data_policy", "context_cache", "future").map {
            json("kind" to it, "title" to rawTextProbe, "message" to rawTextProbe)
        })
        requestRawTextModel(vm, fixture)
        checkRawTextProbe("model", rawTextLabel("This model may cost more."))
        if (!rawTextBefore) {
            compose.onNodeWithText(rawTextLabel("This model's provider has its own data rules."), substring = true).assertExists()
            compose.onNodeWithText(rawTextLabel("This model uses a large context."), substring = true).assertExists()
        }
    }

    @Test fun rawTextLegacyModelConfirmation() = withFixture { vm, fixture ->
        fixture.modelConfirmationDetail = rawTextProbe
        requestRawTextModel(vm, fixture)
        checkRawTextProbe("model-legacy", rawTextLabel("Model: {0}").replace("{0}", "confirm-model"))
    }

    private fun requestRawTextModel(vm: BeaconViewModel, fixture: NativeExperienceFixture) {
        val session = fixture.scope.session("chat-a")
        compose.runOnIdle {
            vm.action("/api/session/update", json("session_id" to session.session, "scope_key" to session.key,
                "model" to "confirm-model", "model_provider" to "fixture"))
        }
    }

    @Test fun rawTextShareFailures() {
        val brokenShare = object : ContextWrapper(compose.activity) {
            override fun startActivity(intent: Intent) {
                if (intent.action == Intent.ACTION_CHOOSER) throw IllegalArgumentException(rawTextProbe)
                super.startActivity(intent)
            }
        }
        withFixture(testContext = brokenShare) { vm, _ ->
            compose.onNodeWithContentDescription(rawTextLabel("Chat actions")).performClick()
            compose.onNodeWithText(rawTextLabel("Share chat")).performClick()
            checkRawTextProbe("share-chat", rawTextLabel("No app can share this chat"))
            compose.runOnIdle { vm.notice("") }
            val id = vm.chat.value.messages.first().id
            compose.onNodeWithText("Compare the two plans.").performTouchInput { longClick() }
            compose.onNodeWithTag("message-share:$id").performClick()
            checkRawTextProbe("share-message", rawTextLabel("No app is available to share this message"))
        }
    }

    @Test fun rawTextRichContentCopyFailures() {
        val look = fixUx3bLook()
        val brokenClipboard = object : ContextWrapper(compose.activity) {
            override fun getSystemService(name: String): Any? {
                if (name == Context.CLIPBOARD_SERVICE) throw IllegalStateException(rawTextProbe)
                return super.getSystemService(name)
            }
        }
        compose.setContent {
            FixUx3bTheme(look) {
                CompositionLocalProvider(LocalContext provides brokenClipboard) {
                    Column {
                        CodeBlock("kotlin", "val ready = true")
                        NativeTable(listOf(listOf("Plan", "Status"), listOf("City", "Ready")))
                    }
                }
            }
        }
        val expected = if (rawTextBefore) rawTextProbe else rawTextLabel("Couldn't copy all of it. Select part of the text and copy that.")
        compose.onNodeWithContentDescription(rawTextLabel("Copy code")).performClick()
        checkRawTextProbe("copy-code", expected)
        compose.onNodeWithContentDescription(rawTextLabel("Copy table")).performClick()
        compose.onAllNodesWithText(expected).assertCountEquals(2)
        capture("rawtext-copy-table")
    }

    @Test fun modelAndEffortPickersConfirmNativeResultsWithoutDroppingMessages() = withFixture { vm, fixture ->
        fun models() {
            compose.onNodeWithTag("composer-model-effort").performClick()
            await { vm.data.value["picker:models"] != null }
        }
        models()
        compose.onNode(hasText("other-model") and hasClickAction()).performScrollTo().performClick()
        await { vm.catalog.value.isBlank() && vm.chat.value.raw.string("model") == "other-model" }
        assertEquals(2, vm.chat.value.messages.size)
        models()
        compose.onNode(hasText("confirm-model") and hasClickAction()).performScrollTo().performClick()
        compose.onNodeWithText("Confirm model change").assertExists()
        compose.onNodeWithText("Cancel").performClick()
        assertEquals("other-model", fixture.sessions.getValue("chat-a").getJSONObject("info").getString("model"))
        assertFalse(fixture.requests.any { it.string("method") == "config.set" && it.optJSONObject("params")?.optBoolean("confirm_expensive_model") == true })
        models()
        compose.onNode(hasText("confirm-model") and hasClickAction()).performScrollTo().performClick()
        compose.onNodeWithText("Use model").performClick()
        await { vm.form.value == null && vm.chat.value.raw.string("model") == "confirm-model" }
        assertEquals(2, vm.chat.value.messages.size)
        models()
        compose.onNodeWithText("Enter a configured model ID").performScrollTo().performClick()
        compose.onNode(hasSetTextAction() and hasText("Model *")).performTextReplacement("custom-model")
        compose.onNode(hasSetTextAction() and hasText("Provider ID")).performTextReplacement("fixture")
        compose.onNodeWithText("Save", useUnmergedTree = true).performClick()
        await { vm.form.value == null && vm.chat.value.raw.string("model") == "custom-model" }
        assertEquals(2, vm.chat.value.messages.size)
        compose.onNodeWithTag("composer-model-effort").performTouchInput { longClick() }
        await { vm.data.value["picker:reasoning"]?.optJSONArray("options")?.strings()?.contains("high") == true }
        compose.onNodeWithTag("reasoning-level:low").performScrollTo().performClick()
        await { vm.catalog.value.isBlank() && vm.chat.value.raw.string("reasoning_effort") == "low" && vm.chat.value.sessionReasoningEffort == "low" }
        await { !vm.reasoningSaving.value }
        assertEquals("medium", fixture.reasoningEffort)
        assertEquals("low", fixture.sessionReasoning["chat-a"])
        compose.onNodeWithTag("message-input").performClick().performTextInput("Keep low reasoning for this conversation")
        compose.onNodeWithTag("message-send").performClick()
        await { fixture.requests.any { it.string("method") == "prompt.submit" && it.optJSONObject("params")?.string("text") == "Keep low reasoning for this conversation" } }
        compose.onNodeWithTag("composer-model-effort").assertTextContains("Low")
        compose.runOnIdle { vm.selectSession("chat-a") }
        await { vm.chat.value.projectionReady && vm.chat.value.sessionReasoningEffort == "low" }
        compose.onNodeWithTag("composer-model-effort").assertTextContains("Low")
        receipts += "Configured/custom models show fresh native readback; native confirmation cancel makes no change; confirmed selection preserves messages; low effort stays session-scoped after send and refresh."
        capture("audit-model-effort")
    }

    @Test fun retiredSettingsRoutesReturnToAUsableRootWithoutABackLoop() = withFixture { vm, _ ->
        for (page in listOf("retired-settings-page", "category:retired-category")) {
            compose.runOnIdle { vm.more(page) }
            await { vm.ui.value.tab == "More" && vm.ui.value.morePage.isBlank() }
            androidx.test.espresso.Espresso.pressBack()
            await { vm.ui.value.tab == "Chat" }
        }
    }

    @Test fun clientCreatedUnpromptedShellResumesFromCacheAfterViewModelRestart() = withFixture { vm, fixture ->
        val owner = fixture.scope
        val initialShellBefore = runBlocking { app.cache.read(owner, "new-chat-shell") }
        val initialAttemptBefore = runBlocking { app.cache.read(owner, "new-chat-attempt") }
        val initialDraftBefore = runBlocking { app.cache.read(owner, "initial-draft") }
        val selectedBefore = runBlocking { app.cache.read(owner, "selected-session") }
        val indexBefore = runBlocking { app.cache.read(owner, "conversation-index") }
        val likelyShell = owner.session("new-2")
        val clientCreatedBefore = runBlocking { app.cache.read(likelyShell, "client-created-shell") }
        val projectionBefore = runBlocking { app.cache.read(likelyShell, "session") }
        val draftBefore = runBlocking { app.cache.read(likelyShell, "draft") }
        runBlocking { app.cache.delete(likelyShell, "client-created-shell"); app.cache.delete(likelyShell, "session") }
        val createsBefore = fixture.requests.count { it.string("method") == "session.create" }
        var shellId = ""
        var restartedClient: dev.hermes.android.data.BeaconClient? = null
        val restartedStore = ViewModelStore()
        try {
            compose.runOnIdle {
                field(vm, "sourceScope", null)
                flow<ChatState>(vm, "_chat").value = ChatState()
                flow<AppState>(vm, "_ui").value = vm.ui.value.copy(tab = "Chat", initialChatReady = true)
                vm.newChat()
            }
            await { vm.chat.value.sessionId.startsWith("new-") && !vm.ui.value.newChatOpening }
            shellId = vm.chat.value.sessionId
            assertEquals(createsBefore + 1, fixture.requests.count { it.string("method") == "session.create" })
            // The first app leaves the shell before it is marked unsaved: while it shows or is bound to the shell, its own reads
            // (the approval shield, a background socket reopen) could resume and so save it, leaving the restarted app nothing to resume.
            compose.runOnIdle { vm.selectSession("chat-a") }
            await { vm.chat.value.sessionId == "chat-a" }
            compose.waitForIdle()
            runBlocking { fixture.client.nativeSession("chat-a") }
            fixture.markUnpromptedShell(shellId)
            assertFalse(fixture.sessions.containsKey(shellId))
            val cachedShell = requireNotNull(runBlocking { app.cache.read(owner, "new-chat-shell") })
            assertEquals(shellId, cachedShell)
            assertEquals("1", runBlocking { app.cache.read(owner.session(shellId), "client-created-shell") })

            val auth = requireNotNull(vm.client).auth
            val newClient = fixture.clientFor(auth, app.auth)
            restartedClient = newClient
            lateinit var restarted: BeaconViewModel
            assertFalse("The shell is still unsaved when the app restarts", fixture.sessions.containsKey(shellId))
            fun shellResumes() = fixture.requests.count { it.string("method") == "session.resume" && it.getJSONObject("params").string("session_id") == shellId }
            val resumesBefore = shellResumes()
            compose.runOnUiThread {
                restarted = ViewModelProvider(restartedStore, viewModelFactory { initializer { BeaconViewModel(app, SavedStateHandle()) } })[BeaconViewModel::class.java]
                field(restarted, "client", newClient)
                field(restarted, "cachedOwnerScope", owner)
                field(restarted, "sourceScope", null)
                flow<AppState>(restarted, "_ui").value = vm.ui.value.copy(tab = "Chat", initialChatReady = true, newChatOpening = false, newChatError = "", restoringSession = false)
                flow<ChatState>(restarted, "_chat").value = ChatState()
                @Suppress("UNCHECKED_CAST")
                val shells = BeaconViewModel::class.java.getDeclaredField("initialShells").apply { isAccessible = true }.get(restarted) as MutableMap<String, String>
                shells[owner.key] = cachedShell
            }
            compose.runOnIdle {
                restarted.composer(TextFieldValue("Keep this draft after restart"))
                restarted.newChat()
            }
            try { await { restarted.chat.value.sessionId == shellId && !restarted.ui.value.newChatOpening } }
            catch (error: Throwable) {
                val calls = recentCalls(fixture)
                throw AssertionError("Restarted unprompted shell: id=${restarted.chat.value.sessionId} opening=${restarted.ui.value.newChatOpening} error=${restarted.ui.value.error} notice=${restarted.ui.value.notice} requests=$calls", error)
            }
            assertEquals("Keep this draft after restart", restarted.composer.value.text)
            assertEquals(createsBefore + 1, fixture.requests.count { it.string("method") == "session.create" })
            assertTrue(fixture.requests.any { it.string("method") == "GET" && it.string("path") == "/api/sessions/$shellId" })
            assertEquals(resumesBefore + 1, shellResumes())
            assertTrue(fixture.sessions.containsKey(shellId))
            receipts += "After a fresh ViewModel restores the owner-bound shell, passive history may be absent until Hermes resumes the minted key; the same shell resumes without another create and the draft survives."
        } finally {
            compose.runOnUiThread { restartedStore.clear(); restartedClient?.closeNative() }
            runBlocking {
                if (initialShellBefore == null) app.cache.delete(owner, "new-chat-shell") else app.cache.write(owner, "new-chat-shell", initialShellBefore, true)
                if (initialAttemptBefore == null) app.cache.delete(owner, "new-chat-attempt") else app.cache.write(owner, "new-chat-attempt", initialAttemptBefore, true)
                if (initialDraftBefore == null) app.cache.delete(owner, "initial-draft") else app.cache.write(owner, "initial-draft", initialDraftBefore, true)
                if (selectedBefore == null) app.cache.delete(owner, "selected-session") else app.cache.write(owner, "selected-session", selectedBefore, true)
                if (indexBefore == null) app.cache.delete(owner, "conversation-index") else app.cache.write(owner, "conversation-index", indexBefore, true)
                if (shellId.isNotBlank() && shellId != likelyShell.session) {
                    val session = owner.session(shellId)
                    app.cache.delete(session, "client-created-shell")
                    app.cache.delete(session, "session")
                    app.cache.delete(session, "draft")
                }
                if (clientCreatedBefore == null) app.cache.delete(likelyShell, "client-created-shell") else app.cache.write(likelyShell, "client-created-shell", clientCreatedBefore, true)
                if (projectionBefore == null) app.cache.delete(likelyShell, "session") else app.cache.write(likelyShell, "session", projectionBefore, true)
                if (draftBefore == null) app.cache.delete(likelyShell, "draft") else app.cache.write(likelyShell, "draft", draftBefore, true)
            }
        }
    }

    @Test fun newChatReplacesAConfirmedMissingInitialShellWithoutLosingTheDraft() = withFixture { vm, fixture ->
        val staleScope = fixture.scope.session("removed-initial-shell")
        // Older runs could leave a false phone-created marker for this never-created fixture id.
        runBlocking { app.cache.delete(staleScope, "client-created-shell"); app.cache.delete(staleScope, "session") }
        var createdId = ""
        try {
            compose.runOnIdle {
                field(vm, "sourceScope", null)
                flow<ChatState>(vm, "_chat").value = ChatState()
                flow<AppState>(vm, "_ui").value = vm.ui.value.copy(tab = "Chat", initialChatReady = true)
                @Suppress("UNCHECKED_CAST")
                val shells = BeaconViewModel::class.java.getDeclaredField("initialShells").apply { isAccessible = true }.get(vm) as MutableMap<String, String>
                shells[fixture.scope.key] = "removed-initial-shell"
                vm.composer(TextFieldValue("Keep this unsent thought"))
                vm.newChat()
            }
            try { await { vm.chat.value.sessionId.startsWith("new-") && !vm.ui.value.newChatOpening } }
            catch (error: Throwable) {
                val calls = recentCalls(fixture)
                throw AssertionError("Initial recovery: tab=${vm.ui.value.tab} ready=${vm.ui.value.initialChatReady} opening=${vm.ui.value.newChatOpening} id=${vm.chat.value.sessionId} error=${vm.ui.value.error} newChatError=${vm.ui.value.newChatError} notice=${vm.ui.value.notice} requests=$calls", error)
            }
            assertEquals("Keep this unsent thought", vm.composer.value.text)
            createdId = vm.chat.value.sessionId
            val calls = recentCalls(fixture)
            assertEquals("Expected one native session.create; requests=$calls", 1, fixture.requests.count { it.string("method") == "session.create" })
            assertTrue(fixture.sessions.containsKey(vm.chat.value.sessionId))
            @Suppress("UNCHECKED_CAST")
            val shells = BeaconViewModel::class.java.getDeclaredField("initialShells").apply { isAccessible = true }.get(vm) as MutableMap<String, String>
            assertEquals(vm.chat.value.sessionId, shells[fixture.scope.key])
        } finally {
            runBlocking {
                app.cache.delete(fixture.scope, "new-chat-shell"); app.cache.delete(fixture.scope, "new-chat-attempt"); app.cache.delete(fixture.scope, "initial-draft")
                app.cache.delete(fixture.scope, "selected-session"); app.cache.delete(fixture.scope, "conversation-index")
                app.cache.delete(staleScope, "client-created-shell"); app.cache.delete(staleScope, "session")
                if (createdId.isNotBlank()) {
                    val createdScope = fixture.scope.session(createdId)
                    app.cache.delete(createdScope, "client-created-shell"); app.cache.delete(createdScope, "session"); app.cache.delete(createdScope, "draft")
                }
            }
        }
    }

    @Test fun aNewChatAndItsDraftComeBackAfterSwitchingProfileAndBack() = withFixture { vm, fixture ->
        val createsBefore = fixture.requests.count { it.string("method") == "session.create" }
        compose.runOnIdle { vm.newChat() }
        await { vm.chat.value.sessionId.startsWith("new-") && vm.chat.value.projectionReady && !vm.ui.value.newChatOpening }
        val shell = vm.chat.value.sessionId
        compose.runOnIdle { vm.composer(TextFieldValue("Keep this across profiles")) }
        compose.runOnIdle { vm.switchProfile("coder") }
        // The other profile opens its own new chat; wait for it so the switch back is not racing it.
        await { vm.client?.scope?.profile == "coder" && vm.chat.value.sessionId.startsWith("new-") && vm.chat.value.sessionId != shell && vm.chat.value.projectionReady && !vm.ui.value.newChatOpening }
        compose.runOnIdle { vm.switchProfile("default") }
        await { vm.client?.scope?.profile == "default" && vm.chat.value.sessionId == shell && vm.composer.value.text == "Keep this across profiles" }
        assertEquals("", vm.ui.value.newChatError)
        assertEquals("The unsent chat is reopened, not replaced: one chat per profile and no extra shell on the way back", createsBefore + 2, fixture.requests.count { it.string("method") == "session.create" })
        receipts += "Switching profile and back reopens the unsent new chat with its draft instead of a blank new-chat screen."
    }

    /**
     * APPFIX-121 (backlog 47/66), on the fixture (the live Gemini check is pending the owner's top-up): two calls that end with no spoken request, in two untitled chats and
     * starting in the same minute, give two titled chats, differently, and Hermes' unique-title rule refuses nothing (on a real Hermes each refusal is a dispatch crash).
     */
    @Test fun twoVoiceOnlyCallsGiveTwoTitledChatsAndNoRefusedTitle() = withFixture { vm, fixture ->
        val started = System.currentTimeMillis()
        val titles = mutableListOf<String>()
        for (id in listOf("chat-a", "chat-b")) {
            fixture.sessions.getValue(id).getJSONObject("info").put("title", "")
            compose.runOnIdle { vm.selectSession(id) }
            await { vm.chat.value.sessionId == id && vm.chat.value.projectionReady }
            val target = fixture.scope.session(id)
            app.calls.update { CallState(active = true, state = "listening", callId = "synthetic-call-$id", conversationScope = target, startedAt = started) }
            runBlocking { kotlinx.coroutines.delay(600) }
            app.calls.update { it.copy(active = false, state = "idle") }
            await { fixture.sessions.getValue(id).getJSONObject("info").string("title").startsWith("Call with ") }
            titles += fixture.sessions.getValue(id).getJSONObject("info").string("title")
            await { vm.chat.value.sessionId == id && vm.chat.value.title == titles.last() }
        }
        app.calls.update { CallState() }
        assertEquals("two chats, two different titles: $titles", 2, titles.toSet().size)
        assertEquals("the second, with the same start, is numbered the way Hermes numbers its own: $titles", titles[0] + " #2", titles[1])
        assertEquals("Hermes refused no title", 0, fixture.refusedTitles)
        receipts += "Two voice-only calls ending with no spoken request name their two chats differently; no rename was refused."
    }

    /** APPFIX-121 (backlog 54): Hermes still settling after a profile switch fails the first command-list load; the list loads again by itself and no Retry is left. */
    @Test fun theCommandListReloadsByItselfAfterAProfileSwitch() = withFixture { vm, fixture ->
        runBlocking { vm.loadSlashCatalog(force = true).join() }
        fixture.commandCatalogFailure = true
        compose.runOnIdle { vm.switchProfile("coder") }
        await { vm.client?.scope?.profile == "coder" && recordError(vm.data.value["slash:catalog"]).isNotBlank() }
        // The reload is a background read: its failed tries raise no app-wide error.
        assertTrue("A failed reload shows no banner: '${vm.ui.value.error}'", vm.ui.value.error.isBlank())
        fixture.commandCatalogFailure = false
        await { vm.client?.scope?.profile == "coder" && recordError(vm.data.value["slash:catalog"]).isBlank() && vm.data.value["slash:catalog"]?.optBoolean("available") == true && vm.data.value["slash:catalog"]?.rows("commands")?.isNotEmpty() == true }
        assertTrue(vm.ui.value.error.isBlank())
        receipts += "After a profile switch the command list reloads by itself until it is clean; no Retry commands is left on a list that is shown."
    }

    /** APPFIX-121 (backlog 27): a profile switch with no connection says so instead of returning silently, and changes nothing. */
    @Test fun aProfileSwitchWithNoConnectionSaysSo() = withFixture { vm, _ ->
        val connected = vm.client
        val profile = vm.ui.value.profile
        try {
            compose.runOnIdle { field(vm, "client", null); vm.notice("") }
            compose.runOnIdle { vm.switchProfile("coder") }
            await { vm.ui.value.notice == "Reconnect before switching profiles. Your drafts are kept." }
            assertEquals(profile, vm.ui.value.profile)
        } finally { compose.runOnIdle { field(vm, "client", connected) } }
    }

    @Test fun aNewChatAfterSwitchingProfileHasUsableControlsBeforeTheFirstMessage() = withFixture { vm, fixture ->
        // Nothing was ever opened through the app in either profile, so each switch lands on a new chat with no chat behind it.
        compose.runOnIdle { vm.switchProfile("coder") }
        await { vm.client?.scope?.profile == "coder" && vm.chat.value.sessionId.startsWith("new-") && vm.chat.value.projectionReady && !vm.ui.value.newChatOpening }
        compose.runOnIdle { vm.switchProfile("default") }
        await { vm.client?.scope?.profile == "default" && vm.chat.value.sessionId.startsWith("new-") && vm.chat.value.projectionReady && !vm.ui.value.newChatOpening }
        await { compose.onAllNodes(hasTestTag("composer-approvals") and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
        await { compose.onAllNodes(hasTestTag("composer-model-effort") and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
        // The shield shows the profile default (the fixture's profile mode), not Unknown.
        await { compose.onAllNodesWithContentDescription("Approvals: ${approvalChoiceLabel(fixture.approvalMode)}", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
        compose.onAllNodesWithContentDescription("Approvals: Unknown", useUnmergedTree = true).assertCountEquals(0)
        assertEquals("", vm.ui.value.newChatError)
        receipts += "A new chat after a profile switch is a real chat: the approvals shield shows the profile default and the model chip is enabled before the first message."
    }

    @Test fun aProfileWithoutBeaconOpensItsFirstChatByItselfWithNobodyAsked() = withFixture { vm, fixture ->
        // Hermes serves the profile (sessions, models) but its own config does not list the Beacon plugin, so the plugin's ticket is refused. The phone turns Beacon on for that profile by
        // itself (the plugin's route with auto, Hermes' own activation) and asks again: the first chat opens as in any profile, with no line or button about Beacon (owner, 14 Nov).
        val enablePath = "/api/plugins/beacon/admin/profile-plugin/enable"
        val coder = fixture.scope.copy(profile = "coder")
        // Only the coder profile is under test; the default profile goes on with its own work, so only the coder's own creates are counted (review R29 Nice 3).
        fun coderCreates() = fixture.requests.count { it.string("method") == "session.create" && it.optJSONObject("params")?.optString("profile") == "coder" }
        fun enableCalls() = fixture.requests.filter { it.string("path") == enablePath }
        compose.runOnIdle { vm.newChat() }
        await { vm.chat.value.sessionId.startsWith("new-") && vm.chat.value.projectionReady && !vm.ui.value.newChatOpening }
        val createsBefore = coderCreates()
        // The turn-on is held so what the person sees meanwhile can be checked.
        val gate = java.util.concurrent.CountDownLatch(1)
        fixture.profileEnableGate = gate
        fixture.pluginOffProfiles = setOf("coder")
        compose.runOnIdle { vm.switchProfile("coder") }
        await { vm.client?.scope?.profile == "coder" && enableCalls().isNotEmpty() }
        for (text in listOf("Beacon isn't turned on for this profile.", "Couldn't turn on Beacon for this profile.", "Turn on", "Turning on Beacon…")) compose.onAllNodesWithText(text).assertCountEquals(0)
        assertEquals("", vm.ui.value.newChatError)
        gate.countDown()
        await { vm.chat.value.sessionId.startsWith("new-") && vm.chat.value.projectionReady && !vm.ui.value.newChatOpening }
        assertEquals("", vm.ui.value.newChatError)
        assertEquals(createsBefore + 1, coderCreates())
        assertTrue(fixture.rejectedRequests.any { it.string("path") == "/api/plugins/beacon/mobile/gateway-ticket" && it.optInt("status") == 403 })
        // Every turn-on is for exactly this profile and asked by the phone itself (each refused request may ask; the plugin answers a repeat without writing).
        val asked = enableCalls()
        assertTrue("$asked", asked.isNotEmpty() && asked.all { it.getJSONObject("body").toString() == json("profile" to "coder", "auto" to true).toString() && it.string("profile") == "coder" })
        assertTrue(fixture.pluginOffProfiles.isEmpty())
        compose.onAllNodesWithText("Couldn't load models").assertCountEquals(0)
        compose.onAllNodesWithText("Beacon isn't turned on for this profile.").assertCountEquals(0)
        assertNull(runBlocking { app.cache.read(coder, "new-chat-attempt") })
        assertTrue(vm.ui.value.connected)
        receipts += "A profile whose config does not list Beacon opens its first chat by itself: the phone turns Beacon on for that profile once (auto), the chat opens, and no line or button about Beacon is shown."
    }

    @Test fun aRememberedFirstChatInAProfileWithoutBeaconOpensByItself() = withFixture { vm, fixture ->
        // Beacon is on for coder, so its first chat opens: an empty chat the phone remembers. Hermes has no saved row for it (never sent), and the plugin is then off for the profile.
        compose.runOnIdle { vm.switchProfile("coder") }
        await { vm.client?.scope?.profile == "coder" && vm.chat.value.sessionId.startsWith("new-") && vm.chat.value.projectionReady && !vm.ui.value.newChatOpening }
        val shell = vm.chat.value.sessionId
        fixture.markUnpromptedShell(shell)
        fixture.pluginOffProfiles = setOf("coder")
        compose.runOnIdle { vm.switchProfile("default") }
        await { vm.client?.scope?.profile == "default" && !vm.ui.value.newChatOpening }
        // Back in coder the phone resumes the remembered chat over the gateway, where the ticket is refused: Beacon is turned on by itself and the same chat opens.
        // The chat must still be unsaved on Hermes then (a resume the app made in the background after the mark makes it a saved row; see the #381 case).
        fixture.markUnpromptedShell(shell)
        compose.runOnIdle { vm.switchProfile("coder") }
        await { vm.client?.scope?.profile == "coder" && vm.chat.value.sessionId == shell && vm.chat.value.projectionReady && !vm.ui.value.newChatOpening }
        assertEquals("", vm.ui.value.newChatError)
        compose.onAllNodesWithText("Beacon isn't turned on for this profile.").assertCountEquals(0)
        compose.onAllNodesWithText("Not allowed · draft kept").assertCountEquals(0)
        compose.onNodeWithText("Turn on").assertDoesNotExist()
        assertTrue(fixture.pluginOffProfiles.isEmpty())
        receipts += "A remembered empty chat in a profile whose config does not list Beacon opens again by itself: Beacon is turned on for the profile with nobody asked."
    }

    /** Turning Beacon on can still fail (busy, updating, slow, failed, a plugin without the route): one short line with Retry, never a command to run, and Retry opens the chat once it works. */
    @Test fun aTurnOnThatFailsShowsOneLineWithRetryAndRetryOpensTheChat() = withFixture { vm, fixture ->
        val line = "Couldn't turn on Beacon for this profile."
        val enablePath = "/api/plugins/beacon/admin/profile-plugin/enable"
        fun enableCalls() = fixture.requests.filter { it.string("path") == enablePath }
        fixture.pluginOffProfiles = setOf("coder")
        fixture.profileEnableStatus = 503
        compose.runOnIdle { vm.switchProfile("coder") }
        await { vm.client?.scope?.profile == "coder" && !vm.ui.value.newChatOpening && vm.ui.value.newChatError == line }
        await { compose.onAllNodesWithText(line).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Retry").assertExists()
        for (gone in listOf("Turn on", "Copy command", "Check again")) compose.onNodeWithText(gone).assertDoesNotExist()
        compose.onAllNodesWithText("plugins install", substring = true).assertCountEquals(0)
        assertTrue(enableCalls().all { it.getJSONObject("body").optBoolean("auto") })
        for (status in listOf(404, 409, 500, 501, 504)) {
            fixture.profileEnableStatus = status
            val before = enableCalls().size
            compose.onNodeWithText("Retry").performClick()
            await { enableCalls().size > before && !vm.profileTurningOn.value && vm.ui.value.newChatError == line }
            await { compose.onAllNodesWithText(line).fetchSemanticsNodes().isNotEmpty() && compose.onAllNodesWithText("Retry").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText("Turn on").assertDoesNotExist()
        }
        // Hermes no longer has the profile: its own line and nothing to tap.
        fixture.profileEnableStatus = 422
        compose.onNodeWithText("Retry").performClick()
        await { vm.ui.value.newChatError == "Hermes no longer has this profile." && !vm.profileTurningOn.value }
        await { compose.onAllNodesWithText("Hermes no longer has this profile.").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Retry").assertDoesNotExist()
        // Hermes works again: the chat opens (the next tap on the card's chat, as Attach or New chat would ask).
        fixture.profileEnableStatus = 200
        val createsBefore = fixture.requests.count { it.string("method") == "session.create" }
        compose.runOnIdle { vm.retryInitialChat() }
        await { vm.chat.value.sessionId.startsWith("new-") && vm.chat.value.projectionReady && !vm.ui.value.newChatOpening }
        assertEquals("", vm.ui.value.newChatError)
        assertEquals(createsBefore + 1, fixture.requests.count { it.string("method") == "session.create" })
        assertTrue(fixture.pluginOffProfiles.isEmpty())
        receipts += "When the phone cannot turn Beacon on, the card says so in one line with Retry (no command, no Check again); a profile Hermes no longer has says so with no button; once Hermes works the chat opens."
    }

    /** A profile whose own config turned Beacon off (plugins.disabled) is the owner's choice: the phone leaves it, says so in one line with Turn on, and one tap turns it on and opens the chat. */
    @Test fun aProfileThatTurnedBeaconOffShowsTurnOnAndOneTapOpensTheChat() = withFixture { vm, fixture -> turnBeaconOnFromTheCard(vm, fixture, lateAutoTurnOn = false) }

    /**
     * FINAL-121 row 3 (CHATFIX-121 follow-up 4): the phone also asks by itself (`auto`) whenever Hermes refuses the plugin for the profile, so in a busy run one
     * such ask can land after the owner's Turn on. It changes nothing: the plugin leaves a profile turned off on Hermes off for `auto` (no write) and the owner's
     * own turn-on decides, so the chat opens the same, with no error, and the owner's turn-on went exactly once.
     */
    @Test fun anAutoTurnOnThatLandsAfterTheOwnersTapChangesNothing() = withFixture { vm, fixture -> turnBeaconOnFromTheCard(vm, fixture, lateAutoTurnOn = true) }

    private fun turnBeaconOnFromTheCard(vm: BeaconViewModel, fixture: NativeExperienceFixture, lateAutoTurnOn: Boolean) {
        val line = "Beacon isn't turned on for this profile."
        val enablePath = "/api/plugins/beacon/admin/profile-plugin/enable"
        fun enableCalls() = fixture.requests.filter { it.string("path") == enablePath }
        fixture.pluginDisabledProfiles = setOf("coder")
        compose.runOnIdle { vm.switchProfile("coder") }
        await { vm.client?.scope?.profile == "coder" && !vm.ui.value.newChatOpening && vm.ui.value.newChatError == line }
        await { compose.onAllNodesWithText(line).fetchSemanticsNodes().isNotEmpty() }
        // The page is titled with the profile's own name (its readable id here), not the assistant's "Beacon" (review R29 Should 1).
        compose.onAllNodes(isHeading() and hasText("Coder"), useUnmergedTree = true).assertCountEquals(1)
        compose.onNodeWithText("Turn on").assertExists()
        compose.onNodeWithText("Retry").assertDoesNotExist()
        // The phone asked once by itself and left the profile off.
        assertTrue("${enableCalls()}", enableCalls().isNotEmpty() && enableCalls().all { it.getJSONObject("body").toString() == json("profile" to "coder", "auto" to true).toString() })
        assertEquals(setOf("coder"), fixture.pluginDisabledProfiles)
        // One tap, no confirm sheet: the owner's own turn-on (the answer is held so "Turning on" can be seen), then the first chat opens by itself.
        val gate = java.util.concurrent.CountDownLatch(1)
        fixture.profileEnableGate = gate
        val callsBeforeTap = enableCalls().size
        compose.onNodeWithText("Turn on").performClick()
        await { compose.onAllNodesWithText("Turning on Beacon…").fetchSemanticsNodes().isNotEmpty() }
        compose.onAllNodes(isDialog()).assertCountEquals(0)
        compose.onNodeWithText("Turn on").assertDoesNotExist()
        // At least the tap's own ask: a late auto ask may land beside it (FINAL-121 row 3), so the exact count is not the wait's business.
        await { enableCalls().size >= callsBeforeTap + 1 }
        // What a busy run did once (FINAL-121 row 3): one of the phone's own asks lands after the owner's tap, while that tap's answer is still on its way.
        val lateAuto = if (!lateAutoTurnOn) null else kotlin.concurrent.thread {
            runBlocking { runCatching { requireNotNull(vm.client).detached().turnOnBeaconForProfile(auto = true) } }
        }
        if (lateAutoTurnOn) await { enableCalls().size == callsBeforeTap + 2 }
        gate.countDown()
        lateAuto?.join(30_000)
        await { vm.chat.value.sessionId.startsWith("new-") && vm.chat.value.projectionReady && !vm.ui.value.newChatOpening }
        assertEquals("", vm.ui.value.newChatError)
        assertEquals("nothing left on screen for the owner", "", vm.ui.value.error)
        // The owner's own turn-on went once after the tap, whatever came before or after it (the phone's own asks are `auto`).
        val afterTap = enableCalls().drop(callsBeforeTap).map { it.getJSONObject("body").toString() }
        assertEquals("the owner's turn-on, once: $afterTap", 1, afterTap.count { it == json("profile" to "coder").toString() })
        assertTrue("every other ask after the tap is the phone's own: $afterTap", afterTap.all { it == json("profile" to "coder").toString() || it == json("profile" to "coder", "auto" to true).toString() })
        if (lateAutoTurnOn) assertEquals("the late ask went, and is the last one Hermes saw (FINAL-121 row 3's order): $afterTap",
            listOf(json("profile" to "coder").toString(), json("profile" to "coder", "auto" to true).toString()), afterTap)
        assertTrue(fixture.pluginDisabledProfiles.isEmpty())
        receipts += "A profile that turned Beacon off stays off when the phone asks by itself; it says so in one line with Turn on, and one tap (no confirm sheet) turns it on and opens the first chat."
    }

    /** The owner's case (14 Nov): a send in a profile without Beacon goes out with nobody asked; the refused ticket turns Beacon on and the words are sent once. */
    @Test fun aSendInAProfileWithoutBeaconGoesOutWithNobodyAsked() = withFixture { vm, fixture ->
        val words = "Words for a profile without Beacon"
        compose.runOnIdle { vm.switchProfile("coder") }
        awaitProfileChat(vm, "coder")
        fixture.pluginOffProfiles = setOf("coder")
        compose.runOnIdle { vm.selectSession("chat-a") }
        awaitAll("chat-a is open and ready" to { vm.chat.value.sessionId == "chat-a" && vm.chat.value.projectionReady && vm.chat.value.raw.length() > 0 })
        compose.runOnIdle { vm.composer(TextFieldValue(words)); vm.send() }
        awaitAll("the words were submitted to chat-a" to { fixture.requests.any { it.string("method") == "prompt.submit" && it.optJSONObject("params")?.optString("text") == words } })
        assertEquals("The message was sent once", 1, fixture.requests.count { it.string("method") == "prompt.submit" })
        assertTrue(fixture.pluginOffProfiles.isEmpty())
        assertTrue(fixture.requests.any { it.string("path") == "/api/plugins/beacon/admin/profile-plugin/enable" })
        for (text in listOf("Beacon isn't turned on for this profile.", "Couldn't turn on Beacon for this profile.")) compose.onAllNodesWithText(text).assertCountEquals(0)
        assertEquals("chat-a", vm.chat.value.sessionId)
        receipts += "A send in a profile whose config does not list Beacon goes out once: the phone turns Beacon on for the profile by itself, with no line or button shown."
    }

    /**
     * R10 Should 4 (Root: the card is for the remembered first-chat shell only): any other chat X opened in a profile Hermes refuses Beacon for, where the phone could not turn it on, stays X.
     * Its draft stays with X (saved, out of the composer), X shows the one-line status with Retry, no other chat is made, and after Retry X is reopened with its draft. No text moves to
     * another chat.
     */
    @Test fun anOpenedChatInAProfileWhereBeaconCannotBeTurnedOnStaysThatChatAndRetryReopensIt() = withFixture { vm, fixture ->
        val line = "Couldn't turn on Beacon for this profile."
        val draft = "Unsent words that belong to chat b"
        val coder = fixture.scope.copy(profile = "coder")
        compose.runOnIdle { vm.switchProfile("coder") }
        awaitProfileChat(vm, "coder")
        val firstChat = vm.chat.value.sessionId
        // Another chat the phone made and Hermes has not saved yet (a titled one, kept apart from the first chat), with an unsent draft.
        compose.runOnIdle { vm.newChat(json("title" to "A chat kept apart")) }
        awaitProfileChat(vm, "coder", "it is a new chat, not the first" to { vm.chat.value.sessionId != firstChat })
        val other = vm.chat.value.sessionId
        compose.runOnIdle { vm.composer(TextFieldValue(draft)) }
        kotlinx.coroutines.runBlocking { vm.checkpointNow() }
        fixture.markUnpromptedShell(other)
        fixture.pluginOffProfiles = setOf("coder")
        fixture.profileEnableStatus = 503
        compose.runOnIdle { vm.switchProfile("default") }
        awaitAll(
            "client profile is default" to { vm.client?.scope?.profile == "default" },
            "a chat is open" to { vm.chat.value.sessionId.isNotBlank() },
            "chat is ready" to { vm.chat.value.projectionReady },
            "no new chat is opening" to { !vm.ui.value.newChatOpening },
        )
        // What the default profile opens for itself may still be arriving (it varies with how fast the emulator is); only the coder profile is under test, so only its chats are counted.
        fun createCalls() = fixture.requests.filter { it.string("method") == "session.create" && it.optJSONObject("params")?.optString("profile") == "coder" }
        val createsBefore = createCalls().size
        // Back in coder the phone resumes that chat over the gateway, where the ticket is refused. That needs the chat to be one Hermes has not saved: a saved chat opens over REST and never meets the
        // ticket. The app reads the chat it shows once more by itself for a moment after it opens (the approvals shield asks Hermes with a lazy resume), and the fixture's resume makes the chat a
        // saved row; one that landed after the mark above left it saved, the phone opened it over REST and the status never came (G3 run F6, #381). So put it back right before it matters.
        fixture.markUnpromptedShell(other)
        val originBeforeSwitchBack = originGeneration(vm)
        var switchBack: kotlinx.coroutines.Job? = null
        compose.runOnIdle { switchBack = vm.switchProfile("coder") }
        awaitAll(
            "client profile is coder" to { vm.client?.scope?.profile == "coder" },
            "the screen's profile is coder" to { vm.ui.value.profile == "coder" },
            "the chat is the one that was opened" to { vm.chat.value.sessionId == other },
            "the chat says Beacon is off" to { vm.chat.value.status == line },
            extra = {
                "the switch back: job active=${switchBack?.isActive} completed=${switchBack?.isCompleted}; origin generation moved by ${originGeneration(vm) - originBeforeSwitchBack}; " +
                    "Hermes has ${if (fixture.isUnpromptedShell(other)) "no saved row" else "a saved row"} for $other"
            },
        )
        assertEquals("The chat stays the chat that was opened", other, vm.chat.value.sessionId)
        assertNotEquals("It is not replaced by the first chat", firstChat, vm.chat.value.sessionId)
        await { compose.onAllNodesWithText(line).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Retry").assertExists()
        compose.onAllNodesWithText("Not allowed · draft kept").assertCountEquals(0)
        compose.onNodeWithText("Turn on").assertDoesNotExist()
        // The words stay with that chat: saved under it, still in the composer (the page does not clear it), and nothing of them in the first chat's draft.
        assertEquals("The composer keeps the chat's draft", draft, vm.composer.value.text)
        val saved = kotlinx.coroutines.runBlocking { coder.session(other).let { app.cache.read(it, "draft") } }.orEmpty()
        assertTrue("$other keeps its draft: $saved", saved.contains(draft))
        val firstChatDraft = kotlinx.coroutines.runBlocking { app.cache.read(coder, "initial-draft") }.orEmpty()
        assertFalse("The words did not move to the first chat: $firstChatDraft", firstChatDraft.contains(draft))
        assertEquals("No other chat was made: ${createCalls().map { it.toString().take(160) }}", createsBefore, createCalls().size)
        // The person keeps typing on this page: what is typed is the chat's too, saved with it at once, never in the first chat's draft, and no chat is made by typing.
        val typed = " and a line typed while Beacon is off"
        val more = draft + typed
        compose.runOnIdle { vm.composer(TextFieldValue(more)) }
        kotlinx.coroutines.runBlocking { vm.checkpointNow() }
        // Words are typed, yet Send and Attach go nowhere on this page, so they are off (R11 Nice 4 and 5).
        compose.onNodeWithTag("message-send").assertIsNotEnabled()
        compose.onNodeWithTag("composer-attach").assertIsNotEnabled()
        // A draft that starts with "/" offers "Send as text" in the chat menu; on this page it goes nowhere either, so that row is off too (R12 Nice 5).
        compose.runOnIdle { vm.composer(TextFieldValue("/status")) }
        compose.onNodeWithContentDescription("Chat actions").performClick()
        compose.onNodeWithTag("conversation-actions-menu").assertIsDisplayed()
        compose.onNode(hasText("Send as text") and hasClickAction()).assertIsNotEnabled()
        androidx.test.espresso.Espresso.pressBack()
        await { compose.onAllNodesWithTag("conversation-actions-menu").fetchSemanticsNodes().isEmpty() }
        compose.runOnIdle { vm.composer(TextFieldValue(more)) }
        kotlinx.coroutines.runBlocking { vm.checkpointNow() }
        val savedMore = kotlinx.coroutines.runBlocking { coder.session(other).let { app.cache.read(it, "draft") } }.orEmpty()
        assertTrue("What is typed on the off page is saved with the chat: $savedMore", savedMore.contains(typed))
        val firstChatDraftAfter = kotlinx.coroutines.runBlocking { app.cache.read(coder, "initial-draft") }.orEmpty()
        assertFalse("What is typed did not go to the first chat: $firstChatDraftAfter", firstChatDraftAfter.contains(typed))
        assertEquals("It is still the same chat", other, vm.chat.value.sessionId)
        assertEquals("Typing made no chat: ${createCalls().map { it.toString().take(160) }}", createsBefore, createCalls().size)
        // Hermes works again; Retry: that chat opens again with everything typed in it; still no other chat.
        fixture.profileEnableStatus = 200
        compose.onNodeWithText("Retry").performClick()
        await { vm.chat.value.sessionId == other && vm.chat.value.projectionReady && vm.chat.value.status != line }
        assertTrue(fixture.pluginOffProfiles.isEmpty())
        await { vm.composer.value.text == more }
        assertEquals("No other chat was made: ${createCalls().map { it.toString().take(160) }}", createsBefore, createCalls().size)
        // The chat is open again: Send and Attach work.
        await { compose.onAllNodes(hasTestTag("message-send") and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("composer-attach").assertIsEnabled()
        receipts += "A chat opened in a profile where Beacon could not be turned on stays that chat: its draft stays with it, it shows the one-line status with Retry, text typed meanwhile is kept for it, and Retry reopens it with everything typed."
    }

    /**
     * G3G (#379). The profile the phone leaves may still be making its first chat; whatever it is doing, the profile asked for last is the one the phone ends on, with that profile's own
     * chat. The default profile's first chat is made but Hermes' answer is held, so the phone is in default with that chat still opening when coder is asked for again.
     */
    @Test fun switchingBackWhileTheOtherProfilesFirstChatIsStillBeingMadeEndsOnTheProfileAskedFor() = withFixture { vm, fixture ->
        compose.runOnIdle { vm.switchProfile("coder") }
        awaitProfileChat(vm, "coder")
        val coderChat = vm.chat.value.sessionId
        val createsBefore = fixture.requests.count { it.string("method") == "session.create" }
        fixture.holdCreateAcknowledgement = true
        compose.runOnIdle { vm.switchProfile("default") }
        awaitAll(
            "client profile is default" to { vm.client?.scope?.profile == "default" },
            "Hermes was asked for the default profile's chat" to { fixture.requests.count { it.string("method") == "session.create" } > createsBefore },
        )
        compose.runOnIdle { vm.switchProfile("coder") }
        awaitAll("client profile is coder" to { vm.client?.scope?.profile == "coder" })
        fixture.releaseCreateAcknowledgement()
        awaitProfileChat(vm, "coder", "it is the coder's own chat" to { vm.chat.value.sessionId == coderChat })
        compose.waitForIdle()
        assertEquals("The default profile's late answer did not take the screen back", coderChat, vm.chat.value.sessionId)
        assertEquals("coder", vm.client?.scope?.profile)
        assertEquals("coder", vm.ui.value.profile)
    }

    /** G3G (#379). The same, with no wait at all between the two switches: the second is asked for before the first has finished. */
    @Test fun switchingTwiceInARowEndsOnTheLastProfileAskedFor() {
        var scopes = emptyList<Scope>()
        fun forgetFixtureProfileChats() = runBlocking {
            val kinds = listOf("new-chat-attempt", "new-chat-shell", "initial-draft", "selected-session", "conversation-index")
            for (scope in scopes) for (kind in kinds) app.cache.delete(scope, kind)
        }

        try {
            withFixture { vm, fixture ->
                scopes = listOf(fixture.scope, fixture.scope.copy(profile = "coder"))
                forgetFixtureProfileChats()
                compose.runOnIdle { vm.switchProfile("coder") }
                awaitProfileChat(vm, "coder")
                val coderChat = vm.chat.value.sessionId
                compose.runOnIdle { vm.switchProfile("default"); vm.switchProfile("coder") }
                awaitProfileChat(vm, "coder", "it is the coder's own chat" to { vm.chat.value.sessionId == coderChat })
                compose.waitForIdle()
                assertEquals("coder", vm.client?.scope?.profile)
                assertEquals("coder", vm.ui.value.profile)
                assertEquals(coderChat, vm.chat.value.sessionId)
            }
        } finally {
            forgetFixtureProfileChats()
        }
    }

    /**
     * G3G (#379). The failing run's order exactly (a chat kept apart in coder, Beacon off for coder, default, coder again), except that coder is asked for the moment the default profile has a
     * chat open, before that chat is ready and before it is done opening. The chat that was open in coder is the one to come back, with the one-line status.
     */
    @Test fun switchingBackTheMomentTheOtherProfileOpensItsChatStillReopensTheChatThatWasOpen() = withFixture { vm, fixture ->
        val line = "Couldn't turn on Beacon for this profile."
        compose.runOnIdle { vm.switchProfile("coder") }
        awaitProfileChat(vm, "coder")
        val firstChat = vm.chat.value.sessionId
        compose.runOnIdle { vm.newChat(json("title" to "A chat kept apart")) }
        awaitProfileChat(vm, "coder", "it is a new chat, not the first" to { vm.chat.value.sessionId != firstChat })
        val other = vm.chat.value.sessionId
        fixture.markUnpromptedShell(other)
        fixture.pluginOffProfiles = setOf("coder")
        fixture.profileEnableStatus = 503
        compose.runOnIdle { vm.switchProfile("default") }
        awaitAll("client profile is default" to { vm.client?.scope?.profile == "default" }, "a chat is open" to { vm.chat.value.sessionId.isNotBlank() })
        // Still unsaved on Hermes when the phone opens it again (see the #381 case).
        fixture.markUnpromptedShell(other)
        compose.runOnIdle { vm.switchProfile("coder") }
        awaitAll(
            "client profile is coder" to { vm.client?.scope?.profile == "coder" },
            "the screen's profile is coder" to { vm.ui.value.profile == "coder" },
            "the chat is the one that was opened" to { vm.chat.value.sessionId == other },
            "the chat says Beacon is off" to { vm.chat.value.status == line },
        )
    }

    /**
     * G3H (#381). The app resumes the chat it shows by itself shortly after it opens (the approvals shield asks Hermes with a lazy resume), and the fixture's resume turns a chat Hermes had
     * no saved row for into one. Here that resume is made to land after the chat was marked unsaved, every time: the case puts the chat back before the switch back, and the phone then
     * meets the refused ticket and shows the one-line status, as it does for a chat that was never resumed.
     */
    @Test fun aChatTheAppResumedAfterItWasMarkedUnsavedStillShowsTheStatusOnceItIsUnsavedAgain() = withFixture { vm, fixture ->
        val line = "Couldn't turn on Beacon for this profile."
        compose.runOnIdle { vm.switchProfile("coder") }
        awaitProfileChat(vm, "coder")
        val firstChat = vm.chat.value.sessionId
        compose.runOnIdle { vm.newChat(json("title" to "A chat kept apart")) }
        awaitProfileChat(vm, "coder", "it is a new chat, not the first" to { vm.chat.value.sessionId != firstChat })
        val other = vm.chat.value.sessionId
        fixture.markUnpromptedShell(other)
        val resumesBefore = fixture.resumedSessionIds().size
        // The app's own read of the chat it shows, without the passive flag: config.get, then a lazy resume.
        compose.runOnIdle { vm.load("picker:approvals", "/api/approval/mode", mapOf("session_id" to other), force = true, quiet = true) }
        awaitAll(
            "Hermes was asked to resume the chat" to { fixture.resumedSessionIds().size > resumesBefore },
            "the resume made it a saved row" to { !fixture.isUnpromptedShell(other) },
        )
        fixture.pluginOffProfiles = setOf("coder")
        fixture.profileEnableStatus = 503
        compose.runOnIdle { vm.switchProfile("default") }
        awaitAll("client profile is default" to { vm.client?.scope?.profile == "default" }, "a chat is open" to { vm.chat.value.sessionId.isNotBlank() })
        fixture.markUnpromptedShell(other)
        compose.runOnIdle { vm.switchProfile("coder") }
        awaitAll(
            "client profile is coder" to { vm.client?.scope?.profile == "coder" },
            "the chat is the one that was opened" to { vm.chat.value.sessionId == other },
            "the chat says Beacon is off" to { vm.chat.value.status == line },
        )
    }

    /**
     * G3H. In a profile where Hermes refuses the Beacon plugin and the phone cannot turn it on, a saved chat opens over REST as an ordinary chat, and a send meets the refusal at the gateway ticket,
     * before anything is sent. The chat stays that chat, its words stay in the composer and its draft, and it says so in the one line with Retry, as an unsaved chat does when it opens: no other
     * chat is made, nothing is sent, and no "Couldn't send the message" notice is shown. Retry opens that chat again with its words, and the send then works.
     */
    @Test fun aSendInASavedChatWhereBeaconCannotBeTurnedOnShowsRetryKeepsTheWordsAndWorksOnceItIsOn() = withFixture { vm, fixture ->
        val line = "Couldn't turn on Beacon for this profile."
        val words = "Words for the saved chat"
        val coder = fixture.scope.copy(profile = "coder")
        compose.runOnIdle { vm.switchProfile("coder") }
        awaitProfileChat(vm, "coder")
        fixture.pluginOffProfiles = setOf("coder")
        fixture.profileEnableStatus = 503
        // A saved chat opens over REST, which the plugin does not gate: it looks ready.
        compose.runOnIdle { vm.selectSession("chat-a") }
        awaitAll("chat-a is open and ready" to { vm.chat.value.sessionId == "chat-a" && vm.chat.value.projectionReady && vm.chat.value.raw.length() > 0 })
        assertNotEquals("It opened as an ordinary chat", line, vm.chat.value.status)
        fun createCalls() = fixture.requests.filter { it.string("method") == "session.create" && it.optJSONObject("params")?.optString("profile") == "coder" }
        val createsBefore = createCalls().size
        compose.runOnIdle { vm.composer(TextFieldValue(words)); vm.send() }
        awaitAll("the chat says Beacon is off" to { vm.chat.value.status == line }, "it is still chat-a" to { vm.chat.value.sessionId == "chat-a" })
        await { compose.onAllNodesWithText(line).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Retry").assertExists()
        compose.onAllNodesWithText("Couldn't send the message. Review it and try again.").assertCountEquals(0)
        assertTrue("No notice said the send failed: $noticeLog", noticeLog.none { it.contains("Couldn't send the message") })
        // Nothing was sent, no other chat was made, and the words are where they were.
        assertEquals("Nothing was sent", 0, fixture.requests.count { it.string("method") == "prompt.submit" })
        assertEquals("No other chat was made: ${createCalls().map { it.toString().take(160) }}", createsBefore, createCalls().size)
        assertEquals("The composer keeps the words", words, vm.composer.value.text)
        kotlinx.coroutines.runBlocking { vm.checkpointNow() }
        val saved = kotlinx.coroutines.runBlocking { app.cache.read(coder.session("chat-a"), "draft") }.orEmpty()
        assertTrue("chat-a keeps the words in its draft: $saved", saved.contains(words))
        val firstChatDraft = kotlinx.coroutines.runBlocking { app.cache.read(coder, "initial-draft") }.orEmpty()
        assertFalse("The words did not move to another chat: $firstChatDraft", firstChatDraft.contains(words))
        // Hermes works again; Retry: that chat opens again with its words, and the send goes out.
        fixture.profileEnableStatus = 200
        compose.onNodeWithText("Retry").performClick()
        awaitAll(
            "it is chat-a again" to { vm.chat.value.sessionId == "chat-a" && vm.chat.value.projectionReady && vm.chat.value.raw.length() > 0 },
            "the status is gone" to { vm.chat.value.status != line },
            "the composer holds the words" to { vm.composer.value.text == words },
        )
        assertTrue(fixture.pluginOffProfiles.isEmpty())
        compose.runOnIdle { vm.send() }
        awaitAll("the words were submitted to chat-a" to { fixture.requests.any { it.string("method") == "prompt.submit" && it.optJSONObject("params")?.optString("text") == words } })
        assertEquals("The message was sent once", 1, fixture.requests.count { it.string("method") == "prompt.submit" })
        assertEquals("No other chat was made: ${createCalls().map { it.toString().take(160) }}", createsBefore, createCalls().size)
        receipts += "In a profile where Beacon cannot be turned on, a send in a saved chat shows the one-line status with Retry, keeps the words in that chat, sends nothing and makes no other chat; Retry opens that chat again with its words and the send works."
    }

    /**
     * R10F-A round 3: a chat Hermes refuses to open (403) stays that chat, like the Beacon-off page. What was typed stays in the composer, what is typed there is saved with the chat
     * (never lost), and when access is back the chat opens with its latest draft.
     */
    @Test fun aChatHermesRefusesToOpenStaysThatChatAndWhatIsTypedOnItsPageIsKeptForIt() = withFixture { vm, fixture ->
        val denied = "Not allowed \u00b7 draft kept"
        val draft = "Unsent words that belong to this chat"
        val typed = " and a line typed after access was denied"
        compose.runOnIdle { vm.selectSession("chat-b") }
        await { vm.chat.value.sessionId == "chat-b" && vm.chat.value.projectionReady && vm.chat.value.raw.length() > 0 }
        compose.runOnIdle { vm.composer(TextFieldValue(draft)) }
        kotlinx.coroutines.runBlocking { vm.checkpointNow() }
        // Hermes now refuses to read it: the page stays that chat and the draft stays in the composer.
        fixture.deniedSessionIds = setOf("chat-b")
        compose.runOnIdle { vm.selectSession("chat-b") }
        await { vm.chat.value.status == denied }
        assertEquals("The chat stays the chat that was opened", "chat-b", vm.chat.value.sessionId)
        assertEquals("The composer keeps the chat's draft", draft, vm.composer.value.text)
        // The person keeps typing on this page: what is typed is saved with the chat at once.
        compose.runOnIdle { vm.composer(TextFieldValue(draft + typed)) }
        kotlinx.coroutines.runBlocking { vm.checkpointNow() }
        // Words are typed, yet Send and Attach go nowhere on this page, so they are off (R11 Nice 4 and 5).
        compose.onNodeWithTag("message-send").assertIsNotEnabled()
        compose.onNodeWithTag("composer-attach").assertIsNotEnabled()
        val saved = kotlinx.coroutines.runBlocking { fixture.scope.session("chat-b").let { app.cache.read(it, "draft") } }.orEmpty()
        assertTrue("What is typed on the refused page is saved with the chat: $saved", saved.contains(typed))
        assertEquals("It is still the same chat", "chat-b", vm.chat.value.sessionId)
        // Access is back and the chat opens again: its composer holds the latest draft.
        fixture.deniedSessionIds = emptySet()
        compose.runOnIdle { vm.selectSession("chat-b") }
        await { vm.chat.value.sessionId == "chat-b" && vm.chat.value.status != denied && vm.chat.value.raw.length() > 0 }
        await { vm.composer.value.text == draft + typed }
        // Access is back: Send and Attach work again.
        await { compose.onAllNodes(hasTestTag("message-send") and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("composer-attach").assertIsEnabled()
        receipts += "A chat Hermes refuses to open stays that chat: its draft stays in the composer, what is typed there is saved with it, and the chat opens again with the latest draft."
    }

    @Test fun selectingTheCurrentSettingsDestinationClosesTheDrawerWithoutAddingBackHistory() = withFixture { vm, _ ->
        compose.runOnIdle { vm.composer(TextFieldValue("Keep this draft")); vm.more("") }
        compose.onNodeWithTag("navigation-toggle").performClick()
        compose.onNodeWithTag("navigation-settings").performScrollTo().performClick()
        compose.runOnIdle { assertFalse("Current destination must dismiss the menu", vm.ui.value.showSessions) }
        compose.runOnIdle { vm.backFromSettings() }
        assertEquals("Chat", vm.ui.value.tab)
        assertEquals("Keep this draft", vm.composer.value.text)
    }

    @Test fun connectionSummaryAndSignOutRequireTheExplicitConfirmation() = withFixture { vm, fixture ->
        compose.runOnIdle { vm.more("Connection") }
        compose.onNode(hasText(fixture.scope.owner) and hasAnyAncestor(hasTestTag("settings-connection-page")), useUnmergedTree = true).assertExists()
        compose.onNode(hasText(fixture.scope.profile) and hasAnyAncestor(hasTestTag("settings-connection-page")), useUnmergedTree = true).assertExists()
        compose.onNodeWithText("Technical details").assertDoesNotExist()
        compose.onNodeWithText("Account identifier").assertDoesNotExist()
        // Chat join (rules20): the Connection page is a lazy list, and with the plugin's health shown (CACHEFIX-B's fixture route) its lower rows are
        // not composed until the list scrolls to them.
        compose.onNodeWithTag("settings-connection-page").performScrollToNode(hasText("Sign out", ignoreCase = true))
        compose.onNodeWithText("Sign out", ignoreCase = true).performScrollTo().performClick()
        compose.onNodeWithText("Sign out of Beacon").assertExists()
        compose.onNodeWithText("Cancel").performClick()
        assertTrue(vm.ui.value.authenticated)
        compose.onNodeWithTag("settings-connection-page").performScrollToNode(hasText("Sign out", ignoreCase = true))
        compose.onNodeWithText("Sign out", ignoreCase = true).performScrollTo().performClick()
        compose.onAllNodesWithText("Sign out", ignoreCase = true, useUnmergedTree = true).onLast().performClick()
        await { !vm.ui.value.authenticated && vm.client == null }
        assertFalse(app.calls.state.value.active)
        receipts += "Connection details disclose only on request; cancel keeps the account, and confirmed sign-out clears native authority."
    }

    @Test fun connectionListsThisPhoneAndOtherPhonesAndRemovesOnlyAnotherPhoneAfterConfirming() = withFixture { vm, fixture ->
        val pairing = app.getSharedPreferences("native-pairing", android.content.Context.MODE_PRIVATE)
        val key = NativePairing.accountKey(fixture.scope)
        val prior = pairing.getString(key, null)
        fixture.pairedDevices += json("device_id" to "device-123", "name" to "Pixel 9", "last_seen" to "2026-10-24T10:00:00Z")
        fixture.pairedDevices += json("device_id" to "device-other", "name" to "Galaxy Fold", "last_seen" to "2026-10-23T09:00:00Z")
        pairing.edit().putString(key, "device-123").commit()
        try {
            compose.runOnIdle { vm.more("Connection") }
            await { compose.onAllNodesWithText("Galaxy Fold").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText("This phone").performScrollTo().assertIsDisplayed()
            compose.onNodeWithText("Pixel 9").assertIsDisplayed()
            // Chat join (rules20): the lazy Connection list scrolls to it first (the plugin's health block above it, CACHEFIX-B's fixture route).
            compose.onNodeWithTag("settings-connection-page").performScrollToNode(hasText("Other phones"))
            compose.onNodeWithText("Other phones").assertIsDisplayed()
            // Each phone keeps its own id; this phone leaves with Sign out, so it has no Remove.
            compose.onNodeWithTag("settings-device-device-123").assertExists()
            compose.onNodeWithTag("settings-device-device-other").assertExists()
            compose.onNodeWithTag("settings-device-remove-device-123").assertDoesNotExist()
            compose.onNodeWithTag("settings-device-remove-device-other").performScrollTo().performClick()
            compose.onNodeWithText("Remove Galaxy Fold?").assertIsDisplayed()
            compose.onNodeWithText("It stops getting calls and alerts from Beacon.").assertIsDisplayed()
            compose.onNodeWithText("Cancel").performClick()
            assertEquals(2, fixture.pairedDevices.size)
            compose.onNodeWithTag("settings-device-remove-device-other").performScrollTo().performClick()
            compose.onNodeWithTag("settings-device-remove-confirm").performClick()
            await { fixture.pairedDevices.none { it.string("device_id") == "device-other" } }
            await { compose.onAllNodesWithText("Galaxy Fold").fetchSemanticsNodes().isEmpty() }
            compose.onNodeWithText("Pixel 9").assertExists()
            receipts += "Connection lists this phone and each other linked phone by its own id; only another phone can be removed, and only after the confirm dialog."
        } finally {
            if (prior == null) pairing.edit().remove(key).commit() else pairing.edit().putString(key, prior).commit()
        }
    }

    @Test fun aHeldDevicesListCannotRemoveTheReplacementPhone() = checkHeldDevicesList(relinkBeforeReply = true)

    @Test fun aHeldDevicesRefusalIsIgnoredBetweenLinks() = checkHeldDevicesList(relinkBeforeReply = false)

    @Test fun startupDevicesPrefetchCannotPublishAResultFromBeforeRepairing() = withFixture { vm, fixture -> withStallLink(fixture.client) {
        val client = fixture.client
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        // Re-pair to the same fixture device ID. Only the issuing generation distinguishes the lists.
        fixture.deviceListReply = {
            entered.countDown()
            check(release.await(8, java.util.concurrent.TimeUnit.SECONDS))
            200 to json("devices" to JSONArray().put(json("device_id" to "retired-result", "name" to "Retired device")))
        }
        try {
            runBlocking {
                vm.screens.open(fixture.scope)
                val read = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Main).async { vm.prefetchDevices(client) }
                try {
                    assertTrue(entered.await(5, java.util.concurrent.TimeUnit.SECONDS))
                    NativePairing.clearDeviceId(app, fixture.scope)
                    val linkOnly = client.detachedForLogout()
                    try { assertEquals("device-123", NativePairing.link(app, linkOnly)) } finally { linkOnly.closeNative() }
                    fixture.deviceListReply = null
                    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) { vm.prefetchDevices(client) }
                    val current = requireNotNull(vm.data.value[dev.hermes.android.data.PAIRED_DEVICES_KEY]).toString()
                    assertTrue("current-link prefetch published its own list", "retired-result" !in current)
                    release.countDown()
                    kotlinx.coroutines.withTimeout(5_000) { read.await() }
                    assertEquals("a retired link's result must not replace the Devices snapshot", current, vm.data.value[dev.hermes.android.data.PAIRED_DEVICES_KEY]?.toString())
                    assertEquals("a retired link's result must not replace the cached Devices list", current,
                        vm.screens.get(fixture.scope, dev.hermes.android.data.PAIRED_DEVICES_KEY)?.toString())
                } finally { release.countDown(); read.cancel() }
            }
        } finally { fixture.deviceListReply = null }
    } }

    private fun checkHeldDevicesList(relinkBeforeReply: Boolean) = withFixture { vm, fixture -> withStallLink(fixture.client) {
        val scope = fixture.scope
        val previousId = "retired-devices-fixture"
        val prefs = app.getSharedPreferences("native-pairing", android.content.Context.MODE_PRIVATE)
        check(prefs.edit().putString(NativePairing.accountKey(scope), previousId).commit())
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        fixture.deviceListReply = { device ->
            if (device != previousId) null else {
                entered.countDown()
                check(release.await(10, java.util.concurrent.TimeUnit.SECONDS))
                if (relinkBeforeReply) 200 to json("devices" to JSONArray()) else 403 to json("code" to "device_removed")
            }
        }
        fun pairReplacement() {
            val linkOnly = fixture.client.detachedForLogout()
            try { assertEquals("device-123", runBlocking { NativePairing.link(app, linkOnly) }) }
            finally { linkOnly.closeNative() }
        }
        try {
            compose.runOnIdle { vm.more("Connection") }
            compose.onNodeWithTag("settings-connection-page").performScrollToNode(hasTestTag("settings-section:Devices"))
            compose.waitUntil(5_000) { entered.count == 0L }
            NativePairing.clearDeviceId(app, scope)
            if (relinkBeforeReply) pairReplacement()
            release.countDown()
            compose.waitUntil(10_000) {
                compose.onAllNodesWithTag("devices-removed").fetchSemanticsNodes().isNotEmpty() ||
                    runCatching { compose.onNodeWithTag("settings-devices-refresh").assertIsEnabled() }.isSuccess
            }
            compose.onAllNodesWithTag("devices-removed").assertCountEquals(0)
            if (!relinkBeforeReply) pairReplacement()
            assertEquals("device-123", NativePairing.deviceId(app, scope))
        } finally {
            release.countDown()
            fixture.deviceListReply = null
        }
    } }

    @Test fun appearanceChatAndLicenseControlsHaveWorkingChoicesAndRetainStoredPreferences() = withFixture { vm, _ ->
        compose.runOnIdle { vm.more("Appearance") }
        fun choice(label: String, value: String) {
            compose.onNodeWithTag("choice-option:$label:$value").performScrollTo().performClick()
        }
        for (theme in listOf("light", "dark", "system")) { choice("Theme", theme); await { vm.preferences.value.theme == theme } }
        for (skin in NativeSkins) { compose.onNodeWithTag("skin-option:$skin").performScrollTo().performClick(); await { vm.preferences.value.skin == skin } }
        // Text size, language, text direction and motion belong to the phone's own settings.
        for (removed in listOf("Text size", "Language", "Reduce motion", "Right-to-left layout")) compose.onAllNodesWithText(removed, substring = true).assertCountEquals(0)
        capture("audit-appearance")
        compose.runOnIdle { vm.more("Settings") }
        choice("Send shortcut", "ctrl_enter")
        await { vm.data.value["profile-settings"]?.string("send_key") == "ctrl_enter" }
        for (label in listOf("Format your messages", "Show thinking")) compose.onNode(hasText(label) and isToggleable()).performScrollTo().performClick()
        await { vm.data.value["profile-settings"]?.optBoolean("render_user_markdown") == false && vm.data.value["profile-settings"]?.optBoolean("show_thinking") == false }
        compose.runOnIdle { vm.more("Licenses") }
        for (document in listOf("hermes-LICENSE.txt", "conduit-LICENSE.txt", "androidsvg-LICENSE.txt", "androidsvg-NOTICE.txt", "jlatexmath-LICENSE.txt", "jlatexmath-COPYING.txt", "rich/MERMAID-LICENSE", "rich/JSOUP-LICENSE", "rich/CORE-JS-LICENSE", "hermes-mobile-app-LICENSE.txt")) {
            compose.onNodeWithTag("licenses-page").performScrollToNode(hasTestTag("license-document-$document"))
            compose.onNodeWithTag("license-document-$document").performClick()
            val expected = app.assets.open(if (document.startsWith("rich/")) document else "licenses/$document").bufferedReader().use { it.readText().take(80) }
            await { compose.onAllNodes(hasText(expected, substring = true)).fetchSemanticsNodes().isNotEmpty() }
            androidx.test.espresso.Espresso.pressBack()
        }
        receipts += "Appearance choices persist every shipped skin and theme (text size, language, direction and motion follow the phone); chat preferences and every bundled license document control were executed."
        capture("audit-licenses")
    }

    @Test fun voiceSettingsPersistOnThePhoneWithoutStartingACall() = withFixture { vm, fixture ->
        val store = VoiceKeyStore(app)
        val providers = listOf("gemini", "grok", "openai")
        val previousProvider = store.settings().provider
        val previousSelections = providers.associateWith { store.settings(it) }
        val previousKeys = providers.associateWith { store.key(it) }
        val previousLoader = VoiceCatalogCache.loader
        try {
            // Offline: the built-in lists stand in for the provider catalogs.
            VoiceCatalogCache.loader = { _, _ -> VoiceCatalog() }
            providers.forEach { store.saveKey(it, "fixture-$it-key") }
            compose.runOnIdle { vm.more("Beacon") }
            for (provider in listOf("grok", "gemini")) {
                // Change opens the provider list; Continue commits the choice because its key is saved.
                compose.onNodeWithTag("voice-provider-change").performScrollTo().performClick()
                compose.onNodeWithTag("voice-model-$provider").performScrollTo().performClick()
                compose.onNodeWithTag("setup-voice-continue").performScrollTo().performClick()
                await { store.settings().provider == provider }
                val before = store.settings(provider)
                // The stored and requested voice id keeps the provider's spelling.
                val choices = if (provider == "grok") listOf("eve", "ara", "rex", "sal", "leo") else listOf("Puck", "Charon", "Kore", "Fenrir", "Aoede", "Leda", "Orus", "Zephyr")
                val voice = choices.first { it != before.voice }
                // The voice list comes in with the next step's animation; wait until it is settled before scrolling to it.
                compose.waitUntil(5_000) { compose.onAllNodesWithTag("voice-option-voice-$voice").fetchSemanticsNodes().isNotEmpty() }
                compose.onNodeWithTag("voice-option-voice-$voice").performScrollTo().performClick()
                await { store.settings(provider).voice == voice }
                compose.onNodeWithTag("voice-option-voice-$voice").assertIsSelected()
                val currentPersonality = store.settings(provider).personality
                val personality = if (currentPersonality == "concise") "warm" else "concise"
                compose.onNodeWithTag("voice-option-personality-$personality").performScrollTo().performClick()
                await { store.settings(provider).personality == personality }
            }
            assertFalse(fixture.requests.any { it.string("path").endsWith("/voice-settings") && it.string("method") != "GET" })
        } finally {
            VoiceCatalogCache.loader = previousLoader
            providers.forEach { provider -> previousKeys[provider]?.let { store.saveKey(provider, it) } ?: store.removeKey(provider) }
            previousSelections.values.forEach(store::setSelection)
            store.setSelection(previousSelections.getValue(previousProvider))
        }
        assertFalse(app.calls.state.value.active)
        assertNull(app.calls.service)
        receipts += "Gemini/Grok voice and personality choices persist in phone storage without server voice-settings writes or starting a call."
        capture("audit-voice-settings")
    }

    @Test fun conversationManagementBranchesArchivesAndDeletesOnlyAnIdleOwnedConversation() = withFixture { vm, fixture ->
        fun menu(label: String) {
            compose.onNodeWithContentDescription("Chat actions").performClick()
            if (label in dev.hermes.android.ui.conversationMoreActions) compose.onNodeWithTag("conversation-more").performScrollTo().performClick()
            compose.onNodeWithTag("conversation-action:$label").performScrollTo().performClick()
        }
        menu("Archive")
        await { fixture.sessions.getValue("chat-a").getJSONObject("info").optBoolean("hidden") && vm.chat.value.raw.optBoolean("archived") }
        compose.onNodeWithContentDescription("Chat actions").performClick()
        compose.onNodeWithText("Unarchive").performScrollTo().performClick()
        await { !fixture.sessions.getValue("chat-a").getJSONObject("info").optBoolean("hidden") && !vm.chat.value.raw.optBoolean("archived") }
        menu("Compress context")
        await { vm.ui.value.notice == "Nothing to shorten." }
        menu("Branch")
        compose.onNode(hasSetTextAction() and hasText("Branch title")).performTextReplacement("Branch for audit")
        compose.onNodeWithText("Save", useUnmergedTree = true).performClick()
        await { vm.chat.value.sessionId.startsWith("branch-") && vm.chat.value.messages.size == 2 }
        val branch = vm.chat.value.sessionId
        assertEquals(2, fixture.sessions.getValue("chat-a").getJSONArray("messages").length())
        menu("Rename")
        compose.onNode(hasSetTextAction() and hasText("Chat name *")).performTextReplacement("Renamed branch")
        compose.onNodeWithText("Save", useUnmergedTree = true).performClick()
        await { vm.chat.value.title == "Renamed branch" }
        menu("Undo last turn")
        // Owner-Hermes check of F9, W2: the confirm is titled with the menu's words, not the action's id.
        await { compose.onAllNodesWithText("Undo last message").fetchSemanticsNodes().isNotEmpty() }
        compose.onAllNodesWithText("Undo last turn").assertCountEquals(0)
        compose.onNodeWithText("Undo", useUnmergedTree = true).performClick()
        await { vm.chat.value.messages.isEmpty() && vm.chat.value.raw.string("session_id") == branch }
        fixture.sessions.getValue(branch).put("running", true)
        menu("Delete conversation")
        await { compose.onAllNodesWithText("Delete chat").fetchSemanticsNodes().isNotEmpty() }
        compose.onAllNodesWithText("Delete conversation").assertCountEquals(0)
        compose.onNodeWithText("Delete", useUnmergedTree = true).performClick()
        await { vm.ui.value.error == "Stop the reply before deleting this chat." }
        assertNull("The delete dialog closes at the tap", vm.form.value)
        await { vm.submittingForm.value.isBlank() }
        assertTrue(fixture.sessions.containsKey(branch))
        assertFalse(fixture.closedSessions.contains(branch))
        fixture.sessions[branch] = fixture.sessions.getValue(branch).copy().put("running", false)
        fixture.deleteMissingAfterClose = true
        menu("Delete conversation")
        await { compose.onAllNodesWithText("Delete chat").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Delete", useUnmergedTree = true).assertIsEnabled()
        compose.onNodeWithText("Delete", useUnmergedTree = true).performClick()
        try { await { !fixture.sessions.containsKey(branch) && vm.chat.value.sessionId != branch && !vm.ui.value.newChatOpening } }
        catch (error: Throwable) {
            val calls = fixture.requests.map { it.string("method", it.string("path")) }.takeLast(10)
            throw AssertionError("Delete recovery: present=${fixture.sessions.containsKey(branch)} id=${vm.chat.value.sessionId} opening=${vm.ui.value.newChatOpening} form=${vm.form.value?.error} error=${vm.ui.value.error} requests=$calls", error)
        }
        assertTrue(fixture.closedSessions.contains(branch))
        assertFalse(fixture.requests.any { it.string("path").startsWith("/api/plugins/beacon/mobile/sessions/") && it.string("path").endsWith("/reserve") })
        assertEquals(2, fixture.sessions.getValue("chat-a").getJSONArray("messages").length())
        assertTrue(fixture.sessions.containsKey("chat-b"))
        receipts += "Conversation archive/unarchive, compression result, branch/rename/undo and deletion use native receipts. Active work refuses deletion; an already-missing chat after confirmed close counts as deleted without the optional plugin."
        capture("audit-conversation-management")
    }

    @Test fun skillEditorBackReturnsOneLevelAndKeepsUnsubmittedInstructions() = withFixture { vm, fixture ->
        compose.runOnIdle { vm.more("Skills") }
        await { vm.phoneSettings.skills.value.skills.isNotEmpty() && !vm.phoneSettings.skills.value.loading }
        compose.onNodeWithTag("skills-filter-on").performScrollTo().performClick()
        compose.onNodeWithTag("skills-filter-needs-setup").performClick()
        compose.onNodeWithText("No matching skills").assertExists()
        compose.onNodeWithTag("skills-filter-all").performClick()
        compose.onNodeWithTag("skill-row-travel-planning").performScrollTo().performClick()
        await { vm.phoneSettings.skills.value.content != null }
        compose.onNodeWithTag("skill-edit").performScrollTo().performClick()
        compose.onNodeWithContentDescription("Back").performClick()
        assertFalse(vm.phoneSettings.skills.value.editing)
        assertNotNull("Back from editor should keep the skill detail open", vm.phoneSettings.skills.value.selected)
        compose.onNodeWithTag("skill-edit").performScrollTo().performClick()
        compose.onNode(hasSetTextAction() and hasText("Skill instructions")).performScrollTo().performTextReplacement("Unsaved instructions")
        androidx.test.espresso.Espresso.closeSoftKeyboard()
        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithText("Keep editing").performClick()
        assertEquals("Unsaved instructions", vm.phoneSettings.skills.value.draft)
        compose.onNodeWithContentDescription("Back").performClick()
        clickDiscardChanges()
        assertNotNull(vm.phoneSettings.skills.value.selected)
        assertEquals(fixture.skillText, vm.phoneSettings.skills.value.content?.content)
        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithContentDescription("Enable travel-planning").performScrollTo().performClick()
        await { !fixture.skillEnabled && !vm.phoneSettings.skills.value.loading }
        compose.onNodeWithContentDescription("Enable travel-planning").performClick()
        await { fixture.skillEnabled && !vm.phoneSettings.skills.value.loading }
        receipts += "Skills filters, open, clean Back, dirty Back/keep/discard, All skills and enable/disable use the native controller without saving a discarded edit."
        capture("audit-skills")
    }

    @Test fun memoryTabsReadExplanationSaveConflictAndCancelRetainTheRightDocument() = withFixture { vm, fixture ->
        compose.runOnIdle { vm.more("Memory") }
        await { vm.phoneSettings.memory.value.documents.size == 2 && !vm.phoneSettings.memory.value.loading }
        compose.onNodeWithText("How memory works").performScrollTo().performClick()
        compose.onNodeWithText("Hide how memory works").performClick()
        compose.onNodeWithText("About you").performScrollTo().performClick()
        compose.onNodeWithText("Edit about you").performScrollTo().performClick()
        compose.onNode(hasSetTextAction() and hasText("Edit about you")).performTextReplacement("Prefers evidence and clear answers.")
        androidx.test.espresso.Espresso.closeSoftKeyboard()
        compose.onNodeWithContentDescription("Refresh memory").assertIsNotEnabled()
        fixture.rejectMemorySave = true
        compose.onNodeWithText("Save notes").performScrollTo().performClick()
        await { vm.phoneSettings.memory.value.error.isNotBlank() }
        assertEquals("Prefers evidence and clear answers.", vm.phoneSettings.memory.value.draft)
        assertEquals("Synthetic owner", fixture.memoryNotes["user"])
        fixture.rejectMemorySave = false
        compose.onNodeWithText("Save notes").performScrollTo().performClick()
        // The editor closes when the app takes the save; the fixture sees it a request later. Wait for the saved note too.
        await { vm.phoneSettings.memory.value.editing.isBlank() && fixture.memoryNotes["user"] == "Prefers evidence and clear answers." }
        assertEquals("Prefers evidence and clear answers.", fixture.memoryNotes["user"])
        assertEquals("Prefers quiet places", fixture.memoryNotes["memory"])
        compose.onNodeWithText("Agent notes").performScrollTo().performClick()
        compose.onNodeWithText("Edit agent notes").performScrollTo().performClick()
        compose.onNode(hasSetTextAction() and hasText("Edit agent notes")).performTextReplacement("Discard this draft")
        androidx.test.espresso.Espresso.closeSoftKeyboard()
        compose.onNodeWithText("Cancel edit").performScrollTo().performClick()
        compose.onNodeWithText("Keep editing").performClick()
        compose.onNodeWithText("Cancel edit").performScrollTo().performClick()
        clickDiscardChanges()
        compose.onNodeWithContentDescription("Refresh memory").performClick()
        await { !vm.phoneSettings.memory.value.loading }
        assertEquals("Prefers quiet places", fixture.memoryNotes["memory"])
        receipts += "Memory tabs, explanation, edit/save/conflict retry, cancel/keep/discard and refresh preserve the selected document and native acknowledgement."
        capture("audit-memory")
    }

    @Test fun toolAndConnectionControlsChangeNativeStateAndShowVerifiedTools() = withFixture { vm, fixture ->
        compose.runOnIdle { vm.more("Tools & commands") }
        await { vm.data.value["native-tools"] != null }
        compose.onNodeWithText("View tools · 1").performScrollTo().performClick()
        compose.onNodeWithText("web_search").assertExists()
        compose.onNodeWithText("Hide tools").performClick()
        compose.onNode(hasText("Web research") and isToggleable()).performScrollTo().performClick()
        await { !fixture.toolEnabled && "native-tools" !in vm.refreshing.value }
        compose.onNode(hasText("Web research") and isToggleable()).performClick()
        await { fixture.toolEnabled && "native-tools" !in vm.refreshing.value }
        compose.onNode(hasSetTextAction() and hasText("Search tools")).performScrollTo().performTextReplacement("no-match")
        compose.onNodeWithText("No matches").assertExists()
        androidx.test.espresso.Espresso.closeSoftKeyboard()
        compose.onNodeWithTag("tools-commands").performScrollTo().performClick()
        await { vm.ui.value.morePage == "Commands" }
        compose.onNodeWithContentDescription("Refresh commands").performClick()
        compose.onNode(hasSetTextAction() and hasText("Search commands")).performTextReplacement("help")
        compose.onNodeWithText("/help").performScrollTo().performClick()
        assertEquals("/help ", vm.composer.value.text)
        assertFalse(fixture.requests.any { it.string("method") == "chat.send" })
        compose.runOnIdle { vm.more("MCP servers") }
        await { vm.data.value["native-mcp"] != null }
        compose.onNodeWithTag("tool-test:fixture_mcp").performScrollTo().performClick()
        await { vm.data.value["mcp-test:fixture_mcp"] != null }
        compose.onNodeWithText("View tools · 1").performScrollTo().performClick()
        compose.onNodeWithText("read_fixture").assertExists()
        compose.onNode(hasText("fixture_mcp") and isToggleable()).performScrollTo().performClick()
        await { !fixture.connectionEnabled && "native-mcp" !in vm.refreshing.value }
        compose.onNode(hasText("fixture_mcp") and isToggleable()).performClick()
        await { fixture.connectionEnabled && "native-mcp" !in vm.refreshing.value }
        receipts += "Tool groups and MCP search, enable/disable, test connection, tool disclosures and command preparation use real callbacks; selecting a command never sends it."
        capture("audit-connections")
    }

    @Test fun profileAndServerSettingsHaveCompleteNativeNavigationAndConfirmation() = withFixture { vm, fixture ->
        compose.runOnIdle { vm.more("Profiles") }
        await { vm.phoneSettings.bots.value.profiles.isNotEmpty() && !vm.phoneSettings.bots.value.loading }
        compose.onNodeWithTag("profile-open:default").performScrollTo().performClick()
        await { vm.phoneSettings.bots.value.selected != null && !vm.phoneSettings.bots.value.loading }
        // Owner, 4 Nov 2026: the instructions preview opens the whole text to edit, and Save keeps it in Hermes.
        compose.onNodeWithTag("profile-instructions").performScrollTo().assertTextContains("Check sources before answering.").performClick()
        compose.onNodeWithTag("profile-instructions-field").performTextReplacement("Check two sources before answering.")
        compose.onNodeWithTag("profile-instructions-save").performClick()
        await { fixture.profileSoul == "Check two sources before answering." }
        compose.waitUntil(10_000) { compose.onAllNodesWithTag("profile-instructions-editor").fetchSemanticsNodes().isEmpty() }
        compose.onNodeWithTag("profile-instructions").performScrollTo().assertTextContains("Check two sources before answering.")
        compose.onNodeWithTag("profile-description").performScrollTo().assertTextContains("Synthetic assistant").performClick()
        compose.onNodeWithTag("edit-role-field").performTextReplacement("Answers with sources")
        compose.onNodeWithTag("edit-role-save").performClick()
        await { fixture.profileDescription == "Answers with sources" }
        compose.waitUntil(10_000) { compose.onAllNodesWithTag("edit-role-field").fetchSemanticsNodes().isEmpty() }
        compose.onNodeWithTag("profile-description").performScrollTo().assertTextContains("Answers with sources")
        compose.onNodeWithTag("profile-model").performScrollTo().performClick()
        await { vm.phoneSettings.bots.value.editing }
        val modelList = compose.onAllNodes(hasScrollToNodeAction()).fetchSemanticsNodes().maxBy { it.boundsInRoot.right }
        compose.onNode(SemanticsMatcher("Profile model settings list") { it.id == modelList.id })
            .performScrollToNode(hasTestTag("profile-model-custom"))
        compose.onNodeWithTag("profile-model-custom").performClick()
        compose.onNode(hasSetTextAction() and hasText("Model ID")).performScrollTo().performTextReplacement("next-model")
        androidx.test.espresso.Espresso.closeSoftKeyboard()
        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithText("Keep editing").performClick()
        compose.onNodeWithText("Save default model").performScrollTo().performClick()
        await { fixture.profileModel == "next-model" && !vm.phoneSettings.bots.value.editing }
        compose.onNodeWithTag("profile-skills").performScrollTo().performClick()
        await { vm.ui.value.morePage == "Skills" }
        compose.runOnIdle { vm.more("Health") }
        await { vm.phoneSettings.server.value.version == "fixture" && !vm.phoneSettings.server.value.loading }
        compose.onNodeWithContentDescription("Refresh").performClick()
        compose.runOnIdle { vm.more("Logs") }
        await { !vm.phoneSettings.server.value.loading }
        for ((file, label) in listOf("errors" to "Errors", "agent" to "Agent", "gateway" to "Gateway", "gui" to "App", "desktop" to "Desktop", "mcp" to "MCP")) {
            compose.onNodeWithText(label).performScrollTo().performClick()
            await { vm.phoneSettings.server.value.logFile == file && !vm.phoneSettings.server.value.loading }
        }
        compose.onNode(hasSetTextAction() and hasText("Search log entries")).performScrollTo().performTextReplacement("none")
        androidx.test.espresso.Espresso.closeSoftKeyboard()
        compose.onNodeWithContentDescription("Refresh").performClick()
        compose.runOnIdle { vm.more("Session checkpoints") }
        await { !vm.phoneSettings.server.value.loading }
        compose.onNodeWithText("No backups yet.").assertExists()
        compose.runOnIdle { vm.more("Server updates") }
        await { vm.phoneSettings.server.value.update != null && !vm.phoneSettings.server.value.loading }
        compose.onNodeWithText("Check now").performClick()
        await { !vm.phoneSettings.server.value.loading }
        compose.onNodeWithTag("server-update-apply").performScrollTo().performClick()
        compose.onNodeWithText("Cancel").performClick()
        assertFalse(fixture.updateApplied)
        compose.onNodeWithTag("server-update-apply").performScrollTo().performClick()
        compose.onNodeWithText("Apply update").performClick()
        await { vm.phoneSettings.server.value.outcome == "success" }
        assertTrue(fixture.updateApplied)
        compose.onNodeWithText("Server update completed").performScrollTo().assertExists()
        receipts += "Profile behavior, model edit/keep/save, cross-page return, health/log categories/search, checkpoints and server-update cancel/apply/result exercised on isolated native responses."
        capture("audit-server-update")
    }

    @Test fun profileDisplayNamesReachSettingsConnectionAssistantAndProfiles() = withFixture { vm, fixture ->
        // The assistant uses a different profile than the chats, so both labels are checked.
        runBlocking { app.preferences.edit { it[stringPreferencesKey("assistant_profile")] = "coder"; it[stringPreferencesKey("assistant_name")] = "Beacon" } }
        await { vm.preferences.value.assistantProfile == "coder" && vm.preferences.value.assistantName == "Beacon" }
        showProfileDisplayNames(vm, fixture)
        compose.runOnIdle { vm.more("") }
        await { vm.ui.value.tab == "More" && vm.ui.value.morePage.isBlank() }
        // Hub rows keep their compatibility tags (Connection is settings-connection).
        fun summary(tag: String, text: String, substring: Boolean = false) = compose.onNode(hasText(text, substring = substring) and hasAnyAncestor(hasTestTag(tag)), useUnmergedTree = true)
        summary("settings-connection", "Personal profile", substring = true).assertExists()
        summary("settings-connection", "Connected").assertExists()
        summary("settings-row:Profiles", "Personal profile", substring = true).assertExists()
        summary("settings-row:Assistant", "Beacon · Code profile").assertExists()

        compose.runOnIdle { vm.more("Connection") }
        compose.onNode(hasText("Personal profile") and hasAnyAncestor(hasTestTag("settings-connection-page")), useUnmergedTree = true).assertExists()
        compose.runOnIdle { vm.more("Assistant") }
        compose.onNode(hasText("Profile") and hasText("Code profile")).assertExists()
        compose.onNode(hasText("Code profile") and hasAnyAncestor(hasTestTag("settings-section:What needs you")), useUnmergedTree = true).assertExists()
        compose.runOnIdle { vm.more("Profiles") }
        await { vm.phoneSettings.bots.value.profiles.isNotEmpty() && !vm.phoneSettings.bots.value.loading }
        // The closed drawer's profile switcher shows the same name.
        compose.onNode(hasText("Personal profile") and !hasAnyAncestor(hasTestTag("navigation-menu"))).assertExists()
        compose.runOnIdle { vm.tab("Tasks") }
        await { vm.data.value["crons"]?.rows("jobs")?.isNotEmpty() == true }
        compose.onNode(hasText("Personal profile · ", substring = true) and hasAnyAncestor(hasTestTag("schedule-card:task-a")), useUnmergedTree = true).assertExists()
        compose.runOnIdle { vm.tab("Chat") }
        compose.onNodeWithTag("composer-approvals").performClick()
        compose.onNodeWithTag("approvals-menu").assertExists()
        // R6M moved policy changes to profile Settings; this menu describes the chat's bypass.
        compose.onNodeWithText("Approvals in this chat").assertExists()
        await { vm.data.value["picker:approvals"]?.let { it.string("scope_key") == fixture.scope.key && it.string("session_id") == vm.chat.value.sessionId } == true && "picker:approvals" !in vm.refreshing.value }
        compose.onNodeWithContentDescription("Approvals: Ask for risky ones").assertExists()
        compose.onNodeWithTag("approval-ask").assertTextContains("Ask for risky ones").assertIsSelected()
    }

    @Test fun botOverviewKeepsUnsupportedMembershipAndConfirmedDeletionExplicit() = withFixture { vm, fixture ->
        fixture.botProfiles = listOf("default", "coder", "academic")
        compose.runOnIdle { vm.navigate("Bots") }
        await { vm.botMode.state.value.bots.size == 3 && !vm.ui.value.botModeSwitching }
        compose.onNodeWithText("Create shared space").assertDoesNotExist()
        compose.onNode(hasText("Shared workspace") and hasAnyAncestor(hasTestTag("bot-mode-home"))).performScrollTo().performClick()
        await { vm.botMode.state.value.selectedSpace == "fixture-room" && !vm.botMode.state.value.loading }
        compose.runOnIdle { vm.botMode.draft("Keep this team draft") }
        compose.onNodeWithContentDescription("Shared-space actions").performClick()
        compose.onNodeWithText("Change bots unavailable").assertDoesNotExist()
        compose.onNodeWithText("Edit shared space").performClick()
        compose.onNodeWithText("Change bots unavailable").assertDoesNotExist()
        compose.onNode(hasText("Create another space") and hasAnyAncestor(isDialog())).assertExists()
        compose.onNodeWithText("Cancel").performClick()
        assertEquals(setOf("default", "coder"), vm.botMode.state.value.members.toSet())
        assertEquals("Keep this team draft", vm.botMode.state.value.draft)
        assertFalse(fixture.requests.any { it.string("path").endsWith("/members") })
        compose.onNodeWithContentDescription("Shared-space actions").performClick()
        compose.onNodeWithText("Delete shared space").performClick()
        compose.onNodeWithText("Cancel").performClick()
        assertFalse(fixture.roomDeleted)
        compose.onNodeWithContentDescription("Shared-space actions").performClick()
        compose.onNodeWithText("Delete shared space").performClick()
        compose.onNodeWithText("Delete space").performClick()
        await { fixture.roomDeleted && vm.botMode.state.value.selectedSpace.isBlank() }
        assertEquals(1, fixture.requests.count { it.string("path").endsWith("/fixture-room/delete") })
        receipts += "Bot overview navigates directly; unsupported roster edits retain members/draft with no mutation, cancel does not delete, and native disband confirmation removes only the selected room."
        capture("flow-bot-overview")
    }

    @Test fun absentNativeBotCapabilitiesDisableApprovalRenameAndDeletion() = withFixture { vm, fixture ->
        fixture.roomCapabilitiesAvailable = false
        fixture.roomActions += json("kind" to "approval", "task_id" to "task-once", "member_id" to "coder",
            "request_id" to "request-once", "execution_generation" to 1,
            "approval" to json("description" to "Inspect a synthetic file", "choices" to JSONArray(listOf("once", "deny"))))
        compose.runOnIdle { vm.navigate("Bots") }
        await { vm.ui.value.botModeEnabled && !vm.ui.value.botModeSwitching && !vm.botMode.state.value.loading }
        compose.runOnIdle { vm.openBotSpace("fixture-room") }
        await { vm.botMode.state.value.selectedSpace == "fixture-room" && !vm.botMode.state.value.loading }
        compose.onNodeWithText("Couldn't check approvals. Refresh this space.", substring = true).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Allow once").assertDoesNotExist()
        compose.onNodeWithText("Deny").assertDoesNotExist()
        compose.onNodeWithContentDescription("Shared-space actions").performClick()
        compose.onNodeWithText("Can't delete").assertIsNotEnabled()
        compose.onNodeWithText("Edit shared space").performClick()
        compose.onNodeWithText("Save").assertIsNotEnabled()
        compose.onNodeWithText("Cancel").performClick()
        assertFalse(fixture.requests.any { row -> listOf("/action", "/members", "/rename", "/delete").any { row.string("path").endsWith(it) } })
        assertFalse(fixture.roomDeleted)
        assertEquals(1, fixture.roomActions.size)
    }

    @Test fun freshRowsFollowTheTailAndPreserveAnOlderReadingPosition() = withFixture { vm, fixture ->
        val rows = JSONArray((1..42).map { json("row_id" to it, "role" to "assistant", "content" to "Synthetic transcript line $it") })
        fixture.sessions.getValue("chat-b").put("messages", rows)
        compose.runOnIdle { vm.selectSession("chat-b") }
        await { vm.chat.value.sessionId == "chat-b" && vm.chat.value.projectionReady && vm.chat.value.messages.lastOrNull()?.id == "42" }
        fun list() = requireNotNull(dev.hermes.android.ui.TranscriptScrollProbe.state)
        fun waitForViewport(label: String, condition: () -> Boolean) {
            try {
                compose.waitUntil(15_000) { condition() }
            } catch (error: androidx.compose.ui.test.ComposeTimeoutException) {
                val current = list()
                throw AssertionError("$label: last=${vm.chat.value.messages.lastOrNull()?.id}, anchor=${vm.chat.value.anchorId}, " +
                    "count=${current.layoutInfo.totalItemsCount}, visible=${current.layoutInfo.visibleItemsInfo.map { it.key }}", error)
            }
        }
        fun expectTail(id: Int) {
            waitForViewport("Follow row $id") {
                dev.hermes.android.ui.TranscriptScrollProbe.state?.let { current ->
                    !current.canScrollForward && current.layoutInfo.visibleItemsInfo.any { it.key == id.toString() }
                } == true
            }
            // The layout reports the row before its semantics node is marked displayed after an instant follow; wait for that frame.
            try {
                compose.waitUntil(15_000) { runCatching { compose.onNodeWithTag("message-row:$id").assertIsDisplayed() }.isSuccess }
            } catch (error: androidx.compose.ui.test.ComposeTimeoutException) {
                val current = list()
                val reason = runCatching { compose.onNodeWithTag("message-row:$id").assertIsDisplayed() }.exceptionOrNull()?.message
                throw AssertionError("Show row $id: $reason; count=${current.layoutInfo.totalItemsCount}, visible=${current.layoutInfo.visibleItemsInfo.map { it.key }}", error)
            }
            compose.onNodeWithTag("message-row:$id").assertIsDisplayed()
        }
        fun append(id: Int) {
            val oldCount = list().layoutInfo.totalItemsCount
            val row = json("row_id" to id, "role" to "assistant", "content" to "Synthetic transcript line $id")
            compose.runOnIdle {
                rows.put(row)
                val current = vm.chat.value
                flow<ChatState>(vm, "_chat").value = current.copy(
                    raw = current.raw.copy().put("messages", rows),
                    messages = current.messages + Message.from(row, rows.length() - 1, "chat-b"),
                )
            }
            waitForViewport("Append row $id") { list().layoutInfo.totalItemsCount > oldCount }
        }
        expectTail(42)
        append(43)
        expectTail(43)
        repeat(2) { compose.onNodeWithTag("conversation-transcript").performTouchInput { swipeDown() } }
        await { list().canScrollForward && !list().isScrollInProgress && vm.chat.value.anchorId.isNotBlank() }
        val anchor = vm.chat.value.anchorId
        val top = list().firstVisibleItemIndex
        append(44)
        compose.waitForIdle()
        assertEquals(anchor, vm.chat.value.anchorId)
        assertEquals(top, list().firstVisibleItemIndex)
        compose.onNodeWithTag("scroll-to-latest").performClick()
        expectTail(44)
        append(45)
        expectTail(45)
    }

    @Test fun reopeningSavedChatDoesNotResumeAnAgentAndShowsTailImmediately() = withFixture { vm, fixture ->
        val rows = JSONArray((1..45).map { json("role" to "user", "text" to "Saved message $it", "row_id" to it) })
        fixture.sessions.getValue("chat-b").put("messages", rows)
        // A prior live snapshot can be cached; its old runtime id does not authorize a new resume.
        runBlocking { app.cache.write(fixture.scope.session("chat-b"), "session", fixture.snapshot("chat-b").toString()) }
        compose.runOnIdle { vm.selectSession("chat-b") }
        await { vm.chat.value.projectionReady && vm.chat.value.messages.size == 45 }
        compose.onNodeWithText("Saved message 45").assertIsDisplayed()
        compose.onNodeWithText("Saved message 1").assertDoesNotExist()
        assertFalse(fixture.requests.any { it.string("method") in setOf("session.resume", "session.history", "session.create", "prompt.submit") })
        val count = fixture.requests.size
        compose.runOnIdle { vm.more("Appearance"); vm.backFromSettings() }
        compose.onNodeWithText("Saved message 45").assertIsDisplayed()
        assertFalse(fixture.requests.drop(count).any { it.string("method") == "prompt.submit" })
        receipts += "Initial native history is measured at the tail and returning from settings preserves it; reads never resume/create a Hermes agent."
        capture("flow-passive-history-tail")
    }

    @Test fun optionalPluginOutageKeepsStockHistoryBrowsingAndNativeSend() = withFixture { vm, fixture ->
        val passive = setOf("session.resume", "session.history", "session.create", "prompt.submit")
        for ((status, id) in listOf(404 to "chat-b", 500 to "chat-a")) {
            fixture.pluginStatus = status
            fixture.sessions.getValue(id).put("messages", JSONArray((1..3).map { json("id" to it, "role" to "user", "text" to "Stock saved $id $it during plugin $status") }))
            val before = fixture.requests.size
            compose.runOnIdle { vm.selectSession(id) }
            await { vm.chat.value.sessionId == id && vm.chat.value.projectionReady && vm.chat.value.messages.any { it.text == "Stock saved $id 3 during plugin $status" } }
            compose.onNodeWithText("Stock saved $id 3 during plugin $status").assertIsDisplayed()
            val reads = fixture.requests.drop(before)
            assertTrue("History came from the stock route", reads.any { it.string("path") == "/api/sessions/$id/messages" && it.string("profile") == fixture.scope.profile })
            assertTrue("Plugin history routes are not used", reads.none { it.string("path").startsWith("/api/plugins/beacon/mobile/sessions") && !it.string("path").endsWith("/voice-history") })
            assertTrue("Browsing never resumes, creates or sends", reads.none { it.string("method") in passive })
            assertFalse(vm.chat.value.raw.optBoolean("voice_transcripts_available"))
            assertFalse(vm.chat.value.status.contains("Could not load"))
            compose.onNodeWithTag("message-input").performClick().performTextInput("Native send while the plugin is down")
            // Send enables once the history read settles; a loaded device can take a moment.
            await { compose.onAllNodes(hasTestTag("message-send") and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
            val submitsBefore = fixture.requests.count { it.string("method") == "prompt.submit" }
            compose.onNodeWithTag("message-send").performClick()
            if (status == 404) {
                await { fixture.requests.count { it.string("method") == "prompt.submit" } == submitsBefore + 1 }
                val submit = fixture.requests.last { it.string("method") == "prompt.submit" }.getJSONObject("params")
                assertEquals("The native send resumes only the selected conversation", "runtime-$id", submit.string("session_id"))
                assertTrue(submit.string("text").contains("Native send while the plugin is down"))
            } else {
                // A failing plugin must not downgrade the native route (BeaconClient: only an unknown route is "not installed"), so the send is refused in plain words.
                await { vm.ui.value.notice == "Couldn't send the message. Review it and try again." }
                assertEquals("A refused send never reaches Hermes", submitsBefore, fixture.requests.count { it.string("method") == "prompt.submit" })
                // S1 (owner's queue rule): a send that never reached Hermes waits in the box as Not sent, never back in the draft.
                await { vm.chat.value.queued.any { it.text == "Native send while the plugin is down" && it.notSent() } }
                assertEquals("Never back in the composer", "", vm.composer.value.text)
                assertTrue("A plugin outage does not sign the user out", vm.ui.value.authenticated && vm.ui.value.connected)
                // The plugin answers again: Edit brings the words back to the composer and Send connects by itself, with no new sign-in.
                fixture.pluginStatus = null
                compose.onNodeWithTag("queue-edit:${vm.chat.value.queued.single { it.text == "Native send while the plugin is down" }.id}").performClick()
                await { vm.composer.value.text == "Native send while the plugin is down" && vm.chat.value.queued.isEmpty() }
                compose.onNodeWithTag("message-send").performClick()
                await { fixture.requests.count { it.string("method") == "prompt.submit" } == submitsBefore + 1 }
                val resumed = fixture.requests.last { it.string("method") == "prompt.submit" }.getJSONObject("params")
                assertEquals("runtime-$id", resumed.string("session_id"))
                assertTrue(resumed.string("text").contains("Native send while the plugin is down"))
                assertTrue("The recovered send needed no sign-in", vm.ui.value.authenticated)
            }
        }
        receipts += "With the optional plugin returning 404/500, saved history loads from stock /api/sessions routes without resuming an agent; a plugin that is absent (404) still lets a native send resume and submit, a plugin that fails (500) refuses the send in plain words and keeps the draft, and the next send after the plugin recovers goes through without signing in again."
        capture("flow-stock-history-plugin-outage")
    }

    @Test fun sendInFlightShowsTheMessageOnceWithoutTheUnknownOutcomeBanner() = withFixture { vm, fixture ->
        fixture.holdPromptAcknowledgement = true
        try {
            compose.runOnIdle { vm.composer(TextFieldValue("In flight message")); vm.send() }
            await { fixture.requests.any { it.string("method") == "prompt.submit" } }
            // eb63be54 (send-129): the send in flight is drawn in its place as the phone's own copy of its pending record (pendingTimelineCopy).
            compose.waitUntil(5_000) { compose.onAllNodesWithTag("queued-message:${vm.chat.value.uncertain}").fetchSemanticsNodes().isNotEmpty() }
            assertEquals("The message shows once: in the transcript, not again in the composer", 1, compose.onAllNodesWithText("In flight message").fetchSemanticsNodes().size)
            assertEquals("A send still in flight is not an unknown outcome", 0, compose.onAllNodesWithText("Checking whether your last message arrived. Your draft is saved.").fetchSemanticsNodes().size)
            // CHATQA-121 D10: the composer lets go of the sent words at tap time; the send keeps them.
            assertEquals("The composer is free while the message is in flight", "", vm.composer.value.text)
            assertEquals("In flight message", vm.pendingSendText())
            // Typing meanwhile is the next message.
            compose.onNodeWithTag("message-input").performTextInput("Next thought")
            compose.waitUntil(5_000) { vm.composer.value.text == "Next thought" }
        } finally { fixture.releasePromptAcknowledgement() }
        await { vm.chat.value.uncertain.isBlank() && vm.chat.value.streamId.isNotBlank() }
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("sending-message").fetchSemanticsNodes().isEmpty() && compose.onAllNodesWithTag("live-reply").fetchSemanticsNodes().isNotEmpty() }
        assertEquals("Words typed while it was in flight stay for the next message", "Next thought", vm.composer.value.text)
        assertEquals("Sent once", 1, fixture.requests.count { it.string("method") == "prompt.submit" })
    }

    @Test fun queuedPromptWaitsWhenAFinishedTurnsReplyIsNotInHistory() = withFixture { vm, fixture ->
        kotlinx.coroutines.runBlocking { app.cache.delete(fixture.scope.session("chat-a"), "live:runtime-chat-a") }
        val subscriptionsBeforeSend = fixture.streamSubscriptions.get()
        // Hermes saves the prompt when the turn starts...
        compose.runOnIdle { fixture.persistTerminalMessages = true; vm.composer(TextFieldValue("First prompt")); vm.send() }
        await { fixture.requests.any { it.string("method") == "prompt.submit" } && vm.chat.value.streamId == "runtime-chat-a" }
        await { fixture.streamSubscriptions.get() > subscriptionsBeforeSend }
        compose.runOnIdle { vm.composer(TextFieldValue("Queued follow-up")); vm.queue() }
        await { vm.chat.value.queued.singleOrNull()?.text == "Queued follow-up" }
        // ...but this reply never reaches the saved history.
        fixture.persistTerminalMessages = false
        fixture.emitNativeEvent("message.complete", json("text" to "A reply history never saved"))
        // An unconfirmed reply keeps its live output; what matters is that the queue does not advance.
        // Every unproven ending keeps the streamed reply on screen as an ordinary reply, without any internal wording.
        try { await { vm.chat.value.streamId.isBlank() && vm.chat.value.raw.rows("_unconfirmed_replies").any { it.string("text") == "A reply history never saved" } } }
        catch (error: Throwable) { throw AssertionError("Unproven ending not reported: status=${vm.chat.value.status} stream=${vm.chat.value.streamId} queued=${vm.chat.value.queued.map { it.text }} submits=${fixture.requests.count { it.string("method") == "prompt.submit" }}", error) }
        runCatching { compose.waitUntil(3_000) { fixture.requests.count { it.string("method") == "prompt.submit" } > 1 } }
        assertEquals("The queued prompt waits for review", "Queued follow-up", vm.chat.value.queued.single().text)
        assertEquals("Nothing more is sent after an unconfirmed reply", 1, fixture.requests.count { it.string("method") == "prompt.submit" })
        // Where the held message shows (T1): a row of the queue box, never a chat bubble, until it is sent.
        val held = vm.chat.value.queued.single().id
        compose.onNodeWithTag("queue-text:$held").assertIsDisplayed()
        compose.onAllNodesWithTag("queued-message:$held").assertCountEquals(0)
        compose.onAllNodes(hasText("Queued follow-up") and hasAnyAncestor(hasTestTag("conversation-transcript")), useUnmergedTree = true).assertCountEquals(0)
    }

    // Live 2026-10-26: a message sent seconds after the network returned finished in Hermes, but the chat stayed "Working" until the app was backgrounded.
    @Test fun aStreamThatLostItsSubscriptionSettlesFromHistoryWithoutSendingAgain() = withFixture { vm, fixture ->
        field(vm, "streamSilenceMs", 1_500L)
        field(vm, "streamWatchMs", 300L)
        kotlinx.coroutines.runBlocking { app.cache.delete(fixture.scope.session("chat-a"), "live:runtime-chat-a") }
        val subscriptionsBeforeSend = fixture.streamSubscriptions.get()
        compose.runOnIdle { fixture.persistTerminalMessages = true; vm.composer(TextFieldValue("Prompt whose events go astray")); vm.send() }
        await { fixture.requests.any { it.string("method") == "prompt.submit" } && vm.chat.value.streamId == "runtime-chat-a" }
        await { fixture.streamSubscriptions.get() > subscriptionsBeforeSend }
        // Another connection subscribes to the same turn, as an overlapping attach or a reconnect does: Hermes now sends the turn's events there.
        val other = fixture.client.detached()
        try {
            runBlocking { other.nativeSession("chat-a"); other.nativeReplay() }
            fixture.nativeTurnStatus = "idle"
            fixture.emitNativeEvent("message.complete", json("text" to "A reply the first stream never heard"))
            try { await { vm.chat.value.streamId.isBlank() && vm.chat.value.messages.any { it.text == "A reply the first stream never heard" } } }
            catch (error: Throwable) { throw AssertionError("Chat stayed on its stream: status=${vm.chat.value.status} stream=${vm.chat.value.streamId} requests=${recentCalls(fixture)}", error) }
            assertEquals("Settling reads history; it never sends the prompt again", 1, fixture.requests.count { it.string("method") == "prompt.submit" })
            receipts += "A stream another connection took over asks Hermes after a quiet spell and settles the finished turn from history."
        } finally { other.closeNative() }
    }

    @Test fun browsingAChatAcrossWatcherTicksNeverResumesIt() = withFixture { vm, fixture ->
        // The app's rule: reading a chat opens or resumes no native session. The re-arm only asks Hermes about a chat that shows a running turn.
        field(vm, "streamWatchMs", 300L)
        // Opened the normal way, so its watcher runs with the short tick.
        compose.runOnIdle { vm.selectSession("chat-a") }
        await { vm.chat.value.sessionId == "chat-a" && vm.chat.value.projectionReady && vm.chat.value.streamId.isBlank() }
        compose.waitForIdle()
        fun asks() = fixture.requests.count { it.string("method") in setOf("session.resume", "session.active_list") }
        // The open's own reads belong to the open, not to a tick: without authority its effort read looks at Hermes' inventory, once, and again when the
        // chat's row fills in its provider. selectSession on the chat already shown reopens it after the await above, so those looks could land in the window
        // (context-129, on base too; a P4PROBE build showed both). Count from when the row has its provider and the looks have stopped for 2 s; a tick every
        // 300 ms that looked would never let them stop, and the window below still catches it.
        var last = -1; var since = 0L
        runCatching { compose.waitUntil(20_000) {
            asks().let { now -> if (now != last) { last = now; since = android.os.SystemClock.uptimeMillis() } }
            vm.chat.value.raw.string("model_provider").isNotBlank() && android.os.SystemClock.uptimeMillis() - since >= 2_000
        } }
        val before = asks()
        val seen = fixture.requests.size
        // What the chat's effort read is keyed on (ChatScreen re-reads it when these change), at both ends of the window.
        fun keys() = vm.chat.value.let { "${it.projectionReady}/${it.raw.string("model")}/${it.raw.string("model_provider")}/${it.sessionReasoningEffort}/${vm.reasoningSelection}" }
        val keysBefore = keys()
        Thread.sleep(1_500); compose.waitForIdle()
        assertEquals("An idle chat is not resumed or probed on watcher ticks: ${fixture.requests.drop(seen).map { "${it.string("method")} ${it.string("path")}".trim() }} " +
            "all=${fixture.requests.filter { it.string("method") in setOf("session.resume", "session.active_list") }.map { it.string("method") }} keys $keysBefore -> ${keys()}", before, asks())
    }

    @Test fun aRunningTurnInAChatThatWasDeletedElsewhereSaysSoInsteadOfReconnecting() = withFixture { vm, fixture ->
        field(vm, "streamWatchMs", 300L)
        compose.runOnIdle { vm.newChat() }
        await { vm.chat.value.sessionId.startsWith("new-") && vm.chat.value.projectionReady && !vm.ui.value.newChatOpening }
        val stored = vm.chat.value.sessionId
        compose.runOnIdle { vm.composer(TextFieldValue("Still there?")); vm.send() }
        await { fixture.requests.any { it.string("method") == "prompt.submit" } && vm.chat.value.streamId.isNotBlank() && sendAccepted(vm, fixture, stored) }
        @Suppress("UNCHECKED_CAST")
        val streams = BeaconViewModel::class.java.getDeclaredField("streams").apply { isAccessible = true }.get(vm) as MutableMap<String, kotlinx.coroutines.Job>
        val watch = BeaconViewModel::class.java.getDeclaredField("sessionWatch").apply { isAccessible = true }
        fun recoveryReads() = fixture.requests.count { request ->
            request.string("path") == "/api/sessions/$stored" || request.optJSONObject("params")?.string("session_id") == stored
        }
        val (oldWatch, readsBeforeDelete) = compose.runOnIdle {
            val job = checkNotNull(watch.get(vm) as? Job)
            assertTrue(job.isActive)
            streams.values.toList().forEach { it.cancel() }
            streams.clear()
            val before = recoveryReads()
            // Deleted on another device: its runtime and its saved row are gone.
            fixture.reapRuntime(stored)
            fixture.sessions.remove(stored)
            job to before
        }
        await { vm.ui.value.showSessions }
        val readsAtExit = recoveryReads()
        assertNotEquals(stored, vm.chat.value.sessionId)
        assertNotEquals(stored, runBlocking { app.cache.read(fixture.scope, "selected-session") })
        assertTrue("Recovery checked the deleted chat before leaving it", readsAtExit > readsBeforeDelete)
        await { oldWatch.isCompleted }
        compose.waitForIdle()
        assertEquals("Recovery stopped asking for the deleted chat; asked: ${recoveryAsked(fixture, stored)} shells=${rememberedShells(vm)}", readsAtExit, recoveryReads())
        receipts += "A running turn in a chat deleted elsewhere opens the chat list, clears the deleted selection, and stops asking for it."
    }

    // Live 2026-10-27: a new chat's first message finished in Hermes in 4.3 s, but the chat stayed "Working" with Stop for minutes, until the app was backgrounded.
    // The socket that sent the prompt closed at once, no stream socket ever opened, and Hermes dropped the idle runtime a few seconds later.
    // Before the fix nothing re-armed such a chat: a saved history names no running stream and cannot end a turn nobody heard, and the silence watcher lives inside the stream.
    @Test fun aNewChatsFirstReplySettlesWhenNoStreamFollowedItAndHermesDroppedTheRuntime() = withFixture { vm, fixture ->
        compose.runOnIdle { vm.newChat() }
        await { vm.chat.value.sessionId.startsWith("new-") && vm.chat.value.projectionReady && !vm.ui.value.newChatOpening }
        val stored = vm.chat.value.sessionId
        val creatingRuntime = "runtime-$stored"
        fixture.persistTerminalMessages = true
        compose.runOnIdle { vm.composer(TextFieldValue("QA unfolded check. Reply ok.")); vm.send() }
        await { fixture.requests.any { it.string("method") == "prompt.submit" } && vm.chat.value.streamId == creatingRuntime && sendAccepted(vm, fixture, stored) }
        // The stream that should follow the reply is gone, as in the live run.
        @Suppress("UNCHECKED_CAST")
        val streams = BeaconViewModel::class.java.getDeclaredField("streams").apply { isAccessible = true }.get(vm) as MutableMap<String, kotlinx.coroutines.Job>
        compose.runOnIdle { streams.values.toList().forEach { it.cancel() }; streams.clear() }
        // Hermes finishes the turn, then drops the idle runtime: a call naming it now answers 4001, a resume by the stored id mints another.
        fixture.nativeTurnStatus = "idle"
        fixture.retainNativeEvent(creatingRuntime, "message.complete", json("text" to "ok"))
        fixture.reapRuntime(stored)
        fun storedResumes() = fixture.requests.count { it.string("method") == "session.resume" && it.getJSONObject("params").string("session_id") == stored }
        val resumesBefore = storedResumes()
        // Within the silence window (45 s), without leaving the app.
        try { compose.waitUntil(40_000) { vm.chat.value.streamId.isBlank() && vm.chat.value.messages.any { it.text == "ok" } } }
        catch (error: Throwable) {
            // What the app held at the time, so a stuck chat says whether a stream was running, whether the watcher was alive and which submission the chat was following.
            fun held(name: String) = BeaconViewModel::class.java.getDeclaredField(name).apply { isAccessible = true }.get(vm)
            val inner = runCatching {
                "streams=${(held("streams") as Map<*, *>).mapValues { (it.value as kotlinx.coroutines.Job).isActive }} watcher=${(held("sessionWatch") as kotlinx.coroutines.Job?)?.isActive} " +
                    "foreground=${held("foreground")} generation=${held("sessionGeneration")} source=${(held("sourceScope") as dev.hermes.android.core.Scope?)?.session} " +
                    "submission='${vm.chat.value.raw.string("_display_submission_id")}' frames=${(held("liveFrames") as Map<*, *>).entries.joinToString { f -> "${f.key}=${(f.value as JSONObject).let { j -> j.string("cursor") + "/" + j.optBoolean("terminal") }}" }} " +
                    "resumes=${storedResumes() - resumesBefore} nativeTurn=${fixture.nativeTurnStatus} reply=${vm.chat.value.messages.map { it.text }.takeLast(3)}"
            }.getOrElse { "unreadable: $it" }
            throw AssertionError("Chat stayed on its turn: status=${vm.chat.value.status} stream=${vm.chat.value.streamId} $inner requests=${recentCalls(fixture)}", error)
        }
        assertEquals("Settling reads history; it never sends the prompt again", 1, fixture.requests.count { it.string("method") == "prompt.submit" })
        assertTrue("The stored conversation was resumed, not the dropped runtime", storedResumes() > resumesBefore)
        receipts += "A new chat whose first reply nothing followed asks Hermes after a quiet spell, finds the runtime gone, and settles the finished turn from history without leaving the app."
    }

    @Test fun aLiveSuccessorOnTheReplacementRuntimeKeepsItsStreamAndAnswer() = withFixture { vm, fixture ->
        field(vm, "streamWatchMs", 300L)
        compose.runOnIdle { vm.newChat() }
        await { vm.chat.value.sessionId.startsWith("new-") && vm.chat.value.projectionReady && !vm.ui.value.newChatOpening }
        val stored = vm.chat.value.sessionId
        val original = "runtime-$stored"
        val firstReply = "First answer saved on Hermes."
        val nextReply = "Answer from the replacement runtime."
        // The fixture reuses runtime IDs, so a prior test's cursor could already cover the successor's frames.
        runBlocking { app.cache.delete(fixture.scope.session(stored), "live:$original-resumed") }
        fixture.persistTerminalMessages = true
        compose.runOnIdle { vm.composer(TextFieldValue("First question on this phone.")); vm.send() }
        await { vm.chat.value.streamId == original && sendAccepted(vm, fixture, stored) }
        @Suppress("UNCHECKED_CAST")
        val streams = BeaconViewModel::class.java.getDeclaredField("streams").apply { isAccessible = true }.get(vm) as MutableMap<String, kotlinx.coroutines.Job>
        lateinit var replacement: String
        compose.runOnIdle {
            streams.values.toList().forEach { it.cancel() }; streams.clear()
            fixture.retainNativeEvent(original, "message.complete", json("text" to firstReply))
            fixture.reapRuntime(stored)
            replacement = fixture.startReplacementTurn(stored, "Next question from another client.")
            fixture.retainNativeEvent(replacement, "message.delta", json("text" to nextReply))
        }
        await { fixture.activeRuntimeForTest() == replacement && fixture.liveRoutedToCollector() }
        assertEquals("The live successor owns the displayed stream", replacement, vm.chat.value.streamId)
        await { vm.chat.value.liveText == nextReply }
        assertEquals("The live successor has not settled", replacement, vm.chat.value.streamId)
        fixture.nativeTurnStatus = "idle"
        fixture.emitNativeEvent("message.complete", json("text" to nextReply))
        await { vm.chat.value.streamId.isBlank() && vm.chat.value.messages.any { it.text == nextReply } }
        compose.onAllNodes(inConversation(hasText(firstReply))).assertCountEquals(1)
        compose.onAllNodes(inConversation(hasText(nextReply))).assertCountEquals(1)
        assertEquals("The phone only sent its own first prompt", 1, fixture.requests.count { it.string("method") == "prompt.submit" })
    }

    /**
     * Hermes accepted the prompt and runs the turn whatever the screen does meanwhile; the answer to the send reaches the phone after the same chat was opened again (a new selection of the open chat).
     * The send must still learn its outcome (stream followed, nothing left unconfirmed), not be dropped because the selection counter moved.
     */
    @Test fun aLateAcknowledgementStillSettlesTheSendWhenTheSameChatWasOpenedAgainMeanwhile() = withFixture { vm, fixture ->
        compose.runOnIdle { vm.newChat() }
        await { vm.chat.value.sessionId.startsWith("new-") && vm.chat.value.projectionReady && !vm.ui.value.newChatOpening }
        val shellId = vm.chat.value.sessionId
        fixture.persistTerminalMessages = true
        fixture.holdPromptAcknowledgement = true
        try {
            compose.runOnIdle { vm.composer(TextFieldValue("First words")); vm.send() }
            await { fixture.requests.any { it.string("method") == "prompt.submit" } }
            compose.runOnIdle { vm.selectSession(shellId) }
            runBlocking { vm.awaitSelection() }
            await { vm.chat.value.sessionId == shellId && vm.chat.value.projectionReady }
        } finally { fixture.releasePromptAcknowledgement() }
        await { vm.chat.value.uncertain.isBlank() && vm.chat.value.streamId.isNotBlank() }
        assertEquals("The prompt is sent once", 1, fixture.requests.count { it.string("method") == "prompt.submit" })
    }

    @Test fun matchingHistoryTextDoesNotSettleAFirstSendWithoutItsAcknowledgement() = withFixture { vm, fixture ->
        val owner = fixture.scope
        var shellId = ""
        try {
            compose.runOnUiThread {
                field(vm, "sourceScope", null)
                flow<ChatState>(vm, "_chat").value = ChatState()
                flow<AppState>(vm, "_ui").value = vm.ui.value.copy(tab = "Chat", initialChatReady = true, newChatOpening = false, sessions = emptyList())
            }
            compose.runOnIdle { vm.newChat() }
            await { vm.chat.value.sessionId.startsWith("new-") && vm.chat.value.projectionReady && !vm.ui.value.newChatOpening }
            shellId = vm.chat.value.sessionId
            val shell = owner.session(shellId)
            @Suppress("UNCHECKED_CAST")
            val created = BeaconViewModel::class.java.getDeclaredField("clientCreatedSessions").apply { isAccessible = true }.get(vm) as Set<String>
            @Suppress("UNCHECKED_CAST")
            val shells = BeaconViewModel::class.java.getDeclaredField("initialShells").apply { isAccessible = true }.get(vm) as Map<String, String>
            assertTrue(created.contains(shell.key))
            assertEquals(shellId, shells[owner.key])
            assertEquals("1", runBlocking { app.cache.read(shell, "client-created-shell") })
            assertEquals(shellId, runBlocking { app.cache.read(owner, "new-chat-shell") })

            fixture.persistTerminalMessages = true
            fixture.holdPromptAcknowledgement = true
            fun projectReads() = fixture.requests.count { it.string("method") == "projects.for_cwd" }
            compose.waitForIdle()
            val projectReadsBefore = projectReads()
            try {
                compose.runOnIdle { vm.composer(TextFieldValue("First words")); vm.send() }
                await { fixture.requests.any { it.string("method") == "prompt.submit" } }
                // The row is visible, but its identity is not known until the held acknowledgement arrives.
                compose.runOnIdle { vm.reconcileSend() }
                // The uncertain send is the field, not a status word (1.1.34 chat: the status line "Send outcome unknown" is gone; the message shows its own ticks).
                await { vm.chat.value.uncertain.isNotBlank() && vm.chat.value.messages.any { it.text == "First words" } }
                assertTrue("Equal text is not a receipt", vm.chat.value.uncertain.isNotBlank())
                val historyRowId = vm.chat.value.messages.single { it.role == "user" && it.text == "First words" }.id
                assertTrue("The history row itself has an identity", historyRowId.isNotBlank())
                assertTrue("The creating-client marker remains until delivery is proved", created.contains(shell.key))
                assertEquals("1", runBlocking { app.cache.read(shell, "client-created-shell") })
                assertEquals(shellId, shells[owner.key])
                assertEquals(shellId, runBlocking { app.cache.read(owner, "new-chat-shell") })
                assertEquals("No uncertain prompt is replayed", 1, fixture.requests.count { it.string("method") == "prompt.submit" })
                fixture.releasePromptAcknowledgement()
                await { vm.chat.value.uncertain.isBlank() && vm.chat.value.streamId.isNotBlank() }
                assertEquals("The acknowledged row is shown exactly once", historyRowId, vm.chat.value.messages.single { it.role == "user" && it.text == "First words" }.id)
                await { projectReads() == projectReadsBefore + 1 }
                Thread.sleep(500); compose.waitForIdle()
                assertEquals("One project read, not one per update", projectReadsBefore + 1, projectReads())
                assertFalse("The exact acknowledgement releases the creating-client marker", created.contains(shell.key))
                assertNull(runBlocking { app.cache.read(shell, "client-created-shell") })
                assertNull(shells[owner.key])
                assertNull(runBlocking { app.cache.read(owner, "new-chat-shell") })
                // History gets a summary row, not the chat's messages.
                await { vm.ui.value.sessions.any { it.string("session_id") == shellId } }
                assertTrue(vm.ui.value.sessions.filter { it.string("session_id") == shellId }.none { it.has("messages") || it.has("voice_transcripts") })
            } finally { fixture.releasePromptAcknowledgement() }
            await { vm.chat.value.streamId.isNotBlank() }
            assertEquals("The settled send is not sent again", 1, fixture.requests.count { it.string("method") == "prompt.submit" })
            receipts += "Matching history text leaves a first send uncertain until its actual acknowledgement clears the new-chat markers."
        } finally {
            runBlocking {
                listOf("new-chat-shell", "new-chat-attempt", "initial-draft", "selected-session", "conversation-index").forEach { app.cache.delete(owner, it) }
                if (shellId.isNotBlank()) listOf("client-created-shell", "session", "draft", "pending").forEach { app.cache.delete(owner.session(shellId), it) }
            }
        }
    }

    @Test fun newConversationKeepsTheOpenUnsentChatInsteadOfAddingEmptyRows() = withFixture { vm, fixture ->
        val owner = fixture.scope
        val created = mutableListOf<String>()
        try {
            compose.runOnIdle { vm.newChat() }
            await { vm.chat.value.sessionId.startsWith("new-") && vm.chat.value.projectionReady && !vm.ui.value.newChatOpening }
            val shell = vm.chat.value.sessionId.also { created += it }
            val createsBefore = fixture.requests.count { it.string("method") == "session.create" }
            repeat(3) { compose.runOnIdle { vm.newChat() } }
            compose.waitForIdle()
            assertEquals("Tapping New conversation again keeps the open unsent chat", shell, vm.chat.value.sessionId)
            assertEquals("...and creates no further empty chat", createsBefore, fixture.requests.count { it.string("method") == "session.create" })
            // A named thread asks for a chat of its own.
            compose.runOnIdle { vm.newChat(json("title" to "A separate thread")) }
            await { vm.chat.value.sessionId.startsWith("new-") && vm.chat.value.sessionId != shell && vm.chat.value.projectionReady && !vm.ui.value.newChatOpening }
            created += vm.chat.value.sessionId
            assertEquals(createsBefore + 1, fixture.requests.count { it.string("method") == "session.create" })
            receipts += "New conversation reuses the open unsent chat, so History gains no empty rows; a chat with options still opens its own."
        } finally {
            runBlocking { created.forEach { id -> listOf("client-created-shell", "session", "draft", "pending").forEach { app.cache.delete(owner.session(id), it) } } }
        }
    }

    @Test fun anEmptyNewChatJoinsHistoryWithItsFirstMessageAndANamedThreadAtOnce() = withFixture { vm, fixture ->
        val owner = fixture.scope
        val created = mutableListOf<String>()
        fun listed(id: String) = vm.ui.value.sessions.any { it.string("session_id") == id }
        fun listReads() = fixture.requests.count { it.string("method") == "GET" && it.string("path") == "/api/sessions" }
        try {
            // The list's own first read must be in before the baseline, or it lands later and looks like a read the open caused.
            await { listReads() > 0 && !vm.ui.value.historyLoading }
            compose.waitForIdle()
            val readsBefore = listReads()
            compose.runOnIdle { vm.newChat() }
            await { vm.chat.value.sessionId.startsWith("new-") && vm.chat.value.projectionReady && !vm.ui.value.newChatOpening }
            val plain = vm.chat.value.sessionId.also { created += it }
            assertFalse("An empty new chat is not a History row", listed(plain))
            Thread.sleep(1_000)
            compose.waitForIdle()
            val extra = fixture.requests.filter { it.string("method") == "GET" && it.string("path") == "/api/sessions" }.drop(readsBefore).map { it.string("query") }
            assertEquals("Opening a chat does not read the History list again: $extra", readsBefore, listReads())
            // Its first message puts it there, as a summary row.
            fixture.persistTerminalMessages = true
            compose.runOnIdle { vm.composer(TextFieldValue("First words")); vm.send() }
            await { fixture.requests.any { it.string("method") == "prompt.submit" } && listed(plain) }
            assertTrue(vm.ui.value.sessions.first { it.string("session_id") == plain }.optInt("message_count") >= 1)
            // A named thread is listed as soon as it exists, empty.
            compose.runOnIdle { vm.newThread("A fresh thread") }
            await { vm.chat.value.sessionId.startsWith("new-") && vm.chat.value.sessionId != plain && vm.chat.value.projectionReady && !vm.ui.value.newChatOpening }
            val thread = vm.chat.value.sessionId.also { created += it }
            assertTrue("A named thread is listed at once", listed(thread))
            receipts += "An empty new chat is listed only after its first message; a named thread at once; opening a chat reads no History list."
        } finally {
            runBlocking { created.forEach { id -> listOf("client-created-shell", "session", "draft", "pending").forEach { app.cache.delete(owner.session(id), it) } } }
        }
    }

    @Test fun newConversationOpensAChatOfItsOwnAfterAnUnsentThreadOrOptionChat() = withFixture { vm, fixture ->
        val owner = fixture.scope
        val created = mutableListOf<String>()
        fun creates() = fixture.requests.count { it.string("method") == "session.create" }
        fun marker(id: String) = runBlocking { app.cache.read(owner.session(id), "client-created-shell") }
        var earlierPlain: String? = null
        try {
            for (options in listOf(json("title" to "An unsent thread", "thread" to true), json("title" to "A titled chat", "model" to "other-model", "model_provider" to "fixture"))) {
                compose.runOnIdle { vm.newChat(options) }
                await { vm.chat.value.sessionId.startsWith("new-") && vm.chat.value.sessionId !in created && vm.chat.value.projectionReady && !vm.ui.value.newChatOpening }
                val apart = vm.chat.value.sessionId.also { created += it }
                assertEquals("A chat with options is remembered as one kept apart", "apart", marker(apart))
                val createsBefore = creates()
                compose.runOnIdle { vm.newChat() }
                val plain: String
                if (earlierPlain == null) {
                    await { vm.chat.value.sessionId.startsWith("new-") && vm.chat.value.sessionId !in created && vm.chat.value.projectionReady && !vm.ui.value.newChatOpening }
                    plain = vm.chat.value.sessionId.also { created += it }
                    assertEquals("New conversation does not reuse it", createsBefore + 1, creates())
                    earlierPlain = plain
                } else {
                    // S6 (9 Nov): the empty plain chat made before is reopened instead of adding another empty session; the kept-apart chat is still never the one reused.
                    await { vm.chat.value.sessionId == earlierPlain && vm.chat.value.projectionReady && !vm.ui.value.newChatOpening }
                    plain = vm.chat.value.sessionId
                    assertEquals("New conversation reopens the empty plain chat and makes no other session", createsBefore, creates())
                    assertNotEquals("and it is not the kept-apart chat", apart, plain)
                }
                assertEquals("A plain chat keeps the plain marker", "1", marker(plain))
            }
            receipts += "Plain New conversation opens its own chat after an unsent thread or a chat opened with a title or model."
        } finally {
            runBlocking { created.forEach { id -> listOf("client-created-shell", "session", "draft", "pending").forEach { app.cache.delete(owner.session(id), it) } } }
        }
    }

    @Test fun anUnsentThreadStaysApartFromNewConversationAfterAnAppRestart() = withFixture { vm, fixture ->
        val owner = fixture.scope
        val saved = listOf("new-chat-shell", "new-chat-attempt", "initial-draft", "selected-session", "conversation-index").associateWith { runBlocking { app.cache.read(owner, it) } }
        val created = mutableListOf<String>()
        var restartedClient: dev.hermes.android.data.BeaconClient? = null
        val restartedStore = ViewModelStore()
        try {
            compose.runOnIdle {
                field(vm, "sourceScope", null)
                flow<ChatState>(vm, "_chat").value = ChatState()
                flow<AppState>(vm, "_ui").value = vm.ui.value.copy(tab = "Chat", initialChatReady = true, newChatOpening = false)
                vm.newChat(json("title" to "An unsent thread", "thread" to true))
            }
            await { vm.chat.value.sessionId.startsWith("new-") && vm.chat.value.projectionReady && !vm.ui.value.newChatOpening }
            val thread = vm.chat.value.sessionId.also { created += it }
            // After a restart Hermes has no row for the unsent chat and its resume snapshot carries no source: only the saved marker remains.
            fixture.markUnpromptedShell(thread)
            assertEquals("apart", runBlocking { app.cache.read(owner.session(thread), "client-created-shell") })
            val cachedShell = requireNotNull(runBlocking { app.cache.read(owner, "new-chat-shell") })
            val newClient = fixture.clientFor(requireNotNull(vm.client).auth, app.auth)
            restartedClient = newClient
            lateinit var restarted: BeaconViewModel
            compose.runOnUiThread {
                restarted = ViewModelProvider(restartedStore, viewModelFactory { initializer { BeaconViewModel(app, SavedStateHandle()) } })[BeaconViewModel::class.java]
                field(restarted, "client", newClient)
                field(restarted, "cachedOwnerScope", owner)
                field(restarted, "sourceScope", null)
                flow<AppState>(restarted, "_ui").value = vm.ui.value.copy(tab = "Chat", initialChatReady = true, newChatOpening = false, newChatError = "", restoringSession = false)
                flow<ChatState>(restarted, "_chat").value = ChatState()
                @Suppress("UNCHECKED_CAST")
                val shells = BeaconViewModel::class.java.getDeclaredField("initialShells").apply { isAccessible = true }.get(restarted) as MutableMap<String, String>
                shells[owner.key] = cachedShell
            }
            compose.runOnIdle { restarted.newChat() }
            await { restarted.chat.value.sessionId == thread && restarted.chat.value.projectionReady && !restarted.ui.value.newChatOpening }
            val createsBefore = fixture.requests.count { it.string("method") == "session.create" }
            compose.runOnIdle { restarted.newChat() }
            await { restarted.chat.value.sessionId.startsWith("new-") && restarted.chat.value.sessionId != thread && restarted.chat.value.projectionReady && !restarted.ui.value.newChatOpening }
            created += restarted.chat.value.sessionId
            assertEquals("The restored thread is not reused", createsBefore + 1, fixture.requests.count { it.string("method") == "session.create" })
            receipts += "A thread that was never sent still gets a plain chat of its own from New conversation after the app restarts."
        } finally {
            compose.runOnUiThread { restartedStore.clear(); restartedClient?.closeNative() }
            runBlocking {
                saved.forEach { (key, value) -> if (value == null) app.cache.delete(owner, key) else app.cache.write(owner, key, value, true) }
                created.forEach { id -> listOf("client-created-shell", "session", "draft", "pending").forEach { app.cache.delete(owner.session(id), it) } }
            }
        }
    }

    @Test fun aCreateThatNeverLeftThePhoneLeavesNoUnconfirmedAttemptToRetry() = withFixture { vm, fixture ->
        val owner = fixture.scope
        val saved = listOf("new-chat-shell", "new-chat-attempt", "initial-draft", "selected-session", "conversation-index").associateWith { runBlocking { app.cache.read(owner, it) } }
        val created = mutableListOf<String>()
        @Suppress("UNCHECKED_CAST")
        val attempts = BeaconViewModel::class.java.getDeclaredField("initialCreateAttempts").apply { isAccessible = true }.get(vm) as Map<String, String>
        try {
            compose.runOnIdle {
                field(vm, "sourceScope", null)
                flow<ChatState>(vm, "_chat").value = ChatState()
                flow<AppState>(vm, "_ui").value = vm.ui.value.copy(tab = "Chat", initialChatReady = true, newChatOpening = false, newChatError = "", error = "")
                // The network is down: no connection can open, so nothing reaches Hermes.
                fixture.client.closeNative()
                fixture.refuseConnection = true
                vm.newChat()
            }
            // Root, 9 Dec: the wait reads the field the case asserts. A refused cold start sets newChatError, not the connect's error.
            await { !vm.ui.value.newChatOpening && vm.ui.value.newChatError.isNotBlank() }
            assertEquals("A definite no-write failure still says why the chat did not open",
                "Couldn't open the chat.", vm.ui.value.newChatError)
            assertTrue(attempts.isEmpty())
            assertNull("...and no unconfirmed-attempt marker is kept", runBlocking { app.cache.read(owner, "new-chat-attempt") })
            assertEquals(0, fixture.requests.count { it.string("method") == "session.create" })
            // Typing while Hermes is unreachable does not retry the create on every key.
            val refused = fixture.refusedConnections.get()
            compose.runOnIdle { listOf("h", "he", "hey").forEach { vm.composer(androidx.compose.ui.text.input.TextFieldValue(it)) } }
            compose.waitForIdle()
            assertEquals(refused, fixture.refusedConnections.get())
            compose.runOnIdle { vm.composer(androidx.compose.ui.text.input.TextFieldValue()) }
            // A verified reconnect can open the chat without reusing an unconfirmed attempt.
            compose.runOnIdle {
                fixture.refuseConnection = false
                flow<AppState>(vm, "_ui").value = vm.ui.value.copy(connected = true)
                vm.openInitialChat()
            }
            await { vm.chat.value.sessionId.startsWith("new-") && vm.chat.value.projectionReady && !vm.ui.value.newChatOpening }
            created += vm.chat.value.sessionId
            assertEquals(1, fixture.requests.count { it.string("method") == "session.create" })
            receipts += "A new chat that failed before anything was sent shows the new-chat error, keeps no unconfirmed marker, and opens after reconnecting."
        } finally {
            fixture.refuseConnection = false
            runBlocking {
                saved.forEach { (key, value) -> if (value == null) app.cache.delete(owner, key) else app.cache.write(owner, key, value, true) }
                created.forEach { id -> listOf("client-created-shell", "session", "draft", "pending").forEach { app.cache.delete(owner.session(id), it) } }
            }
        }
    }

    @Test fun aQuietRunningTurnIsAskedAboutLessAndLessOftenAndNeverSentAgain() = withFixture { vm, fixture ->
        field(vm, "streamSilenceMs", 800L)
        field(vm, "streamWatchMs", 200L)
        kotlinx.coroutines.runBlocking { app.cache.delete(fixture.scope.session("chat-a"), "live:runtime-chat-a") }
        val subscriptionsBeforeSend = fixture.streamSubscriptions.get()
        fixture.nativeTurnStatus = "working"
        compose.runOnIdle { vm.composer(TextFieldValue("A long quiet task")); vm.send() }
        await { fixture.requests.any { it.string("method") == "prompt.submit" } && vm.chat.value.streamId == "runtime-chat-a" }
        await { fixture.streamSubscriptions.get() > subscriptionsBeforeSend }
        val probesBefore = fixture.requests.count { it.string("method") == "session.active_list" }
        Thread.sleep(7_000)
        // Windows of 0.8 s, 1.6 s, 3.2 s: about three questions in seven seconds, not one every 0.8 s.
        val probes = fixture.requests.count { it.string("method") == "session.active_list" } - probesBefore
        assertTrue("Hermes is asked about the quiet turn (asked $probes times)", probes >= 1)
        assertTrue("Each answer of \"still working\" stretches the wait (asked $probes times)", probes <= 4)
        assertEquals("Asking never sends the prompt again", 1, fixture.requests.count { it.string("method") == "prompt.submit" })
        assertTrue("The turn is still shown as running", vm.chat.value.streamId.isNotBlank())
        receipts += "A quiet turn Hermes still runs is asked about less and less often, picked up again each time, and never sent twice."
    }

    @Test fun aSavedTextOnlyMessageIsNotShownAgainLiveWhileTheTurnGoesOnWithToolSteps() = withFixture { vm, fixture ->
        val words = "I'll set that alarm for you now."
        kotlinx.coroutines.runBlocking { app.cache.delete(fixture.scope.session("chat-a"), "live:runtime-chat-a") }
        val subscriptionsBeforeSend = fixture.streamSubscriptions.get()
        compose.runOnIdle { fixture.persistTerminalMessages = true; vm.composer(TextFieldValue("Set an alarm for 10 am")); vm.send() }
        await { fixture.requests.any { it.string("method") == "prompt.submit" } && vm.chat.value.streamId == "runtime-chat-a" }
        await { fixture.streamSubscriptions.get() > subscriptionsBeforeSend }
        fixture.emitNativeEvent("message.delta", json("text" to words))
        fixture.emitNativeEvent("message.interim", json("text" to words, "already_streamed" to true))
        await { vm.chat.value.liveText == words }

        // Hermes saves the message, which names no tool call, and its hidden steering row; the history is read while the turn goes on.
        val saved = fixture.sessions.getValue("chat-a").getJSONArray("messages")
        saved.put(json("role" to "assistant", "text" to words, "row_id" to "saved-prelude"))
        saved.put(json("role" to "user", "text" to "[System: Continue now. Execute the required tool calls and only send your final answer after completing the task.]", "row_id" to "steering"))
        val subscriptionsBeforeReconnect = fixture.streamSubscriptions.get()
        fixture.interruptActiveNativeStream()
        await { fixture.streamSubscriptions.get() > subscriptionsBeforeReconnect }
        await { vm.chat.value.messages.any { it.id == "saved-prelude" } }

        repeat(3) { fixture.emitNativeEvent("tool.start", json("tool_call_id" to "describe-$it", "name" to "describe", "context" to "")) }
        await { vm.chat.value.liveTools.size == 3 }
        assertEquals("The saved message is not also the live bubble", "", vm.chat.value.liveText)
        assertEquals("The turn goes on", "runtime-chat-a", vm.chat.value.streamId)
        compose.waitForIdle()
        compose.onAllNodes(hasText(words) and hasAnyAncestor(hasTestTag("conversation-transcript")), useUnmergedTree = true).assertCountEquals(1)

        fixture.emitNativeEvent("message.complete", json("text" to "The alarm is set."))
        await { vm.chat.value.streamId.isBlank() && vm.chat.value.messages.any { it.text == "The alarm is set." } }
        compose.waitForIdle()
        compose.onAllNodes(hasText(words) and hasAnyAncestor(hasTestTag("conversation-transcript")), useUnmergedTree = true).assertCountEquals(1)
        receipts += "A text-only message Hermes saved mid-turn is shown once while the turn goes on with tool steps."
    }

    /** Lane G3M, 12 Nov 2026: a 68 s turn showed the model's progress sentence for 0.3 s and then an empty Working state for 50 s. Hermes' own order is turn_tool_round.py:133-164. */
    @Test fun theWordsBeforeALongToolStayOnScreenThroughTheNextStepAndAreShownOnceWhenSaved() = withFixture { vm, fixture ->
        val first = "I'll look at the picture first, then run the check."
        val second = "The picture is clear; now the command."
        val done = "Done. The picture shows a few shapes."
        kotlinx.coroutines.runBlocking { app.cache.delete(fixture.scope.session("chat-a"), "live:runtime-chat-a") }
        val subscriptionsBeforeSend = fixture.streamSubscriptions.get()
        compose.runOnIdle { fixture.persistTerminalMessages = true; vm.composer(TextFieldValue("Inspect this picture")); vm.send() }
        await { fixture.requests.any { it.string("method") == "prompt.submit" } && vm.chat.value.streamId == "runtime-chat-a" }
        await { fixture.streamSubscriptions.get() > subscriptionsBeforeSend }
        fun shownTimes(words: String, under: String) = compose.onAllNodes(hasText(words) and hasAnyAncestor(hasTestTag(under)), useUnmergedTree = true).fetchSemanticsNodes().size

        // The words, the interim seal, the empty chunk that is only the segment boundary, then a tool that keeps running.
        fixture.emitNativeEvent("message.delta", json("text" to first))
        fixture.emitNativeEvent("message.interim", json("text" to first, "already_streamed" to true))
        fixture.emitNativeEvent("message.delta", json("text" to null))
        fixture.emitNativeEvent("tool.start", json("tool_call_id" to "vision-0", "name" to "vision_analyze", "context" to ""))
        await { vm.chat.value.liveTools.size == 1 }
        compose.waitForIdle()
        assertEquals("The words stay while the tool runs", first, vm.chat.value.liveText)
        assertEquals(1, shownTimes(first, "live-reply"))

        // The next model step begins: the words stay as an ordinary bubble above the new ones.
        fixture.emitNativeEvent("tool.complete", json("tool_call_id" to "vision-0", "name" to "vision_analyze"))
        fixture.emitNativeEvent("message.delta", json("text" to second))
        await { vm.chat.value.liveSealed == listOf(first) && vm.chat.value.liveText == second }
        compose.waitForIdle()
        assertEquals("The sealed words are a bubble of the live column", 1, shownTimes(first, "live-sealed:0"))
        assertEquals(1, shownTimes(second, "live-reply"))

        // Hermes saved the first message before its tool ran; the history is read while the turn goes on: it is shown once, as its row.
        val saved = fixture.sessions.getValue("chat-a").getJSONArray("messages")
        saved.put(json("role" to "assistant", "text" to first, "row_id" to "saved-first", "tool_calls" to JSONArray().put(json("id" to "vision-0"))))
        val subscriptionsBeforeReconnect = fixture.streamSubscriptions.get()
        fixture.interruptActiveNativeStream()
        await { fixture.streamSubscriptions.get() > subscriptionsBeforeReconnect }
        await { vm.chat.value.messages.any { it.id == "saved-first" } }
        compose.waitForIdle()
        assertEquals(emptyList<String>(), vm.chat.value.liveSealed)
        assertEquals("The turn goes on with its newer words", second, vm.chat.value.liveText)
        assertEquals(1, shownTimes(first, "conversation-transcript"))
        assertEquals(1, shownTimes(second, "conversation-transcript"))

        saved.put(json("role" to "assistant", "text" to second, "row_id" to "saved-second"))
        fixture.emitNativeEvent("message.complete", json("text" to done))
        await { vm.chat.value.streamId.isBlank() && vm.chat.value.messages.any { it.text == done } }
        compose.waitForIdle()
        assertEquals("Nothing is left of the live words after the turn", emptyList<String>(), vm.chat.value.liveSealed)
        listOf(first, second, done).forEach { assertEquals("$it is shown once", 1, shownTimes(it, "conversation-transcript")) }
        receipts += "The words a model says before a tool step stay on screen through the tool and the next step, and are shown once when Hermes' saved rows arrive."
    }

    @Test fun theBeaconChatNamedOnlyByTheCacheIsRestoredWhenTheAssistantProfileDiffersFromTheChats() = withFixture { vm, fixture ->
        val coder = fixture.scope.copy(profile = "coder")
        fun handle(): String? = BeaconViewModel::class.java.getDeclaredMethod("readBeaconSessionHandle", Scope::class.java).apply { isAccessible = true }.invoke(vm, coder) as String?
        runBlocking {
            app.preferences.edit { it[stringPreferencesKey("assistant_profile")] = "coder" }
            app.cache.write(coder, "beacon-session", "chat-b", protected = true)
        }
        try {
            await { vm.preferences.value.assistantProfile == "coder" }
            assertNull("Only the cache names the Beacon chat", compose.runOnIdle { handle() })
            compose.runOnIdle { vm.openAssistant() }
            await { vm.ui.value.tab == "Beacon" && vm.ui.value.profile == "coder" && !vm.ui.value.beaconOpening && vm.chat.value.projectionReady && vm.chat.value.sessionId == "chat-b" }
            assertEquals("The saved handle is restored from the cache", "chat-b", compose.runOnIdle { handle() })
            assertTrue("The Beacon screen trusts only that handle", vm.isBeaconConversation())
            receipts += "The Beacon chat the cache names is restored as the saved handle for an assistant profile other than the chats'."
        } finally {
            runBlocking {
                app.preferences.edit { it.remove(stringPreferencesKey("assistant_profile")); it.remove(stringPreferencesKey("assistant_return")) }
                listOf("beacon-session", "beacon-opening", "new-chat-shell", "selected-session").forEach { app.cache.delete(coder, it) }
            }
        }
    }

    /** Owner, 4 Nov 2026: Tailscale dropped on its own and nothing said Hermes was out of reach; a send only came back to the box. */
    @Test fun hermesOutOfReachShowsTheBannerAndRetryClearsItOnceHermesAnswers() = withFixture { vm, _ ->
        await { vm.ui.value.connected && vm.client != null }
        compose.onAllNodesWithTag("beacon-offline-banner").assertCountEquals(0)
        dev.hermes.android.data.HermesReach.failed(vm.ui.value.origin, java.net.ConnectException("Failed to connect"))
        compose.waitUntil(10_000) { compose.onAllNodesWithText("Can't reach Hermes · check your connection").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("beacon-offline-retry").assertTextContains("Retry").performClick()
        compose.waitUntil(15_000) { compose.onAllNodesWithTag("beacon-offline-banner").fetchSemanticsNodes().isEmpty() }
    }

    /**
     * tailnet-129 (owner, 1 Dec 2026: "when on phone tailscale connection freezes ... everything gets stalled"): Hermes answers nothing at all while the
     * phone's own internet works. The next use says so within about 5 s; once Hermes answers again the line goes by itself and the waiting message goes once.
     */
    @Test fun aSilentHermesIsSaidWithinAboutFiveSecondsAndEverythingResumesByItself() = withFixture(canonical = true) { vm, fixture -> withStallLink(fixture.client) {
        await { vm.ui.value.connected && vm.client != null && vm.preferences.value.busySendLoaded }
        compose.onAllNodesWithTag("beacon-offline-banner").assertCountEquals(0)
        // A frozen tailnet path: requests and open sockets hear nothing, and a socket opened meanwhile never becomes ready.
        fixture.silentHermes = true; fixture.holdReady.set(Int.MAX_VALUE)
        Thread.sleep(6_000) // the chat's socket last heard Hermes longer ago than its check before a turn (steer-129 part 7), as after a quiet while
        val words = "Synthetic words while Hermes is silent"
        val asked = android.os.SystemClock.elapsedRealtime()
        compose.runOnIdle { vm.composer(TextFieldValue(words)); vm.send() }
        compose.waitUntil(10_000) { compose.onAllNodesWithText("Can't reach Hermes · check your connection").fetchSemanticsNodes().isNotEmpty() }
        val tookMs = android.os.SystemClock.elapsedRealtime() - asked
        androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().sendStatus(2, android.os.Bundle().apply { putString("tailnet_line_ms", "$tookMs") })
        assertTrue("said within about 5 s of the send (took $tookMs ms)", tookMs <= 7_000)
        fun sent() = fixture.requests.count { it.string("method") == "prompt.submit" && it.optJSONObject("params")?.string("text") == words }
        assertEquals("nothing went into the silence", 0, sent())
        // Hermes answers again (sockets can be ready before requests are answered), with nothing to tap.
        fixture.holdReady.set(0); fixture.silentHermes = false
        compose.waitUntil(30_000) { compose.onAllNodesWithTag("beacon-offline-banner").fetchSemanticsNodes().isEmpty() }
        compose.waitUntil(60_000) { sent() >= 1 }
        Thread.sleep(6_000)
        assertEquals("Hermes got the message once", 1, sent())
        assertTrue("nothing of it still waits", vm.chat.value.queued.none { it.text == words && it.state == "queued" })
        // The stall is on record on the phone: its times, the network kind and three booleans, nothing else.
        val stall = app.stalls.completedRows(vm.ui.value.origin).last()
        assertEquals(setOf("started_at", "ended_at", "network", "vpn", "tailnet_host", "internet_validated"), stall.keys().asSequence().toSet())
        assertTrue(stall.getLong("ended_at") >= stall.getLong("started_at")); assertFalse("the fixture's host is no tailnet name", stall.getBoolean("tailnet_host"))
        assertFalse("no address in the row", stall.toString().contains("ui-fixture"))
        app.stalls.forget(vm.ui.value.origin)
        receipts += "A silent Hermes is said within $tookMs ms of a send; when it answers again the line clears and the waiting message goes once."
    } }

    /**
     * tailnet-129 (Root msg_93c0a9e8404d, A1): for a tailnet Hermes with a VPN up and the phone's own internet working, the line names Tailscale; Open Tailscale
     * takes Retry's place when the app is there, and Retry stays when it is not. The emulator has neither a VPN nor Tailscale, so the hint is stood in for.
     */
    @Test fun aTailnetHermesOutOfReachNamesTailscaleAndOffersItsApp() = withFixture { vm, fixture ->
        await { vm.ui.value.connected && vm.client != null }
        val hint = dev.hermes.android.data.TailscaleHint
        val (stuck, launch) = hint.stuck to hint.launch
        assertNull("Tailscale is not installed on the test phone", launch(app))
        val tailscaleLine = "Can't reach Hermes. Tailscale may be stuck."
        fun outOfReach() { fixture.silentHermes = true; dev.hermes.android.data.HermesReach.failed(vm.ui.value.origin, java.net.ConnectException("Synthetic tailnet freeze")) }
        fun backAgain() { fixture.silentHermes = false; compose.waitUntil(20_000) { compose.onAllNodesWithTag("beacon-offline-banner").fetchSemanticsNodes().isEmpty() } }
        try {
            // Not a tailnet Hermes (or no VPN): the line stays generic, with Retry.
            outOfReach()
            compose.waitUntil(10_000) { compose.onAllNodesWithText("Can't reach Hermes · check your connection").fetchSemanticsNodes().isNotEmpty() }
            compose.onAllNodesWithText(tailscaleLine).assertCountEquals(0)
            backAgain()
            // Tailscale is the likely cause, but its app is not installed: the line says so, and Retry keeps its place.
            hint.stuck = { _, _ -> true }
            outOfReach()
            compose.waitUntil(10_000) { compose.onAllNodesWithText(tailscaleLine).fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("beacon-offline-retry").assertTextContains("Retry")
            compose.onAllNodesWithTag("beacon-open-tailscale").assertCountEquals(0)
            backAgain()
            // With the app there, Open Tailscale replaces Retry.
            hint.launch = { Intent(Intent.ACTION_MAIN).setPackage(dev.hermes.android.data.TAILSCALE_PACKAGE) }
            outOfReach()
            compose.waitUntil(10_000) { compose.onAllNodesWithText(tailscaleLine).fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("beacon-open-tailscale").assertTextContains("Open Tailscale").assertHasClickAction()
            compose.onAllNodesWithTag("beacon-offline-retry").assertCountEquals(0)
            val reach = dev.hermes.android.data.ReachNetwork("wifi", true, true)
            hint.stuck = { _, capabilities -> capabilities.vpn && capabilities.internetValidated }
            fun changeReach(network: dev.hermes.android.data.ReachNetwork) {
                compose.runOnIdle { flow<dev.hermes.android.data.ReachNetwork>(vm, "_reachNetwork").value = network }
            }
            changeReach(reach)
            for (lost in listOf(reach.copy(vpn = false), reach.copy(internetValidated = false))) {
                changeReach(lost)
                compose.waitUntil(5_000) { compose.onAllNodesWithText(tailscaleLine).fetchSemanticsNodes().isEmpty() }
                compose.onNodeWithTag("beacon-offline-retry").assertExists()
                changeReach(reach)
                compose.waitUntil(5_000) { compose.onAllNodesWithTag("beacon-open-tailscale").fetchSemanticsNodes().isNotEmpty() }
            }
            backAgain()
            // Root msg_2a40bebf7c23 (3): opening the app into a freeze, the cold connect that got no answer says the same, in place of the offline line.
            flow<AppState>(vm, "_ui").value = vm.ui.value.copy(connected = false, loading = false)
            outOfReach()
            compose.waitUntil(10_000) { compose.onAllNodesWithText(tailscaleLine).fetchSemanticsNodes().isNotEmpty() }
            compose.onAllNodesWithText("Offline · showing saved chats").assertCountEquals(0)
            compose.onNodeWithTag("beacon-open-tailscale").assertTextContains("Open Tailscale")
            receipts += "The Tailscale line shows only when the hint says so, connected or on a cold connect; Open Tailscale replaces Retry only when the app resolves."
        } finally { hint.stuck = stuck; hint.launch = launch; fixture.silentHermes = false }
    }

    @Test fun replacementSignInClearsTheOldScreenBeforeVerification() = withFixture { vm, fixture ->
        saveColdReconnectSignIn(vm)
        val owner = fixture.scope
        val scope = owner.session("chat-a")
        val durable = Draft("Already saved under this account").encode()
        runBlocking {
            app.cache.write(scope, "draft", durable, protected = true)
            app.cache.write(owner, "selected-session", scope.session, protected = true)
        }
        compose.runOnIdle {
            flow<TextFieldValue>(vm, "_composer").value = TextFieldValue("Old unsaved words")
            flow<List<JSONObject>>(vm, "_attachments").value = listOf(json("name" to "old-unsaved.txt"))
        }
        val previous = app.auth.read(owner.origin)
        val otherStore = ViewModelStore()
        try {
            val other = compose.runOnIdle {
                ViewModelProvider(otherStore, viewModelFactory { initializer { BeaconViewModel(app, SavedStateHandle()) } })[BeaconViewModel::class.java].also {
                    field(it, "originGeneration", 100)
                    it.profileSwitchClientFactoryForTest = { auth -> fixture.freshClientFor(auth, app.auth) }
                }
            }
            val fresh = BeaconViewModel::class.java.getDeclaredMethod("connect", String::class.java,
                dev.hermes.android.data.AuthContext::class.java, Boolean::class.javaPrimitiveType, dev.hermes.android.data.StallPermit::class.java).apply { isAccessible = true }
            val signIn = compose.runOnIdle { fresh.invoke(other, owner.origin, previous.copy(), false, null) as Job }
            runBlocking { withTimeout(15_000) { signIn.join() } }
            assertTrue("The second model established a new sign-in", other.ui.value.connected)
            assertNotSame(previous.signInAdmission, app.auth.read(owner.origin).signInAdmission)
            compose.runOnIdle { otherStore.clear() }

            fixture.holdNextAuthResponse.set(true)
            val connect = compose.runOnIdle { vm.connect(owner.origin) }
            await { fixture.heldAuthRequest.get() != null }
            val erased = vm.chat.value.messages.isEmpty() && vm.composer.value.text.isEmpty() && vm.attachments.value.isEmpty() && !vm.ui.value.authenticated
            val send = compose.runOnIdle { vm.send() }
            runBlocking {
                withTimeout(10_000) { send.join() }
                assertEquals("A stale screen cannot change the saved draft or box", durable, app.cache.read(scope, "draft"))
            }
            assertTrue("The old transcript, draft and chip are off screen during verification", erased)
            fixture.releaseHeldAuthResponse.set(true)
            runBlocking { withTimeout(15_000) { connect.join(); vm.awaitSelection() } }
            assertTrue(vm.ui.value.connected)
            assertEquals("Already saved under this account", vm.composer.value.text)
            assertTrue(fixture.requests.none { it.string("method") == "prompt.submit" })
        } finally {
            fixture.releaseHeldAuthResponse.set(true)
            compose.runOnIdle { otherStore.clear() }
        }
    }

    @Test fun coldRestoreCannotPublishAnAdmissionRetiredDuringItsRead() = withFixture { vm, fixture ->
        saveColdReconnectSignIn(vm)
        val owner = fixture.scope
        val lock = app.cache.javaClass.getDeclaredField("lock").apply { isAccessible = true }.get(app.cache) as kotlinx.coroutines.sync.Mutex
        val lockOwner = Any()
        val captured = CompletableDeferred<Unit>()
        val factory = requireNotNull(vm.profileSwitchClientFactoryForTest)
        runBlocking {
            app.cache.write(owner, "selected-session", "chat-a", protected = true)
            lock.lock(lockOwner)
        }
        try {
            fixture.holdNextAuthResponse.set(true)
            val connect = compose.runOnIdle {
                field(vm, "client", null)
                field(vm, "sourceScope", null)
                flow<ChatState>(vm, "_chat").value = ChatState()
                flow<AppState>(vm, "_ui").value = AppState(origin = owner.origin, authenticated = false, connected = false)
                vm.profileSwitchClientFactoryForTest = { auth -> factory(auth).also { captured.complete(Unit) } }
                vm.connect(owner.origin)
            }
            runBlocking {
                withTimeout(10_000) { captured.await() }
                assertTrue(app.auth.retireIfUnchanged(owner, app.auth.authorityEpoch.readVersion()).removed)
            }
            lock.unlock(lockOwner)
            await { connect.isCompleted || fixture.heldAuthRequest.get() != null }
            assertFalse("A retired saved sign-in never paints the cached owner", vm.ui.value.authenticated)
            assertTrue(vm.chat.value.sessionId.isBlank())
        } finally {
            if (lock.holdsLock(lockOwner)) lock.unlock(lockOwner)
            fixture.releaseHeldAuthResponse.set(true)
            vm.profileSwitchClientFactoryForTest = factory
        }
    }

    @Test fun heldOfflineSendCannotCommitUnderAReplacementAdmission() = withFixture { vm, fixture ->
        val owner = fixture.scope
        val scope = owner.session("chat-a")
        val admitted = app.auth.read(owner.origin)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val before = Draft("Durable draft").encode()
        val outboxBefore = runBlocking { app.cache.read(owner, OFFLINE_OUTBOX_KIND) }
        runBlocking { app.cache.write(scope, "draft", before, protected = true) }
        vm.beforeUnsentBoxCommitForTest = { entered.complete(Unit); release.await() }
        try {
            val send = compose.runOnIdle {
                field(vm, "cachedOwnerScope", owner)
                field(vm, "cachedOwnerAdmission", admitted.signInAdmission)
                field(vm, "client", null)
                flow<AppState>(vm, "_ui").value = vm.ui.value.copy(connected = false)
                flow<TextFieldValue>(vm, "_composer").value = TextFieldValue("Queued by the retiring sign-in")
                vm.send()
            }
            runBlocking {
                withTimeout(8_000) { entered.await() }
                val held = CompletableDeferred<Unit>()
                val unlock = java.util.concurrent.CountDownLatch(1)
                val replace = async(kotlinx.coroutines.Dispatchers.IO) {
                    synchronized(app.auth) {
                        app.auth.write(admitted)
                        held.complete(Unit)
                        check(unlock.await(10, java.util.concurrent.TimeUnit.SECONDS))
                    }
                }
                try {
                    withTimeout(8_000) { held.await() }
                    release.complete(Unit)
                    withTimeout(8_000) { send.join() }
                } finally {
                    unlock.countDown()
                    replace.await()
                }
                assertEquals(before, app.cache.read(scope, "draft"))
                assertEquals(outboxBefore, app.cache.read(owner, OFFLINE_OUTBOX_KIND))
            }
            assertTrue(vm.chat.value.queued.isEmpty())
            assertTrue(fixture.requests.none { it.string("method") == "prompt.submit" })
        } finally {
            release.complete(Unit)
            vm.beforeUnsentBoxCommitForTest = null
        }
    }

    @Test fun reconnectKeepsTheOpenChatDraftAndAttachmentVisible() = withFixture(canonical = true) { vm, fixture ->
        val origin = fixture.scope.origin
        saveColdReconnectSignIn(vm)
        runBlocking { app.cache.write(fixture.scope, "selected-session", "chat-a", protected = true) }
        val reachedCache = kotlinx.coroutines.CompletableDeferred<Unit>()
        val releaseCache = kotlinx.coroutines.CompletableDeferred<Unit>()
        val releaseProbe = kotlinx.coroutines.CompletableDeferred<Unit>()
        val draft = TextFieldValue("Keep this draft", androidx.compose.ui.text.TextRange(4))
        val source = File.createTempFile("reconnect-image-", ".png", app.cacheDir)
        Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888).apply {
            source.outputStream().use { assertTrue(compress(Bitmap.CompressFormat.PNG, 100, it)) }
            recycle()
        }
        val scope = fixture.scope.session("chat-a")
        val chip = dev.hermes.android.data.stagedChatFile(source, "notes.png", "image/png", scope.key).getJSONObject("file")
        runBlocking { app.cache.write(scope, "draft", Draft(draft.text, 4, 4, listOf(chip)).encode(), protected = true) }
        val transcript = "Compare the two plans."
        try {
            compose.runOnIdle {
                fixture.refuseConnection = true
                vm.reachRetryDelayForTest = { releaseProbe.await() }
                vm.restoreReadGateForTest = { reachedCache.complete(Unit); releaseCache.await() }
                vm.composer(draft)
                flow<List<JSONObject>>(vm, "_attachments").value = listOf(chip)
                flow<AppState>(vm, "_ui").value = vm.ui.value.copy(connected = false)
                dev.hermes.android.data.HermesReach.failed(origin, java.net.ConnectException("Synthetic outage"))
            }
            await { compose.onAllNodesWithText("Can't reach Hermes · check your connection").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText("Can't reach Hermes · check your connection").assertIsDisplayed()
            compose.onNodeWithText(transcript).assertIsDisplayed()
            fixture.holdNextAuthResponse.set(true)
            fixture.refuseConnection = false
            compose.onNodeWithTag("beacon-offline-retry").performClick()
            await { fixture.heldAuthRequest.get() != null }
            compose.onNodeWithTag("session-restore-logo").assertDoesNotExist()
            compose.onNodeWithText(transcript).assertIsDisplayed()
            compose.onNodeWithTag("message-input").assertIsDisplayed()
            compose.onNodeWithTag("pending-attachment-chip").assertTextContains("notes.png")
            compose.onNodeWithTag("beacon-offline-text").assertTextEquals("Reconnecting…")
            assertEquals(draft, vm.composer.value)
            assertEquals(listOf(chip), vm.attachments.value)
            fixture.releaseHeldAuthResponse.set(true)
            await { reachedCache.isCompleted }
            assertEquals(draft, vm.composer.value)
            val persisted = runBlocking { Draft.decode(requireNotNull(app.cache.read(scope, "draft"))) }
            assertEquals(chip.string("staged_base64"), persisted.attachments.single().string("staged_base64"))
            releaseCache.complete(Unit)
            runBlocking { withTimeout(15_000) { vm.awaitSelection() } }
            assertTrue(vm.ui.value.connected)
            assertEquals("chat-a", vm.chat.value.sessionId)
            compose.onNodeWithTag("beacon-offline-banner").assertDoesNotExist()
            compose.onNodeWithText(transcript).assertIsDisplayed()
            compose.onNodeWithTag("pending-attachment-chip").assertTextContains("notes.png")
            assertEquals(draft, vm.composer.value)
            compose.onNodeWithTag("message-send").assertIsEnabled().performClick()
            await { fixture.requests.any { it.string("method") == "prompt.submit" } }
            assertEquals(1, fixture.requests.count { it.string("method") == "image.attach_bytes" })
            val prompt = fixture.requests.single { it.string("method") == "prompt.submit" }.getJSONObject("params")
            assertEquals(draft.text, prompt.string("text"))
            assertEquals(fixture.unseenRuntime("chat-a"), prompt.string("session_id"))
        } finally {
            fixture.refuseConnection = false
            releaseProbe.complete(Unit)
            releaseCache.complete(Unit)
            fixture.releaseHeldAuthResponse.set(true)
            dev.hermes.android.data.HermesReach.answered(origin)
            source.delete()
        }
    }

    @Test fun pickerReadBegunBeforeRemovalCannotRestageBytes() = withFixture { vm, fixture -> withStallLink(fixture.client) {
        saveColdReconnectSignIn(vm)
        val owner = fixture.scope
        val name = "held-before-unlink.txt"
        val export = File(File(app.cacheDir, "exports").apply { mkdirs() }, name)
        export.delete()
        android.system.Os.mkfifo(export.path, "600".toInt(8))
        val readerOpen = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val size = (dev.hermes.android.data.textFrameFileBytes(name, "text/plain") + 65_536).toInt()
        val picked = File.createTempFile("removed-pick-", ".txt", export.parentFile).apply { writeText("Picked before removal") }
        val oldFile = ChatAttachmentStore.adopt(File.createTempFile("removed-staged-", ".txt", app.cacheDir).apply { writeText("Old staged bytes") },
            java.util.UUID.randomUUID().toString(), owner)
        val writer = kotlin.concurrent.thread(isDaemon = true) {
            runCatching { export.outputStream().use { out ->
                readerOpen.countDown()
                check(release.await(12, java.util.concurrent.TimeUnit.SECONDS))
                out.write(ByteArray(size) { 'a'.code.toByte() })
            } }
        }
        val suffix = "." + owner.copy(profile = "", session = "").key
        val uri = androidx.core.content.FileProvider.getUriForFile(app, app.packageName + ".files", export)
        try {
            val pickedUri = androidx.core.content.FileProvider.getUriForFile(app, app.packageName + ".files", picked)
            val pickedUpload = compose.runOnIdle { requireNotNull(vm.uploadPickedAttachment(pickedUri, vm.attachmentPickerRequest())) }
            runBlocking { withTimeout(15_000) { pickedUpload.join() } }
            val ready = vm.attachments.value.single { it.string("name") == picked.name }
            val kept = requireNotNull(ChatAttachmentStore.file(ready, owner.session(vm.chat.value.sessionId)))
            assertEquals("Picked before removal", kept.readText())
            assertTrue(kept.name.endsWith(suffix))

            val upload = compose.runOnIdle { requireNotNull(vm.uploadPickedAttachment(uri, vm.attachmentPickerRequest())) }
            assertTrue("The provider read is held", readerOpen.await(8, java.util.concurrent.TimeUnit.SECONDS))
            app.push
            NativeDeviceRemoval.removed(requireNotNull(app.auth.deviceRemovalAuthority(owner)))
            await { NativePairing.deviceId(app, owner) == null && !oldFile.exists() && !kept.exists() }
            release.countDown()
            runBlocking { withTimeout(15_000) { upload.join() } }
            assertTrue("No chip from the retired link", vm.attachments.value.none { it.string("name") == name })
            assertTrue("No bytes restaged after the purge", ChatAttachmentStore.dir?.listFiles().orEmpty().none { it.name.endsWith(suffix) })
            assertTrue(fixture.requests.none { it.string("method") == "prompt.submit" || it.string("path") == "/api/upload" })
        } finally {
            release.countDown()
            writer.join(2_000)
            export.delete()
            picked.delete()
            oldFile.delete()
            ChatAttachmentStore.dir?.listFiles()?.filter { it.name.endsWith(suffix) }?.forEach { it.delete() }
            app.getSharedPreferences("push-binding", Context.MODE_PRIVATE).edit()
                .remove("removed:" + NativePairing.accountKey(owner).removePrefix("device:")).commit()
        }
    } }

    private fun heldColdRetry(remove: Boolean) = withFixture { vm, fixture -> withStallLink(fixture.client) {
        saveColdReconnectSignIn(vm)
        val owner = fixture.scope
        val received = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val retryTick = CompletableDeferred<Unit>()
        val attempts = java.util.concurrent.atomic.AtomicInteger()
        val reachProbe = BeaconViewModel::class.java.getDeclaredField("reachProbe").apply { isAccessible = true }
        try {
            val connect = compose.runOnIdle {
                vm.reachRetryDelayForTest = { retryTick.await() }
                vm.profileSwitchClientFactoryForTest = { auth ->
                    dev.hermes.android.data.BeaconClient(auth, app.auth, fixture, persistContext = false) { builder ->
                        builder.addInterceptor { chain ->
                            if (chain.request().url.encodedPath == "/api/auth/me" && attempts.incrementAndGet() == 1) {
                                received.countDown()
                                check(release.await(10, java.util.concurrent.TimeUnit.SECONDS))
                                throw java.net.SocketTimeoutException("Synthetic connect timeout")
                            }
                            chain.proceed(chain.request())
                        }
                        fixture.configureHttp(builder)
                    }
                }
                vm.connect(owner.origin)
            }
            assertTrue(received.await(6, java.util.concurrent.TimeUnit.SECONDS))
            if (remove) {
                app.push
                NativeDeviceRemoval.removed(requireNotNull(app.auth.deviceRemovalAuthority(owner)))
                assertNull(NativePairing.deviceId(app, owner))
            }
            release.countDown()
            runBlocking { withTimeout(12_000) { connect.join() } }
            assertTrue(owner.origin in HermesReach.origins.value)
            val retry = compose.runOnIdle {
                vm.foreground(false)
                vm.foreground(true)
                reachProbe.get(vm) as Job?
            }
            retryTick.complete(Unit)
            runBlocking { withTimeout(12_000) { retry?.join() } }
            assertEquals("Only a current link can start the automatic cold retry", if (remove) 1 else 2, attempts.get())
            if (remove) {
                val manual = compose.runOnIdle { vm.connect(owner.origin) }
                runBlocking { withTimeout(12_000) { manual.join() } }
                assertEquals(2, attempts.get())
            }
            await { vm.ui.value.connected }
        } finally {
            release.countDown()
            retryTick.complete(Unit)
            vm.reachRetryDelayForTest = null
            HermesReach.answered(owner.origin)
            app.getSharedPreferences("push-binding", Context.MODE_PRIVATE).edit()
                .remove("removed:" + NativePairing.accountKey(owner).removePrefix("device:")).commit()
        }
    } }

    @Test fun heldColdRequestCannotRestartAutomaticRetryAfterRemoval() = heldColdRetry(true)
    @Test fun heldColdRequestCanRestartAutomaticRetryOnTheSameLink() = heldColdRetry(false)

    private fun heldColdContinuationAfterRemoval(afterPush: Boolean) = withFixture { vm, fixture -> withStallLink(fixture.client) {
        saveColdReconnectSignIn(vm)
        val owner = fixture.scope
        val startedLink = NativePairing.capture(owner)
        val admitted = app.auth.read(owner.origin).signInAdmission
        val attempts = java.util.concurrent.atomic.AtomicInteger()
        val release = CompletableDeferred<Unit>()
        val held = CompletableDeferred<Unit>()
        val source = "fixture-held-reconnect"
        val previousPushFactory = dev.hermes.android.push.KeepConnectedService.clientFactoryForTest
        val deferred = BeaconViewModel::class.java.getDeclaredField("connectAfterPush").apply { isAccessible = true }
        val connectJob = BeaconViewModel::class.java.getDeclaredField("connectJob").apply { isAccessible = true }
        fun unlink() {
            NativeDeviceRemoval.removed(requireNotNull(app.auth.deviceRemovalAuthority(owner)))
            assertNull(NativePairing.deviceId(app, owner))
            assertFalse(startedLink.isCurrent())
            assertSame(admitted, app.auth.read(owner.origin).signInAdmission)
        }
        try {
            val first = compose.runOnIdle {
                vm.profileSwitchClientFactoryForTest = { auth ->
                    dev.hermes.android.data.BeaconClient(auth, app.auth, fixture, persistContext = false) { builder ->
                        builder.addInterceptor { chain ->
                            if (chain.request().url.encodedPath == "/api/auth/me" && attempts.incrementAndGet() == 1)
                                throw java.net.SocketTimeoutException("Synthetic cold connect timeout")
                            chain.proceed(chain.request())
                        }
                        fixture.configureHttp(builder)
                    }
                }
                vm.connect(owner.origin)
            }
            runBlocking { withTimeout(12_000) { first.join() } }
            assertNull(vm.client)
            assertTrue(vm.ui.value.authenticated)
            assertEquals(1, attempts.get())
            compose.runOnIdle { vm.foreground(false) }
            HermesReach.answered(owner.origin)
            if (afterPush) {
                dev.hermes.android.push.KeepConnectedService.clientFactoryForTest = fixture::freshClientFor
                assertTrue(app.push.bindKeepConnectedSource(owner, source))
                val push = compose.runOnIdle {
                    val transition = vm.viewModelScope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
                        try { kotlinx.coroutines.awaitCancellation() }
                        finally { kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { held.complete(Unit); release.await() } }
                    }
                    field(vm, "modeTransition", transition)
                    vm.handlePush(source, "fixture-event")
                }
                runBlocking { withTimeout(8_000) { held.await() } }
                compose.runOnIdle { vm.foreground(true) }
                await { deferred.get(vm) != null }
                unlink()
                release.complete(Unit)
                runBlocking { withTimeout(12_000) { push.join() } }
            } else runBlocking {
                withTimeout(12_000) {
                    val writer = launch { app.cache.edit { held.complete(Unit); release.await() } }
                    try {
                        held.await()
                        val foregroundWork = compose.runOnIdle {
                            val scope = checkNotNull(vm.viewModelScope.coroutineContext[Job])
                            val earlier = scope.children.toSet()
                            vm.foreground(true)
                            scope.children.filterNot { it in earlier }.toList()
                        }
                        assertTrue("Foreground waits for the saved chat while the Room writer is held", foregroundWork.any { it.isActive })
                        unlink()
                        release.complete(Unit)
                        writer.join()
                        foregroundWork.forEach { it.join() }
                    } finally { release.complete(Unit) }
                }
            }
            val resumed = compose.runOnIdle { connectJob.get(vm) as Job? }
            runBlocking { withTimeout(12_000) { resumed?.join() } }
            assertEquals("A retired link must not start a deferred connect", 1, attempts.get())
            val deliberate = compose.runOnIdle {
                vm.checkHermesReach(now = true)
                requireNotNull(connectJob.get(vm) as Job?)
            }
            runBlocking { withTimeout(12_000) { deliberate.join() } }
            assertEquals(2, attempts.get())
            assertTrue(vm.ui.value.connected)
        } finally {
            release.complete(Unit)
            HermesReach.answered(owner.origin)
            if (afterPush) dev.hermes.android.push.KeepConnectedService.clientFactoryForTest = previousPushFactory
            app.getSharedPreferences("push-binding", Context.MODE_PRIVATE).edit()
                .remove("source:" + source.digest())
                .remove("removed:" + NativePairing.accountKey(owner).removePrefix("device:")).commit()
        }
    } }

    @Test fun foregroundCachePaintCannotRestartAColdConnectAfterRemoval() = heldColdContinuationAfterRemoval(false)
    @Test fun failedPushCannotResumeAColdConnectAfterRemoval() = heldColdContinuationAfterRemoval(true)

    @Test fun aTailscaleSelfReconnectKeepsItsButtonAndNeverShowsTheLogo() = withFixture { vm, fixture ->
        val hint = dev.hermes.android.data.TailscaleHint
        val (stuck, launch) = hint.stuck to hint.launch
        val origin = fixture.scope.origin
        saveColdReconnectSignIn(vm)
        runBlocking { app.cache.write(fixture.scope, "selected-session", "chat-a", protected = true) }
        val reachedCache = kotlinx.coroutines.CompletableDeferred<Unit>()
        val releaseCache = kotlinx.coroutines.CompletableDeferred<Unit>()
        try {
            hint.stuck = { _, _ -> true }
            hint.launch = { Intent(Intent.ACTION_MAIN).setPackage(dev.hermes.android.data.TAILSCALE_PACKAGE) }
            fixture.refuseConnection = true
            val cold = compose.runOnIdle { vm.connect(origin) }
            runBlocking { withTimeout(12_000) { cold.join() } }
            fixture.holdNextAuthResponse.set(true)
            compose.runOnIdle {
                vm.restoreReadGateForTest = { reachedCache.complete(Unit); releaseCache.await() }
                fixture.refuseConnection = false
            }
            compose.onNodeWithTag("beacon-open-tailscale").assertHasClickAction()
            await { reachedCache.isCompleted || fixture.heldAuthRequest.get() != null }
            compose.onNodeWithTag("session-restore-logo").assertDoesNotExist()
            compose.onNodeWithTag("beacon-open-tailscale").assertIsDisplayed().assertHasClickAction()
            compose.onNodeWithTag("beacon-offline-text").assertTextEquals("Reconnecting…")
            releaseCache.complete(Unit)
            fixture.releaseHeldAuthResponse.set(true)
            await { vm.ui.value.connected && origin !in dev.hermes.android.data.HermesReach.origins.value }
            compose.onNodeWithTag("beacon-offline-banner").assertDoesNotExist()
        } finally {
            releaseCache.complete(Unit)
            fixture.releaseHeldAuthResponse.set(true)
            dev.hermes.android.data.HermesReach.answered(origin)
            hint.stuck = stuck
            hint.launch = launch
        }
    }

    @Test fun aGenericColdStallRetriesInTheForegroundAndPicksUpTheLink() = withFixture { vm, fixture ->
        val hint = dev.hermes.android.data.TailscaleHint
        val stuck = hint.stuck
        val origin = fixture.scope.origin
        saveColdReconnectSignIn(vm)
        try {
            hint.stuck = { _, _ -> false }
            fixture.refuseConnection = true
            compose.runOnIdle { vm.connect(origin) }
            await { !vm.ui.value.loading && !vm.ui.value.connected && origin in dev.hermes.android.data.HermesReach.origins.value }
            compose.onNodeWithText("Can't reach Hermes · check your connection").assertIsDisplayed()
            fixture.holdNextAuthResponse.set(true)
            fixture.refuseConnection = false
            compose.waitUntil(12_000) { fixture.heldAuthRequest.get() != null }
            fixture.releaseHeldAuthResponse.set(true)
            await { vm.ui.value.connected && origin !in dev.hermes.android.data.HermesReach.origins.value }
            compose.onNodeWithTag("beacon-offline-banner").assertDoesNotExist()
        } finally {
            fixture.refuseConnection = false
            fixture.releaseHeldAuthResponse.set(true)
            dev.hermes.android.data.HermesReach.answered(origin)
            hint.stuck = stuck
        }
    }

    @Test fun aColdUnreachableHermesWithoutAVpnSaysSoAndKeepsReconnect() = withFixture { vm, fixture ->
        await { vm.ui.value.connected && vm.client != null }
        try {
            compose.runOnIdle {
                fixture.silentHermes = true
                flow<dev.hermes.android.data.ReachNetwork>(vm, "_reachNetwork").value =
                    dev.hermes.android.data.ReachNetwork("wifi", false, true)
                flow<AppState>(vm, "_ui").value = vm.ui.value.copy(connected = false, loading = false)
                dev.hermes.android.data.HermesReach.failed(vm.ui.value.origin, java.net.ConnectException("Synthetic cold freeze"))
            }
            compose.onNodeWithTag("beacon-offline-banner").assertIsDisplayed()
            dev.hermes.android.ui.fixUxShot("fixux3b-cold-banner")
            compose.onNodeWithText(fixUx3bText("Can't reach Hermes · check your connection")).assertIsDisplayed()
            compose.onNodeWithTag("beacon-offline-retry").assertTextContains(fixUx3bText("Reconnect"))
            compose.onAllNodesWithTag("beacon-open-tailscale").assertCountEquals(0)
        } finally {
            fixture.silentHermes = false
            dev.hermes.android.data.HermesReach.answered(fixture.scope.origin)
        }
    }

    private fun fixUx3bText(text: String): String {
        val language = args.getString("native_ui_language", "en")
        if (language == "en") return text
        return translateUi(app.readTranslations().optJSONObject(language) ?: EmptyUiStrings, text)
    }

    @Test fun aDeletedSelectedChatWithoutADraftReturnsToTheChatList() = withFixture { vm, fixture ->
        compose.runOnIdle {
            field(vm, "streamWatchMs", 150L)
            vm.selectSession("chat-a")
        }
        val selection = BeaconViewModel::class.java.getDeclaredField("selectionJob").apply { isAccessible = true }
        val watch = BeaconViewModel::class.java.getDeclaredField("sessionWatch").apply { isAccessible = true }
        await { vm.chat.value.sessionId == "chat-a" && vm.chat.value.projectionReady &&
            (selection.get(vm) as? Job)?.isCompleted == true && (watch.get(vm) as? Job)?.isActive == true }
        val before = fixture.rejectedRequests.size
        fixture.sessions.remove("chat-a")
        await { fixture.rejectedRequests.drop(before).any { it.string("path") == "/api/sessions/chat-a" && it.optInt("status") == 404 } }
        await { vm.ui.value.showSessions || vm.chat.value.status.startsWith("Chat unavailable") }
        dev.hermes.android.ui.fixUxShot("fixux3b-deleted-selected-chat")
        assertTrue("Hermes confirmed the chat was gone, so the list is open", vm.ui.value.showSessions)
        assertNotEquals("chat-a", vm.chat.value.sessionId)
    }

    /**
     * UX-REVIEW2 P2-4: each banner state keeps 6 dp between its words and the banner's top and bottom at this run's text scale, including
     * the two-line Tailscale line at 1.3. The run's font comes from its arguments, so the class runs once at 1.0 and once at 1.3.
     */
    @Test fun everyOfflineBannerStateKeepsItsWordsOffTheBannerEdges() = withFixture { vm, fixture ->
        await { vm.ui.value.connected && vm.client != null }
        val hint = dev.hermes.android.data.TailscaleHint
        val (stuck, launch) = hint.stuck to hint.launch
        val origin = vm.ui.value.origin
        fun wordsClearTheEdges(label: String) {
            compose.waitForIdle()
            val banner = compose.onNodeWithTag("beacon-offline-banner").getUnclippedBoundsInRoot()
            val words = compose.onNodeWithTag("beacon-offline-text", useUnmergedTree = true).getUnclippedBoundsInRoot()
            assertTrue("$label: words start below the top edge (gap ${words.top - banner.top})", words.top - banner.top >= 6.dp - 1.dp)
            assertTrue("$label: words end above the bottom edge (gap ${banner.bottom - words.bottom})", banner.bottom - words.bottom >= 6.dp - 1.dp)
            assertTrue("$label: the banner keeps its 48 dp target (${banner.height})", banner.height >= 48.dp)
        }
        try {
            // No client: a stopped connection cannot publish its own state over the banner's while the test reads it.
            compose.runOnIdle { field(vm, "client", null); flow<AppState>(vm, "_ui").value = vm.ui.value.copy(connected = false, loading = false) }
            compose.waitUntil(5_000) { compose.onAllNodesWithText("Offline · showing saved chats").fetchSemanticsNodes().isNotEmpty() }
            wordsClearTheEdges("offline")
            capture("fixux3c-banner-${args.getString("native_ui_font")}-offline")
            compose.runOnIdle { flow<AppState>(vm, "_ui").value = vm.ui.value.copy(connected = false, loading = true) }
            compose.waitUntil(5_000) { compose.onAllNodesWithText("Reconnecting…").fetchSemanticsNodes().isNotEmpty() }
            wordsClearTheEdges("reconnecting")
            capture("fixux3c-banner-${args.getString("native_ui_font")}-reconnecting")
            compose.runOnIdle { field(vm, "client", fixture.client); flow<AppState>(vm, "_ui").value = vm.ui.value.copy(connected = true, loading = false) }
            fixture.silentHermes = true
            dev.hermes.android.data.HermesReach.failed(origin, java.net.ConnectException("Synthetic banner check"))
            compose.waitUntil(10_000) { compose.onAllNodesWithText("Can't reach Hermes · check your connection").fetchSemanticsNodes().isNotEmpty() }
            wordsClearTheEdges("can't reach")
            capture("fixux3c-banner-${args.getString("native_ui_font")}-cant-reach")
            hint.stuck = { _, _ -> true }
            hint.launch = { Intent(Intent.ACTION_MAIN).setPackage(dev.hermes.android.data.TAILSCALE_PACKAGE) }
            // The hint is not state the screen observes: a fresh reach answer recomposes the banner with it.
            dev.hermes.android.data.HermesReach.answered(origin)
            dev.hermes.android.data.HermesReach.failed(origin, java.net.ConnectException("Synthetic banner check"))
            compose.waitUntil(10_000) { compose.onAllNodesWithText("Can't reach Hermes. Tailscale may be stuck.").fetchSemanticsNodes().isNotEmpty() }
            wordsClearTheEdges("tailscale")
            capture("fixux3c-banner-${args.getString("native_ui_font")}-tailscale")
        } finally {
            hint.stuck = stuck; hint.launch = launch
            fixture.silentHermes = false
            dev.hermes.android.data.HermesReach.answered(origin)
        }
    }

    /**
     * tailnet-129 report shots: the Tailscale line with Open Tailscale as the owner sees it. The run's theme, language and font come from its arguments, so
     * this waits on tags only; each shot goes out in the run's log as base64 (no device file to pull).
     */
    @Test fun theTailscaleLineShot() = withFixture { vm, fixture ->
        await { vm.ui.value.connected && vm.client != null }
        val hint = dev.hermes.android.data.TailscaleHint
        val (stuck, launch) = hint.stuck to hint.launch
        try {
            hint.stuck = { _, _ -> true }
            hint.launch = { Intent(Intent.ACTION_MAIN).setPackage(dev.hermes.android.data.TAILSCALE_PACKAGE) }
            fixture.silentHermes = true
            dev.hermes.android.data.HermesReach.failed(vm.ui.value.origin, java.net.ConnectException("Synthetic tailnet freeze"))
            compose.waitUntil(10_000) { compose.onAllNodesWithTag("beacon-open-tailscale").fetchSemanticsNodes().isNotEmpty() }
            compose.waitForIdle(); Thread.sleep(500)
            val shot = compose.onNodeWithTag("beacon-offline-banner").captureToImage().asAndroidBitmap()
            val png = java.io.ByteArrayOutputStream().also { shot.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
            val name = listOf(args.getString("native_ui_theme", "dark"), args.getString("native_ui_language", "en"), args.getString("native_ui_font", "1.0")).joinToString("-")
            androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().sendStatus(2, android.os.Bundle().apply { putString("tailnet_shot_$name", android.util.Base64.encodeToString(png, android.util.Base64.NO_WRAP)) })
        } finally { hint.stuck = stuck; hint.launch = launch; fixture.silentHermes = false }
    }

    /**
     * tailnet-129 (Root msg_2a40bebf7c23 (3), msg_0a8f7d72aac5): opening the app into a frozen tailnet. The cold connect gets no answer, the line names
     * Tailscale with Open Tailscale, and once Hermes answers again the app connects by itself within about 5 s, with nothing to tap.
     */
    @Test fun aColdOpenIntoASilentHermesSaysTailscaleAndConnectsByItselfOnceHermesAnswers() = withFixture { vm, fixture ->
        await { vm.ui.value.connected && vm.client != null }
        // The hint stands in for a tailnet Hermes, a VPN and the phone's own internet (the emulator has none). By name, so the base build runs this too.
        val hint = runCatching { Class.forName("dev.hermes.android.data.TailscaleHint") }.getOrNull()
        val instance = hint?.getField("INSTANCE")?.get(null)
        fun set(name: String, value: Any?) { hint?.methods?.first { it.name == "set$name" }?.invoke(instance, value) }
        val prior = hint?.let { it.getMethod("getStuck").invoke(instance) to it.getMethod("getLaunch").invoke(instance) }
        val origin = vm.ui.value.origin
        try {
            set("Stuck", { _: String, _: dev.hermes.android.data.ReachNetwork -> true })
            set("Launch", { _: android.content.Context -> Intent(Intent.ACTION_MAIN).setPackage("com.tailscale.ipn") })
            // A cold open: no connection yet, and Hermes answers nothing.
            saveColdReconnectSignIn(vm)
            fixture.refuseConnection = true
            val opening = compose.runOnIdle {
                field(vm, "client", null)
                flow<AppState>(vm, "_ui").value = vm.ui.value.copy(connected = false, loading = false)
                vm.connect(origin)
            }
            runBlocking { withTimeout(10_000) { opening.join() } }
            fixture.silentHermes = true
            fixture.holdNextAuthResponse.set(true)
            fixture.refuseConnection = false
            compose.waitUntil(10_000) { compose.onAllNodesWithText("Can't reach Hermes. Tailscale may be stuck.").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("beacon-open-tailscale").assertExists()
            await { fixture.heldAuthRequest.get() != null }
            compose.onNodeWithTag("beacon-offline-text").assertTextEquals("Reconnecting…")
            compose.onNodeWithTag("beacon-open-tailscale").assertIsDisplayed()
            // Hermes answers again: the app connects by itself.
            val back = android.os.SystemClock.elapsedRealtime()
            fixture.silentHermes = false
            await { vm.ui.value.connected && vm.client != null && origin !in dev.hermes.android.data.HermesReach.origins.value }
            assertTrue("the stalled call needed to be cancelled", fixture.heldAuthRequest.get().isCanceled())
            val tookMs = android.os.SystemClock.elapsedRealtime() - back
            androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().sendStatus(2, android.os.Bundle().apply { putString("tailnet_cold_reconnect_ms", "$tookMs") })
            assertTrue("connected by itself within about 5 s of Hermes answering (took $tookMs ms)", tookMs <= 8_000)
            compose.waitUntil(10_000) { compose.onAllNodesWithTag("beacon-offline-banner").fetchSemanticsNodes().isEmpty() }
            receipts += "A cold open into a silent Hermes says Tailscale and connects by itself $tookMs ms after Hermes answers."
        } finally {
            prior?.let { (stuck, launch) -> set("Stuck", stuck); set("Launch", launch) }
            fixture.silentHermes = false
            fixture.refuseConnection = false
            HermesReach.answered(origin)
        }
    }

    @Test fun leavingCancelsAHeldColdAuthResponse() = cancelsHeldColdAuth { it.foreground(false) }

    @Test fun signingOutCancelsAHeldColdAuthResponse() = cancelsHeldColdAuth(signOut = true) { it.logout() }

    private fun saveColdReconnectSignIn(vm: BeaconViewModel) = runBlocking {
        val active = checkNotNull(vm.client)
        app.auth.persist(active.auth.copy(cookies = listOf("hermes_session_at=fixture-only; Max-Age=3600; Path=/; Secure; HttpOnly")))
        active.markAuthPersisted(checkNotNull(app.auth.read(active.scope.origin).signInAdmission))
    }

    private fun cancelsHeldColdAuth(signOut: Boolean = false, cancel: (BeaconViewModel) -> Unit) = withFixture { vm, fixture ->
        await { vm.ui.value.connected && vm.client != null }
        saveColdReconnectSignIn(vm)
        val origin = vm.ui.value.origin
        fixture.holdNextAuthResponse.set(true)
        compose.runOnIdle {
            field(vm, "client", null)
            flow<AppState>(vm, "_ui").value = vm.ui.value.copy(connected = false, loading = false)
            val first = vm.connect(origin)
            assertTrue("loading is visible before the reconnect suspends", vm.ui.value.loading)
            assertSame("another entry reuses the in-flight request", first, vm.connect(origin))
        }
        await { fixture.heldAuthRequest.get() != null }
        compose.runOnIdle { cancel(vm) }
        compose.waitUntil(3_000) { fixture.heldAuthRequest.get().isCanceled() && !vm.ui.value.loading }
        assertFalse(vm.ui.value.connected)
        if (signOut) await { !vm.ui.value.authenticated && app.auth.read(origin).owner.isBlank() }
    }

    @Test fun retiredCallCannotRecreateItsPurgedHeldWords() = withFixture(canonical = true) { vm, fixture ->
        await { vm.ui.value.connected && vm.client != null }
        val origin = vm.ui.value.origin
        val client = fixture.freshClientFor(app.auth.read(origin), app.auth)
        val chat = fixture.scope.session("chat-a")
        val version = checkNotNull(app.auth.authorityEpoch.readVersion())
        val permit = client.signInPermit()
        val current = { permit {} }
        val words = "Synthetic held call words across retirement"
        runBlocking {
            assertTrue(dev.hermes.android.voice.keepUnsentWork(app.cache, chat, listOf(words), current))
            val cacheHeld = kotlinx.coroutines.CompletableDeferred<Unit>()
            val releaseCache = kotlinx.coroutines.CompletableDeferred<Unit>()
            val admitted = kotlinx.coroutines.CompletableDeferred<Unit>()
            try {
                kotlinx.coroutines.withTimeout(6_000) {
                    val purge = launch {
                        app.cache.changeBox(chat) { saved ->
                            cacheHeld.complete(Unit)
                            releaseCache.await()
                            saved?.copy(queued = saved.queued.filterNot { it.text == words })
                        }
                    }
                    cacheHeld.await()
                    val delayed = async {
                        dev.hermes.android.voice.keepUnsentWork(app.cache, chat, listOf(words)) { current().also { admitted.complete(Unit) } }
                    }
                    admitted.await()
                    assertTrue(app.auth.retireIfUnchanged(client.scope, version).removed)
                    releaseCache.complete(Unit)
                    purge.join()
                    assertFalse(delayed.await())
                    app.cache.changeBox(chat) { saved ->
                        assertTrue(saved?.queued.orEmpty().none { it.text == words })
                        null
                    }
                }
            } finally { releaseCache.complete(Unit); client.closeNative() }
        }
    }

    @Test fun aLateStatusFailureCannotRecreateTheStallAfterRetirement() = withFixture { vm, fixture -> withStallLink(fixture.client) {
        await { vm.ui.value.connected && vm.client != null }
        val origin = vm.ui.value.origin
        val reach = dev.hermes.android.data.HermesReach
        val client = fixture.freshClientFor(app.auth.read(origin), app.auth)
        val version = checkNotNull(app.auth.authorityEpoch.readVersion())
        val received = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        try {
            runBlocking {
                fixture.failStatusWhenReleased = {}
                runCatching { client.get("/api/status") }
                assertTrue("failure while signed in marks the outage", origin in reach.origins.value)
                fixture.failStatusWhenReleased = null
                client.get("/api/status")
                assertTrue("the first ordering wrote a stall", app.stalls.completedRows(origin).isNotEmpty())
                fixture.failStatusWhenReleased = { received.countDown(); check(release.await(8, java.util.concurrent.TimeUnit.SECONDS)) }
                val late = checkNotNull(client.suspectReach(client.stallPermit()))
                assertTrue(received.await(5, java.util.concurrent.TimeUnit.SECONDS))
                assertTrue(app.auth.retireIfUnchanged(client.scope, version).removed)
                app.stalls.forget(origin)
                release.countDown(); late.join()
                val detached = client.detachedForLogout()
                try {
                    assertNull("detached logout starts no process-scope probe", detached.suspectReach(detached.stallPermit()))
                } finally { detached.closeNative() }
                assertFalse("the retired request cannot re-open reach", origin in reach.origins.value)
                reach.answered(origin)
                assertTrue("the retired request left no local row", app.stalls.completedRows(origin).isEmpty())
            }
        } finally { release.countDown(); fixture.failStatusWhenReleased = null; client.closeNative(); reach.answered(origin) }
    } }

    /** tailnet-129 (brief: "open chats refresh"): when Hermes answers again, the open chat shows what Hermes wrote in it meanwhile, with nothing to tap. */
    @Test fun theOpenChatIsReadAgainWhenHermesAnswersAgain() = withFixture { vm, fixture ->
        await { vm.ui.value.connected && vm.client != null && vm.chat.value.projectionReady }
        fixture.silentHermes = true
        dev.hermes.android.data.HermesReach.failed(vm.ui.value.origin, java.net.ConnectException("Synthetic tailnet freeze"))
        compose.waitUntil(10_000) { compose.onAllNodesWithTag("beacon-offline-banner").fetchSemanticsNodes().isNotEmpty() }
        val meanwhile = "Synthetic reply written while the phone could not reach Hermes"
        fixture.sessions.getValue("chat-a").getJSONArray("messages").put(json("role" to "assistant", "text" to meanwhile, "row_id" to 970_101))
        fixture.silentHermes = false
        compose.waitUntil(20_000) { compose.onAllNodesWithTag("beacon-offline-banner").fetchSemanticsNodes().isEmpty() }
        await { vm.chat.value.messages.any { it.text == meanwhile } }
        receipts += "When Hermes answers again, the open chat shows what came meanwhile."
    }

    /**
     * tailnet-129 (Root msg_93c0a9e8404d, C2): the owner hung up on a call that could not reach Hermes. The hand-over the call kept for its chat waits in the
     * open chat's box and goes once, by itself, when Hermes answers again.
     */
    @Test fun aHandOverKeptWhenTheCallEndedWaitsInTheChatAndGoesOnceHermesAnswers() = withFixture(canonical = true) { vm, fixture ->
        await { vm.ui.value.connected && vm.client != null && vm.preferences.value.busySendLoaded }
        val words = "Synthetic request kept from a call"
        val chat = fixture.scope.session("chat-a")
        try {
            fixture.silentHermes = true; fixture.holdReady.set(Int.MAX_VALUE)
            dev.hermes.android.data.HermesReach.failed(chat.origin, java.net.ConnectException("Synthetic tailnet freeze"))
            // What the call service does as the call ends, then what the app does when it hears the call ended.
            val signIn = checkNotNull(vm.client).signInPermit()
            runBlocking { dev.hermes.android.voice.keepUnsentWork(app.cache, chat, listOf(words)) { signIn {} } }
            compose.runOnIdle {
                BeaconViewModel::class.java.getDeclaredMethod("showKeptCallWork", dev.hermes.android.voice.CallState::class.java).apply { isAccessible = true }
                    .invoke(vm, dev.hermes.android.voice.CallState(conversationScope = chat))
            }
            await { vm.chat.value.queued.singleOrNull { it.text == words }?.waitingForConnection() == true }
            fun sent() = fixture.requests.count { it.string("method") == "prompt.submit" && it.optJSONObject("params")?.string("text") == words }
            Thread.sleep(2_000)
            assertEquals("nothing went while Hermes was out of reach", 0, sent())
            fixture.holdReady.set(0); fixture.silentHermes = false
            // A timed-out wait reports the chat's state; the reach state and the rows are named with it.
            // Taken by Hermes: no longer waiting (this fixture keeps no user rows, so an accepted row stays on screen as accepted).
            try { await { vm.chat.value.queued.none { it.text == words && it.state == "queued" } && sent() >= 1 } }
            catch (e: Throwable) { throw AssertionError("reach=${dev.hermes.android.data.HermesReach.origins.value} sent=${sent()} rows=${vm.chat.value.queued.map { r -> "${r.state}/${r.outcome}/${r.kind}/${r.held}" }}", e) }
            Thread.sleep(6_000)
            assertEquals("Hermes got it once", 1, sent())
            receipts += "A hand-over kept from a call waits in its chat and goes once when Hermes answers."
        } finally {
            fixture.silentHermes = false
            runBlocking { app.cache.changeBox(chat) { saved -> saved?.copy(queued = saved.queued.filterNot { it.text == words }) } }
        }
    }

    @Test fun interruptedTurnKeepsLiveProgressAndQueuedDraftUntilTerminalReplay() = withFixture { vm, fixture ->
        kotlinx.coroutines.runBlocking { app.cache.delete(fixture.scope.session("chat-a"), "live:runtime-chat-a") }
        val subscriptionsBeforeSend = fixture.streamSubscriptions.get()
        compose.runOnIdle { fixture.persistTerminalMessages = true; vm.composer(TextFieldValue("First prompt")); vm.send() }
        await { fixture.requests.any { it.string("method") == "prompt.submit" } && vm.chat.value.streamId == "runtime-chat-a" }
        await { fixture.streamSubscriptions.get() > subscriptionsBeforeSend }
        fixture.emitNativeEvent("message.delta", json("text" to "Partial answer"))
        await { vm.chat.value.liveText == "Partial answer" }

        compose.runOnIdle { vm.composer(TextFieldValue("Queued follow-up")); vm.queue() }
        await { vm.chat.value.queued.singleOrNull()?.text == "Queued follow-up" }
        val subscriptionsBeforeReconnect = fixture.streamSubscriptions.get()
        val requestsBeforeReconnect = fixture.requests.size
        // An inventory read can land while recovery is checking this runtime.
        fun scopedStatus() = fixture.requests.asSequence().drop(requestsBeforeReconnect)
            .filter { it.string("method") == "session.active_list" }
            .mapNotNull { it.optJSONObject("params") }
            .firstOrNull { it.string("current_session_id") == "runtime-chat-a" && it.string("profile") == fixture.scope.profile }
        fixture.nativeStatusFailure = true
        fixture.interruptActiveNativeStream()
        await { scopedStatus() != null }
        await { fixture.streamSubscriptions.get() > subscriptionsBeforeReconnect }

        assertEquals("The interrupted runtime remains selected", "runtime-chat-a", vm.chat.value.streamId)
        assertEquals("Live text survives passive history without active_stream_id", "Partial answer", vm.chat.value.liveText)
        assertEquals("The queued draft is retained", "Queued follow-up", vm.chat.value.queued.single().text)
        // Where the retained message shows (T1): a row of the queue box, not a chat bubble, while the turn is interrupted.
        val heldId = vm.chat.value.queued.single().id
        compose.onNodeWithTag("queue-text:$heldId").assertIsDisplayed()
        compose.onAllNodesWithTag("queued-message:$heldId").assertCountEquals(0)
        compose.onAllNodes(hasText("Queued follow-up") and hasAnyAncestor(hasTestTag("conversation-transcript")), useUnmergedTree = true).assertCountEquals(0)
        // Either line says the outcome is not known: "Reply status unknown", or "Couldn't check the reply \u00b7 your messages are kept".
        assertTrue("The UI keeps explicit recovery uncertainty: ${vm.chat.value.status}", vm.chat.value.status.let { it.contains("unknown", ignoreCase = true) || it.startsWith("Couldn't check the reply") })
        assertFalse("An unproven outcome is not shown as complete", vm.chat.value.status.contains("complete", ignoreCase = true))
        assertEquals("No queued prompt is submitted on an unproven outcome", 1, fixture.requests.count { it.string("method") == "prompt.submit" })
        val activeList = checkNotNull(scopedStatus())
        assertEquals("runtime-chat-a", activeList.getString("current_session_id"))
        assertEquals(fixture.scope.profile, activeList.getString("profile"))

        fixture.nativeStatusFailure = false
        val requestsBeforeCompletion = fixture.requests.size
        fixture.terminalOnActiveList = json("text" to "Completed answer")
        fixture.interruptActiveNativeStream()
        // 1.1.34 (93c0090b): the replayed terminal event ends the stream and the final reply is read from the saved history and shown, but this legacy gateway names no
        // admission, so the turn cannot be proven and the queued follow-up stays queued (FinishedTurnTest.aQueuedFollowUpIsSentOnlyOnceTheFinishedTurnIsProven covers the
        // proven case; on the device terminalCanonicalAdmissionWakesTheNextPhoneMessageWithoutManualReview).
        await { vm.chat.value.streamId.isBlank() && vm.chat.value.messages.any { it.text == "Completed answer" } }
        val afterTerminal = fixture.requests.toList().drop(requestsBeforeCompletion)
        assertTrue("The terminal history refresh happens", afterTerminal.any { it.string("path") == "/api/sessions/chat-a/messages" })
        assertTrue("The terminal read follows a scoped status read", afterTerminal.any { it.string("method") == "session.active_list" && it.getJSONObject("params").string("current_session_id") == "runtime-chat-a" && it.getJSONObject("params").string("profile") == fixture.scope.profile })
        assertTrue("The completed fixture turn reported idle", fixture.nativeStatusProbes.contains("idle"))
        // Once in the conversation; the closed drawer may preview the same line, so look in the transcript.
        assertEquals(1, vm.chat.value.messages.count { it.text == "Completed answer" })
        compose.onNode(hasText("Completed answer") and hasAnyAncestor(hasTestTag("conversation-transcript")), useUnmergedTree = true).assertIsDisplayed()
        runCatching { compose.waitUntil(3_000) { fixture.requests.count { it.string("method") == "prompt.submit" } > 1 } }
        assertEquals("Nothing is sent before the turn is proven", 1, fixture.requests.count { it.string("method") == "prompt.submit" })
        assertEquals("The queued follow-up is kept, once, and not sent", listOf("Queued follow-up" to "queued"), vm.chat.value.queued.map { it.text to it.state })
        // Still the box's row, and still not a chat bubble: only the final reply is in the conversation.
        compose.onNodeWithTag("queue-text:$heldId").assertIsDisplayed()
        compose.onAllNodesWithTag("queued-message:$heldId").assertCountEquals(0)
        compose.onAllNodes(hasText("Queued follow-up") and hasAnyAncestor(hasTestTag("conversation-transcript")), useUnmergedTree = true).assertCountEquals(0)
        compose.runOnIdle { vm.selectSession("chat-a") }
        await { fixture.requests.count { it.string("method") == "prompt.submit" } == 2 }
        assertTrue("The send after reopening follows a scoped status read", fixture.requests.toList().drop(requestsBeforeCompletion).any { it.string("method") == "session.active_list" && it.getJSONObject("params").string("current_session_id") == "runtime-chat-a" })
        await { vm.chat.value.queued.singleOrNull()?.state == "sent" }
        val retained = vm.chat.value.queued.single()
        assertTrue("The sent queue record carries the exact row identity", retained.rowId.isNotBlank())
        // The saved row reaches the conversation with the next history read after the send (the acknowledgement only names its id).
        await { vm.chat.value.messages.any { it.role == "user" && it.text == "Queued follow-up" } }
        assertEquals(retained.rowId, vm.chat.value.messages.single { it.role == "user" && it.text == "Queued follow-up" }.id)
        assertEquals("The follow-up is submitted once", 2, fixture.requests.count { it.string("method") == "prompt.submit" })
        // Sent: it left the box and is in the conversation once, as its saved row, with its ticks.
        await { compose.onAllNodesWithTag("queue-text:$heldId").fetchSemanticsNodes().isEmpty() }
        compose.onAllNodesWithTag("queue-box").assertCountEquals(0)
        val sentRow = "message-row:${retained.rowId}"
        compose.onNodeWithTag("conversation-transcript").performScrollToNode(hasTestTag(sentRow))
        compose.onAllNodes(hasText("Queued follow-up") and hasAnyAncestor(hasTestTag("conversation-transcript")), useUnmergedTree = true).assertCountEquals(1)
        compose.onNode((hasTestTag("send-tick:delivered") or hasTestTag("send-tick:answered")) and hasAnyAncestor(hasTestTag(sentRow)), useUnmergedTree = true).assertExists()
        receipts += "A real synthetic WebSocket failure preserves partial progress and the queued follow-up while native status is unknown; a replayed terminal event persists the final assistant row, refreshes history immediately, and only then advances the queue."
    }

    @Test fun backgroundCompletedTurnSettlesOnResumeBeforeQueuedSend() = withFixture { vm, fixture ->
        val subscriptionsBefore = fixture.streamSubscriptions.get()
        compose.runOnIdle { vm.newChat() }
        await { vm.chat.value.sessionId.startsWith("new-") && vm.chat.value.projectionReady && !vm.ui.value.newChatOpening }
        // The fixture names the runtime it creates for a chat runtime-<id>; the REST projection carries no runtime id.
        val creatingRuntime = "runtime-" + vm.chat.value.sessionId
        fixture.persistTerminalMessages = true
        compose.runOnIdle { vm.composer(TextFieldValue("First prompt")); vm.send() }
        try { await { fixture.requests.any { it.string("method") == "prompt.submit" } && vm.chat.value.streamId.isNotBlank() } }
        catch (error: Throwable) { throw AssertionError("Send blocked: notice=${vm.ui.value.notice} error=${vm.ui.value.error} status=${vm.chat.value.status} raw=${vm.chat.value.raw.length()} ready=${vm.chat.value.projectionReady} stream=${vm.chat.value.streamId} id=${vm.chat.value.sessionId} requests=${recentCalls(fixture)}", error) }
        val firstRuntime = vm.chat.value.streamId
        assertEquals("The first prompt stays on the runtime that created this chat", creatingRuntime,
            fixture.requests.last { it.string("method") == "prompt.submit" }.getJSONObject("params").string("session_id"))
        @Suppress("UNCHECKED_CAST")
        val clientCreatedSessions = BeaconViewModel::class.java.getDeclaredField("clientCreatedSessions").apply { isAccessible = true }.get(vm) as Set<String>
        assertFalse("The creating-client marker ends after the first accepted prompt", clientCreatedSessions.contains(fixture.scope.session(vm.chat.value.sessionId).key))
        await { fixture.streamSubscriptions.get() > subscriptionsBefore }
        // The follow-up is queued once the first send is settled, as the Queue control allows it (it is off while the send is unsure, ChatScreen composerSendEnabled) and as queue() requires (it refuses,
        // with a short-lived notice and nothing else, while the chat is unsure about the send). A stream can be shown before the send is settled: the chat's own open can follow the run by itself
        // (reattachMarkedRun sets the stream while the send still holds its receipt). G3 run F6, #273: the queue was asked at that moment, refused, and the wait below never saw it.
        await { sendAccepted(vm, fixture, vm.chat.value.sessionId) }
        compose.runOnIdle { vm.composer(TextFieldValue("Queued follow-up")); vm.queue() }
        await { vm.chat.value.queued.singleOrNull()?.text == "Queued follow-up" }

        val observer = LifecycleEventObserver { _, event -> when (event) {
            androidx.lifecycle.Lifecycle.Event.ON_STOP -> vm.foreground(false)
            androidx.lifecycle.Lifecycle.Event.ON_START -> vm.foreground(true)
            else -> Unit
        } }
        compose.runOnUiThread { compose.activity.lifecycle.addObserver(observer) }
        try {
            compose.activityRule.scenario.moveToState(androidx.lifecycle.Lifecycle.State.CREATED)
            fixture.nativeTurnStatus = "idle"
            // Hermes moved the chat while the app was away: its old runtime is gone and refused (4001); a resume mints the next one. While a runtime is
            // live, a resume reuses it (tui_gateway/methods_session.py, the live fast path), so only remapping the resume left two live runtimes.
            fixture.reapRuntime(vm.chat.value.sessionId)
            fixture.retainNativeEvent(firstRuntime, "message.complete", json("text" to "Completed while backgrounded"))
            val beforeResume = fixture.requests.size
            // A send naming the moved chat's old runtime is refused (4001) and never reaches a turn: the accepted attempts are the sends.
            fun submits() = fixture.requests.withIndex().filter { it.value.string("method") == "prompt.submit" }
            fun refused() = submits().filter { (i, r) -> i >= beforeResume && r.getJSONObject("params").string("session_id") in fixture.reapedRuntimes }
            fun accepted() = submits().size - refused().size
            compose.activityRule.scenario.moveToState(androidx.lifecycle.Lifecycle.State.RESUMED)

            try { await { vm.chat.value.messages.any { it.text == "Completed while backgrounded" } } }
            catch (error: Throwable) { throw AssertionError("Background reply missing: status=${vm.chat.value.status} requests=${recentCalls(fixture)}", error) }
            try { await { accepted() == 2 } }
            catch (error: Throwable) { throw AssertionError("Queued follow-up not submitted: status=${vm.chat.value.status} queued=${vm.chat.value.queued.map { it.state }} probes=${fixture.nativeStatusProbes} requests=${recentCalls(fixture)}", error) }
            val queuedSubmitIndex = fixture.requests.indexOfLast { it.string("method") == "prompt.submit" }
            assertTrue("Resume asks about the scoped runtime before the FIFO send", fixture.requests.toList().subList(beforeResume, queuedSubmitIndex).any {
                it.string("method") == "session.active_list" && it.getJSONObject("params").string("current_session_id") == "$firstRuntime-resumed" && it.getJSONObject("params").string("profile") == fixture.scope.profile
            })
            assertTrue("The resumed fixture turn reported idle", fixture.nativeStatusProbes.contains("idle"))
            await { vm.chat.value.queued.singleOrNull()?.state == "sent" }
            val retained = vm.chat.value.queued.single()
            assertTrue("The retained follow-up has an exact row receipt", retained.rowId.isNotBlank())
            await { vm.chat.value.messages.any { it.role == "user" && it.id == retained.rowId } }
            assertEquals(retained.rowId, vm.chat.value.messages.single { it.role == "user" && it.text == "Queued follow-up" }.id)
            assertEquals("The queued follow-up is sent once", 2, accepted())
            assertEquals("It reached the chat's live runtime once", 1, submits().count { (_, r) -> r.getJSONObject("params").let { it.string("session_id") == "$firstRuntime-resumed" && it.string("text").contains("Queued follow-up") } })
            assertEquals("Only one attempt named the old runtime, and it was refused", 1, refused().size)
            // Once in the conversation; the closed drawer's history row may preview the same line, so look in the transcript.
            assertEquals(1, vm.chat.value.messages.count { it.text == "Completed while backgrounded" })
            compose.onNode(hasText("Completed while backgrounded") and hasAnyAncestor(hasTestTag("conversation-transcript")), useUnmergedTree = true).assertIsDisplayed()

            await { fixture.streamSubscriptions.get() > subscriptionsBefore + 1 }
            fixture.nativeTurnStatus = "idle"
            fixture.emitNativeEvent("message.complete", json("text" to "Queued follow-up completed"))
            fun followUpSettled() = vm.chat.value.messages.any { it.text == "Queued follow-up completed" } && vm.chat.value.streamId.isBlank()
            // The fixture pushes a live event only to the socket subscribed at that instant; if the app was re-subscribing,
            // the reply is still persisted, so foreground recovery (the behaviour under test above) must settle it.
            if (!runCatching { compose.waitUntil(5_000) { followUpSettled() } }.isSuccess) {
                compose.activityRule.scenario.moveToState(androidx.lifecycle.Lifecycle.State.CREATED)
                compose.activityRule.scenario.moveToState(androidx.lifecycle.Lifecycle.State.RESUMED)
            }
            try { await { followUpSettled() } }
            catch (error: Throwable) {
                throw AssertionError("Queued follow-up: stream=${vm.chat.value.streamId} status=${vm.chat.value.status} texts=${vm.chat.value.messages.map { it.text.take(30) }} live=${vm.chat.value.liveText.take(40)} active=${fixture.activeRuntimeForTest()} requests=${recentCalls(fixture)}", error)
            }
            compose.onNode(inConversation(hasText("Queued follow-up completed")), useUnmergedTree = true).assertIsDisplayed()
            compose.onNodeWithTag("message-input").performClick().performTextInput("Send after recovery")
            compose.onNodeWithTag("message-send").assertIsEnabled().performClick()
            await { accepted() == 3 }
            assertEquals("The first accepted prompt releases the creating-client marker for later sends", "$firstRuntime-resumed",
                fixture.requests.last { it.string("method") == "prompt.submit" }.getJSONObject("params").string("session_id"))
            assertEquals("No later send named the old runtime", 1, refused().size)
        } finally { compose.runOnUiThread { compose.activity.lifecycle.removeObserver(observer) } }
        receipts += "A first prompt remains owner-bound to its creating runtime; terminal idle from a resumed runtime after Activity stop restores history, advances the queued prompt, and returns Send after completion."
    }

    /**
     * REVIEW-DELTA8-129 M4: only the end's own render of its read of the saved chat lets a kept copy take the saved final answer's place. Here the end's render
     * is held while it reads its receipts, and another render of the same chat lands meanwhile with an older copy of the turn: its first segment's row does
     * not name its call yet, so it looks final. The end's own render never installs, so the final words keep their own place and stay drawn on every frame.
     */
    @Test fun aRenderThatLandsDuringTheEndsReadNeverRetiresTheFinalWords() = withFixture { vm, fixture ->
        compose.runOnIdle { vm.newChat() }
        await { vm.chat.value.sessionId.startsWith("new-") && vm.chat.value.projectionReady && !vm.ui.value.newChatOpening }
        val chat = vm.chat.value.sessionId
        val scope = fixture.scope.session(chat)
        fixture.persistTerminalMessages = true
        compose.runOnIdle { vm.composer(TextFieldValue("First prompt")); vm.send() }
        await { fixture.requests.any { it.string("method") == "prompt.submit" } && vm.chat.value.streamId.isNotBlank() }
        await { sendAccepted(vm, fixture, chat) }
        compose.runOnIdle { vm.composer(TextFieldValue("Queued follow-up")); vm.queue() }
        await { vm.chat.value.queued.singleOrNull()?.text == "Queued follow-up" }
        val subscriptions = fixture.streamSubscriptions.get()
        fixture.nativeTurnStatus = "idle"
        fixture.emitNativeEvent("message.complete", json("text" to "First answer"))
        try { await { vm.chat.value.queued.singleOrNull()?.let { it.state == "sent" && it.rowId.isNotBlank() } == true && fixture.streamSubscriptions.get() > subscriptions } }
        catch (error: Throwable) { throw AssertionError("Follow-up not followed: queued=${vm.chat.value.queued.map { "${it.state}/${it.rowId}" }} stream=${vm.chat.value.streamId} requests=${recentCalls(fixture)}", error) }
        // The follow-up's turn: words, a tool step, then its final words (the turn's second segment).
        fixture.emitNativeEvent("message.delta", json("text" to "Let me look"))
        fixture.emitNativeEvent("tool.start", json("tool_call_id" to "m4-step", "name" to "terminal", "context" to ""))
        fixture.emitNativeEvent("tool.complete", json("tool_call_id" to "m4-step", "name" to "terminal", "result" to "synthetic result"))
        fixture.emitNativeEvent("message.delta", json("text" to "Final words"))
        await { vm.chat.value.liveText.contains("Final words") }
        // Hermes saved the turn before its end; the older copy holds only the first segment's row, without its call.
        fixture.persistTerminalMessages = false
        val saved = fixture.sessions.getValue(chat).getJSONArray("messages")
        val older = fixture.snapshot(chat).apply {
            remove("runtime_session_id")
            put("messages", JSONArray(saved.toString()).put(json("role" to "assistant", "text" to "Let me look", "row_id" to 9401)))
        }
        saved.put(json("role" to "assistant", "text" to "Let me look", "row_id" to 9401,
                "tool_calls" to JSONArray().put(json("id" to "m4-step", "type" to "function", "function" to json("name" to "terminal", "arguments" to "{}")))))
            .put(json("role" to "tool", "text" to "synthetic result", "tool_call_id" to "m4-step", "row_id" to 9402))
            .put(json("role" to "assistant", "text" to "Final words", "row_id" to 9403))
        fun shown(state: ChatState) = state.liveText.contains("Final words") || state.messages.any { it.text == "Final words" } ||
            state.raw.rows(UNCONFIRMED_REPLIES).any { it.string("text") == "Final words" }
        val hidden = java.util.concurrent.CopyOnWriteArrayList<String>()
        val watch = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Main.immediate).launch {
            vm.chat.collect { if (it.sessionId == chat && !shown(it)) hidden += "stream=${it.streamId} rows=${it.messages.map { m -> m.text.take(16) }} kept=${it.raw.rows(UNCONFIRMED_REPLIES).map { r -> r.string("text") }}" }
        }
        val landed = java.util.concurrent.atomic.AtomicBoolean()
        vm.renderReceiptsReadForTest = { at, expected -> if (at == scope && expected != null && landed.compareAndSet(false, true)) vm.renderSessionForTest(older, at) }
        try {
            fixture.emitNativeEvent("message.complete", json("text" to "Final words"))
            try { await { landed.get() && vm.chat.value.streamId.isBlank() } }
            catch (error: Throwable) { throw AssertionError("End not reached: landed=${landed.get()} stream=${vm.chat.value.streamId} requests=${recentCalls(fixture)}", error) }
            compose.waitForIdle()
            assertEquals("The final words were drawn on every frame after the end (a copy may show twice, never none)", emptyList<String>(), hidden.toList())
            assertTrue("They are on screen now", shown(vm.chat.value))
        } finally { vm.renderReceiptsReadForTest = null; watch.cancel() }
    }

}

/** A node in the open conversation, not the chat list beside it (which previews each chat's latest message). */
private val inChatList = SemanticsMatcher("in the chat list") {
    it.config.getOrNull(androidx.compose.ui.semantics.SemanticsProperties.TestTag)?.let { tag -> tag.startsWith("history-row") || tag == "history-beacon-row" } == true
}
internal fun inConversation(matcher: SemanticsMatcher): SemanticsMatcher = matcher and !inChatList and !hasAnyAncestor(inChatList)
