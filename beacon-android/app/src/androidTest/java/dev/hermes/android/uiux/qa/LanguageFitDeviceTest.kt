package dev.hermes.android.uiux.qa

import android.Manifest
import android.app.LocaleManager
import android.content.ContextWrapper
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.os.Build
import android.os.Bundle
import android.os.LocaleList
import android.os.SystemClock
import android.view.inputmethod.InputMethodManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.input.TextFieldValue
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import dev.hermes.android.*
import dev.hermes.android.core.*
import dev.hermes.android.ui.*
import dev.hermes.android.updates.AppUpdateUi
import dev.hermes.android.updates.UpdatePhase
import dev.hermes.android.voice.AudioRoute
import dev.hermes.android.voice.CallState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import java.io.File

/** Opt-in, read-only walk of the handset UI against in-process Hermes. Fit problems are receipts, not assertions. */
class LanguageFitDeviceTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val app get() = instrumentation.targetContext.applicationContext as BeaconApplication
    private lateinit var activity: ComponentActivity
    private lateinit var vm: BeaconViewModel
    private lateinit var fixture: NativeExperienceFixture
    private lateinit var output: File
    private lateinit var language: String
    private lateinit var strings: JSONObject
    private lateinit var backwards: Map<String, List<String>>
    @Volatile private var applied = ""
    /** A slow phone is no missing page: Compose's own time-out is a Throwable, neither an Exception nor an AssertionError. */
    private val WAIT = 6_000L
    private val LANGUAGE_BUDGET = 300_000L
    private var deadline = 0L
    private var shots = 0
    private var sequence = 0
    private val english = mutableMapOf<String, Map<String, Sample>>()
    private val excluded = mutableSetOf<String>()
    private val readingProblems = mutableListOf<String>()
    private val loading = SemanticsMatcher("loading") { node -> node.config.tag.let {
        it == "history-searching" || it.endsWith("-loading") || it.endsWith("-skeleton") || it == "settings-restoring"
    } }

    @Test(timeout = 2_100_000) fun walk() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("languageFit") == "1")
        assumeTrue(Build.VERSION.SDK_INT >= 33)
        check(app.packageName.endsWith(".debug") && !app.calls.state.value.active && app.calls.service == null) {
            "Use the debug app without a real call"
        }
        val tags = listOf("en") + (args.getString("fitLanguages")?.split(',')?.map(String::trim) ?: NativeLanguages.keys.toList())
            .filter { it.isNotEmpty() && it != "en" }.distinct()
        require(tags.all { it in NativeLanguages }) { "Unknown fitLanguages tag" }
        val case = args.getString("fitCase", "default").orEmpty()
        require(case.matches(Regex("[a-zA-Z0-9_-]{1,64}"))) { "Invalid fitCase folder name" }
        output = File(app.filesDir, "language-fit/$case.jsonl").apply {
            parentFile!!.mkdirs()
            check(createNewFile()) { "Use a new fitCase for each run" }
        }
        val locales = app.getSystemService(LocaleManager::class.java)
        val previous = locales.applicationLocales
        val prefs = runBlocking { app.preferences.data.first() }
        val priorCall = app.calls.state.value
        val priorOwner = app.calls.ownerScope
        val update = mutableFlow<AppUpdateUi>(app.updates, "_state")
        val priorUpdate = update.value
        val voiceLoader = VoiceCatalogCache.loader
        val fixtureName = "fit-${System.nanoTime()}"
        try {
            VoiceCatalogCache.loader = { _, _ -> VoiceCatalog() }
            runBlocking { app.preferences.edit { it[stringPreferencesKey("origin")] = "" } }
            // A local-shaped fixture admits the Terminal PIN screen; its HTTP and socket factories answer in process.
            fixture = NativeExperienceFixture(fixtureName, "https://$fixtureName.localhost").apply { canonicalAuthority = true }
            runBlocking { app.auth.persist(fixture.client.auth) }
            fixture.client.markAuthPersisted(checkNotNull(app.auth.read(fixture.scope.origin).signInAdmission))
            seed()
            for (tag in tags) {
                language = tag
                deadline = SystemClock.elapsedRealtime() + LANGUAGE_BUDGET
                try {
                    strings = if (tag == "en") JSONObject() else app.readTranslations(tag).also { check(it.has("settings")) { "Locale catalog was not loaded" } }
                    backwards = strings.keys().asSequence().groupBy { normalized(strings.optString(it)) }
                    locales.applicationLocales = LocaleList.forLanguageTags(tag)
                    runLanguage(update, priorUpdate)
                } catch (failure: Throwable) {
                    unopened("Language walk", failure)
                }
                val elapsed = SystemClock.elapsedRealtime() - deadline + LANGUAGE_BUDGET
                append(listOf(json("kind" to "language-end", "language" to tag, "elapsedMs" to elapsed)))
                instrumentation.sendStatus(2, Bundle().apply { putString("languageFit", "$tag: ${elapsed}ms") })
            }
        } finally {
            instrumentation.runOnMainSync { app.calls.update { priorCall }; app.calls.ownerScope = priorOwner; update.value = priorUpdate }
            VoiceCatalogCache.loader = voiceLoader
            locales.applicationLocales = previous
            if (::fixture.isInitialized) {
                fixture.client.closeNative()
                runBlocking { app.auth.remove(fixture.scope.origin) }
            }
            runBlocking { app.preferences.updateData { prefs } }
        }
        check(readingProblems.isEmpty()) { readingProblems.joinToString("\n", prefix = "Reading stops with readable children:\n") }
    }

    private fun runLanguage(update: MutableStateFlow<AppUpdateUi>, priorUpdate: AppUpdateUi) {
        val store = ViewModelStore()
        applied = ""
        ActivityScenario.launch(ComponentActivity::class.java).use { scenario ->
            try {
                scenario.onActivity { host ->
                    activity = host
                    host.enableEdgeToEdge()
                    vm = ViewModelProvider(store, viewModelFactory { initializer { BeaconViewModel(app, SavedStateHandle()) } })[BeaconViewModel::class.java]
                    field(vm, "originGeneration").setInt(vm, 100)
                    field(vm, "client").set(vm, fixture.client)
                    vm.profileSwitchClientFactoryForTest = { fixture.freshClientFor(it, app.auth) }
                    vm.connectionDoctorClientFactoryForTest = { fixture.client.detached() }
                    app.calls.ownerScope = fixture.scope
                    ui(AppState(origin = fixture.scope.origin, owner = fixture.scope.owner, authenticated = true, connected = true,
                        restoringSession = false, setupComplete = true, sessions = fixture.sessions.keys.sorted().map(fixture::snapshot),
                        bootstrap = json("voice" to json("available" to false))))
                    chat()
                    vm.storeData("profile-settings", json("show_thinking" to true, "render_user_markdown" to true))
                    val context = object : ContextWrapper(host) {
                        override fun checkPermission(permission: String, pid: Int, uid: Int): Int =
                            if (permission == Manifest.permission.RECORD_AUDIO) PackageManager.PERMISSION_DENIED else super.checkPermission(permission, pid, uid)
                    }
                    host.setContent {
                        val locale = LocalConfiguration.current.locales[0]
                        val current = nativeLanguageFor(locale)
                        val data by vm.data.collectAsState()
                        val prefs by vm.preferences.collectAsState()
                        val call by app.calls.state.collectAsState()
                        CompositionLocalProvider(LocalContext provides context, LocalBeaconSettings provides (data["profile-settings"] ?: JSONObject()), LocalAssistantName provides prefs.assistantName) {
                            NativeLocalization(current) { BeaconTheme(dark = true) { NativeWindowLayout(host) {
                                Box(Modifier.fillMaxSize().testTag("fit-viewport")) {
                                    BeaconRoot(vm)
                                    CallEndNotice(call, onOpen = {})
                                }
                                val probe = uiText("Settings")
                                SideEffect { if (probe == translateUi(strings, "Settings")) applied = current }
                            } } }
                        }
                    }
                }
                compose.waitUntil(WAIT) { applied == language }
                tour(update, priorUpdate)
            } finally {
                scenario.onActivity { store.clear(); app.calls.update { CallState() }; update.value = priorUpdate }
            }
        }
    }

    private fun seed() {
        val text = fixture.sessions.getValue("chat-a").getJSONArray("messages")
        text.getJSONObject(1).put("text", "The synthetic comparison is ready.").put("tool_calls", JSONArray().put(
            json("id" to "fit-tool", "type" to "function", "function" to json("name" to "terminal", "arguments" to "{\"command\":\"echo fixture\"}"))))
        text.put(json("role" to "tool", "row_id" to 12, "tool_call_id" to "fit-tool", "name" to "terminal", "text" to "Synthetic tool output"))
        fixture.messageSearch = { _, _ -> 200 to json("results" to JSONArray().put(json("id" to 10, "chat_id" to "chat-a", "session_id" to "chat-a", "role" to "user", "title" to "Travel planning", "snippet" to "Compare the two plans.", "timestamp" to 1_790_000_000.0, "source" to "android"))) }
        fixture.cue = { route -> if (route == "/api/plugins/beacon/mobile/plugin/version") 200 to json("running" to "1.2.11", "installed" to "1.2.11") else null }
        fun add(value: Any?) {
            when (value) {
                is String -> if (value.isNotBlank()) excluded += value
                is JSONObject -> value.keys().forEach { add(value.opt(it)) }
                is JSONArray -> (0 until value.length()).forEach { add(value.opt(it)) }
            }
        }
        listOf(fixture.sessions.values, fixture.jobs.values, fixture.boardTasks.values, fixture.projects.values, fixture.learningNodes)
            .forEach { collection -> collection.forEach(::add) }
        excluded += listOf(fixture.scope.owner, fixture.scope.origin, fixture.scope.origin.substringAfter("://"), "notes.md", "output.log", "echo fixture", "Linear", "Travel",
            "Synthetic queued message", "Synthetic unsent message", "Which sample should I open?", "Sample A", "Sample B", "Synthetic release note.",
            "Prefers quiet places", "Synthetic owner", "fixture_mcp", "read_fixture", "travel-planning", "Check sources before answering.", "Synthetic assistant")
    }

    private fun chat(change: (ChatState) -> ChatState = { it }) {
        val row = fixture.snapshot("chat-a").apply { remove("runtime_session_id") }
        field(vm, "sourceScope").set(vm, fixture.scope.session("chat-a"))
        mutableFlow<ChatState>(vm, "_chat").value = change(ChatState(sessionId = "chat-a", title = row.string("title"), raw = row,
            messages = row.rows("messages").mapIndexed { index, message -> Message.from(message, index, "chat-a") }))
    }

    private fun tour(update: MutableStateFlow<AppUpdateUi>, priorUpdate: AppUpdateUi) {
        fun page(tab: String, more: String? = null) = act {
            vm.dismissForm(); vm.closeCatalog(); vm.toggleSessions(false)
            if (more == null) vm.tab(tab) else vm.more(more)
        }
        fun settings(route: String) = page("More", route)
        fun conversation() { page("Chat"); act { chat(); vm.composer(TextFieldValue()) } }
        fun actions() = label("Chat actions")
        fun history() { act { vm.toggleSessions(true) }; expectTag("history-filter") }
        fun filesMenu() = tap("files-menu")
        fun scheduleMenu() = tap("schedule-menu:task-a")
        fun taskMenu() = label("Task actions")
        fun dialog(name: String, open: () -> Unit) { surface(name, isDialog(), open); dismissDialog() }
        surface("Chat · finished reply", hasTestTag("conversation-transcript")) { conversation() }
        surface("Chat · tool card", hasTestTag("tool-card-status")) {}
        surface("Chat · tool details", hasTestTag("tool-card-details")) { tap("tool-card-toggle") }
        surface("Chat · attachment sheet", hasTestTag("attach-menu")) { tap("composer-attach") }; backIf("attach-menu")
        surface("Chat · model and effort menu", hasTestTag("composer-model-menu")) { tap("composer-model-effort") }
        surface("Chat · model picker", hasTestTag("models-search")) { tap("composer-choose-model") }
        surface("Chat · reasoning picker", hasTestTag("catalog-sheet")) { act { vm.openCatalog("Reasoning") } }
        act { vm.closeCatalog() }
        surface("Chat · command list", hasTestTag("composer-command-list")) { tap("composer-commands"); hideIme() }
        act { vm.composer(TextFieldValue()) }
        surface("Chat · actions", hasTestTag("conversation-actions-menu"), ::actions)
        surface("Chat · mute menu", hasTestTag("conversation-mute-menu")) { tap("conversation-mute", scroll = true) }; backIf("conversation-mute-menu", "conversation-actions-menu")
        surface("Chat · more actions", hasTestTag("conversation-more-menu")) { actions(); tap("conversation-more", scroll = true) }; backIf("conversation-more-menu", "conversation-actions-menu")
        surface("Chat · find in conversation", hasTestTag("find-in-conversation")) {
            label("Search in chat")
            node("find-in-conversation").performTextInput("Compare"); hideIme()
        }
        if (has(hasTestTag("find-in-conversation"))) runCatching { label("Close search") }
        dialog("Chat · rename dialog") { conversation(); actions(); tap("conversation-action:Rename", scroll = true) }
        dialog("Chat · delete dialog") { actions(); tap("conversation-action:Delete conversation", scroll = true) }
        surface("Chat · message menu", tagPrefix("message-actions:")) { nodePrefix("message-bubble:").performTouchInput { longClick() } }
        surface("Chat · more message actions", tagPrefix("message-actions-more:").and(hasStateDescription(words("Expanded")))) { nodePrefix("message-actions-more:").performClick() }
        if (has(tagPrefix("message-actions:"))) back()
        surface("Chat · waiting row", hasTestTag("queue-held:fit-wait")) { act {
            chat { it.copy(queued = listOf(QueuedMessage("Synthetic queued message", id = "fit-wait", held = TURN_STOPPED)), queueHeld = true) }
        } }
        surface("Chat · not-sent row", hasTestTag("queue-not-sent:fit-unsent")) { act {
            chat { it.copy(queued = listOf(QueuedMessage("Synthetic unsent message", id = "fit-unsent", state = "settled", outcome = CHAT_GONE_OUTCOME))) }
        } }
        surface("Chat · paused", hasTestTag("global-pause")) { act { chat(); mutableFlow<JSONObject?>(vm, "_globalPause").value = json("engaged" to true) } }
        act { mutableFlow<JSONObject?>(vm, "_globalPause").value = null }
        surface("Chat · approval", hasText(words("Allow once"))) { act { chat { it.copy(approval = json("approval_id" to "fit-approval", "command" to "echo fixture", "choices" to JSONArray(listOf("once", "always", "deny")))) } } }
        surface("Chat · question", hasText("Which sample should I open?")) { act { chat { it.copy(clarification = json("clarify_id" to "fit-question", "question" to "Which sample should I open?", "choices" to JSONArray(listOf("Sample A", "Sample B")))) } } }
        surface("Chat · connection card", hasTestTag("connection-approve:0")) { act { chat { it.copy(connection = json("op_id" to "fit-connect", "targets" to JSONArray().put(json("name" to "Linear", "state" to "connect")))) } } }
        surface("Call · folded", hasTestTag("beacon-call-pill")) { act {
            chat(); app.calls.update { CallState(active = true, state = "listening", callId = "fit-call", startedAt = System.currentTimeMillis(),
                conversationScope = fixture.scope.session("chat-a"), cameraSharing = true, cameraCanFlip = true,
                routes = listOf(AudioRoute("speaker", "Speaker")), route = "speaker") }
            vm.toggleSessions(true)
        } }
        surface("Call · open, camera on", hasTestTag("beacon-camera-sharing-status")) { tap("beacon-call-pill-open") }
        surface("Call · conversation dock", hasTestTag("beacon-conversation-toggle")) { tap("beacon-view-conversation") }
        surface("Call · ended card", hasTestTag("beacon-call-ended")) { act { app.calls.update { it.copy(active = false, state = "idle", cameraSharing = false) } } }
        backIf("beacon-call-ended")
        surface("Navigation · normal", hasTestTag("navigation-tiles")) { history() }
        surface("Navigation · profiles", hasTestTag("navigation-profile-menu")) { tap("navigation-profile") }; backIf("navigation-profile-menu")
        surface("Navigation · new thread dialog", hasTestTag("new-thread-name")) { history(); tap("navigation-new-thread") }; dismissDialog()
        surface("History · filters", hasTestTag("history-current-profile")) { history(); tap("history-filter") }; backIf("history-current-profile")
        surface("History · search", hasTestTag("history-search")) { history(); tap("history-search-toggle"); node("history-search").performTextInput("Travel"); hideIme() }
        surface("History · calendar", hasTestTag("history-calendar-sheet")) { tap("history-search-close"); tap("history-calendar") }; backIf("history-calendar-sheet")
        surface("Assistant chat", hasTestTag("composer-area")) { page("Beacon"); compose.waitUntil(WAIT) { !vm.ui.value.beaconOpening && vm.isBeaconConversation() } }
        surface("Schedules", hasTestTag("schedule-card:task-a")) { page("Tasks"); act { vm.selectTasksTab("Schedules") } }
        surface("Schedules · expanded", hasTestTag("schedule-menu:task-a")) { tap("schedule-card:task-a") }
        surface("Schedules · actions", hasTestTag("schedule-action:task-a:edit"), ::scheduleMenu)
        surface("Schedules · edit", isDialog().or(hasText(words("Edit schedule")))) { tap("schedule-action:task-a:edit") }; act { vm.dismissForm() }
        surface("Schedules · new schedule", isDialog().or(hasText(words("New schedule")))) { tap("tasks-create") }; act { vm.dismissForm() }
        surface("Schedules · run history", tagPrefix("schedule-run-open:")) { scheduleMenu(); tap("schedule-action:task-a:history") }
        surface("Kanban", hasTestTag("kanban-edit:t_fixture")) { page("Kanban") }
        surface("Kanban · task actions", hasTestTag("kanban-task-details:t_fixture"), ::taskMenu)
        surface("Kanban · task detail", hasTestTag("kanban-detail")) { tap("kanban-task-details:t_fixture") }
        backIf("kanban-detail")
        surface("Kanban · new task", hasTestTag("kanban-title")) { tap("kanban-new-task") }; backIf("kanban-title")
        surface("Files · list", tagPrefix("file-list:")) { page("Spaces"); expectTag("files-content"); if (has(tagPrefix("file-grid:"))) toggleFileView() }
        surface("Files · actions", hasTestTag("files-go-to-path"), ::filesMenu)
        surface("Files · go to path", hasTestTag("files-go-panel")) { tap("files-go-to-path"); hideIme() }
        backIf("files-go-panel")
        surface("Files · grid", tagPrefix("file-grid:")) { if (!has(tagPrefix("file-grid:"))) toggleFileView() }
        surface("Files · file menu", tagPrefix("file-ask:")) { nodePrefix("file-actions:").performClick() }; if (has(isPopup())) back()
        dialog("Files · new file dialog") { filesMenu(); tap("files-new-file") }
        surface("Projects", hasTestTag("projects-screen")) { page("Projects") }
        dialog("Projects · new project dialog") { tap("projects-create") }
        surface("Settings · hub", hasTestTag("settings-overview")) { settings("") }
        surface("Settings · search", hasTestTag("settings-results")) { node("settings-search").performTextInput(words("Connection")); hideIme() }
        for (name in settingsSearchRoutes) {
            val route = settingsRoute(name)
            val marker = when (name) {
                "Devices" -> hasTestTag("settings-section:Devices")
                "Terminal" -> hasTestTag("terminal-pin")
                "Approvals" -> hasText(words("Approvals"), substring = true)
                else -> hasTestTag("beacon-tab-body") and hasAnyDescendant(SemanticsMatcher.keyIsDefined(SemanticsActions.GetTextLayoutResult))
            }
            surface("Settings · $name", marker) {
                settings(route)
                check(vm.ui.value.let { it.tab == "More" && it.morePage == route && !it.showSessions }) { "Settings route did not settle: $route" }
                if (name == "Terminal") { expectTag("terminal-pin"); hideIme() }
                if (name == "Devices" && !has(marker)) node("settings-connection-page").performScrollToNode(marker)
            }
        }
        surface("Settings · connection doctor", hasTestTag("connection-doctor-page")) { settings("Connection"); tap("connection-doctor-open", scroll = true) }
        fun signOutQuestion() {
            settings("Connection")
            if (!has(hasTestTag("connection-sign-out"))) node("settings-connection-page").performScrollToNode(hasTestTag("connection-sign-out"))
            tap("connection-sign-out", scroll = true)
        }
        dialog("Settings · sign out question") { signOutQuestion(); expectTag("connection-sign-out-confirm") }
        surface("Settings · erase phone question", hasTestTag("connection-erase-dialog")) { signOutQuestion(); tap("connection-sign-out-erase") }; dismissDialog()
        surface("Settings · available update card", hasTestTag("update-state:Available")) { settings("App updates"); act {
            update.value = AppUpdateUi(phase = UpdatePhase.Available, release = Release(999999999, "9.9.9", app.packageName,
                "https://example.invalid/fixture.apk", "", 1024, "", "1.2.11", "Synthetic release note."))
        } }; act { update.value = priorUpdate }
        for (name in listOf("Commands", "Session usage")) surface("Settings · $name", hasTestTag(if (name == "Commands") "commands-page" else "usage-page")) { settings(name) }
        surface("Bot Mode · home", hasTestTag("bot-mode-home-list")) { act { vm.navigate("Bots") }; compose.waitUntil(WAIT) { vm.ui.value.botModeEnabled && !vm.ui.value.botModeSwitching } }
        surface("Navigation · Bot Mode drawer", hasTestTag("bot-mode-sidebar")) { act { vm.toggleSessions(true) } }
        surface("Bot Mode · create menu", hasTestTag("bot-mode-new-bot")) { act { vm.toggleSessions(false) }; tap("bot-mode-create") }
        surface("Bot Mode · new bot", hasTestTag("new-profile-name")) { tap("bot-mode-new-bot") }; dismissDialog()
        surface("Bot Mode · new space", hasTestTag("shared-space-name")) { tap("bot-mode-create"); tap("bot-mode-new-chat") }; dismissDialog()
        val setup = vm.ui.value.copy(botModeEnabled = false, showSessions = false, setupWizard = true, setupComplete = false, setupOrigin = fixture.scope.origin,
            setupReachable = true, setupVersion = "1.2.11", setupProfile = "default")
        for ((step, marker) in listOf("connect" to "setup-address", "probe" to "setup-probe-retry", "signin" to "setup-signin", "unsupported" to "", "plugin" to "",
            "voice-provider" to "setup-voice-continue", "voice-key" to "voice-provider-key", "voice-customize" to "setup-voice-customize-continue",
            "permission-microphone" to "setup-permission-primary", "permission-notifications" to "setup-permission-primary",
            "permission-full-screen" to "setup-permission-primary", "done" to "setup-finish")) {
            val proof = if (marker.isNotEmpty()) hasTestTag(marker) else hasText(words(if (step == "plugin") "Add Beacon to Hermes" else "Update needed"))
            surface("Setup · $step", proof) { act {
                val bootstrap = if (step == "plugin") json("optional_features" to json("plugin" to "absent")) else setup.bootstrap
                ui(setup.copy(setupStep = step, bootstrap = bootstrap, authenticated = step !in setOf("connect", "probe", "signin", "unsupported")))
            } }
            if (step == "connect") surface("Setup · address help", hasTestTag("setup-address")) { tap("setup-address-help") }
            if (step == "done") surface("Setup · keep connected details", hasTestTag("setup-keep-connected-details")) { tap("setup-keep-connected-info", scroll = true) }
        }
    }

    private fun surface(name: String, marker: SemanticsMatcher, open: () -> Unit) {
        val result = try {
            check(SystemClock.elapsedRealtime() < deadline) { "Language time budget exhausted" }
            open()
            compose.waitForIdle()
            compose.waitUntil(WAIT) { !vm.ui.value.loading && has(marker) && !has(loading) }
            scan()
        } catch (failure: Throwable) { unopened(name, failure); return }
        readingProblems += compose.readingStopProblems("$language · $name")
        val baseline = english[name].orEmpty()
        if (language == "en") english[name] = result.associateBy { it.key }
        val findings = result.flatMap { sample ->
            val reverseKeys = backwards[normalized(sample.text)].orEmpty()
            val matched = baseline[sample.key]?.takeIf { it.text == sample.text || words(it.text) == sample.text || normalized(it.text) in reverseKeys }
            val key = matched?.text ?: reverseKeys.singleOrNull() ?: sample.text
            if (matched?.lines == 1 && sample.lines > 1 && sample.height <= matched.height + 1f) sample.losses["wrapped-without-room"] = sample.lineHeight
            sample.losses.filter { (reason, _) -> matched?.losses?.containsKey(reason) != true }.map { (reason, loss) ->
                json("kind" to if (language == "en") "english" else "fit", "language" to language, "surface" to name,
                    "tag" to sample.tag, "english" to key, "shown" to sample.text, "fontSp" to sample.font,
                    "neededDp" to sample.needed, "givenDp" to sample.given, "lines" to sample.lines, "reason" to reason, "lossDp" to loss)
            }
        }
        val picture = if (findings.isNotEmpty() && shots < 150) runCatching { photograph() }.getOrDefault("") else ""
        findings.forEach { it.put("picture", picture) }
        append(listOf(json("kind" to "surface", "language" to language, "surface" to name, "samples" to result.size, "findings" to findings.size)) + findings)
    }

    private data class Sample(val key: String, val tag: String, val text: String, val font: Float?, val needed: Float, val given: Float,
        val lines: Int, val height: Float, val lineHeight: Float, val ink: List<Rect>, val losses: MutableMap<String, Float>)

    private fun scan(): List<Sample> {
        val roots = nodes(isRoot())
        return compose.runOnUiThread {
            val decor = activity.window.decorView
            val origin = IntArray(2).also(decor::getLocationOnScreen)
            val window = Rect(origin[0].toFloat(), origin[1].toFloat(), (origin[0] + decor.width).toFloat(), (origin[1] + decor.height).toFloat())
            val density = decor.resources.displayMetrics.density
            val orders = mutableMapOf<String, Int>()
            roots.flatMap { root ->
                val windowKind = when {
                    descendants(root).any { SemanticsProperties.IsPopup in it.config } -> "popup"
                    descendants(root).any { SemanticsProperties.IsDialog in it.config } -> "dialog"
                    else -> "host"
                }
                val visible = descendants(root).filter { it.size.width > 0 && it.size.height > 0 && SemanticsProperties.HideFromAccessibility !in it.config }.toList()
                val buttons = visible.filter { SemanticsActions.OnClick in it.config }
                val textSamples = mutableListOf<Sample>()
                for (n in visible) {
                    val ancestry = generateSequence(n) { it.parent }.toList()
                    val tag = ancestry.firstNotNullOfOrNull { it.config.tag.takeIf(String::isNotBlank) }.orEmpty()
                    val indexTag = if (tag.startsWith("settings-section:")) "settings-section" else tag
                    val anchor = "$windowKind/$indexTag"
                    val layouts = mutableListOf<TextLayoutResult>()
                    n.config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action?.invoke(layouts)
                    val p = n.positionOnScreen
                    if (!p.x.isFinite() || !p.y.isFinite()) continue
                    val full = Rect(p.x, p.y, p.x + n.size.width, p.y + n.size.height)
                    val bounds = n.boundsInRoot.translate(p - n.positionInRoot)
                    val scrollX = ancestry.drop(1).any { SemanticsProperties.HorizontalScrollAxisRange in it.config }
                    val scrollY = ancestry.drop(1).any { SemanticsProperties.VerticalScrollAxisRange in it.config }
                    val outside = maxOf(if (scrollX) 0f else maxOf(window.left - full.left, full.right - window.right),
                        if (scrollY) 0f else maxOf(window.top - full.top, full.bottom - window.bottom))
                    fun sample(text: String, layout: TextLayoutResult? = null): Sample? {
                        if (text.isBlank() || text in excluded || text.startsWith("C:/synthetic-workspace") || text.startsWith("Synthetic ")) return null
                        val bucket = if (layout == null) "$anchor/click" else anchor
                        val order = orders.getOrDefault(bucket, 0) + 1
                        orders[bucket] = order
                        val key = "$bucket/$order"
                        val losses = mutableMapOf<String, Float>()
                        val given = minOf(bounds.width.coerceAtLeast(0f), layout?.size?.width?.toFloat() ?: full.width)
                        val needed = layout?.multiParagraph?.maxIntrinsicWidth ?: full.width
                        val lines = layout?.lineCount ?: 0
                        val ink = layout?.let { l -> (0 until lines).map { line ->
                            Rect(p.x + l.getLineLeft(line), p.y + l.getLineTop(line), p.x + l.getLineRight(line), p.y + l.getLineBottom(line)).intersect(bounds)
                        }.filterNot(Rect::isEmpty) }.orEmpty()
                        fun loss(reason: String, px: Float) { losses[reason] = px.coerceAtLeast(1f) / density }
                        if (layout != null && (!bounds.isEmpty || !scrollX && !scrollY)) {
                            if ((0 until lines).any(layout::isLineEllipsized)) loss("ellipsized", needed - given)
                            if (layout.didOverflowWidth) loss("overflow-width", needed - given)
                            if (layout.didOverflowHeight) loss("overflow-height", layout.multiParagraph.height - layout.size.height)
                            if (!scrollX && bounds.width + 1f < full.width) loss("clipped-width", full.width - bounds.width)
                        }
                        if (outside > 1f) loss("outside-window", outside)
                        return Sample(key, tag, text, layout?.layoutInput?.style?.fontSize?.value?.takeIf(Float::isFinite), needed / density,
                            given / density, lines, full.height / density, (if (layout != null && lines > 0) layout.getLineBottom(0) else full.height) / density, ink, losses)
                    }
                    layouts.mapNotNullTo(textSamples) { sample(it.layoutInput.text.text, it) }
                    val squeezed = n in buttons && full.width < 40f * density && !bounds.isEmpty && buttons.any { other ->
                        other.id !in ancestry.map { it.id } && generateSequence(other.parent) { it.parent }.none { it.id == n.id } &&
                            other.boundsInRoot.let { b -> val a = n.boundsInRoot; !b.isEmpty && minOf(a.bottom, b.bottom) - maxOf(a.top, b.top) >= a.height * .5f &&
                                minOf(kotlin.math.abs(a.right - b.left), kotlin.math.abs(b.right - a.left)) <= 16f * density }
                    }
                    if (squeezed || layouts.isEmpty() && outside > 1f) {
                        val name = n.config.getOrNull(SemanticsProperties.ContentDescription)?.joinToString().orEmpty()
                            .ifBlank { descendants(n).firstNotNullOfOrNull { it.config.getOrNull(SemanticsProperties.Text)?.firstOrNull()?.text }.orEmpty() }
                            .ifBlank { tag.ifBlank { "(unlabelled control)" } }
                        sample(name)?.let { own ->
                            if (squeezed) own.losses["squeezed-clickable"] = 40f - full.width / density
                            textSamples += own
                        }
                    }
                }
                val ink = textSamples.filter { it.ink.isNotEmpty() }.sortedBy { it.ink.first().top }
                ink.forEachIndexed { i, a -> for (j in i + 1 until ink.size) {
                    val b = ink[j]
                    if (b.ink.first().top >= a.ink.last().bottom) break
                    val overlap = a.ink.maxOf { x -> b.ink.maxOf { y -> x.intersect(y).let { minOf(it.width, it.height) } } }
                    if (overlap > 1f) for (sample in listOf(a, b)) sample.losses.merge("overlap", overlap / density, ::maxOf)
                } }
                textSamples
            }
        }
    }

    private fun photograph(): String {
        val image = instrumentation.uiAutomation.takeScreenshot() ?: return ""
        val file = File(output.parentFile, "${output.nameWithoutExtension}/${language}-${++sequence}.png")
        return try {
            file.parentFile!!.mkdirs()
            if (file.outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }) { shots++; "${output.nameWithoutExtension}/${file.name}" } else ""
        } catch (_: java.io.IOException) { "" } finally { image.recycle() }
    }

    private fun append(rows: List<JSONObject>) = output.appendText(rows.joinToString("\n", postfix = "\n"))
    private fun unopened(name: String, failure: Throwable) = append(listOf(json("kind" to "unopened", "language" to language,
        "surface" to name, "reason" to (failure.message ?: failure.javaClass.simpleName).lineSequence().first().take(300))))
    private fun words(english: String) = translateUi(strings, english)
    private fun nodes(matcher: SemanticsMatcher) = compose.onAllNodes(matcher, useUnmergedTree = true).fetchSemanticsNodes(atLeastOneRootRequired = false)
    private fun has(matcher: SemanticsMatcher) = nodes(matcher).any { !it.boundsInRoot.isEmpty }
    private fun node(tag: String) = compose.onNodeWithTag(tag, useUnmergedTree = true)
    private fun tagPrefix(prefix: String) = SemanticsMatcher(prefix) { it.config.tag.startsWith(prefix) }
    private fun nodePrefix(prefix: String) = compose.onAllNodes(tagPrefix(prefix), useUnmergedTree = true).onFirst()
    private fun expectTag(tag: String) = compose.waitUntil(WAIT) { has(hasTestTag(tag)) }
    private fun tap(tag: String, scroll: Boolean = false) { val target = node(tag); if (scroll && !target.isDisplayed()) target.performScrollTo(); target.assertIsEnabled().performClick() }
    private fun label(text: String) = compose.onAllNodesWithContentDescription(words(text)).onFirst().assertIsEnabled().performClick()
    private fun backIf(vararg tags: String) { if (tags.any { has(hasTestTag(it)) }) back() }
    private fun dismissDialog() { if (has(isDialog())) back() }
    private fun back() { runCatching { androidx.test.espresso.Espresso.pressBackUnconditionally() }.onFailure { unopened("Dismiss overlay", it) } }
    private fun toggleFileView() { if (!has(hasTestTag("files-view-toggle"))) tap("files-menu"); tap("files-view-toggle") }
    private fun act(block: () -> Unit) = compose.runOnIdle(block)
    private fun hideIme() = act { activity.getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(activity.window.decorView.windowToken, 0) }
    private fun ui(value: AppState) { mutableFlow<AppState>(vm, "_ui").value = value }
    private fun field(target: Any, name: String) = target.javaClass.getDeclaredField(name).apply { isAccessible = true }
    @Suppress("UNCHECKED_CAST") private fun <T> mutableFlow(target: Any, name: String) = field(target, name).get(target) as MutableStateFlow<T>
    private val androidx.compose.ui.semantics.SemanticsConfiguration.tag get() = getOrNull(SemanticsProperties.TestTag).orEmpty()
    private fun descendants(node: SemanticsNode): Sequence<SemanticsNode> = sequence { yield(node); node.children.forEach { yieldAll(descendants(it)) } }
}
