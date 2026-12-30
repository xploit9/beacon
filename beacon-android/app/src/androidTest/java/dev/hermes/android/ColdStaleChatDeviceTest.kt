package dev.hermes.android

import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.semantics.getOrNull

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import dev.hermes.android.core.*
import dev.hermes.android.data.AppPreferences
import dev.hermes.android.data.AuthContext
import dev.hermes.android.data.DELETED_HISTORY_KIND
import dev.hermes.android.data.NativeBearerRecord
import dev.hermes.android.data.NativePairing
import dev.hermes.android.data.ScreenCache
import dev.hermes.android.data.UNSENT_CHATS_KIND
import dev.hermes.android.data.changeBox
import dev.hermes.android.data.confirmDeletedHistory
import dev.hermes.android.data.hasUnsentWords
import dev.hermes.android.data.saveBox
import dev.hermes.android.data.saveUnsentRow
import dev.hermes.android.data.savedUnsentRows
import dev.hermes.android.data.screenRequest
import dev.hermes.android.share.saveSharedDraft
import dev.hermes.android.ui.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.io.File

/**
 * TRACE-COLD-121: a cold start whose saved chat Hermes no longer has (deleted elsewhere after this phone saved it).
 *
 * UX-121 P3-11 captured it on the visual tour's first open: the Chat tab showed "New chat" holding the old chat's messages under "Saved copy · reconnect to update"
 * while the app read Connected, and later "Couldn't load reasoning" and an app-wide error row under Server address. Every test signs in through the real `connect()` against
 * the synthetic native authority (a saved bearer, so the cold start restores the saved account and its selected chat before Hermes answers), seeds the cache with what a phone
 * that had this chat open keeps (`selected-session`, a saved `session` with two user rows and no title), and never lets the fixture hold that chat. The saved copy's exact
 * contents in the tour are not known (the emulator state was restored after each run), so the seed is a stand-in with the same shape, not a copy.
 * Synthetic text only. The fixture's own chats are chat-a and chat-b; the saved chat below is in neither.
 */
class ColdStaleChatDeviceTest {
    private val restartedModel = mutableStateOf<BeaconViewModel?>(null)
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val app get() = ApplicationProvider.getApplicationContext<BeaconApplication>()
    private val openSection = mutableStateOf("")
    /** Whose start page the last composition holds. A draw before it still shows the page of the case's own set-up. */
    private var iconModel: BeaconViewModel? = null

    /** Sample the first draw containing the destination, including its reconnect alternative. A later refresh cannot satisfy it. */
    private fun firstDraw(label: String, destination: (Set<String>) -> Boolean, content: (Set<String>) -> Boolean, state: () -> String = { "" }, navigate: () -> Unit) {
        val view = compose.activity.window.decorView
        val observed = java.util.concurrent.atomic.AtomicReference<Boolean?>(null)
        val markers = java.util.concurrent.atomic.AtomicReference("")
        // A destination that never draws leaves nothing behind; the last draw that missed says what was on screen instead.
        val sheets = java.util.concurrent.atomic.AtomicReference("")
        val listener = ViewTreeObserver.OnDrawListener {
            if (observed.get() == null) {
                val values = mutableSetOf<String>()
                fun node(n: SemanticsNode) {
                    if (!n.layoutInfo.isPlaced) return
                    n.config.getOrNull(SemanticsProperties.TestTag)?.let(values::add)
                    n.config.getOrNull(SemanticsProperties.Text)?.forEach { values += it.text }
                    n.config.getOrNull(SemanticsProperties.ContentDescription)?.let(values::addAll)
                    n.children.forEach(::node)
                }
                fun walk(v: View) {
                    if (v is ViewRootForTest) node(v.semanticsOwner.unmergedRootSemanticsNode)
                    if (v is ViewGroup) for (i in 0 until v.childCount) walk(v.getChildAt(i))
                }
                android.view.inspector.WindowInspector.getGlobalWindowViews().forEach(::walk)
                if (destination(values)) {
                    markers.set(listOf("settings-skeleton", "settings-reconnect", "skill-hero", "Instructions", "skill-edit",
                        "Saved skill directions", "composer-approvals", "composer-model-effort", "reasoning-skeleton", "reasoning-level:high")
                        .filter(values::contains).joinToString())
                    val right = content(values)
                    if (!right) markers.set(values.sorted().joinToString().take(1_500))
                    observed.set(right)
                }
                if (observed.get() == null) {
                    sheets.set(values.filter { "reasoning" in it || "catalog" in it || "composer" in it || "settings-skel" in it || "settings-recon" in it }
                        .sorted().take(12).joinToString())
                    view.postInvalidateOnAnimation()
                }
            }
        }
        try {
            // A page that already stands there draws nothing new by itself: ask for one draw.
            compose.runOnIdle { view.viewTreeObserver.addOnDrawListener(listener); navigate(); view.invalidate() }
            compose.waitUntil(20_000) { observed.get() != null }
            assertEquals("First draw of $label [${markers.get()}]", true, observed.get())
        } catch (error: Throwable) {
            if (error.javaClass.simpleName != "ComposeTimeoutException") throw error
            throw AssertionError("First draw of $label: ${error.message}; on screen [${sheets.get()}] state ${runCatching(state).getOrElse { "unavailable: $it" }}", error)
        } finally { compose.runOnUiThread { view.viewTreeObserver.removeOnDrawListener(listener) } }
    }

    private companion object {
        const val GONE = "cold-gone-chat"
        const val FIRST_ID_OF_C = "chat-c-first"
        const val STALE_ONE = "Synthetic saved prompt one of the deleted chat"
        const val STALE_TWO = "Synthetic saved prompt two of the deleted chat"
        const val OTHER_COPY = "Synthetic saved copy of chat-a"
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T> flow(vm: BeaconViewModel, name: String) = BeaconViewModel::class.java.getDeclaredField(name).apply { isAccessible = true }.get(vm) as MutableStateFlow<T>
    private fun selecting(vm: BeaconViewModel) = (BeaconViewModel::class.java.getDeclaredField("selectionJob").apply { isAccessible = true }.get(vm) as Job?)?.isActive == true
    private fun any(vm: BeaconViewModel, name: String): Any? = BeaconViewModel::class.java.getDeclaredField(name).apply { isAccessible = true }.get(vm)
    private fun set(vm: BeaconViewModel, name: String, value: Any?) { BeaconViewModel::class.java.getDeclaredField(name).apply { isAccessible = true }.set(vm, value) }
    private fun shell(command: String): String =
        InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command).use { java.io.FileInputStream(it.fileDescriptor).bufferedReader().readText().trim() }

    /** The saved copy of a chat Hermes deleted: two user rows, no assistant row and no title (a chat Hermes had not titled), in the shape `/api/session` returns it. */
    private fun staleSnapshot(fixture: NativeExperienceFixture): JSONObject = fixture.snapshot("chat-a").apply {
        remove("runtime_session_id")
        // A saved copy names its profile (passiveHistory puts it on every projection); the call-transcript projection refuses a copy of another scope.
        put("session_id", GONE); put("stored_session_id", GONE); put("profile", fixture.scope.profile); put("title", ""); put("message_count", 2)
        put("messages", JSONArray().put(json("role" to "user", "text" to STALE_ONE, "row_id" to 1)).put(json("role" to "user", "text" to STALE_TWO, "row_id" to 2)))
    }

    /** The state in the message is the one after the wait: written inside assertTrue's own message, it would be the one before it. */
    private fun assertSoon(why: String, vm: BeaconViewModel, fixture: NativeExperienceFixture, timeoutMs: Long = 30_000, condition: () -> Boolean) {
        val held = runCatching { compose.waitUntil(timeoutMs, condition) }.isSuccess
        assertTrue("$why: ${describe(vm, fixture)} notice='${vm.ui.value.notice}'", held)
    }

    private fun describe(vm: BeaconViewModel, fixture: NativeExperienceFixture): String {
        val chat = vm.chat.value; val ui = vm.ui.value
        return "chat='${chat.sessionId}' title='${chat.title}' rows=${chat.messages.size} status='${chat.status}' projection=${chat.projectionReady} reading=${chat.reading} loading=${ui.loading} selecting=${selecting(vm)} " +
            "connected=${ui.connected} authenticated=${ui.authenticated} initialReady=${ui.initialChatReady} tab=${ui.tab} wizard=${ui.setupWizard} newChatOpening=${ui.newChatOpening} newChatError='${ui.newChatError}' appError='${ui.error}' creates=${fixture.requests.count { it.string("method") == "session.create" }} " +
            "ofTheDeletedChat=${fixture.requests.filter { it.toString().contains(GONE) }.map { "${it.string("method")} ${it.string("path")}" }}"
    }

    /** What the Server pages hold when one of them is opened cold: the phone's saved copy, the load, and the scope the page bound to. */
    private fun serverPages(vm: BeaconViewModel, fixture: NativeExperienceFixture): String {
        val state = vm.phoneSettings.server.value
        val scope = vm.client?.scope ?: vm.restoredScope()
        val saved = scope?.let { runCatching { vm.screens.exact(it, "settings:backups") }.getOrNull() }
        return "server asked=${state.asked} loading=${state.loading} error='${state.error}' answered=${state.answered.sorted()} " +
            "checkpoints=${state.checkpoints.size} bytes=${state.checkpointBytes} savedRow=${saved != null} savedAt=${saved?.at} " +
            "client=${vm.client != null} uiLoading=${vm.ui.value.loading} restoring=${vm.ui.value.restoringSession} bound='${vm.phoneSettings.scopeKey}'"
    }

    /** Samples what the screen holds every 100 ms until stopped, so a red says what it went through and not only where it ended. */
    private fun trace(vm: BeaconViewModel, fixture: NativeExperienceFixture): Pair<Thread, () -> String> {
        val seen = java.util.Collections.synchronizedList(ArrayList<String>())
        val began = android.os.SystemClock.elapsedRealtime()
        val thread = Thread {
            while (!Thread.currentThread().isInterrupted) {
                seen += "+${android.os.SystemClock.elapsedRealtime() - began}ms " + runCatching { describe(vm, fixture) }.getOrElse { "state unavailable: $it" }
                try { Thread.sleep(100) } catch (_: InterruptedException) { return@Thread }
            }
        }.apply { isDaemon = true; name = "cold-stale-trace"; start() }
        // Asked in order: an open that never went out has no read in it, and one that made a chat shows where.
        return thread to { thread.interrupt(); seen.joinToString("\n") + "\nasked: " + fixture.requests.map { "${it.string("method")} ${it.string("path")}" } }
    }

    /**
     * A phone that was closed with [GONE] open: the saved sign-in (a bearer, so a start restores the saved account), the saved selection and the saved copy.
     * [setupDone]: the wizard is over (a plain cold start) or the debug app's first run, where `finishSetupWizard` follows the sign-in as the visual tour does.
     */
    private fun withColdPhone(canonical: Boolean = true, setupDone: Boolean, sessionReadDelayMs: Long = 0, identityReadDelayMs: Long = 0, assistantReturn: String? = null, goneDraft: Draft? = null, copy: SavedCopy = SavedCopy.Readable, account: String = "synthetic-owner", block: ViewModelStore.(BeaconViewModel, NativeExperienceFixture) -> Unit) {
        check(!app.calls.state.value.active && app.calls.service == null) { "Never replace an active real call" }
        val fixture = NativeExperienceFixture(account).apply { canonicalAuthority = canonical; currentRefreshToken = "cold-refresh" }
        fixture.identityReadDelayMs = identityReadDelayMs
        val scope = fixture.scope
        val auth = AuthContext(scope.origin, emptyList(), scope.owner, scope.profile, backend = "hermes-dashboard", nativeProvider = scope.nativeProvider,
            bearer = NativeBearerRecord("cold-access", "cold-refresh", 2_000_000_000L, scope.origin, scope.owner, scope.profile, scope.nativeProvider, issuedAt = 200))
        assertEquals("The saved sign-in restores the fixture's own account", scope, auth.scope())
        val prior = runBlocking { app.preferences.data.first() }
        val owners = listOf(scope, scope.copy(profile = "coder"))
        val ownerKinds = listOf("new-chat-shell", "new-chat-attempt", "initial-draft", "selected-session", "conversation-index", UNSENT_CHATS_KIND, "beacon-session", "beacon-opening", "read-invalidated-at", DELETED_HISTORY_KIND)
        val chatKinds = listOf("pending", "draft", "session", "running-turn", "live-turn", "side-question", "alerts", "client-created-shell", "live:runtime-chat-a", "live:chat-a")
        fun clean() = runBlocking {
            owners.forEach { owner ->
                ownerKinds.forEach { app.cache.delete(owner, it) }
                listOf(GONE, "chat-a", "chat-b").forEach { id -> chatKinds.forEach { kind -> app.cache.delete(owner.session(id), kind) } }
                (1..8).forEach { n -> listOf("pending", "draft", "session", "client-created-shell", "running-turn").forEach { app.cache.delete(owner.session("new-$n"), it) } }
            }
        }
        val animatorScale = shell("settings get global animator_duration_scale")
        shell("settings put global animator_duration_scale 0")
        val store = ViewModelStore()
        lateinit var vm: BeaconViewModel
        try {
            runBlocking {
                app.preferences.edit { values -> values[stringPreferencesKey("origin")] = ""; values.remove(stringPreferencesKey("assistant_return")); assistantReturn?.let { values[stringPreferencesKey("assistant_return")] = it } }
                app.auth.persist(auth)
            }
            clean()
            // A new process holds no page of calls that an earlier case read.
            dev.hermes.android.ui.CallHistoryMemory.clear()
            runBlocking {
                app.cache.write(scope, "selected-session", GONE, protected = true)
                // Written to disk only: a cold process holds no in-memory transcripts (ProjectionCache.recent).
                when (copy) {
                    SavedCopy.Readable -> app.cache.write(scope.session(GONE), "session", staleSnapshot(fixture).toString())
                    SavedCopy.Unreadable -> unreadableCopy(scope.session(GONE), staleSnapshot(fixture).toString())
                    SavedCopy.None -> Unit
                }
                // CHATFIX-121 follow-up 1: the gone chat holds the owner's own unsent words (a draft or a waiting message).
                goneDraft?.let { app.cache.write(scope.session(GONE), "draft", it.encode(), protected = true) }
            }
            compose.runOnUiThread { vm = ViewModelProvider(store, viewModelFactory { initializer { BeaconViewModel(app, SavedStateHandle()) } })[BeaconViewModel::class.java] }
            compose.waitUntil(10_000) { !vm.ui.value.restoringSession }
            compose.runOnIdle {
                // [sessionReadDelayMs]: a Hermes that was restarted seconds ago (the visual tour's first open) answers the read of the saved chat late; its other answers are not slowed.
                vm.profileSwitchClientFactoryForTest = { next ->
                    if (sessionReadDelayMs <= 0) fixture.freshClientFor(next, app.auth)
                    else dev.hermes.android.data.BeaconClient(initial = next, authStore = app.auth, socketFactory = fixture, persistContext = false, configureHttp = {},
                        sharedHttp = fixture.client.http.newBuilder().apply {
                            interceptors().add(0, okhttp3.Interceptor { chain -> if (chain.request().url.encodedPath == "/api/sessions/$GONE") Thread.sleep(sessionReadDelayMs); chain.proceed(chain.request()) })
                        }.build())
                }
                if (setupDone) flow<AppState>(vm, "_ui").value = vm.ui.value.copy(setupWizard = false, setupComplete = true, tab = "Chat")
            }
            val look = fixUx3bLook()
            compose.setContent {
                val shown = restartedModel.value ?: vm
                val settings by shown.data.collectAsState()
                val prefs by shown.preferences.collectAsState()
                CompositionLocalProvider(LocalBeaconSettings provides (settings["profile-settings"] ?: JSONObject()), LocalAssistantName provides prefs.assistantName) {
                    FixUx3bTheme(look) { NativeWindowLayout(compose.activity) { Box(Modifier.fillMaxSize()) {
                        when (openSection.value) {
                            "Phones" -> DevicesSettingsSection(shown, pluginAbsent = false)
                            "Call history" -> CallHistorySheet(shown, { _, _ -> }, { openSection.value = "" })
                            "Inbox" -> InboxSection(shown, markRead = { JSONObject() })
                            "Icon" -> CompositionLocalProvider(androidx.compose.ui.platform.LocalWindowInfo provides testWindowInfo(360f, 740f)) {
                                BeaconRoot(shown, coldStart = true)
                                androidx.compose.runtime.SideEffect { iconModel = shown }
                            }
                            else -> BeaconRoot(shown)
                        }
                    } } }
                }
            }
            store.block(vm, fixture)
            fixture.listAskedInHermesWords()
        } finally {
            compose.runOnUiThread { store.clear(); fixture.client.closeNative() }
            runBlocking { app.preferences.updateData { prior }; app.auth.remove(scope.origin) }
            clean()
            shell(if (animatorScale == "null" || animatorScale.isBlank()) "settings delete global animator_duration_scale" else "settings put global animator_duration_scale $animatorScale")
        }
    }

    /** The gone chat's saved copy at the cold start: readable, written under another key (a keystore reset: ProjectionDb reads it as a miss), or never saved (a bare remembered id). */
    private enum class SavedCopy { Readable, Unreadable, None }
    private suspend fun unreadableCopy(chat: Scope, value: String) {
        val db = dev.hermes.android.data.ProjectionCache::class.java.getDeclaredField("db").apply { isAccessible = true }.get(app.cache) as dev.hermes.android.data.ProjectionDb
        val key = "${chat.key}:${"session".digest()}"
        val damaged = dev.hermes.android.data.AppCipher().encrypt(value.toByteArray(), key).apply { this[lastIndex] = (this[lastIndex].toInt() xor 1).toByte() }
        db.rows().put(dev.hermes.android.data.Projection(key, chat.key, damaged, System.currentTimeMillis(), false, damaged.size.toLong()))
        assertNull("The damaged copy reads as a miss", app.cache.read(chat, "session"))
    }

    /** The visual tour's start: sign in, then the wizard's last step opens Chat. A plain cold start only signs in (the wizard is over). */
    private fun startUp(vm: BeaconViewModel, fixture: NativeExperienceFixture, wizard: Boolean) {
        compose.runOnIdle { vm.connect(fixture.scope.origin) }
        compose.waitUntil(30_000) { vm.ui.value.authenticated && vm.ui.value.connected && !vm.ui.value.loading }
        if (wizard) compose.runOnIdle { vm.finishSetupWizard(keepConnected = false) }
    }

    private fun withSavedComposerAndSettings(fixture: NativeExperienceFixture, model: String = "Fixture Atlas", block: () -> Unit) {
        val owner = fixture.scope
        val account = owner.copy(profile = "", session = "")
        val prior = runBlocking { app.cache.read(account, "screens") }
        try {
            runBlocking {
                val seed = ScreenCache({ null }, { scope, text -> app.cache.write(scope, "screens", text) }, {}, this, quietMs = 0)
                seed.open(owner)
                seed.set(owner, "picker:approvals", json("scope_key" to owner.key, "session_id" to GONE, "profile_mode" to "smart",
                    "session_status_known" to true, "session_bypass" to true), screenRequest("/api/approval/mode", mapOf("session_id" to GONE)))
                seed.set(owner, "profile-defaults", json("scope_key" to owner.key, "profile" to owner.profile, "model" to model,
                    "reasoning_effort" to "high"), "/api/profile/defaults")
                seed.set(owner, "native-mcp", json("servers" to JSONArray().put(json("name" to "Offline fixture MCP", "transport" to "stdio",
                    "enabled" to true))), "/api/mcp/servers")
                seed.set(owner, "settings:health", json("status" to json("overall" to "ok", "version" to "9.8.7", "gateway_state" to "running")))
                seed.set(owner, "settings:update-check", json("update_available" to false, "current_version" to "9.8.7"))
                seed.set(owner, "settings:logs:errors", json("count" to 7))
                seed.set(owner, "settings:memory", json("status" to json("active" to "builtin"), "notes" to json("documents" to JSONArray().put(
                    json("target" to "memory", "content" to "Persisted fixture note", "revision" to "a".repeat(64), "enabled" to true, "limit" to 2000)))))
                seed.set(owner, "settings:backups", json("checkpoints" to JSONArray(), "total_bytes" to 0))
                seed.set(owner, "native-usage:${owner.profile}:$GONE", json("input_tokens" to 37, "output_tokens" to 14),
                    screenRequest("/api/session/usage", mapOf("session_id" to GONE)))
                val assistant = AppPreferences.read(app.preferences.data.first()).assistantProfile
                seed.set(owner, agentPhoneCacheKey(assistant), json("installed" to true, "yours" to true, "profile" to assistant,
                    "phone" to "on", "install" to json("state" to "idle")).put(PAGE_POLICY, json("enabled" to true, "ask" to "every_action")))
                seed.set(owner, "paired-devices", json("devices" to JSONArray().put(json("id" to "second", "name" to "Previously linked fixture phone"))))
                seed.set(owner, CALL_HISTORY_KEY, json("calls" to JSONArray().put(json("id" to "first-call", "conversation_id" to GONE,
                    "direction" to "outgoing", "state" to "completed", "started_at" to 1_800_000_000, "duration_s" to 60, "reason" to "Saved fixture call"))))
                seed.set(owner, "settings:skills", json("items" to JSONArray().put(json("name" to "trip-planning", "description" to "Offline planning",
                    "enabled" to true, "requirements" to JSONArray(), "category" to "travel", "essential" to false, "provenance" to "fixture"))))
                seed.set(owner, "skill-content:trip-planning", json("name" to "trip-planning", "content" to "Saved skill directions", "revision" to "a".repeat(64)))
                seed.set(owner, "picker:reasoning", json("value" to "high", "known" to true, "options" to JSONArray(listOf("low", "high"))),
                    screenRequest("/api/reasoning", mapOf("session_id" to GONE, "model" to "", "provider" to "")))
                seed.flush(owner)
                val raw = staleSnapshot(fixture).apply {
                    listOf("model", "model_provider", "reasoning", "reasoning_effort", "info", "model_config").forEach(::remove)
                }
                app.cache.write(owner.session(GONE), "session", raw.toString())
            }
            fixture.refuseConnection = true
            block()
        } finally {
            runBlocking {
                if (prior == null) app.cache.delete(account, "screens") else app.cache.write(account, "screens", prior)
            }
        }
    }

    private fun firstRestoredComposerDraw(owner: Scope, model: () -> BeaconViewModel, navigate: () -> Unit) {
        firstDraw("restored composer", {
            val vm = model()
            vm.ui.value.authenticated && vm.authenticatedScope() == owner.session(GONE) &&
                "composer-approvals" in it && "composer-model-effort" in it
        }, { words ->
            "Approvals: Don't ask" in words && words.any { it.equals("Fixture Atlas, High", true) }
        }, navigate = navigate)
    }

    private fun iconPreferences(fixture: NativeExperienceFixture) = runBlocking {
        app.preferences.edit {
            it[stringPreferencesKey("origin")] = fixture.scope.origin
            it[booleanPreferencesKey("setup_complete")] = true
            it[booleanPreferencesKey("setup_active")] = false
            it[stringPreferencesKey("setup_step")] = "done"
        }
    }

    // The app reads both sign-ins from disk. Only Hermes is replaced.
    private fun ViewModelStore.iconStart(fixture: NativeExperienceFixture): BeaconViewModel {
        clear()
        return ViewModelProvider(this, viewModelFactory { initializer { BeaconViewModel(app, SavedStateHandle()) } })[BeaconViewModel::class.java].also {
            it.profileSwitchClientFactoryForTest = { auth -> fixture.freshClientFor(auth, app.auth) }
            it.startsHome = true
            restartedModel.value = it
            openSection.value = "Icon"
        }
    }

    @Test(timeout = 90_000) fun aSignInReadThatTakesLongShowsTheMovingMark() = withColdPhone(setupDone = true) { _, fixture ->
        iconPreferences(fixture)
        val hold = kotlinx.coroutines.CompletableDeferred<Unit>()
        val since = android.os.SystemClock.uptimeMillis()
        val vm = compose.runOnIdle { iconStart(fixture).also { it.afterSignInReadForTest = { hold.await() } } }
        try {
            compose.waitUntil(20_000) { compose.onAllNodesWithTag("session-restore").fetchSemanticsNodes().isNotEmpty() }
            assertTrue("Android's own splash stands for two seconds first", android.os.SystemClock.uptimeMillis() - since > 2_000)
            assertTrue("the start still waits", vm.startReading.value)
        } finally { hold.complete(Unit) }
        compose.waitUntil(20_000) { vm.ui.value.authenticated && !vm.ui.value.restoringSession }
    }

    @Test(timeout = 90_000) fun aDestinationDuringSignInReleasesTheSplashWithoutDrawingHome() = withColdPhone(setupDone = true) { _, fixture ->
        iconPreferences(fixture)
        val hold = kotlinx.coroutines.CompletableDeferred<Unit>()
        val vm = compose.runOnIdle { iconStart(fixture).also { it.afterSignInReadForTest = { hold.await() } } }
        try {
            compose.waitUntil(20_000) { vm.startReading.value && vm.ui.value.origin == fixture.scope.origin }
            firstDraw("incoming destination", { "session-restore" in it || "navigation-new-chat" in it }, {
                "session-restore" in it && "navigation-new-chat" !in it
            }) { vm.takeLaunchDestination() }
            assertFalse(vm.startReading.value)
            assertFalse(vm.ui.value.showSessions)
        } finally { hold.complete(Unit) }
        compose.waitUntil(20_000) { vm.ui.value.authenticated && !vm.ui.value.restoringSession }
    }

    @Test(timeout = 90_000) fun aColdListWithoutAnIndexWaitsForItsAnswer() = withColdPhone(setupDone = true) { _, fixture ->
        iconPreferences(fixture)
        runBlocking { app.cache.write(fixture.scope, "conversation-index", "{broken") }
        val card = java.util.concurrent.atomic.AtomicBoolean()
        app.cache.readKindsForTest = { scope, kinds ->
            if (scope == fixture.scope && "beacon-session" in kinds) {
                card.set(true)
                throw java.io.IOException("Missing card")
            }
        }
        fixture.holdNextSessionList.set(true)
        val vm = compose.runOnIdle { iconStart(fixture) }
        try {
            compose.waitUntil(20_000) { vm.ui.value.authenticated && !vm.ui.value.restoringSession }
            assertTrue(card.get())
            assertTrue(fixture.sessionListCaptured.await(5, java.util.concurrent.TimeUnit.SECONDS))
            assertTrue(vm.shownListKey.isEmpty())
            assertTrue("loading rows; " + vm.ui.value.run { "read=$historyLoading connected=$connected home=$showSessions tab=$tab rows=${sessions.size} error=$historyError" } +
                " key=${vm.shownListKey} asked=${fixture.requests.takeLast(12).map { it.string("path") }}",
                compose.onAllNodesWithTag("history-loading").fetchSemanticsNodes().isNotEmpty())
            compose.onNodeWithText("No chats here").assertDoesNotExist()
        } finally {
            app.cache.readKindsForTest = null
            fixture.releaseSessionList.countDown()
        }
        compose.waitUntil(20_000) { vm.shownListKey == vm.historyListKey(fixture.scope) }
        compose.onNodeWithTag("history-loading").assertDoesNotExist()
    }

    @Test(timeout = 120_000) fun theReplacementProfileNeverOpensSetupOnAnIconStart() = withColdPhone(setupDone = true) { _, fixture ->
        iconPreferences(fixture)
        runBlocking {
            val auth = app.auth.read(fixture.scope.origin)
            app.auth.persist(auth.copy(profile = "coder", bearer = auth.bearer?.copy(profile = "coder")))
        }
        coderIsDeleted(fixture)
        val reading = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        app.cache.readKindsForTest = { scope, kinds ->
            if (scope == fixture.scope && "conversation-index" in kinds) {
                reading.countDown()
                check(release.await(30, java.util.concurrent.TimeUnit.SECONDS))
            }
        }
        val vm = compose.runOnIdle { iconStart(fixture) }
        try {
            compose.waitUntil(30_000) { reading.count == 0L }
            assertTrue(vm.ui.value.restoringSession)
            compose.onNodeWithTag("setup-beacon-glow").assertDoesNotExist()
        } finally {
            release.countDown()
            app.cache.readKindsForTest = null
        }
        compose.waitUntil(30_000) { vm.ui.value.run { authenticated && profile == "default" && !restoringSession } }
    }

    @Test(timeout = 90_000) fun iconHomeDrawsBeforeTheIndexAndTheIndexDrawsBeforeScreens() = withColdPhone(setupDone = true) { _, fixture ->
        val owner = fixture.scope
        runBlocking {
            val row = json("session_id" to GONE, "title" to "Synthetic morning notes", "profile" to owner.profile, "message_count" to 2)
            app.cache.write(owner, "conversation-index", JSONObject().put("sessions", JSONArray().put(row)).toString())
        }
        iconPreferences(fixture)
        val modeRead = java.util.concurrent.atomic.AtomicBoolean()
        val index = java.util.concurrent.CountDownLatch(1)
        val screens = java.util.concurrent.CountDownLatch(1)
        app.cache.readKindsForTest = { scope, kinds ->
            if (scope == owner) when {
                "bot-mode-return" in kinds -> { modeRead.set(true); throw java.io.IOException("Mode unavailable") }
                "conversation-index" in kinds -> check(index.await(30, java.util.concurrent.TimeUnit.SECONDS))
                "read-invalidated-at" in kinds -> check(screens.await(30, java.util.concurrent.TimeUnit.SECONDS))
            }
        }
        try {
            lateinit var vm: BeaconViewModel
            firstDraw("home", { iconModel === vm && ("setup-beacon-glow" in it || "session-restore" in it || "navigation-new-chat" in it) }, {
                "navigation-beacon" in it && "history-search-toggle" in it && "No chats here" !in it && "history-row:$GONE" !in it
            }) {
                vm = iconStart(fixture)
            }
            assertTrue(modeRead.get())
            firstDraw("saved list", { "history-row:$GONE" in it }, {
                vm.ui.value.restoringSession && !vm.ui.value.authenticated && "message-input" !in it
            }) { index.countDown() }
            val taps = mutableListOf<String>()
            compose.runOnIdle {
                // Isolate local publication from the response to a server mutation.
                val pinned = JSONObject(vm.ui.value.sessions.first().toString()).put("pinned", true)
                flow<AppState>(vm, "_ui").value = vm.ui.value.copy(sessions = listOf(pinned))
                vm.afterHomeRestore { taps += "old" }
                repeat(2) { vm.afterHomeRestore { taps += if (vm.ui.value.sessions.firstOrNull()?.optBoolean("pinned") == true) "pinned" else "lost" } }
            }
            screens.countDown()
            compose.waitUntil(20_000) { vm.ui.value.authenticated && !vm.ui.value.restoringSession }
            compose.runOnIdle { assertEquals(listOf("pinned"), taps) }
        } finally {
            index.countDown()
            screens.countDown()
            app.cache.readKindsForTest = null
        }
    }

    @Test(timeout = 120_000) fun aFreshViewModelShowsSavedComposerAndSettingsBeforeAnyServerAnswer() = withColdPhone(setupDone = true) { _, fixture ->
        withSavedComposerAndSettings(fixture) {
            val owner = fixture.scope
            runBlocking {
                app.preferences.edit {
                    it[stringPreferencesKey("origin")] = owner.origin
                    it[booleanPreferencesKey("setup_complete")] = true
                    it[booleanPreferencesKey("setup_active")] = false
                    it[stringPreferencesKey("setup_step")] = "done"
                }
            }
            lateinit var vm: BeaconViewModel
            firstRestoredComposerDraw(owner, { vm }) {
                clear()
                vm = ViewModelProvider(this, viewModelFactory { initializer { BeaconViewModel(app, SavedStateHandle()) } })[BeaconViewModel::class.java]
                vm.profileSwitchClientFactoryForTest = { fixture.freshClientFor(it, app.auth) }
                restartedModel.value = vm
            }
            check(vm.ui.value.launchRestore)
            compose.waitUntil(20_000) { vm.ui.value.authenticated && vm.chat.value.sessionId == GONE && vm.chat.value.projectionReady }
            compose.onNodeWithContentDescription("Approvals: Don't ask").assertIsDisplayed()
            compose.onNodeWithContentDescription("Fixture Atlas, High", ignoreCase = true).assertIsDisplayed()
            firstDraw("MCP servers", { "tools-search" in it || "settings-reconnect" in it }, { "Offline fixture MCP" in it }) { vm.more("MCP servers") }
            compose.onNodeWithText("Offline fixture MCP", useUnmergedTree = true).assertIsDisplayed()
            firstDraw("Health", { "server-health-hero" in it || "settings-reconnect" in it }, { "Hermes 9.8.7" in it }) { vm.more("Health") }
            firstDraw("Logs", { "server-log-lines" in it || "settings-reconnect" in it }, { "7" in it }) { vm.more("Logs") }
            firstDraw("Memory", { "memory-page" in it || "settings-reconnect" in it }, { "Persisted fixture note" in it }) { vm.more("Memory") }
            firstDraw("Server updates", { "server-health-hero" in it || "settings-reconnect" in it }, { it.any { line -> "9.8.7" in line } }) { vm.more("Server updates") }
            firstDraw("Earlier versions", { "Earlier versions" in it && ("Nothing saved" in it || "settings-skeleton" in it || "settings-reconnect" in it) },
                { "Nothing saved" in it }, state = { serverPages(vm, fixture) }) { vm.more("Session checkpoints") }
            firstDraw("Session usage", { "usage-page" in it || "settings-reconnect" in it }, { "37 / 14" in it }) { vm.more("Session usage") }
            firstDraw("Agent phone", { "agent-phone-page" in it || "settings-reconnect" in it }, { "agent-phone-use" in it || "agent-phone-hero-line" in it }) { vm.more(AGENT_PHONE_ROUTE) }
            firstDraw("Skills", { "skills-page" in it || "settings-reconnect" in it }, { "Offline planning" in it }) { vm.more("Skills") }
            val openSkill = compose.onNodeWithTag("skill-row-trip-planning").assertIsEnabled().fetchSemanticsNode()
                .config[androidx.compose.ui.semantics.SemanticsActions.OnClick].action!!
            firstDraw("Skill instructions", { "skill-hero" in it }, { "Saved skill directions" in it }) {
                check(openSkill())
            }
            firstDraw("Linked phones", { "Other phones" in it || "Reconnect to see devices" in it }, { "Previously linked fixture phone" in it }) { openSection.value = "Phones" }
            firstDraw("Call history", { "call-history-close" in it }, { "Saved fixture call" in it }) { openSection.value = "Call history" }
            compose.runOnIdle { openSection.value = ""; vm.tab("Chat") }
            var openNotice = ""
            firstDraw("Reasoning", { "reasoning-skeleton" in it || "reasoning-level:high" in it }, { "reasoning-level:high" in it && "reasoning-skeleton" !in it },
                state = { "catalog='${vm.catalog.value}' notice='${vm.ui.value.notice}' openNotice='$openNotice' selecting=${selecting(vm)} " +
                    "data=${vm.data.value.keys.sorted()} ${describe(vm, fixture)}" }) {
                vm.openCatalog("Reasoning")
                // What the tap itself said: a refused tap leaves a notice that the page clears again long before a timeout reports.
                openNotice = vm.ui.value.notice
            }
            assertFalse(vm.ui.value.connected)
        }
    }

    private fun BeaconViewModel.verifiedStart() = ui.value.run {
        authenticated && connected && !loading && !restoringSession && bootstrap.length() > 0
    }

    @Test(timeout = 120_000) fun aFoldInTheFirstMomentsOfAStartStillConnects() = withColdPhone(setupDone = true) { _, fixture ->
        iconPreferences(fixture)
        for (begun in listOf(false, true)) {
            val held = CompletableDeferred<Unit>()
            val unwind = CompletableDeferred<Unit>()
            val restoring = CompletableDeferred<Boolean>()
            val vm = compose.runOnIdle {
                iconStart(fixture).also {
                    if (begun) it.afterConnectStallCaptureForTest = {
                        held.complete(Unit)
                        try { kotlinx.coroutines.awaitCancellation() }
                        finally { withContext(NonCancellable) { unwind.await() } }
                    } else it.foreground(false)
                }
            }
            try {
                compose.waitUntil(20_000) { if (begun) held.isCompleted else vm.ui.value.origin == fixture.scope.origin }
                compose.runOnIdle {
                    assertFalse(vm.ui.value.authenticated)
                    vm.afterConnectStallCaptureForTest = null
                    vm.afterSignInReadForTest = { restoring.complete(vm.ui.value.restoringSession) }
                    if (begun) vm.foreground(false)
                    vm.foreground(true)
                    assertTrue(vm.ui.value.run { launchRestore && restoringSession && !setupWizard })
                }
            } finally { unwind.complete(Unit) }
            var setup = false
            compose.waitUntil(30_000) {
                setup = setup || compose.onAllNodesWithTag("setup-beacon-glow").fetchSemanticsNodes().isNotEmpty()
                vm.verifiedStart()
            }
            assertTrue("restore still belongs to the replacement", runBlocking { withTimeout(5_000) { restoring.await() } })
            assertFalse("no setup page on the way, the attempt begun=$begun", setup)
            compose.onNodeWithTag("navigation-new-chat").assertIsDisplayed()
        }
    }

    @Test(timeout = 90_000) fun aFoldResumesTheSavedSetupStep() = withColdPhone(setupDone = false) { _, fixture ->
        iconPreferences(fixture)
        runBlocking { app.preferences.edit {
            it[booleanPreferencesKey("setup_complete")] = false
            it[booleanPreferencesKey("setup_active")] = true
            it[stringPreferencesKey("setup_step")] = "voice-key"
        } }
        val held = CompletableDeferred<Unit>()
        val vm = compose.runOnIdle {
            iconStart(fixture).also { it.afterConnectStallCaptureForTest = { held.complete(Unit); kotlinx.coroutines.awaitCancellation() } }
        }
        compose.waitUntil(20_000) { held.isCompleted }
        compose.runOnIdle {
            vm.afterConnectStallCaptureForTest = null
            vm.foreground(false)
            vm.foreground(true)
        }
        compose.waitUntil(30_000) { vm.verifiedStart() }
        assertTrue(vm.ui.value.setupWizard)
        assertEquals("voice-key", vm.ui.value.setupStep)
    }

    private enum class Interrupt { Background, Again, SignOut, Opens, Provisional, Here, Setup }

    @Test(timeout = 90_000) fun aFailedNoticeForAnotherAccountResumesTheColdStart() = interruptedStart(Interrupt.Background)
    @Test(timeout = 90_000) fun theSecondNoticeInheritsTheFirstsUnfinishedCapture() = interruptedStart(Interrupt.Again)
    @Test(timeout = 90_000) fun signOutCancelsTheInterruptedStart() = interruptedStart(Interrupt.SignOut)
    @Test(timeout = 90_000) fun aSuccessfulNoticeReplacesTheInterruptedStart() = interruptedStart(Interrupt.Opens)

    @Test(timeout = 90_000) fun aFailedNoticeAfterProvisionalInstallResumesTheColdStart() = interruptedStart(Interrupt.Provisional)
    @Test(timeout = 90_000) fun aReturnDuringTheProvisionalClientsOwnNoticeResumesStartup() = interruptedStart(Interrupt.Here)
    @Test(timeout = 90_000) fun anInstalledNoticeLeavesThePreviousAccountsSetupAndSignInBar() = interruptedStart(Interrupt.Setup)

    private fun interruptedStart(case: Interrupt) = withColdPhone(setupDone = true) { _, fixture ->
        iconPreferences(fixture)
        val reading = CompletableDeferred<Unit>()
        val finishRead = CompletableDeferred<Unit>()
        val capturing = CompletableDeferred<Unit>()
        val finishCapture = CompletableDeferred<Unit>()
        var starts = 0
        val vm = compose.runOnIdle {
            iconStart(fixture).also { model ->
                model.afterSignInReadForTest = { starts++; reading.complete(Unit); finishRead.await() }
                model.beforeDeferredConnectForTest = { capturing.complete(Unit); finishCapture.await() }
            }
        }
        compose.waitUntil(20_000) { reading.isCompleted }
        val second = NativeExperienceFixture("other-owner", "https://other-notice.example.test").apply {
            canonicalAuthority = true
            currentRefreshToken = "cold-refresh"
        }
        val other = second.scope
        val opens = case == Interrupt.Opens || case == Interrupt.Setup
        val index = java.util.concurrent.CountDownLatch(1)
        var attempts = 0
        try {
            runBlocking {
                val auth = app.auth.read(fixture.scope.origin)
                app.auth.persist(auth.copy(origin = other.origin, owner = other.owner, bearer = auth.bearer?.copy(origin = other.origin, owner = other.owner)))
            }
            if (case == Interrupt.Provisional || case == Interrupt.Here) {
                val held = java.util.concurrent.CountDownLatch(1)
                app.cache.readKindsForTest = { scope, kinds ->
                    if (scope == fixture.scope && "conversation-index" in kinds) {
                        held.countDown()
                        check(index.await(30, java.util.concurrent.TimeUnit.SECONDS))
                    }
                }
                finishRead.complete(Unit)
                assertTrue(held.await(20, java.util.concurrent.TimeUnit.SECONDS))
                assertTrue(vm.client != null && vm.client === any(vm, "provisionalConnectClient") && !vm.ui.value.authenticated)
            }
            if (case == Interrupt.Here) {
                withANoticeOfChatC(vm, fixture) { tap ->
                    fixture.holdNextNoticeDetail.set(true)
                    try {
                        compose.runOnIdle { vm.takeLaunchDestination(); tap() }
                        assertTrue(fixture.noticeDetailHeld.await(20, java.util.concurrent.TimeUnit.SECONDS))
                        compose.runOnIdle {
                            assertFalse(capturing.isCompleted)
                            vm.foreground(false)
                            vm.foreground(true)
                            assertEquals(1, starts)
                            assertTrue(any(vm, "launchOwed") != null && any(vm, "pushOpening") != null)
                        }
                    } finally { index.countDown(); fixture.releaseNoticeDetail.countDown() }
                    compose.waitUntil(30_000) { vm.verifiedStart() && any(vm, "pushOpening") == null }
                    assertEquals(2, starts)
                    assertNull(any(vm, "launchOwed"))
                    assertEquals(fixture.scope, vm.client?.scope)
                }
                return@withColdPhone
            }
            withANoticeOfChatC(vm, second) { tap ->
                dev.hermes.android.push.KeepConnectedService.clientFactoryForTest = { auth, store ->
                    attempts++
                    if (!opens) throw java.io.IOException("Notice offline")
                    second.freshClientFor(auth, store)
                }
                val first = compose.runOnIdle {
                    vm.profileSwitchClientFactoryForTest = { auth ->
                        (if (auth.origin == other.origin) second else fixture).freshClientFor(auth, app.auth)
                    }
                    if (case == Interrupt.Setup) flow<AppState>(vm, "_ui").value =
                        vm.ui.value.copy(setupWizard = true, setupComplete = false, signInLapsed = true)
                    vm.takeLaunchDestination()
                    tap()
                    any(vm, "pushOpening") as Job
                }
                compose.waitUntil(20_000) { capturing.isCompleted }
                index.countDown()
                finishRead.complete(Unit)
                compose.waitUntil(10_000) { (any(vm, "connectJob") as Job).isCompleted }
                compose.runOnIdle {
                    vm.beforeDeferredConnectForTest = null
                    if (case == Interrupt.Again) tap()
                    if (case == Interrupt.Background || case == Interrupt.SignOut) vm.foreground(false)
                }
                finishCapture.complete(Unit)
                compose.waitUntil(30_000) { first.isCompleted && any(vm, "pushOpening") == null }
                if (case == Interrupt.SignOut) signsOut(vm, fixture)
                if (case == Interrupt.Background || case == Interrupt.SignOut) compose.runOnIdle {
                    assertEquals("no offscreen restart", 1, starts)
                    vm.foreground(true)
                    vm.foreground(true)
                }
                if (case != Interrupt.SignOut) compose.waitUntil(30_000) { vm.verifiedStart() }
                compose.runOnIdle {
                    if (opens) assertFalse(vm.ui.value.setupWizard || vm.ui.value.signInLapsed)
                    assertEquals("the alternate notice reached its fixture", 1, attempts)
                    assertEquals(if (opens || case == Interrupt.SignOut) 1 else 2, starts)
                    assertEquals(when (case) {
                        Interrupt.SignOut -> null
                        Interrupt.Opens, Interrupt.Setup -> other
                        else -> fixture.scope
                    }, vm.client?.scope)
                    assertEquals(null, any(vm, "launchOwed"))
                    assertEquals(null, any(vm, "connectAfterPush"))
                }
            }
        } finally {
            index.countDown()
            if (case == Interrupt.Provisional || case == Interrupt.Here) app.cache.readKindsForTest = null
            finishRead.complete(Unit)
            finishCapture.complete(Unit)
            second.client.closeNative()
            runBlocking { app.auth.remove(other.origin) }
        }
    }

    @Test(timeout = 120_000) fun manualConnectShowsTheSavedComposerBeforeAnyServerAnswer() = withColdPhone(setupDone = true) { vm, fixture ->
        withSavedComposerAndSettings(fixture) {
            val owner = fixture.scope
            // Observe publication before Compose gets a frame, even if this run misses the redraw race.
            val firstAuthenticatedChat = vm.viewModelScope.async(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
                vm.ui.first { it.authenticated }
                vm.authenticatedScope() to vm.chat.value.sessionId
            }
            firstRestoredComposerDraw(owner, { vm }) { vm.connect(owner.origin) }
            assertEquals("The first authenticated state already selects the saved chat", owner.session(GONE) to GONE,
                runBlocking { withTimeout(5_000) { firstAuthenticatedChat.await() } })
        }
    }

    /** The most of [kinds] this account had on read at the same moment while [block] ran; each read waits up to 1.5 s for the others. */
    private fun readTogether(owner: Scope, kinds: Set<String>, block: () -> Unit): Int {
        val lock = Object()
        val open = mutableSetOf<String>()
        var most = 0
        app.cache.readKindsForTest = { scope, asked ->
            val kind = asked.singleOrNull()
            if (kind in kinds && scope.sameAccount(owner)) synchronized(lock) {
                open += requireNotNull(kind); most = maxOf(most, open.size); lock.notifyAll()
                val until = android.os.SystemClock.elapsedRealtime() + 1_500
                while (most < kinds.size) { val left = until - android.os.SystemClock.elapsedRealtime(); if (left <= 0) break; lock.wait(left) }
                open -= kind
            }
        }
        try { block() } finally { app.cache.readKindsForTest = null }
        return synchronized(lock) { most }
    }

    /** V-D: the saved rows a cold start reads after its first pass do not wait for each other, and a saved screen is shown without parsing it again. */
    @Test(timeout = 120_000) fun aColdStartReadsItsSavedRowsSideBySideAndSharesTheSavedScreens() = withColdPhone(setupDone = true) { vm, fixture ->
        withSavedComposerAndSettings(fixture) {
            val kinds = setOf("chat-glances", "beacon-session", "bot-mode-return", "read-invalidated-at")
            val most = readTogether(fixture.scope, kinds) {
                compose.runOnIdle { vm.connect(fixture.scope.origin) }
                compose.waitUntil(30_000) { vm.ui.value.authenticated && vm.chat.value.sessionId == GONE && vm.chat.value.projectionReady }
            }
            assertEquals("saved rows on read at the same moment", kinds.size, most)
            val shown = requireNotNull(vm.data.value["paired-devices"]) { "the saved screen is shown" }
            assertTrue("a saved screen carries its own marks", shown.has("_cached_at"))
            val saved = requireNotNull(vm.screens.exact(fixture.scope, "paired-devices")).value
            assertFalse("the marks stay off the saved copy", saved.has("_cached_at"))
            assertSame("the saved rows are not written out and parsed again", saved.getJSONArray("devices"), shown.getJSONArray("devices"))
        }
    }

    /** V-I: Keep connected's look at the saved sign-in, once per connect, never holds the screen's thread. */
    @Test(timeout = 120_000) fun aConnectChecksKeepConnectedOffTheScreensThread() = withColdPhone(setupDone = true) { vm, fixture ->
        val service = dev.hermes.android.push.KeepConnectedService
        val prefs = app.getSharedPreferences(service.PREFS, android.content.Context.MODE_PRIVATE)
        val before = prefs.all.toMap()
        val onScreen = java.util.concurrent.atomic.AtomicInteger()
        val behind = java.util.concurrent.atomic.AtomicInteger()
        try {
            // Switched on for another account of this Hermes: the look runs, and no service starts.
            check(prefs.edit().putBoolean(service.KEY_ENABLED, true).putString(service.KEY_ORIGIN, fixture.scope.origin)
                .putString(service.KEY_OWNER, "another-synthetic-owner").putString(service.KEY_NATIVE_PROVIDER, fixture.scope.nativeProvider).commit())
            app.cipher.beforeDecryptForTest = {
                if (Throwable().stackTrace.any { it.methodName == "startIfEnabled" })
                    (if (android.os.Looper.getMainLooper().isCurrentThread) onScreen else behind).incrementAndGet()
            }
            compose.runOnIdle { vm.connect(fixture.scope.origin) }
            compose.waitUntil(30_000) { vm.ui.value.connected && vm.client != null && onScreen.get() + behind.get() > 0 &&
                prefs.getString(service.KEY_STATUS, null) == service.STATUS_SIGNED_OUT }
            assertEquals("sealed rows opened on the screen's thread", 0, onScreen.get())
        } finally {
            app.cipher.beforeDecryptForTest = null
            prefs.edit().clear().apply { before.forEach { (key, value) -> when (value) {
                is Boolean -> putBoolean(key, value); is Long -> putLong(key, value); is Int -> putInt(key, value); is String -> putString(key, value)
            } } }.commit()
        }
    }

    /** Finding 1 (perf-a): the saved sign-in's screen is usable, and says connected, before Hermes' identity read returns. */
    @Test(timeout = 120_000) fun aColdStartUsesTheSavedScreenBeforeTheIdentityAnswers() =
        withColdPhone(setupDone = true, identityReadDelayMs = 3_000, goneDraft = Draft("Saved cold-start draft")) { vm, fixture ->
            val (watcher, trail) = trace(vm, fixture)
            compose.runOnIdle { vm.connect(fixture.scope.origin) }
            val painted = System.currentTimeMillis() + 10_000
            while (System.currentTimeMillis() < painted && !(vm.ui.value.authenticated && vm.chat.value.sessionId == GONE && vm.chat.value.projectionReady)) Thread.sleep(20)
            assertTrue("The saved chat is painted: ${describe(vm, fixture)}\n${trail()}", vm.ui.value.authenticated && vm.chat.value.sessionId == GONE && vm.chat.value.projectionReady)
            assertTrue("The saved sign-in is usable before the identity read: ${describe(vm, fixture)}\n${trail()}", vm.ui.value.connected)
            watcher.interrupt()
            assertEquals(listOf(STALE_ONE, STALE_TWO), vm.chat.value.messages.map { it.text })
            assertEquals("Saved cold-start draft", vm.composer.value.text)
            compose.waitUntil(20_000) { vm.ui.value.connected && vm.client != null }
        }

    /** Finding 6 (perf-a): the tap paints the destination profile's saved chat and draft before the catalog answers. */
    @Test(timeout = 120_000) fun aProfileSwitchPaintsTheDestinationsSavedChatBeforeTheCatalogAnswers() = withColdPhone(setupDone = true) { vm, fixture ->
        compose.runOnIdle { vm.connect(fixture.scope.origin) }
        compose.waitUntil(30_000) { vm.ui.value.connected && vm.client != null }
        val coder = fixture.scope.copy(profile = "coder")
        val saved = staleSnapshot(fixture).apply { put("profile", "coder") }
        runBlocking {
            app.cache.write(coder, "selected-session", GONE, protected = true)
            app.cache.write(coder.session(GONE), "session", saved.toString())
            app.cache.write(coder.session(GONE), "draft", Draft("Saved coder draft").encode(), protected = true)
        }
        fixture.profileReadDelayMs = 3_000
        val switching = compose.runOnIdle { vm.switchProfile("coder") }
        val deadline = System.currentTimeMillis() + 1_500
        while (System.currentTimeMillis() < deadline && (vm.ui.value.profile != "coder" || vm.chat.value.sessionId != GONE ||
                !vm.chat.value.projectionReady || vm.chat.value.messages.size < 2 || vm.composer.value.text != "Saved coder draft")) Thread.sleep(20)
        assertEquals("The tap painted the destination's saved copy: ${describe(vm, fixture)}", "coder", vm.ui.value.profile)
        assertEquals(GONE, vm.chat.value.sessionId)
        assertEquals(listOf(STALE_ONE, STALE_TWO), vm.chat.value.messages.map { it.text })
        assertEquals("Saved coder draft", vm.composer.value.text)
        runBlocking { withTimeout(20_000) { switching.join() } }
        fixture.profileReadDelayMs = 0
        compose.waitUntil(20_000) { vm.ui.value.connected && vm.ui.value.profile == "coder" }
    }

    /** A push starts the app for a chat no saved list names yet: the start's menu, published after the notice, keeps that chat's shortcut. */
    @Test(timeout = 60_000) fun aNoticesNewChatStaysOnTheIconWhenTheStartsMenuComesAfterIt() = withColdPhone(setupDone = true) { _, fixture ->
        val icon = app.getSystemService(android.content.pm.ShortcutManager::class.java)
        try {
            runBlocking {
                app.preferences.edit { it[stringPreferencesKey("origin")] = fixture.scope.origin; it[booleanPreferencesKey("setup_complete")] = true }
                dev.hermes.android.shortcuts.ensureForScope(app, fixture.scope, "fixture-new-chat", "Fixture new")
                dev.hermes.android.shortcuts.publishSaved(app)
            }
            assertTrue("the notice's chat lost its shortcut", icon.dynamicShortcuts.any { it.id == dev.hermes.android.shortcuts.conversationShortcutId("fixture-new-chat") })
            // A list read after the notice that lacks the chat: it was deleted or archived, so it leaves the icon.
            runBlocking { dev.hermes.android.shortcuts.publishSaved(app, askedAt = Long.MAX_VALUE) }
            assertTrue("a chat the fresh list lacks stayed on the icon", icon.dynamicShortcuts.none { it.id == dev.hermes.android.shortcuts.conversationShortcutId("fixture-new-chat") })
        } finally { dev.hermes.android.shortcuts.clear(app) }
    }

    /** V-J: the icon's menu is rebuilt beside a profile switch, never in front of its chat. */
    @Test(timeout = 120_000) fun aProfileSwitchDoesNotWaitForTheIconsMenu() = withColdPhone(setupDone = true) { vm, fixture ->
        compose.runOnIdle { vm.connect(fixture.scope.origin) }
        compose.waitUntil(30_000) { vm.ui.value.connected && vm.client != null }
        val menu = requireNotNull(Class.forName("dev.hermes.android.shortcuts.ConversationShortcutsKt").getDeclaredField("shortcutLock").apply { isAccessible = true }.get(null))
        val held = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val holder = kotlin.concurrent.thread { synchronized(menu) { held.countDown(); release.await(60, java.util.concurrent.TimeUnit.SECONDS) } }
        try {
            held.await()
            val switching = compose.runOnIdle { vm.switchProfile("coder") }
            runBlocking { withTimeout(15_000) { switching.join() } }
            assertEquals("the switch ended while the menu was still held", "coder", vm.client?.scope?.profile)
        } finally { release.countDown(); holder.join() }
    }

    /** A call or Beacon task keeps the profile it had until Hermes confirms the switch. */
    @Test(timeout = 120_000) fun aProvisionalProfileSwitchKeepsTheCallsOwnProfile() = withColdPhone(setupDone = true) { vm, fixture ->
        compose.runOnIdle { vm.connect(fixture.scope.origin) }
        compose.waitUntil(30_000) { vm.ui.value.connected && vm.client != null }
        val before = app.calls.ownerScope
        assertEquals("the call starts on the signed-in profile", fixture.scope, before)
        fixture.profileReadDelayMs = 3_000
        try {
            val switching = compose.runOnIdle { vm.switchProfile("coder") }
            compose.waitUntil(10_000) { vm.ui.value.profile == "coder" }
            assertEquals("a call keeps its own profile while the switch is unconfirmed", before, app.calls.ownerScope)
            runBlocking { withTimeout(20_000) { switching.join() } }
            compose.waitUntil(20_000) { vm.ui.value.profile == "coder" }
            assertEquals("the confirmed switch owns the call's profile", fixture.scope.copy(profile = "coder"), app.calls.ownerScope)
        } finally {
            fixture.profileReadDelayMs = 0
        }
    }

    private fun trackRestoreOwners(vm: BeaconViewModel, vararg fixtures: NativeExperienceFixture): List<Scope> {
        val owners = mutableListOf<Scope>()
        fixtures.forEach { it.refuseConnection = true }
        compose.runOnIdle {
            vm.reachRetryDelayForTest = { kotlinx.coroutines.awaitCancellation() }
            vm.profileSwitchClientFactoryForTest = { auth ->
                val owner = auth.scope()
                owners += owner
                fixtures.single { it.scope == owner }.freshClientFor(auth, app.auth)
            }
        }
        return owners
    }

    private fun leaveDuringComposerRestore(vm: BeaconViewModel, owner: Scope, readScope: Scope = owner.session(GONE), whileReading: () -> Unit = {}) {
        val held = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        try {
            val opening = compose.runOnIdle {
                vm.restoreReadGateForTest = { if (it == readScope && held.complete(Unit)) release.await() }
                vm.connect(owner.origin)
            }
            runBlocking { withTimeout(10_000) { held.await() } }
            whileReading()
            compose.runOnIdle { vm.foreground(false) }
            runBlocking { withTimeout(10_000) { opening.join() } }
            assertTrue("Leaving cancels the held restore", opening.isCancelled)
        } finally {
            release.complete(Unit)
            compose.runOnIdle { vm.restoreReadGateForTest = null }
        }
    }

    @Test(timeout = 120_000) fun aReturnDuringSavedComposerRestoreReopensTheCachedChat() = withColdPhone(setupDone = true) { vm, fixture ->
        val owner = fixture.scope
        val attempts = trackRestoreOwners(vm, fixture)
        leaveDuringComposerRestore(vm, owner)
        compose.runOnIdle {
            assertEquals(listOf(owner), attempts)
            vm.foreground(true)
            vm.foreground(true)
        }
        compose.waitUntil(10_000) {
            vm.ui.value.authenticated && vm.chat.value.messages.map { it.text } == listOf(STALE_ONE, STALE_TWO)
        }
        compose.waitUntil(10_000) { !vm.ui.value.loading && !vm.ui.value.restoringSession }
        compose.runOnIdle { assertEquals(listOf(owner, owner), attempts) }
    }

    @Test(timeout = 120_000) fun returningDuringColdRestoreKeepsTheDraftFilesAndQueue() = withColdPhone(setupDone = true) { vm, fixture ->
        val owner = fixture.scope
        val scope = owner.session(GONE)
        val file = json("id" to "cold-restore-file", "name" to "notes.txt", "mime" to "text/plain",
            "state" to "ready", "scope_key" to scope.key, "staged_base64" to "bm90ZXM=")
        val row = QueuedMessage("Waiting after a cold restore")
        val saved = Draft("Words before leaving", attachments = listOf(file), queued = listOf(row))
        runBlocking { app.cache.write(scope, "draft", saved.encode(), protected = true) }
        val attempts = trackRestoreOwners(vm, fixture)
        leaveDuringComposerRestore(vm, owner)
        compose.runOnIdle { vm.foreground(true) }
        compose.waitUntil(15_000) {
            attempts.size == 2 && !vm.ui.value.loading && vm.chat.value.messages.map { it.text } == listOf(STALE_ONE, STALE_TWO)
        }
        val disk = runBlocking { Draft.decodeStored(requireNotNull(app.cache.read(scope, "draft"))) }
        assertEquals("The reconnect must preserve the saved draft text", saved.text, disk.text)
        assertEquals(saved.attachments.map(JSONObject::toString), disk.attachments.map(JSONObject::toString))
        assertEquals(saved.queued, disk.queued)
        assertEquals(saved.text, vm.composer.value.text)
        assertEquals(saved.attachments.map(JSONObject::toString), vm.attachments.value.map(JSONObject::toString))
        assertEquals(saved.queued, vm.chat.value.queued)
        assertTrue(vm.chat.value.projectionReady)
        // The next letter he types is saved behind them, not in their place.
        compose.runOnIdle { vm.composer(TextFieldValue(vm.composer.value.text + "!")) }
        val typed = runBlocking { vm.checkpointNow(); Draft.decodeStored(requireNotNull(app.cache.read(scope, "draft"))) }
        assertEquals(saved.text + "!", typed.text)
        assertEquals(saved.attachments.map(JSONObject::toString), typed.attachments.map(JSONObject::toString))
    }

    @Test(timeout = 120_000) fun offlineReconnectWithoutATranscriptRestoresTheDraft() {
        val saved = Draft("Words without a saved transcript")
        withColdPhone(setupDone = true, goneDraft = saved, copy = SavedCopy.None) { vm, fixture ->
            val owner = fixture.scope
            val attempts = trackRestoreOwners(vm, fixture)
            leaveDuringComposerRestore(vm, owner)
            val reconnect = compose.runOnIdle {
                vm.foreground(true)
                vm.connect(owner.origin)
            }
            runBlocking { withTimeout(15_000) { reconnect.join() } }
            assertEquals(listOf(owner, owner), attempts)
            assertFalse(vm.ui.value.connected)
            assertEquals(GONE, vm.chat.value.sessionId)
            assertTrue("Offline Reconnect must release the saved composer", vm.chat.value.projectionReady)
            assertEquals(saved.text, vm.composer.value.text)
        }
    }

    @Test(timeout = 120_000) fun coldSelectionCompletesWhenAnotherWindowSettlesItsHistoryRow() =
        withColdPhone(setupDone = true, copy = SavedCopy.None, goneDraft = Draft(queued = listOf(QueuedMessage("Last local History row")))) { first, fixture ->
            val owner = fixture.scope
            val scope = owner.session(GONE)
            runBlocking {
                assertNotNull(app.cache.confirmDeletedHistory(scope, "Deleted fixture chat", NativePairing.capture(owner)) { true })
            }
            val secondStore = ViewModelStore()
            try {
                val second = compose.runOnIdle {
                    ViewModelProvider(secondStore, viewModelFactory { initializer { BeaconViewModel(app, SavedStateHandle()) } })[BeaconViewModel::class.java]
                }
                trackRestoreOwners(second, fixture)
                trackRestoreOwners(first, fixture)
                val secondOpen = compose.runOnIdle {
                    flow<AppState>(second, "_ui").value = second.ui.value.copy(setupWizard = false, setupComplete = true, tab = "Chat")
                    second.connect(owner.origin)
                }
                runBlocking { withTimeout(15_000) { secondOpen.join() } }
                assertTrue(second.chat.value.confirmedDeleted)
                val row = second.chat.value.queued.single()
                // The first publishes History, then its selection joins the held editor checkpoint before reading the row.
                val checkpoint = BeaconViewModel::class.java.getDeclaredField("editorCheckpoint").apply { isAccessible = true }
                val retired = CompletableDeferred<Unit>()
                val firstOpen = compose.runOnIdle {
                    first.viewModelScope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
                        first.ui.first { state -> state.localDeletedChats.any { sessionRowId(it) == GONE } }
                        first.viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
                            withContext(NonCancellable) {
                                second.removeQueued(row.id).join()
                                retired.complete(Unit)
                            }
                        }.also { checkpoint.set(first, it) }
                    }
                    first.connect(owner.origin)
                }
                runBlocking { withTimeout(15_000) { retired.await(); firstOpen.join() } }
                assertTrue("The second window settled the local row", second.chat.value.queued.isEmpty())
                assertNull(runBlocking { app.cache.read(owner, DELETED_HISTORY_KIND) })
                assertNotEquals("The first window must replace its provisional chat state", "Saved copy · reconnecting", first.chat.value.status)
                assertTrue(first.chat.value.projectionReady)
            } finally {
                compose.runOnIdle { secondStore.clear() }
            }
        }

    @Test(timeout = 120_000) fun leavingDuringTheInitialDraftReadKeepsTheWordsAndFiles() =
        withColdPhone(setupDone = true, copy = SavedCopy.None) { vm, fixture ->
            val owner = fixture.scope
            val saved = unreadDraft(owner)
            runBlocking {
                app.cache.delete(owner, "selected-session")
                app.cache.write(owner, "initial-draft", saved.encode(), protected = true)
            }
            val attempts = trackRestoreOwners(vm, fixture)
            leaveDuringComposerRestore(vm, owner, readScope = owner)
            checkpointComposer(vm)
            assertSavedComposer(saved, owner, "initial-draft")
            val reconnect = compose.runOnIdle {
                vm.foreground(true)
                vm.connect(owner.origin)
            }
            runBlocking { withTimeout(15_000) { reconnect.join() } }
            assertEquals(listOf(owner, owner), attempts)
            assertEquals("", vm.chat.value.sessionId)
            assertEquals(saved.text, vm.composer.value.text)
            assertEquals(saved.attachments.map(JSONObject::toString), vm.attachments.value.map(JSONObject::toString))
            assertTrue(vm.ui.value.initialChatReady)
        }

    /** Row 498: words wait in the box of the new chat page when Beacon starts, and the chat it opens first is gone from Hermes. The empty chat that opens then has them. */
    @Test(timeout = 120_000) fun wordsWaitingOnTheNewChatPageOutliveAStartOnAGoneChat() = withColdPhone(setupDone = true) { vm, fixture ->
        runBlocking { app.cache.write(fixture.scope, "initial-draft", Draft(text = "Hello").encode(), protected = true) }
        startUp(vm, fixture, wizard = false)
        opensAnotherEmptyChat(vm, fixture, than = "")
        assertTrue("the start asked for the gone chat", fixture.rejectedRequests.any { it.string("path") == "/api/sessions/$GONE" })
        assertEquals("the words stand in the box: ${describe(vm, fixture)}", "Hello", vm.composer.value.text)
    }

    /** Row 498: words wait on a new chat page that could not open, and the next chat he taps is refused with words of its own in the box. New chat has the waiting words, that chat keeps its own, and neither stands twice. */
    @Test(timeout = 150_000) fun newChatFromAChatThatCannotOpenKeepsBothBoxesApart() = withColdPhone(setupDone = true) { vm, fixture ->
        openHistoryOverChatA(vm, fixture)
        val refused = fixture.scope.session("chat-b")
        runBlocking { app.cache.write(refused, "draft", Draft(text = "Of chat B").encode(), protected = true) }
        fixture.failNextCreate = 500 to "Synthetic refusal"
        compose.runOnIdle { vm.newChat() }
        theCardStands(vm, fixture)
        compose.runOnIdle { vm.composer(TextFieldValue("Waiting")) }
        fixture.deniedSessionIds = setOf("chat-b")
        compose.runOnIdle { vm.openById("chat-b") }
        val stays = runCatching { compose.waitUntil(30_000) { vm.chat.value.run { sessionId == "chat-b" && status == ACCESS_DENIED_RETAINED } && !selecting(vm) } }.isSuccess
        assertTrue("the page says that it is refused: ${describe(vm, fixture)}", stays)
        assertEquals("with its own words", "Of chat B", vm.composer.value.text)
        // Typed last and not saved yet when he taps New chat.
        compose.runOnIdle { vm.composer(TextFieldValue("Of chat B, longer")); vm.newChat() }
        opensAnotherEmptyChat(vm, fixture, than = "")
        assertEquals("the words that waited: ${describe(vm, fixture)}", "Waiting", vm.composer.value.text)
        runBlocking { vm.checkpointNow() }
        assertEquals("each box has its own, once", listOf("Waiting") to "Of chat B, longer",
            savedBoxes(fixture, vm.chat.value.sessionId) to runBlocking { app.cache.read(refused, "draft") }?.let(Draft::decode)?.text)
    }

    /** Row 498: Private chat is tapped while the start still reads the box of the new chat page. The waiting words are not drawn on the private page; New chat has them. */
    @Test(timeout = 120_000) fun aPrivateChatTurnedOnWhileTheBoxIsReadShowsNothingOfIt() = privateOnAndOffWhileTheBoxIsRead("")
    /** ... and what he typed before it goes along and comes back. Both stand in the box once. */
    @Test(timeout = 120_000) fun wordsTypedWhileTheBoxIsReadStandOnceAfterThePrivateSwitch() = privateOnAndOffWhileTheBoxIsRead("Typed")
    private fun privateOnAndOffWhileTheBoxIsRead(typed: String) = withColdPhone(setupDone = true, copy = SavedCopy.None) { vm, fixture ->
        val owner = fixture.scope
        runBlocking {
            app.cache.delete(owner, "selected-session")
            app.cache.write(owner, "initial-draft", Draft(text = "Hello").encode(), protected = true)
        }
        val reading = CompletableDeferred<Unit>()
        val goOn = CompletableDeferred<Unit>()
        fixture.failNextPrivateCreate = 500 to "Synthetic refusal"
        try {
            compose.runOnIdle {
                vm.restoreReadGateForTest = { if (it == owner && reading.complete(Unit)) goOn.await() }
                vm.connect(owner.origin)
            }
            compose.waitUntil(15_000) { reading.isCompleted && vm.client != null }
            compose.runOnIdle { if (typed.isNotBlank()) vm.composer(TextFieldValue(typed)); vm.newPrivateChat() }
            theCardStands(vm, fixture)
            goOn.complete(Unit)
            compose.waitUntil(15_000) { vm.ui.value.connected && !vm.ui.value.loading }
            Thread.sleep(1_000)
            assertEquals("the private page shows nothing of it: ${describe(vm, fixture)}", true to typed, vm.chat.value.privateChat to vm.composer.value.text)
            compose.runOnIdle { vm.newChat() }
            opensAnotherEmptyChat(vm, fixture, than = "")
            assertEquals("New chat has it: ${describe(vm, fixture)}", false to listOf(typed, "Hello").filter(String::isNotBlank),
                vm.chat.value.privateChat to vm.composer.value.text.split("\n\n").sortedDescending())
        } finally {
            goOn.complete(Unit)
            compose.runOnIdle { vm.restoreReadGateForTest = null }
        }
    }

    /**
     * H1 (hardening backlog): a cold restore's interrupted draft read leaves the account's own composer unread, and every word typed
     * on the New chat page is held out of storage until a reconnect. The owner opens a chat from History, then taps New chat: what is
     * typed there is saved at once, and the words already saved come back rather than an empty box (fix22a, the test above, is the other
     * side of that promise).
     */
    @Test(timeout = 120_000) fun typingOnNewChatAfterAnInterruptedReadIsSaved() =
        withColdPhone(setupDone = true, copy = SavedCopy.None) { vm, fixture ->
            val owner = fixture.scope
            val saved = unreadDraft(owner)
            runBlocking {
                app.cache.delete(owner, "selected-session")
                app.cache.write(owner, "initial-draft", saved.encode(), protected = true)
            }
            trackRestoreOwners(vm, fixture)
            leaveDuringComposerRestore(vm, owner, readScope = owner)
            assertTrue("the interrupted read leaves this account's own composer unread",
                (any(vm, "unreadComposerScopes") as MutableSet<*>).contains(owner))
            // The connected phone the tap comes from: a chat opened from History, on the account the read belongs to.
            val auth = runBlocking { requireNotNull(app.auth.read(owner.origin)) }
            val active = compose.runOnIdle { requireNotNull(vm.profileSwitchClientFactoryForTest).invoke(auth) }
            compose.runOnIdle {
                set(vm, "client", active)
                set(vm, "cachedOwnerScope", owner)
                set(vm, "cachedOwnerAdmission", active.capturedSignInAdmission())
                set(vm, "sourceScope", owner.session("chat-a"))
                flow<ChatState>(vm, "_chat").value = ChatState(sessionId = "chat-a", projectionReady = true)
            }
            val tapped = compose.runOnIdle { vm.newChat() }
            runBlocking { withTimeout(15_000) { tapped.join() } }
            assertEquals("the tap shows the account's saved words", saved.text, vm.composer.value.text)
            compose.runOnIdle { vm.composer(androidx.compose.ui.text.input.TextFieldValue("Typed on New chat after the interrupted read")) }
            checkpointComposer(vm)
            assertSavedComposer(saved.copy(text = "Typed on New chat after the interrupted read"), owner, "initial-draft")
        }

    @Test(timeout = 120_000) fun backgroundingDuringAHistoryDraftReadKeepsTheWordsFilesAndQueue() =
        withColdPhone(setupDone = true) { vm, fixture ->
            val owner = fixture.scope
            val scope = owner.session("chat-a")
            val saved = unreadDraft(scope).copy(queued = listOf(QueuedMessage("Waiting in History")))
            trackRestoreOwners(vm, fixture)
            val opening = compose.runOnIdle { vm.connect(owner.origin) }
            runBlocking {
                withTimeout(15_000) { opening.join() }
                app.cache.writeSession(scope, fixture.snapshot(scope.session).put("profile", owner.profile).toString())
                app.cache.write(scope, "draft", saved.encode(), protected = true)
            }
            val held = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            try {
                compose.runOnIdle {
                    vm.restoreReadGateForTest = { if (it == scope) { held.complete(Unit); release.await() } }
                    vm.openById(scope.session)
                }
                runBlocking { withTimeout(10_000) { held.await() } }
                compose.runOnIdle { vm.foreground(false) }
                checkpointComposer(vm)
                assertSavedComposer(saved, scope, "draft")
                release.complete(Unit)
                runBlocking { withTimeout(10_000) { vm.awaitSelection() } }
                assertEquals(saved.text, vm.composer.value.text)
                assertEquals(saved.attachments.map(JSONObject::toString), vm.attachments.value.map(JSONObject::toString))
                assertEquals(saved.queued, vm.chat.value.queued)
                assertTrue(vm.chat.value.projectionReady)

                compose.runOnIdle {
                    vm.composer(androidx.compose.ui.text.input.TextFieldValue())
                    vm.removeAttachment(0)
                }
                checkpointComposer(vm)
                assertSavedComposer(saved.copy(text = "", attachments = emptyList()), scope, "draft")
            } finally {
                release.complete(Unit)
                compose.runOnIdle { vm.restoreReadGateForTest = null }
            }
        }

    private fun unreadDraft(scope: Scope): Draft = Draft("Saved words before leaving",
        attachments = listOf(json("id" to "unread-file", "name" to "notes.txt", "mime" to "text/plain",
            "state" to "ready", "scope_key" to scope.key, "staged_base64" to "bm90ZXM=")))

    private fun checkpointComposer(vm: BeaconViewModel) {
        val checkpoint = compose.runOnIdle { vm.viewModelScope.launch { vm.checkpointNow() } }
        runBlocking { withTimeout(10_000) { checkpoint.join() } }
    }

    private fun assertSavedComposer(saved: Draft, scope: Scope, kind: String) {
        val disk = runBlocking { app.cache.read(scope, kind) }?.let(Draft::decodeStored) ?: Draft()
        assertEquals("A foreground checkpoint must save only an already read composer", saved.text, disk.text)
        assertEquals(saved.attachments.map(JSONObject::toString), disk.attachments.map(JSONObject::toString))
        assertEquals(saved.queued, disk.queued)
    }

    @Test(timeout = 120_000) fun aMissingLocalHistoryRowLeavesTheOpenComposerSelected() =
        withColdPhone(setupDone = true, goneDraft = Draft("Words in the open chat")) { vm, fixture ->
            val owner = fixture.scope
            trackRestoreOwners(vm, fixture)
            val opening = compose.runOnIdle { vm.connect(owner.origin) }
            runBlocking { withTimeout(15_000) { opening.join() } }
            compose.runOnIdle {
                vm.openConversation(json("session_id" to "chat-b", "_local_deleted" to true, "_scope_key" to owner.key))
            }
            runBlocking { withTimeout(10_000) { vm.awaitSelection() } }
            assertEquals(owner.session(GONE), vm.authenticatedScope())
            assertEquals("Words in the open chat", vm.composer.value.text)
            assertNull(runBlocking { app.cache.read(owner.session("chat-b"), "draft") })
        }

    @Test(timeout = 120_000) fun aTabChangeDuringOfflineReconnectRunsOneCachedFallback() =
        withColdPhone(setupDone = true, copy = SavedCopy.None, goneDraft = Draft("Words in the fallback",
            queued = listOf(QueuedMessage("Waiting in local History")))) { vm, fixture ->
            val owner = fixture.scope
            val scope = owner.session(GONE)
            trackRestoreOwners(vm, fixture)
            leaveDuringComposerRestore(vm, owner)
            runBlocking {
                assertNotNull(app.cache.confirmDeletedHistory(scope, "Deleted fixture chat", NativePairing.capture(owner)) { true })
            }
            val checkpoint = BeaconViewModel::class.java.getDeclaredField("editorCheckpoint").apply { isAccessible = true }
            val held = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            var reads = 0
            try {
                val reconnect = compose.runOnIdle {
                    vm.restoreReadGateForTest = { if (it == scope) reads++ }
                    vm.viewModelScope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
                        vm.ui.first { state -> state.localDeletedChats.any { sessionRowId(it) == GONE } }
                        vm.viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
                            withContext(NonCancellable) {
                                held.complete(Unit)
                                release.await()
                            }
                        }.also { checkpoint.set(vm, it) }
                    }
                    vm.foreground(true)
                    vm.connect(owner.origin)
                }
                runBlocking { withTimeout(10_000) { held.await() } }
                compose.runOnIdle { vm.tab("More") }
                release.complete(Unit)
                runBlocking { withTimeout(15_000) { reconnect.join() } }
                assertEquals("The local-only selection leaves just one fallback read after switching tabs", 1, reads)
                assertEquals("More", vm.ui.value.tab)
                assertEquals("Words in the fallback", vm.composer.value.text)
            } finally {
                release.complete(Unit)
                compose.runOnIdle { vm.restoreReadGateForTest = null }
            }
        }

    @Test(timeout = 120_000) fun offlineReconnectKeepsMainResponsiveWhileUnlinkSaves() =
        reconnectWhileUnlinkSaves(holdHistoryCapture = false)

    @Test(timeout = 120_000) fun offlineHistoryReadKeepsMainResponsiveWhileUnlinkSaves() =
        reconnectWhileUnlinkSaves(holdHistoryCapture = true)

    private fun reconnectWhileUnlinkSaves(holdHistoryCapture: Boolean) =
        withColdPhone(setupDone = true, copy = SavedCopy.None, goneDraft = Draft("Words during unlink")) { vm, fixture ->
            val owner = fixture.scope
            trackRestoreOwners(vm, fixture)
            leaveDuringComposerRestore(vm, owner)
            val main = android.os.Handler(android.os.Looper.getMainLooper())
            val gate = PrefsGate()
            val prefsName = "fix22a-unlink-fixture"
            val context = unlinkContext(prefsName, gate)
            val mainPulse = CompletableDeferred<Unit>()
            val reconnect = CompletableDeferred<Job>()
            val beforeHistory = CompletableDeferred<Unit>()
            val readHistory = CompletableDeferred<Unit>()
            fun resume() {
                main.post {
                    vm.foreground(true)
                    reconnect.complete(vm.connect(owner.origin))
                }
            }
            compose.runOnIdle {
                if (holdHistoryCapture) {
                    vm.beforeLocalDeletedHistoryCaptureForTest = {
                        if (it == owner && beforeHistory.complete(Unit)) {
                            readHistory.await()
                            main.post { mainPulse.complete(Unit) }
                        }
                    }
                } else {
                    val factory = checkNotNull(vm.profileSwitchClientFactoryForTest)
                    vm.profileSwitchClientFactoryForTest = { auth ->
                        main.post { mainPulse.complete(Unit) }
                        factory(auth)
                    }
                }
            }
            try {
                runBlocking {
                    if (holdHistoryCapture) {
                        resume()
                        withTimeout(10_000) { beforeHistory.await() }
                    }
                    val unlink = async(Dispatchers.IO) { NativePairing.clearDeviceId(context, owner) }
                    val responsive = try {
                        assertTrue("The synthetic unlink must reach its held prefs save",
                            gate.entered.await(10, java.util.concurrent.TimeUnit.SECONDS))
                        if (holdHistoryCapture) readHistory.complete(Unit) else resume()
                        kotlinx.coroutines.withTimeoutOrNull(5_000) { mainPulse.await(); true } == true
                    } finally {
                        gate.release.countDown()
                        unlink.await()
                        app.deleteSharedPreferences(prefsName)
                    }
                    withTimeout(15_000) { reconnect.await().join() }
                    assertTrue("The reconnect left the main looper blocked on the pairing prefs commit", responsive)
                    assertEquals("Words during unlink", vm.composer.value.text)
                }
            } finally {
                readHistory.complete(Unit)
                compose.runOnIdle { vm.beforeLocalDeletedHistoryCaptureForTest = null }
            }
        }

    @Test(timeout = 120_000) fun aNewerSelectionDuringReconnectAdmissionOwnsTheCachedRead() =
        reconnectAfterStallCapture(reselect = true)

    @Test(timeout = 120_000) fun anUnchangedReconnectAdmissionRestoresTheCachedComposer() =
        reconnectAfterStallCapture(reselect = false)

    private fun reconnectAfterStallCapture(reselect: Boolean) =
        withColdPhone(setupDone = true, copy = SavedCopy.None, goneDraft = Draft("Words after the reconnect permit")) { vm, fixture ->
            val owner = fixture.scope
            trackRestoreOwners(vm, fixture)
            leaveDuringComposerRestore(vm, owner)
            val permitCaptured = CompletableDeferred<Unit>()
            val finishPermit = CompletableDeferred<Unit>()
            val selectionReading = CompletableDeferred<Unit>()
            val finishSelection = CompletableDeferred<Unit>()
            var reads = 0
            try {
                val reconnect = compose.runOnIdle {
                    vm.afterConnectStallCaptureForTest = {
                        permitCaptured.complete(Unit)
                        finishPermit.await()
                    }
                    vm.restoreReadGateForTest = {
                        if (it == owner.session(GONE)) {
                            reads++
                            if (reselect && selectionReading.complete(Unit)) finishSelection.await()
                        }
                    }
                    vm.foreground(true)
                    vm.connect(owner.origin)
                }
                runBlocking { withTimeout(10_000) { permitCaptured.await() } }
                if (reselect) {
                    compose.runOnIdle { vm.openById(GONE) }
                    runBlocking { withTimeout(10_000) { selectionReading.await() } }
                }
                finishPermit.complete(Unit)
                runBlocking { withTimeout(15_000) { reconnect.join() } }
                assertEquals("Only the current selection reads the cached composer", 1, reads)
                finishSelection.complete(Unit)
                runBlocking { withTimeout(10_000) { vm.awaitSelection() } }
                assertEquals("Words after the reconnect permit", vm.composer.value.text)
                assertTrue(vm.chat.value.projectionReady)
            } finally {
                finishPermit.complete(Unit)
                finishSelection.complete(Unit)
                compose.runOnIdle {
                    vm.afterConnectStallCaptureForTest = null
                    vm.restoreReadGateForTest = null
                }
            }
        }

    @Test(timeout = 120_000) fun unlinkAfterHistoryAdmissionRefusesTheRetiredProjection() =
        historyPublicationAfterAdmission(retire = true)

    @Test(timeout = 120_000) fun unchangedLinkAfterHistoryAdmissionPublishesTheProjection() =
        historyPublicationAfterAdmission(retire = false)

    private fun historyPublicationAfterAdmission(retire: Boolean) =
        withColdPhone(setupDone = true, copy = SavedCopy.None, goneDraft = Draft("Words after History admission",
            queued = listOf(QueuedMessage("Waiting after History admission")))) { vm, fixture ->
            val owner = fixture.scope
            val scope = owner.session(GONE)
            trackRestoreOwners(vm, fixture)
            val link = NativePairing.capture(owner)
            runBlocking { assertNotNull(app.cache.confirmDeletedHistory(scope, "Local fixture History", link) { true }) }
            val admitted = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val published = CompletableDeferred<Unit>()
            val prefsName = "fix22a-retired-projection-fixture"
            val monitor = compose.runOnIdle {
                vm.viewModelScope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
                    vm.ui.first { ui -> ui.localDeletedChats.any { sessionRowId(it) == GONE } }
                    published.complete(Unit)
                }
            }
            try {
                val connect = compose.runOnIdle {
                    vm.beforeLocalDeletedHistoryPublishForTest = { if (it == owner && admitted.complete(Unit)) release.await() }
                    vm.connect(owner.origin)
                }
                runBlocking {
                    withTimeout(10_000) { admitted.await() }
                    if (retire) withContext(Dispatchers.IO) { NativePairing.clearDeviceId(unlinkContext(prefsName), owner) }
                    assertEquals(!retire, link.isCurrent())
                    release.complete(Unit)
                    withTimeout(15_000) { connect.join() }
                }
                assertEquals("Only the unchanged link may publish a local History row", !retire, published.isCompleted)
                assertEquals(!retire, vm.chat.value.confirmedDeleted)
                assertEquals("Words after History admission", vm.composer.value.text)
                assertEquals("Waiting after History admission", vm.chat.value.queued.single().text)
            } finally {
                release.complete(Unit)
                monitor.cancel()
                compose.runOnIdle { vm.beforeLocalDeletedHistoryPublishForTest = null }
                app.deleteSharedPreferences(prefsName)
            }
        }

    private fun unlinkContext(prefsName: String, gate: PrefsGate? = null) = object : android.content.ContextWrapper(app) {
        override fun getApplicationContext(): android.content.Context = this
        override fun getSharedPreferences(name: String, mode: Int): android.content.SharedPreferences {
            check(name == "native-pairing")
            val prefs = app.getSharedPreferences(prefsName, mode)
            return if (gate == null) prefs else GatedPrefs(prefs, gate)
        }
    }

    @Test(timeout = 120_000) fun signingOutDuringSavedComposerRestorePreventsForegroundResume() = withColdPhone(setupDone = true) { vm, fixture ->
        val owner = fixture.scope
        val attempts = trackRestoreOwners(vm, fixture)
        leaveDuringComposerRestore(vm, owner)
        val signedOut = compose.runOnIdle { vm.logout() }
        runBlocking { withTimeout(15_000) { signedOut.join() } }
        compose.runOnIdle {
            vm.foreground(true)
            assertFalse(vm.ui.value.loading)
            assertFalse(vm.ui.value.authenticated)
            assertTrue(vm.chat.value.messages.isEmpty())
            assertEquals(listOf(owner), attempts)
        }
        compose.onNodeWithTag("composer-approvals").assertDoesNotExist()
    }

    @Test(timeout = 120_000) fun switchingAccountsDuringSavedComposerRestoreDrawsOnlyTheNewAccount() =
        switchingAccountsDuringSavedComposerRestore(pinned = false)

    @Test(timeout = 120_000) fun switchingAccountsDuringSavedComposerRestoreShowsOnlyTheNewAccountsPinnedModel() =
        switchingAccountsDuringSavedComposerRestore(pinned = true)

    private fun switchingAccountsDuringSavedComposerRestore(pinned: Boolean) = withColdPhone(setupDone = true) { vm, fixture ->
        val other = NativeExperienceFixture("composer-switch-other")
        val owner = other.scope
        val selection = owner.session(GONE)
        val firstModel = "First Account Model"
        val defaultModel = "Second Account Model"
        val pinnedModel = "Synthetic Model"
        val expectedModel = if (pinned) pinnedModel else defaultModel
        val unexpectedModel = if (pinned) defaultModel else pinnedModel
        val words = "Only the second account's saved chat"
        val otherAuth = other.client.auth.copy(bearer = NativeBearerRecord(
            "composer-access", "composer-refresh", 2_000_000_000L, owner.origin, owner.owner, owner.profile, owner.nativeProvider,
        ))
        val attempts = trackRestoreOwners(vm, fixture, other)
        try {
            withSavedComposerAndSettings(fixture, firstModel) {
                withSavedComposerAndSettings(other, defaultModel) {
                    runBlocking {
                        val saved = if (pinned) staleSnapshot(other)
                            else JSONObject(requireNotNull(app.cache.read(selection, "session")))
                        saved.put("message_count", 1).put("messages",
                            JSONArray().put(json("role" to "user", "text" to words, "row_id" to 1)))
                        app.cache.write(owner, "selected-session", GONE, protected = true)
                        app.cache.write(selection, "session", saved.toString())
                    }
                    leaveDuringComposerRestore(vm, fixture.scope) { runBlocking { app.auth.persist(otherAuth) } }
                    compose.runOnIdle { assertEquals(listOf(fixture.scope), attempts) }
                    // Coming back opens the saved account by itself, which is the second one by now; no tap on Retry.
                    firstDraw("second account's saved composer", {
                        vm.ui.value.authenticated && vm.authenticatedScope() == selection && "composer-model-effort" in it
                    }, { labels ->
                        labels.any { it.equals(expectedModel, true) } &&
                            labels.none { it.contains(firstModel, ignoreCase = true) || it.contains(unexpectedModel, ignoreCase = true) } &&
                            STALE_ONE !in labels && STALE_TWO !in labels
                    }) { vm.foreground(true) }
                    compose.waitUntil(10_000) {
                        !vm.ui.value.loading && !vm.ui.value.restoringSession && vm.chat.value.messages.map { it.text } == listOf(words)
                    }
                    compose.runOnIdle { assertEquals(listOf(fixture.scope, owner), attempts) }
                }
            }
        } finally {
            other.client.closeNative()
            runBlocking {
                app.cache.delete(owner, "selected-session")
                app.cache.delete(selection, "session")
            }
        }
    }

    /**
     * Waits until the open of the saved chat has finished (nothing selecting, Hermes asked about it) and then a little longer, so a late write would show too;
     * returns the distinct states the chat went through (status, rows, app-wide error), the evidence for "what it ends on".
     */
    private fun settle(vm: BeaconViewModel, fixture: NativeExperienceFixture): List<String> {
        val seen = ArrayList<String>()
        val began = android.os.SystemClock.elapsedRealtime()
        var quietSince = 0L
        var last = ""
        while (android.os.SystemClock.elapsedRealtime() - began < 45_000) {
            val now = android.os.SystemClock.elapsedRealtime()
            val state = describe(vm, fixture)
            if (state != last) { last = state; seen += "+${now - began}ms $state"; quietSince = now }
            if (vm.ui.value.connected && !selecting(vm) && now - quietSince > 4_000) break
            Thread.sleep(100)
        }
        // What Hermes was asked while the phone opened the saved chat (REST paths and socket methods), and what it refused: the open's own read is among them or it never went out.
        seen += "asked: " + fixture.requests.map { it.string("method") + " " + it.string("path") + it.optJSONObject("params")?.optString("session_id").orEmpty().let { id -> if (id.isBlank()) "" else " [$id]" } }.filterNot { it.startsWith("POST /auth/native") }
        seen += "refused: " + fixture.rejectedRequests.map { "${it.string("method")} ${it.string("path")} ${it.optInt("status")}" }
        seen += probeRead(vm)
        seen.forEach { println("COLD_STALE $it") }
        return seen
    }

    /** What Hermes (the fixture, which no longer holds the chat) answers to the read the open makes: the exception the open's catch sees. */
    private fun probeRead(vm: BeaconViewModel): String {
        val client = vm.client?.detached() ?: return "no client"
        val failure = try { runBlocking { client.get("/api/session", mapOf("session_id" to GONE)) }; null } catch (e: Throwable) { e } finally { client.closeNative() }
        val api = failure as? dev.hermes.android.data.ApiFailure
        return "the read of the deleted chat answers: ${failure?.javaClass?.simpleName ?: "no failure"} " + if (api != null) "status=${api.status} detail='${api.detail}' plugin=${api.plugin}" else "message='${failure?.message}'"
    }

    private fun capture(name: String) {
        compose.waitForIdle()
        val bitmap = InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot() ?: return
        val directory = File(app.filesDir, "trace-cold-121").apply { mkdirs() }
        File(directory, "$name.png").outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
        bitmap.recycle()
    }

    /** What the person sees first, before Hermes has answered: the saved copy, one chat, its own rows. Recorded, so the later tests read against it. */
    @Test(timeout = 120_000) fun theSavedCopyDrawsFirstUnderTheDeletedChatsOwnId() = withColdPhone(setupDone = true) { vm, fixture ->
        startUp(vm, fixture, wizard = false)
        val seen = settle(vm, fixture)
        capture("plain-cold-start")
        val first = seen.first { it.contains("rows=2") }
        assertTrue("The saved rows draw under the saved chat's own id: $first", first.contains("chat='$GONE'"))
        assertTrue("Only the saved chat's own rows: ${vm.chat.value.messages.map { it.text }}", vm.chat.value.messages.all { it.text == STALE_ONE || it.text == STALE_TWO })
        assertTrue("A saved copy with no title is a 'New conversation' (the header's 'New chat'), not another chat's title: ${vm.chat.value.title}", vm.chat.value.title in setOf("New conversation", ""))
    }

    /** Row 503: Beacon starts with the chat he had open. The saved list knows its title, so the heading never says New chat over it. */
    @Test(timeout = 120_000) fun theChatOpenAtTheStartHasItsTitleFromTheSavedList() = withColdPhone(setupDone = true) { vm, fixture ->
        val row = JSONObject().put("session_id", GONE).put("profile", fixture.scope.profile).put("title", "Synthetic morning notes")
        runBlocking { app.cache.write(fixture.scope, "conversation-index", JSONObject().put("sessions", JSONArray().put(row)).toString()) }
        val titles = java.util.concurrent.CopyOnWriteArrayList<String>()
        val watch = CoroutineScope(Dispatchers.Main.immediate).launch {
            vm.chat.collect { if (it.sessionId == GONE && it.status == "Saved copy · reconnecting") titles += it.title }
        }
        try { startUp(vm, fixture, wizard = false) } finally { watch.cancel() }
        assertEquals("the heading before the chat is read", setOf("Synthetic morning notes"), titles.toSet())
    }

    @Test(timeout = 120_000) fun aColdDeletedChatClearsOnHistoryConfirmationBeforeLocalCleanup() = withColdPhone(setupDone = true) { vm, fixture ->
        val pointer = "session:${fixture.scope.key}"
        val saved = BeaconViewModel::class.java.getDeclaredField("saved").apply { isAccessible = true }.get(vm) as SavedStateHandle
        val cacheLock = app.cache.javaClass.getDeclaredField("lock").apply { isAccessible = true }.get(app.cache) as kotlinx.coroutines.sync.Mutex
        compose.runOnIdle {
            // perf-h: the open's own read leaves at the tap, before the saved-read gate, so hold every read of it from the start.
            fixture.holdEveryHistoryFor = GONE
        }
        var locked = false
        try {
            startUp(vm, fixture, wizard = false)
            compose.waitUntil(5_000) { fixture.historyReadHeld.count == 0L }
            // perf-h: the read left at the tap; wait until the open's local chain has painted and cleared its saved-copy line, the point just before it awaits that read.
            compose.waitUntil(10_000) {
                vm.chat.value.sessionId == GONE && vm.chat.value.projectionReady && vm.chat.value.status.isEmpty() &&
                    compose.runOnUiThread { saved.get<String>(pointer) } == GONE
            }
            assertEquals(GONE, vm.chat.value.sessionId)
            assertEquals(listOf(STALE_ONE, STALE_TWO), vm.chat.value.messages.map { it.text })
            assertEquals(GONE, compose.runOnUiThread { saved.get<String>(pointer) })
            @Suppress("UNCHECKED_CAST")
            val archive = any(vm, "archivedHere") as MutableMap<String, Pair<Scope, JSONObject>>
            val key = fixture.scope.session(GONE).key
            compose.runOnIdle { archive[key] = fixture.scope to json("session_id" to GONE, "archived" to true) }
            runBlocking { kotlinx.coroutines.withTimeout(5_000) { cacheLock.lock() } }
            locked = true
            val releasedAt = android.os.SystemClock.elapsedRealtime()
            fixture.releaseHeldHistory.countDown()
            // The rows go on Hermes' answer. The selection goes last, after what keeps his unsent words has reached the phone.
            compose.waitUntil(5_000) { vm.chat.value.messages.isEmpty() }
            assertFalse("the deleted chat must not come back under Archived", compose.runOnUiThread { key in archive })
            val confirmedAfterMs = android.os.SystemClock.elapsedRealtime() - releasedAt
            println("COLD_DELETION_CONFIRMED afterReleaseMs=$confirmedAfterMs rows=${vm.chat.value.messages.size} cacheHeld=true")
            assertFalse(vm.chat.value.status.startsWith("Saved copy"))
        } finally {
            fixture.releaseHeldHistory.countDown()
            if (locked) cacheLock.unlock()
        }
        compose.waitUntil(15_000) { vm.chat.value.sessionId != GONE }
        assertNotEquals("the next start does not open it", GONE, compose.runOnUiThread { saved.get<String>(pointer) })
    }

    /** Hermes answered that the chat is gone and the app is connected: the line under the chat must not still say it is a saved copy to be updated. */
    @Test(timeout = 120_000) fun connectedWithTheOpenedChatGoneTheStatusIsNotASavedCopyAfterAPlainColdStart() = withColdPhone(setupDone = true) { vm, fixture ->
        startUp(vm, fixture, wizard = false)
        val seen = settle(vm, fixture)
        capture("plain-cold-start-settled")
        assertTrue("Connected, and Hermes was asked about the chat: ${describe(vm, fixture)}", vm.ui.value.connected && fixture.requests.any { it.toString().contains(GONE) })
        assertFalse("The status still reads as a saved copy while connected. Timeline: $seen", vm.chat.value.status.startsWith("Saved copy"))
    }

    /** The same in the visual tour's order (sign in inside the first-run wizard, then the wizard's last step opens Chat). */
    @Test(timeout = 120_000) fun connectedWithTheOpenedChatGoneTheStatusIsNotASavedCopyInTheTourOrder() = withColdPhone(setupDone = false) { vm, fixture ->
        startUp(vm, fixture, wizard = true)
        val seen = settle(vm, fixture)
        capture("tour-order-settled")
        assertTrue("Connected, and Hermes was asked about the chat: ${describe(vm, fixture)}", vm.ui.value.connected && fixture.requests.any { it.toString().contains(GONE) })
        assertFalse("The status still reads as a saved copy while connected. Timeline: $seen", vm.chat.value.status.startsWith("Saved copy"))
    }

    /**
     * The visual tour's first open: Hermes had been restarted seconds before and answers the read of the saved chat late. The app already reads Connected, so the line the offline
     * page drew for the saved copy ("Saved copy · reconnect to update", ChatScreen.transcriptStatusShown hides it only while not connected) is on screen with nothing left to reconnect.
     */
    @Test(timeout = 120_000) fun connectedWhileHermesIsSlowToAnswerTheSavedCopyLineIsNotOnScreen() = withColdPhone(setupDone = true, sessionReadDelayMs = 6_000) { vm, fixture ->
        val (watcher, trail) = trace(vm, fixture)
        startUp(vm, fixture, wizard = false)
        // The tour's own wait before a capture.
        Thread.sleep(2_500)
        compose.waitForIdle()
        capture("slow-hermes-connected")
        val line = compose.onAllNodesWithText("Saved copy · reconnect to update", useUnmergedTree = true).fetchSemanticsNodes().size
        assertTrue("Connected and the open of the saved chat is still waiting for Hermes: ${describe(vm, fixture)}\n${trail()}", vm.ui.value.connected && selecting(vm))
        watcher.interrupt()
        assertEquals("'Saved copy · reconnect to update' is drawn while the app is connected: ${describe(vm, fixture)}", 0, line)
    }

    /**
     * hard-d round 2 (H4 + H6-B): a failed attempt, and the retry after it, must keep the sheet the person has open and the chat the screen shows.
     * While Hermes is out of reach `checkHermesReach` runs this very attempt again every few seconds, which is the window the fresh case's Reasoning
     * step races (1 red in its 9 valid runs): the attempt's `clearDetails()` closed the sheet, dropped its records, and nothing opened it again. Forced
     * here in order — the chat on screen, the sheet open over it, one attempt that fails, then the retry with Hermes back.
     */
    @Test(timeout = 120_000) fun aRetryKeepsTheOpenPickerAndTheChatItShows() = withColdPhone(setupDone = true) { vm, fixture ->
        startUp(vm, fixture, wizard = false)
        // The start opens the gone chat first and Hermes' 404 ends that open: a selection this case made in that window was overridden by the start's
        // own recovery (one class-order run at 20 s), so the case waits for the start to settle before it chooses the chat it holds the sheet over.
        settle(vm, fixture)
        compose.runOnIdle { vm.openById("chat-a") }
        compose.waitUntil(30_000) { vm.chat.value.sessionId == "chat-a" && !selecting(vm) }
        compose.runOnIdle { vm.openCatalog("Reasoning") }
        compose.waitUntil(10_000) { vm.catalog.value == "Reasoning" }
        fixture.refuseConnection = true
        val readyBefore = vm.ui.value.initialChatReady
        val createsBefore = fixture.requests.count { it.string("method") == "session.create" }
        try {
            val failed = compose.runOnIdle { vm.connect(fixture.scope.origin) }
            runBlocking { withTimeout(30_000) { failed.join() } }
            assertEquals("a failed attempt keeps the sheet the person has open: ${describe(vm, fixture)}", "Reasoning", vm.catalog.value)
            assertEquals("and the chat it belongs to on screen: ${describe(vm, fixture)}", "chat-a", vm.chat.value.sessionId)
            assertEquals("and prepares no chat it did not before: ${describe(vm, fixture)}", readyBefore, vm.ui.value.initialChatReady)
            assertEquals("and sends no chat it did not before: ${describe(vm, fixture)}", createsBefore, fixture.requests.count { it.string("method") == "session.create" })
        } finally {
            fixture.refuseConnection = false
        }
        val mark = fixture.requests.size
        val retry = compose.runOnIdle { vm.connect(fixture.scope.origin) }
        runBlocking { withTimeout(30_000) { retry.join() } }
        assertEquals("the retry keeps the sheet: ${describe(vm, fixture)}", "Reasoning", vm.catalog.value)
        assertEquals("and the chat on screen: ${describe(vm, fixture)}", "chat-a", vm.chat.value.sessionId)
        assertTrue("the sheet is still drawn", compose.onAllNodes(androidx.compose.ui.test.hasTestTag("catalog-sheet")).fetchSemanticsNodes().isNotEmpty())
        assertTrue("and it draws its own answer, not a skeleton: ${vm.data.value.keys}", vm.data.value["picker:reasoning"] != null)
        assertTrue("it asked again now the client is back: ${fixture.requests.drop(mark).map { "${it.string("method")} ${it.string("path")}" }}",
            fixture.requests.drop(mark).any { "reasoning" in it.toString() })
        assertEquals("and the retry prepared no chat either: ${describe(vm, fixture)}", readyBefore, vm.ui.value.initialChatReady)
        assertEquals("and sent none: ${describe(vm, fixture)}", createsBefore, fixture.requests.count { it.string("method") == "session.create" })
    }

    /**
     * A leftover "where the chats were" record from the assistant tab (S3ComposerUiTest branch 3 writes the same one) makes `connect()` run `returnFromAssistant()` instead of
     * opening the saved chat (BeaconViewModel.kt:3227). With no session in the record and a chat already restored, nothing selects that chat (:3962-3973: prepareInitialChatIfNone
     * needs no open chat), so the restore's own line is the last word: connected, a saved copy under it, and no request for the chat ever sent.
     */
    @Test(timeout = 120_000) fun aLeftoverAssistantReturnDoesNotLeaveTheSavedCopyLineOnAConnectedApp() = withColdPhone(setupDone = true, assistantReturn = JSONObject().put("profile", "default").put("session", "").toString()) { vm, fixture ->
        startUp(vm, fixture, wizard = false)
        val seen = settle(vm, fixture)
        capture("assistant-return-leftover")
        val line = compose.onAllNodesWithText("Saved copy · reconnect to update", useUnmergedTree = true).fetchSemanticsNodes().size
        val asked = fixture.requests.any { it.string("path") == "/api/sessions/$GONE" }
        println("COLD_STALE assistant-return asked=$asked line=$line ${describe(vm, fixture)}")
        assertTrue("Connected: ${describe(vm, fixture)}", vm.ui.value.connected)
        assertFalse("The chat on screen was never asked about (no read of $GONE) and still reads as a saved copy while connected. Timeline: $seen", !asked && vm.chat.value.status.startsWith("Saved copy"))
        assertEquals("'Saved copy · reconnect to update' is drawn while the app is connected. Timeline: $seen", 0, line)
    }

    /**
     * The saved selection is what brings the gone chat back: Hermes' answer (404) must end it, so the next cold start opens something Hermes has, not the same gone chat again.
     * (Today only a phone-made empty chat that Hermes lost clears it: recoverMissingInitialShell; a chat with saved rows keeps it for good.)
     */
    @Test(timeout = 120_000) fun aChatHermesAnsweredIsGoneIsNotTheSavedSelectionForTheNextColdStart() = withColdPhone(setupDone = true) { vm, fixture ->
        startUp(vm, fixture, wizard = false)
        val seen = settle(vm, fixture)
        assertTrue("Hermes was asked about the chat and refused it: ${fixture.rejectedRequests.map { "${it.string("path")} ${it.optInt("status")}" }}", fixture.rejectedRequests.any { it.string("path") == "/api/sessions/$GONE" && it.optInt("status") == 404 })
        val kept = runBlocking { app.cache.read(fixture.scope, "selected-session") }
        assertNotEquals("The next cold start opens the gone chat again (selected-session still names it). Timeline: $seen", GONE, kept)
    }

    /** The reopen at start-up is not something the person asked for: a chat gone from Hermes must not put an app-wide error row on every page (Server address, Devices). */
    @Test(timeout = 120_000) fun theStartUpReopenOfAGoneChatRaisesNoAppWideError() = withColdPhone(setupDone = true) { vm, fixture ->
        startUp(vm, fixture, wizard = false)
        val seen = settle(vm, fixture)
        assertEquals("No app-wide error after a start nobody asked anything of. Timeline: $seen", "", vm.ui.value.error)
    }

    /** What the tour does next: the person opens Reasoning (a read for the open chat's id). A chat Hermes lacks must not leave "Couldn't load reasoning" and an app-wide error. */
    @Test(timeout = 120_000) fun askingForTheReasoningOfAGoneChatLeavesNoAppWideError() = withColdPhone(setupDone = true) { vm, fixture ->
        startUp(vm, fixture, wizard = false)
        settle(vm, fixture)
        // context-129 part 4 (P2-10): the gone chat left this phone at start-up, so Reasoning has no chat of it to read: asking never reaches Hermes for it
        // and raises no error; the Connection page still draws no error under Server address (CHATFIX-121 follow-up 1).
        assertTrue("The gone chat left: ${describe(vm, fixture)}", vm.chat.value.sessionId != GONE)
        val mark = fixture.requests.size
        compose.runOnIdle { vm.openCatalog("Reasoning") }
        Thread.sleep(1_500); compose.waitForIdle()
        capture("reasoning-of-a-gone-chat")
        println("COLD_STALE reasoning=${vm.data.value["picker:reasoning"]?.optString("_error")} appError='${vm.ui.value.error}' requests=${fixture.requests.filter { it.toString().contains(GONE) }.map { "${it.string("method")} ${it.string("path")}" }}")
        assertTrue("Nothing asked about the gone chat", fixture.requests.drop(mark).none { it.toString().contains(GONE) })
        assertEquals("No app-wide error", "", vm.ui.value.error)
        compose.runOnIdle { vm.tab("More"); vm.more("Connection") }
        compose.waitUntil(10_000) { compose.onAllNodes(androidx.compose.ui.test.hasTestTag("connection-server-row")).fetchSemanticsNodes().isNotEmpty() }
        assertEquals("No error under Server address for a chat setting: appError='${vm.ui.value.error}'", 0, compose.onAllNodes(androidx.compose.ui.test.hasTestTag("connection-error")).fetchSemanticsNodes().size)
    }

    /** Fix 2's other side: a gone chat that holds the owner's unsent words stays the saved selection, on screen with its line, so the words are never lost. */
    private fun aGoneChatHoldingTheOwnersWordsStaysTheSavedSelection(draft: Draft) = withColdPhone(setupDone = true, goneDraft = draft) { vm, fixture ->
        startUp(vm, fixture, wizard = false)
        val seen = settle(vm, fixture)
        assertTrue("Hermes was asked about the chat and refused it", fixture.rejectedRequests.any { it.string("path") == "/api/sessions/$GONE" && it.optInt("status") == 404 })
        assertEquals("The chat stays on screen with its line. Timeline: $seen", "Chat unavailable · draft kept", vm.chat.value.status)
        assertEquals("It stays the saved selection. Timeline: $seen", GONE, runBlocking { app.cache.read(fixture.scope, "selected-session") })
    }

    @Test(timeout = 120_000) fun sendOnAColdDeletedChatKeepsItsOwnNotSentRows() {
        val waiting = QueuedMessage("Waiting at the cold start")
        withColdPhone(setupDone = true, goneDraft = Draft(queued = listOf(waiting))) { vm, fixture ->
            startUp(vm, fixture, wizard = false)
            runBlocking { withTimeout(15_000) { vm.awaitSelection() } }
            compose.waitUntil(10_000) { vm.chat.value.status == "Chat unavailable · draft kept" }
            assertEquals(GONE, vm.chat.value.sessionId)
            assertTrue(vm.chat.value.messages.isEmpty())
            compose.onNodeWithTag("queue-retry:${waiting.id}").assertIsDisplayed()
            val words = "New words from the cold chat"
            compose.onNodeWithTag("message-input").performTextReplacement(words)
            compose.onNodeWithTag("message-send").assertIsEnabled().performClick()
            compose.waitUntil(10_000) { vm.ui.value.showSessions && vm.chat.value.queued.size == 2 }
            val rows = runBlocking { Draft.decodeStored(checkNotNull(app.cache.read(fixture.scope.session(GONE), "draft"))).queued }
            assertEquals(waiting.id, rows.first().id)
            assertEquals(listOf(waiting.text, words), rows.map { it.text })
            assertTrue(rows.all { it.notSent() && it.outcome == CHAT_GONE_OUTCOME })
            assertTrue(fixture.requests.none { it.string("method") == "prompt.submit" })
        }
    }

    @Test(timeout = 120_000) fun aDeletedHistoryRowIsReachableAfterLeavingAndRestarting() {
        val waiting = QueuedMessage("Keep the original words after restarting")
        withColdPhone(setupDone = true, goneDraft = Draft(queued = listOf(waiting))) { vm, fixture ->
            startUp(vm, fixture, wizard = false)
            compose.waitUntil(10_000) { vm.chat.value.confirmedDeleted && vm.ui.value.localDeletedChats.isNotEmpty() }
            val owner = fixture.scope
            val deleted = owner.session(GONE)
            assertNull(runBlocking { app.cache.read(deleted, "session") })
            val checkpoint = checkNotNull(runBlocking { app.cache.read(owner, DELETED_HISTORY_KIND) })
            assertFalse(checkpoint.contains(STALE_ONE) || checkpoint.contains(STALE_TWO) || checkpoint.contains(waiting.text))
            fun openHistoryWith(model: BeaconViewModel, id: String) {
                // Restoring the session id can finish before the restarted toolbar exposes its merged navigation button.
                compose.waitUntil(10_000) {
                    model.ui.value.showSessions ||
                        compose.onAllNodes(androidx.compose.ui.test.hasTestTag("navigation-toggle")).fetchSemanticsNodes().size == 1
                }
                if (!model.ui.value.showSessions) compose.onNodeWithTag("navigation-toggle").assertIsDisplayed().performClick()
                compose.onNodeWithTag("history-row:$id").performClick()
                runBlocking { withTimeout(10_000) { model.awaitSelection() } }
            }
            openHistoryWith(vm, "chat-a")
            openHistoryWith(vm, GONE)
            compose.onNodeWithTag("queue-retry:${waiting.id}").assertIsDisplayed()
            openHistoryWith(vm, "chat-a")
            val afterProof = fixture.requests.size
            compose.runOnUiThread { vm.client?.closeNative(); clear() }
            runBlocking { app.preferences.edit { it[stringPreferencesKey("origin")] = "" } }
            val restarted = ViewModelStore()
            try {
                val next = compose.runOnUiThread {
                    ViewModelProvider(restarted, viewModelFactory { initializer { BeaconViewModel(app, SavedStateHandle()) } })[BeaconViewModel::class.java]
                }
                compose.waitUntil(10_000) { !next.ui.value.restoringSession }
                compose.runOnIdle {
                    next.profileSwitchClientFactoryForTest = { auth -> fixture.freshClientFor(auth, app.auth) }
                    flow<AppState>(next, "_ui").value = next.ui.value.copy(setupWizard = false, setupComplete = true, tab = "Chat")
                    restartedModel.value = next
                }
                startUp(next, fixture, wizard = false)
                compose.waitUntil(10_000) { next.chat.value.sessionId == "chat-a" && next.ui.value.localDeletedChats.isNotEmpty() }
                openHistoryWith(next, GONE)
                assertEquals("Chat unavailable · draft kept", next.chat.value.status)
                assertTrue(next.chat.value.messages.isEmpty())
                assertEquals(waiting.text, next.chat.value.queued.single().text)
                compose.onNodeWithTag("queue-retry:${waiting.id}").assertIsDisplayed()
                val oldReads = fixture.requests.drop(afterProof).filter {
                    it.string("path") == "/api/sessions/$GONE" || it.optJSONObject("params")?.string("session_id") == GONE
                }.map { "${it.string("method")} ${it.string("path")}" }
                assertEquals("A known-deleted History entry opens locally", emptyList<String>(), oldReads)
                compose.onNodeWithTag("queue-remove:${waiting.id}").performClick()
                compose.waitUntil(10_000) { next.ui.value.localDeletedChats.isEmpty() }
                runBlocking { withTimeout(10_000) { compose.runOnIdle { next.refreshSessions() }.join() } }
                assertNull(runBlocking { app.cache.read(owner, DELETED_HISTORY_KIND) })
                compose.runOnIdle { next.toggleSessions(true) }
                compose.onNodeWithTag("history-row:$GONE").assertDoesNotExist()
            } finally {
                compose.runOnUiThread { restartedModel.value = null; restarted.clear() }
            }
        }
    }

    /**
     * drawer-fresh (11 Dec 2026): a chat that got a reply while the app was away is on top the moment the app is back after a cold start, and in
     * History. Keep connected saved the chat list for that reply; the return paints it, and neither the start-up list read nor History's own open
     * may paint History's older saved copy over it while Hermes' answer for a long history is on its way. Synthetic ids only.
     */
    @Test(timeout = 180_000) fun aChatAnsweredWhileAwayStaysOnTopThroughAColdStart() = withColdPhone(setupDone = true, copy = SavedCopy.None) { vm, fixture ->
        startUp(vm, fixture, wizard = false)
        val owner = fixture.scope
        fun top(model: BeaconViewModel) = model.ui.value.sessions.firstOrNull()?.let(::sessionRowId)
        // History was read before, so its saved copy holds the list as it was then.
        runBlocking { withTimeout(30_000) { compose.runOnIdle { vm.refreshSessions() }.join() } }
        runBlocking { vm.screens.flush(owner) }
        // While the app is away a chat gets a reply, and Keep connected saves the chat list for that event as its refreshChatList does.
        val answered = "cold-answered"
        fixture.addListedChat(answered, "Synthetic chat answered while away", System.currentTimeMillis() / 1000.0 + 60)
        val listed = runBlocking(Dispatchers.IO) {
            requireNotNull(vm.client).get("/api/sessions", mapOf("profile" to owner.profile, "include_archived" to "0", "order" to "recent")).rows("sessions")
        }
        assertEquals("Hermes lists the answered chat first", answered, listed.firstOrNull()?.let(::sessionRowId))
        runBlocking { app.cache.write(owner, "conversation-index", JSONObject().put("sessions", JSONArray(listed.map { it.put("profile", owner.profile) })).toString()) }
        compose.runOnUiThread { vm.client?.closeNative(); clear() }
        runBlocking { app.preferences.edit { it[stringPreferencesKey("origin")] = "" } }
        // The return's list read is slow, as a long history on the demo link is.
        fixture.sessionListDelayMs = 6_000
        val restarted = ViewModelStore()
        try {
            val next = compose.runOnUiThread {
                ViewModelProvider(restarted, viewModelFactory { initializer { BeaconViewModel(app, SavedStateHandle()) } })[BeaconViewModel::class.java]
            }
            compose.waitUntil(10_000) { !next.ui.value.restoringSession }
            compose.runOnIdle {
                next.profileSwitchClientFactoryForTest = { auth -> fixture.freshClientFor(auth, app.auth) }
                flow<AppState>(next, "_ui").value = next.ui.value.copy(setupWizard = false, setupComplete = true, tab = "Chat")
                restartedModel.value = next
            }
            val waiting = fixture.sessionListsWaiting.get()
            compose.runOnIdle { next.connect(owner.origin) }
            compose.waitUntil(30_000) { next.ui.value.authenticated && fixture.sessionListsWaiting.get() > waiting }
            compose.waitForIdle()
            assertEquals("The chat list keeps the reply saved while away as the start-up read goes out", answered, top(next))
            compose.runOnIdle { next.toggleSessions(true); next.refreshSessions() }
            compose.waitForIdle()
            assertEquals("History opens with it on top", answered, top(next))
            compose.waitUntil(30_000) { !next.ui.value.historyLoading }
            assertEquals("Hermes' own answer keeps it there", answered, top(next))
        } finally {
            fixture.sessionListDelayMs = 0
            compose.runOnUiThread { restartedModel.value = null; restarted.clear() }
        }
    }

    /**
     * context-129 part 4 (P2-10): a chat Hermes answered is gone, holding none of the owner's words, leaves this phone at start-up: the list comes back,
     * its saved copy goes (so no later start draws it again) and no app-wide error shows. It replaces REVIEW-FIXCHAT-121 P2's "words typed into the gone
     * chat", since the gone chat no longer stays open to type into.
     */
    @Test(timeout = 120_000) fun aGoneChatWithNoWordsLeavesForTheListAndItsSavedCopyGoes() = withColdPhone(setupDone = true) { vm, fixture ->
        startUp(vm, fixture, wizard = false)
        val seen = settle(vm, fixture)
        val saved = runBlocking { app.cache.read(fixture.scope.session(GONE), "session") }
        println("COLD_STALE gone-leaves chat=${vm.chat.value.sessionId} list=${vm.ui.value.showSessions} saved=${saved != null} error='${vm.ui.value.error}'")
        assertTrue("Hermes was asked about the chat and refused it", fixture.rejectedRequests.any { it.string("path") == "/api/sessions/$GONE" && it.optInt("status") == 404 })
        assertTrue("The gone chat left the screen. Timeline: $seen", vm.chat.value.sessionId != GONE)
        assertTrue("The list came back. Timeline: $seen", vm.ui.value.showSessions)
        assertEquals("He tapped nothing, so no line speaks of it. Timeline: $seen", "", vm.ui.value.notice)
        assertNull("Its saved copy is gone. Timeline: $seen", saved)
        assertEquals("No app-wide error. Timeline: $seen", "", vm.ui.value.error)
    }

    /**
     * REVIEW-DELTA8-129 S5 (Root msg_8dca6cfb5ef2, shape A): P2-10's exit is for every chat Hermes says is gone with nothing unsent in it, whatever this phone
     * still holds of it: a saved copy it cannot read, or none at all (a remembered id). It leaves for the list and stops being the saved selection; it never
     * stays on screen as a chat the next start will not open.
     */
    @Test(timeout = 120_000) fun aGoneChatWhoseSavedCopyCannotBeReadLeavesForTheList() = withColdPhone(setupDone = true, copy = SavedCopy.Unreadable) { vm, fixture ->
        startUp(vm, fixture, wizard = false)
        assertLeftForTheList(vm, fixture, settle(vm, fixture))
    }

    @Test(timeout = 120_000) fun aRememberedIdHermesSaysIsGoneLeavesForTheList() = withColdPhone(setupDone = true, copy = SavedCopy.None) { vm, fixture ->
        startUp(vm, fixture, wizard = false)
        assertLeftForTheList(vm, fixture, settle(vm, fixture))
    }

    /**
     * An account new to this phone: its first link lands while Hermes still looks for the chat that is opened. "This chat is gone" is about the chat, so
     * the chat takes the same exit as on a phone linked before. It stood there as if open, without a line, and a share landed in it.
     */
    private fun theFirstLinkLandsBeforeTheAnswer(words: Draft? = null, check: (BeaconViewModel, NativeExperienceFixture, List<String>) -> Unit) = withColdPhone(
        setupDone = true, sessionReadDelayMs = 6_000, goneDraft = words, copy = SavedCopy.None, account = "first-link-${java.util.UUID.randomUUID()}"
    ) { vm, fixture ->
        fixture.holdNextBootstrap.set(true)
        startUp(vm, fixture, wizard = false)
        compose.waitUntil(15_000) { fixture.bootstrapHeld.count == 0L && selecting(vm) && vm.chat.value.sessionId == GONE }
        assertNull("The phone is not linked yet", NativePairing.capture(fixture.scope).deviceId)
        fixture.releaseBootstrap.countDown()
        compose.waitUntil(15_000) { NativePairing.capture(fixture.scope).deviceId != null }
        assertTrue("Hermes still looks for the chat", selecting(vm) && fixture.rejectedRequests.none { it.string("path") == "/api/sessions/$GONE" })
        check(vm, fixture, settle(vm, fixture))
    }

    @Test(timeout = 120_000) fun aGoneChatLeavesThoughThePhonesFirstLinkLandsBeforeTheAnswer() = theFirstLinkLandsBeforeTheAnswer(check = ::assertLeftForTheList)

    @Test(timeout = 120_000) fun aGoneChatWithADraftSaysSoThoughThePhonesFirstLinkLandsBeforeTheAnswer() =
        theFirstLinkLandsBeforeTheAnswer(Draft("Synthetic unsent words")) { vm, fixture, seen ->
            assertTrue("Hermes was asked about the chat and refused it. Timeline: $seen", fixture.rejectedRequests.any { it.string("path") == "/api/sessions/$GONE" && it.optInt("status") == 404 })
            assertEquals("The chat stays with its words. Timeline: $seen", GONE to "Synthetic unsent words", vm.chat.value.sessionId to vm.composer.value.text)
            assertEquals("It says that it is gone. Timeline: $seen", "Chat unavailable · draft kept", vm.chat.value.status)
        }

    /**
     * REVIEW-DELTA8-129 S5 (Root msg_8dca6cfb5ef2, shape A, cases 4 and 5): sign-in's own open of a gone chat while setup shows keeps S3 (the chat stays with
     * its line and stays the saved selection, and no chat is created); the next start is an ordinary one, so the chat it still names takes P2-10's exit.
     */
    @Test(timeout = 240_000) fun aGoneChatSignInKeptLeavesForTheListOnTheNextStart() = withColdPhone(setupDone = false, copy = SavedCopy.None) { vm, fixture ->
        startUp(vm, fixture, wizard = false)
        // Finishing setup navigates and can supersede the read. Let sign-in's own read finish first.
        compose.waitUntil(15_000) {
            !selecting(vm) && fixture.rejectedRequests.any { it.string("path") == "/api/sessions/$GONE" && it.optInt("status") == 404 }
        }
        compose.runOnIdle { vm.finishSetupWizard(keepConnected = false) }
        val seen = settle(vm, fixture)
        assertEquals("Sign-in's own open keeps the gone chat on screen. Timeline: $seen", GONE, vm.chat.value.sessionId)
        fixUxShot("fixux3b-gone-without-draft")
        assertEquals("With its line. Timeline: $seen", "Chat unavailable", vm.chat.value.status)
        assertEquals("It stays the saved selection, as the screen shows it. Timeline: $seen", GONE, runBlocking { app.cache.read(fixture.scope, "selected-session") })
        assertEquals("No chat was made at sign-in. Timeline: $seen", 0, fixture.requests.count { it.string("method") == "session.create" })
        // The next start: a new view model on this phone, its setup over.
        compose.runOnUiThread { vm.client?.closeNative(); clear() }
        // As for the first model, connect only after the synthetic client factory is installed.
        runBlocking { app.preferences.edit { it[stringPreferencesKey("origin")] = "" } }
        val restarted = ViewModelStore()
        lateinit var next: BeaconViewModel
        try {
            compose.runOnUiThread { next = ViewModelProvider(restarted, viewModelFactory { initializer { BeaconViewModel(app, SavedStateHandle()) } })[BeaconViewModel::class.java] }
            compose.waitUntil(10_000) { !next.ui.value.restoringSession }
            compose.runOnIdle {
                next.profileSwitchClientFactoryForTest = { auth -> fixture.freshClientFor(auth, app.auth) }
                flow<AppState>(next, "_ui").value = next.ui.value.copy(setupWizard = false, setupComplete = true, tab = "Chat")
            }
            val mark = fixture.rejectedRequests.size
            startUp(next, fixture, wizard = false)
            val after = settle(next, fixture)
            assertTrue("The next start asked Hermes about it again. Timeline: $after", fixture.rejectedRequests.drop(mark).any { it.string("path") == "/api/sessions/$GONE" && it.optInt("status") == 404 })
            assertLeftForTheList(next, fixture, after)
        } finally { compose.runOnUiThread { restarted.clear() } }
    }

    private fun assertLeftForTheList(vm: BeaconViewModel, fixture: NativeExperienceFixture, seen: List<String>) {
        assertTrue("Hermes was asked about the chat and refused it. Timeline: $seen", fixture.rejectedRequests.any { it.string("path") == "/api/sessions/$GONE" && it.optInt("status") == 404 })
        assertTrue("The gone chat left the screen. Timeline: $seen", vm.chat.value.sessionId != GONE)
        assertTrue("The list came back. Timeline: $seen", vm.ui.value.showSessions)
        assertNotEquals("It is not the saved selection. Timeline: $seen", GONE, runBlocking { app.cache.read(fixture.scope, "selected-session") })
        assertEquals("No app-wide error. Timeline: $seen", "", vm.ui.value.error)
    }

    @Test(timeout = 120_000) fun aGoneChatWithADraftStaysTheSavedSelection() =aGoneChatHoldingTheOwnersWordsStaysTheSavedSelection(Draft("Synthetic unsent words"))

    @Test(timeout = 120_000) fun aGoneChatWithAWaitingMessageStaysTheSavedSelection() = aGoneChatHoldingTheOwnersWordsStaysTheSavedSelection(Draft(queued = listOf(QueuedMessage("Synthetic waiting words"))))

    @Test(timeout = 120_000) fun aGoneChatWithAnUnresolvedReceiptStaysTheSavedSelection() =
        aGoneChatHoldingTheOwnersWordsStaysTheSavedSelection(Draft(queued = listOf(QueuedMessage("Synthetic unresolved words", state = "unknown"))))

    @Test(timeout = 120_000) fun aDeliveredReceiptWaitingForItsUserRowDoesNotKeepAGoneChat() = withColdPhone(
        setupDone = true, goneDraft = Draft(queued = listOf(QueuedMessage("Synthetic delivered words", id = "finished-copy",
            state = "settled", outcome = "completed", submissionId = "finished-submission", admissionId = "finished-admission")))
    ) { vm, fixture ->
        val saved = runBlocking { app.cache.read(fixture.scope.session(GONE), "draft") }?.let(Draft::decode)
        assertTrue("The gone chat has a saved finished receipt and no paired user row",
            saved?.queued?.singleOrNull()?.let { it.admissionId == "finished-admission" && it.rowId.isBlank() } == true)
        startUp(vm, fixture, wizard = false)
        assertLeftForTheList(vm, fixture, settle(vm, fixture))
    }

    @Test(timeout = 120_000) fun theChatTabReopenOfAGoneChatTakesTheExitEvenDuringSetup() = withColdPhone(setupDone = false) { vm, fixture ->
        startUp(vm, fixture, wizard = false)
        settle(vm, fixture)
        assertEquals("Sign-in's open keeps the chat while setup shows", GONE, vm.chat.value.sessionId)
        val previous = fixture.rejectedRequests.size
        compose.runOnIdle {
            check(vm.ui.value.setupWizard)
            // Returning to Chat with no assistant-return chat explicitly reopens the current chat.
            BeaconViewModel::class.java.getDeclaredMethod("setAssistantReturn", JSONObject::class.java).apply { isAccessible = true }
                .invoke(vm, JSONObject().put("profile", fixture.scope.profile).put("session", ""))
            vm.tab("Chat")
        }
        compose.waitUntil(15_000) { fixture.rejectedRequests.drop(previous).any { it.string("path") == "/api/sessions/$GONE" && it.optInt("status") == 404 } }
        assertLeftForTheList(vm, fixture, settle(vm, fixture))
    }

    /**
     * Privacy: nothing of the gone chat's saved rows may show under another chat, and nothing of another chat under it. The person opens chat-a (which has its own saved copy
     * and its own Hermes rows) right after the cold start.
     */
    @Test(timeout = 120_000) fun openingAnotherChatAfterAColdStartOnAGoneOneShowsOnlyThatChatsRows() = withColdPhone(setupDone = true) { vm, fixture ->
        runBlocking {
            val copy = fixture.snapshot("chat-a").apply { remove("runtime_session_id"); put("profile", fixture.scope.profile); put("messages", JSONArray().put(json("role" to "user", "text" to OTHER_COPY, "row_id" to 10))) }
            app.cache.write(fixture.scope.session("chat-a"), "session", copy.toString())
        }
        startUp(vm, fixture, wizard = false)
        settle(vm, fixture)
        compose.runOnIdle { vm.openById("chat-a") }
        val seenRows = ArrayList<String>()
        compose.waitUntil(20_000) {
            val chat = vm.chat.value
            if (chat.sessionId == "chat-a") seenRows += "${chat.title}|${chat.messages.map { it.text }}|${chat.raw.string("session_id")}"
            chat.sessionId == "chat-a" && chat.projectionReady && chat.messages.any { it.text.startsWith("Compare the two plans") }
        }
        Thread.sleep(1_000)
        seenRows += "${vm.chat.value.title}|${vm.chat.value.messages.map { it.text }}|${vm.chat.value.raw.string("session_id")}"
        seenRows.forEach { println("COLD_STALE chat-a $it") }
        for (state in seenRows) {
            assertFalse("The deleted chat's rows under chat-a: $state", state.contains(STALE_ONE) || state.contains(STALE_TWO))
            assertFalse("chat-a's raw projection carries another chat's id: $state", state.substringAfterLast('|') == GONE)
        }
        assertEquals("chat-a opens under its own title. States: ${seenRows.distinct()}", "Travel planning", vm.chat.value.title)
    }

    /** Row 498: chat A is open and connected, and History lies over it. */
    private fun openHistoryOverChatA(vm: BeaconViewModel, fixture: NativeExperienceFixture, keepsTheEmptyChat: Boolean = false, wordsInIt: String = "") {
        startUp(vm, fixture, wizard = false)
        settle(vm, fixture)
        if (wordsInIt.isNotBlank()) compose.runOnIdle {
            assertTrue("the empty chat is open: ${describe(vm, fixture)}", vm.chat.value.sessionId.startsWith("new-"))
            vm.composer(TextFieldValue(wordsInIt))
        }
        // The start made an empty chat, which a plain New chat opens again. Unless [keepsTheEmptyChat] it is gone on Hermes, so New chat asks for a new one.
        if (!keepsTheEmptyChat) fixture.sessions.keys.filter { it.startsWith("new-") }.forEach(fixture::deleteOnHermes)
        compose.runOnIdle { vm.openById("chat-a") }
        compose.waitUntil(30_000) { vm.chat.value.sessionId == "chat-a" && vm.chat.value.projectionReady && !selecting(vm) }
        compose.runOnIdle { vm.toggleSessions(true) }
        compose.waitUntil(10_000) { compose.onAllNodes(androidx.compose.ui.test.hasTestTag("history-row:chat-b")).fetchSemanticsNodes().isNotEmpty() }
    }

    private fun tapChatB(vm: BeaconViewModel, fixture: NativeExperienceFixture) {
        compose.onNodeWithTag("history-row:chat-b").performClick()
        compose.runOnIdle { }
        assertTrue("the tap is on its way: ${describe(vm, fixture)}", selecting(vm))
        assertEquals("and chat A is still on screen: ${describe(vm, fixture)}", "chat-a", vm.chat.value.sessionId)
    }

    private fun theTappedChatOpensAndStays(vm: BeaconViewModel, fixture: NativeExperienceFixture, id: String = "chat-b", row: String = "Keep the literal", online: Boolean = true) {
        val seen = LinkedHashSet<String>()
        val opened = runCatching {
            compose.waitUntil(30_000) {
                val chat = vm.chat.value
                seen += "chat=${chat.sessionId} ready=${chat.projectionReady} connected=${vm.ui.value.connected} selecting=${selecting(vm)} drawer=${vm.ui.value.showSessions} error='${vm.ui.value.error}' notice='${vm.ui.value.notice}'"
                chat.sessionId == id && chat.projectionReady && chat.messages.any { it.text.startsWith(row) }
            }
        }.isSuccess
        assertTrue("the tapped chat opens: ${describe(vm, fixture)}. States: $seen", opened)
        compose.waitUntil(30_000) { vm.ui.value.connected == online && !vm.ui.value.loading && !selecting(vm) }
        Thread.sleep(3_000)
        assertEquals("and nothing pulls the owner back: ${describe(vm, fixture)}", id, vm.chat.value.sessionId)
    }

    /** After the tap he did something else: what he did stands, and chat B never comes over it. */
    private fun chatBNeverOpens(vm: BeaconViewModel, fixture: NativeExperienceFixture, settled: () -> Boolean) {
        val seen = LinkedHashSet<String>()
        compose.waitUntil(40_000) { seen += vm.chat.value.sessionId; settled() && !vm.ui.value.loading && !selecting(vm) }
        repeat(30) { seen += vm.chat.value.sessionId; Thread.sleep(100) }
        assertFalse("chat B stays closed: $seen, ${describe(vm, fixture)}", "chat-b" in seen)
    }

    /** Way 2: [tap] comes while a reconnect waits to put its new client in; [then] is what he does while the phone's storage still holds the tap. */
    private fun whileAReconnectEnds(vm: BeaconViewModel, fixture: NativeExperienceFixture, tap: () -> Unit = { tapChatB(vm, fixture) }, then: () -> Unit = {}) {
        val reached = CompletableDeferred<Unit>()
        val install = CompletableDeferred<Unit>()
        try {
            compose.runOnIdle {
                vm.beforeClientInstallForTest = { if (reached.complete(Unit)) install.await() }
                vm.connect(fixture.scope.origin)
            }
            runBlocking { withTimeout(20_000) { reached.await() } }
            whileTheStoreIsHeld {
                tap()
                install.complete(Unit)
                compose.waitUntil(10_000) { vm.client != null }
                assertEquals("chat A stands until the store answers: ${describe(vm, fixture)}", "chat-a", vm.chat.value.sessionId)
                then()
            }
        } finally {
            install.complete(Unit)
            compose.runOnIdle { vm.beforeClientInstallForTest = null }
        }
    }

    /**
     * Way 1: [then], a reconnect unless said otherwise, comes just after [tap]. Only the saving of the old chat's draft is held: connect() needs the
     * store itself before it raises its generation, so with the whole store held it would wait as well.
     */
    private fun justAfter(vm: BeaconViewModel, fixture: NativeExperienceFixture, tap: () -> Unit = { tapChatB(vm, fixture) }, then: () -> Unit = { vm.connect(fixture.scope.origin) },
        begun: ((before: Any?) -> Boolean) = { any(vm, "originGeneration") != it }) {
        val saving = any(vm, "draftWriteLock") as Mutex
        runBlocking { withTimeout(10_000) { saving.lock() } }
        try {
            tap()
            val before = any(vm, "originGeneration")
            compose.runOnIdle { then() }
            compose.waitUntil(10_000) { begun(before) }
            assertEquals("chat A stands until the draft is saved: ${describe(vm, fixture)}", "chat-a", vm.chat.value.sessionId)
        } finally { saving.unlock() }
    }

    private fun saveACopyOfChatB(fixture: NativeExperienceFixture) = runBlocking {
        app.cache.write(fixture.scope.session("chat-b"), "session", fixture.snapshot("chat-b").apply { remove("runtime_session_id"); put("profile", fixture.scope.profile) }.toString())
    }

    /** After [start] the phone's storage goes on one step at a time until [there]; the step after that waits until [block] is over. */
    private fun atTheStoreStep(start: () -> Unit, there: () -> Boolean, block: () -> Unit) {
        val releases = ArrayList<CompletableDeferred<Unit>>()
        fun holdNext(): CompletableDeferred<Unit> {
            val held = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>().also(releases::add)
            CoroutineScope(Dispatchers.IO).launch { app.cache.edit { held.complete(Unit); release.await() } }
            return held
        }
        fun await(held: CompletableDeferred<Unit>) = runBlocking { withTimeout(10_000) { held.await() } }
        try {
            await(holdNext())
            start()
            val end = android.os.SystemClock.elapsedRealtime() + 30_000
            while (!compose.runOnIdle(there)) {
                assertTrue("the step comes", android.os.SystemClock.elapsedRealtime() < end)
                // First come, first served: what Beacon asks of the store now goes before the next hold.
                Thread.sleep(150)
                val next = holdNext()
                Thread.sleep(50)
                releases[releases.lastIndex - 1].complete(Unit)
                await(next)
                Thread.sleep(150)
            }
            Thread.sleep(300)
            block()
        } finally { releases.forEach { it.complete(Unit) } }
    }

    /** The phone's storage cannot read [kind] of [scope] until [block] is over. */
    private fun whileTheStoreCannotRead(scope: Scope, kind: String, block: () -> Unit) {
        app.cache.readKindsForTest = { asked, kinds -> if (asked.key == scope.key && kind in kinds) throw IllegalStateException("synthetic read failed") }
        try { block() } finally { app.cache.readKindsForTest = null }
    }

    /** The phone's storage refuses to write [kinds] of chat A until [block] is over. */
    private fun whileChatACannotSave(fixture: NativeExperienceFixture, vararg kinds: String, message: String = "synthetic write failed", block: () -> Unit) {
        val db = dev.hermes.android.data.ProjectionCache::class.java.getDeclaredField("db").apply { isAccessible = true }.get(app.cache) as dev.hermes.android.data.ProjectionDb
        val keys = kinds.joinToString { "'${fixture.scope.session("chat-a").key}:${it.digest()}'" }
        val drop = "DROP TRIGGER IF EXISTS row498_save_fails"
        try {
            db.openHelper.writableDatabase.execSQL(drop)
            db.openHelper.writableDatabase.execSQL("CREATE TRIGGER row498_save_fails BEFORE INSERT ON projections WHEN new.`key` IN ($keys) " +
                "BEGIN SELECT RAISE(ABORT, '$message'); END")
            block()
        } finally { db.openHelper.writableDatabase.execSQL(drop) }
    }

    /** A notification of chat C, or of [chat], reaches the phone; [block] gets the tap on it. */
    private fun withANoticeOfChatC(vm: BeaconViewModel, fixture: NativeExperienceFixture, chat: Scope = fixture.scope.session("chat-c"),
                                   source: String = "row498-notice-source", block: (tapNotice: () -> Unit) -> Unit) {
        val event = "row498-notice"
        val service = dev.hermes.android.push.KeepConnectedService
        val original = service.clientFactoryForTest
        val prefs = app.getSharedPreferences("push-binding", android.content.Context.MODE_PRIVATE)
        fixture.addListedChat("chat-c", "Third chat", 1_700_000_000.0)
        try {
            service.clientFactoryForTest = { auth, store -> fixture.freshClientFor(auth, store) }
            assertTrue(app.push.bindKeepConnectedSource(chat.copy(session = ""), source))
            fixture.incomingNotification = JSONObject().put("seq", 1).put("event_id", event).put("owner_id", chat.owner).put("profile", chat.profile)
                .put("kind", "completion").put("state", "finished").put("source_ref", source).put("session_id", chat.session).put("reason", "Row 498")
            block { vm.handlePush(source, event) }
        } finally {
            service.clientFactoryForTest = original
            prefs.edit().remove("source:${source.digest()}").commit()
            forgetChatC(fixture)
        }
    }
    private fun forgetChatC(fixture: NativeExperienceFixture) = runBlocking { listOf("session", "draft", "pending", "running-turn", "live-turn", STOP_MARKER, "live:$FIRST_ID_OF_C").forEach { app.cache.delete(fixture.scope.session("chat-c"), it) } }

    private fun whileTheStoreIsHeld(block: () -> Unit) {
        val held = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val store = CoroutineScope(Dispatchers.IO).launch { app.cache.edit { held.complete(Unit); release.await() } }
        try {
            runBlocking { withTimeout(10_000) { held.await() } }
            block()
        } finally {
            release.complete(Unit)
            runBlocking { store.join() }
        }
    }

    /** Row 498, way 2: the reconnect puts its new client in while the tap still waits for the phone's own storage. */
    @Test(timeout = 120_000) fun aChatTappedWhileAReconnectEndsOpens() = withColdPhone(setupDone = true) { vm, fixture ->
        openHistoryOverChatA(vm, fixture)
        whileAReconnectEnds(vm, fixture)
        theTappedChatOpensAndStays(vm, fixture)
    }

    /** Row 498, way 1: the reconnect starts just after the tap. */
    @Test(timeout = 120_000) fun aChatTappedJustBeforeAReconnectStartsOpens() = withColdPhone(setupDone = true) { vm, fixture ->
        openHistoryOverChatA(vm, fixture)
        justAfter(vm, fixture)
        theTappedChatOpensAndStays(vm, fixture)
    }

    /** Row 231: chat B, which this phone has no copy of, is opened and Hermes' answer about it is held; [block] gets the release and the times its page read as empty. */
    private fun whileChatBIsFirstRead(vm: BeaconViewModel, fixture: NativeExperienceFixture, block: (release: () -> Unit, empty: List<String>) -> Unit) {
        openHistoryOverChatA(vm, fixture)
        val release = java.util.concurrent.CountDownLatch(1)
        val empty = java.util.concurrent.CopyOnWriteArrayList<String>()
        fixture.onHistoryRead = { release.await(60, java.util.concurrent.TimeUnit.SECONDS) }
        forgetTheCopyOfChatB(fixture)
        val watch = CoroutineScope(Dispatchers.Main.immediate).launch { vm.chat.collect { chat ->
            if (chat.sessionId == "chat-b" && chat.messages.isEmpty() && chat.projectionReady && !chat.reading) empty += "status='${chat.status}' connected=${vm.ui.value.connected}"
        } }
        try {
            compose.onNodeWithTag("history-row:chat-b").performClick()   // without a copy to read, chat B may be on screen at once
            compose.waitUntil(20_000) { vm.chat.value.sessionId == "chat-b" && vm.chat.value.projectionReady && vm.chat.value.reading }
            block(release::countDown, empty)
        } finally { release.countDown(); watch.cancel(); fixture.onHistoryRead = null }
    }
    /** The list's warm-up read chat B ahead; without that copy its open is a first read. Called once new reads are held or broken. */
    private fun forgetTheCopyOfChatB(fixture: NativeExperienceFixture) = runBlocking { app.cache.delete(fixture.scope.session("chat-b"), "session") }
    private fun skeletonShown() = compose.onAllNodes(androidx.compose.ui.test.hasTestTag("chat-skeleton")).fetchSemanticsNodes().isNotEmpty()

    /** Row 231: a reconnect cancels the first read and opens the chat again: the page goes on loading, never empty in between. */
    @Test(timeout = 150_000) fun aReconnectDuringTheFirstReadKeepsTheSkeleton() = withColdPhone(setupDone = true) { vm, fixture ->
        whileChatBIsFirstRead(vm, fixture) { release, empty ->
            val reached = CompletableDeferred<Unit>()
            val install = CompletableDeferred<Unit>()
            try {
                compose.runOnIdle {
                    vm.beforeClientInstallForTest = { if (reached.complete(Unit)) install.await() }
                    vm.connect(fixture.scope.origin)
                }
                runBlocking { withTimeout(20_000) { reached.await() } }
                compose.waitUntil(10_000) { !selecting(vm) }
                compose.waitForIdle()
                assertTrue("still loading while the line is away: ${describe(vm, fixture)}", skeletonShown())
            } finally { install.complete(Unit); compose.runOnIdle { vm.beforeClientInstallForTest = null } }
            compose.waitUntil(20_000) { vm.ui.value.connected && !vm.ui.value.loading && selecting(vm) }
            compose.waitForIdle()
            assertTrue("and while the chat is read again: ${describe(vm, fixture)}", skeletonShown())
            release()
            theTappedChatOpensAndStays(vm, fixture)
            assertEquals("never called empty", emptyList<String>(), empty)
        }
    }

    /** Row 231: Hermes does not come back: the page stops loading and says so, and the chat opens once Hermes answers again. */
    @Test(timeout = 150_000) fun aReconnectThatFailsDuringTheFirstReadSaysSo() = withColdPhone(setupDone = true) { vm, fixture ->
        whileChatBIsFirstRead(vm, fixture) { release, _ ->
            fixture.refuseConnection = true
            try {
                compose.runOnIdle { vm.connect(fixture.scope.origin) }
                compose.waitUntil(40_000) { !vm.ui.value.loading && !selecting(vm) && !vm.chat.value.reading }
                compose.waitForIdle()
                assertFalse("no endless skeleton: ${describe(vm, fixture)}", skeletonShown())
                assertEquals("Couldn't load this chat · retry", vm.chat.value.status)
            } finally { fixture.refuseConnection = false; release() }
            compose.runOnIdle { vm.connect(fixture.scope.origin) }
            theTappedChatOpensAndStays(vm, fixture)
        }
    }

    private fun tapRetry() {
        compose.onNode(androidx.compose.ui.test.hasText("Retry") and androidx.compose.ui.test.hasAnyAncestor(androidx.compose.ui.test.hasTestTag("chat-load-failed"))).performClick()
    }
    private fun loadFailedShown() = compose.onAllNodes(androidx.compose.ui.test.hasTestTag("chat-load-failed")).fetchSemanticsNodes().isNotEmpty()
    private fun assertNotCalledEmpty(vm: BeaconViewModel, fixture: NativeExperienceFixture) {
        for (tag in listOf("chat-sphere-empty", "transcript-status", "private-chat-toggle"))
            assertEquals("$tag: ${describe(vm, fixture)}", 0, compose.onAllNodes(androidx.compose.ui.test.hasTestTag(tag), useUnmergedTree = true).fetchSemanticsNodes().size)
        assertEquals("Nothing to show here yet: ${describe(vm, fixture)}", 0, compose.onAllNodesWithText("Nothing to show here yet").fetchSemanticsNodes().size)
    }

    /** Row 231: Beacon was closed before chat B's first rows came. The next start, with a slow Hermes, waits for them and never calls the chat empty. */
    @Test(timeout = 150_000) fun aColdStartIntoAChatWithoutACopyWaitsForItsRows() = aColdStartWaitsForItsRows(beacon = false)

    /** Row 231: the same on the Beacon tab, which looks up its chat between the end of the reconnect and the read. */
    @Test(timeout = 150_000) fun aColdStartIntoBeaconsChatWithoutACopyWaitsForItsRows() = aColdStartWaitsForItsRows(beacon = true)

    /** The phone was closed with chat B open, as Beacon's own chat on the Beacon tab when [beacon]. */
    private fun closedInChatB(vm: BeaconViewModel, fixture: NativeExperienceFixture, beacon: Boolean) {
        runBlocking { app.cache.write(fixture.scope, if (beacon) "beacon-session" else "selected-session", "chat-b", protected = true) }
        if (beacon) compose.runOnIdle { flow<AppState>(vm, "_ui").value = vm.ui.value.copy(tab = "Beacon") }
    }

    private fun aColdStartWaitsForItsRows(beacon: Boolean) = withColdPhone(setupDone = true, identityReadDelayMs = 2_000, copy = SavedCopy.None) { vm, fixture ->
        closedInChatB(vm, fixture, beacon)
        val release = java.util.concurrent.CountDownLatch(1)
        val empty = java.util.concurrent.CopyOnWriteArrayList<String>()
        fixture.onHistoryRead = { release.await(60, java.util.concurrent.TimeUnit.SECONDS) }
        val watch = CoroutineScope(Dispatchers.Main.immediate).launch { vm.chat.collect { chat ->
            if (chat.sessionId == "chat-b" && chat.messages.isEmpty() && chat.projectionReady && !chat.reading) empty += "status='${chat.status}' connected=${vm.ui.value.connected}"
        } }
        try {
            compose.runOnIdle { vm.connect(fixture.scope.origin) }
            compose.waitUntil(20_000) { vm.chat.value.sessionId == "chat-b" && vm.chat.value.projectionReady && skeletonShown() }
            compose.waitUntil(30_000) { vm.ui.value.connected && !vm.ui.value.loading && selecting(vm) }
            compose.waitForIdle()
            assertTrue("still loading once connected: ${describe(vm, fixture)}", skeletonShown())
            release.countDown()
            theTappedChatOpensAndStays(vm, fixture)
            assertEquals("never called empty", emptyList<String>(), empty)
        } finally { release.countDown(); watch.cancel(); fixture.onHistoryRead = null }
    }

    /** Row 231: the same start without a connection says that the chat could not be loaded; Retry tries the connection, and the chat opens once Hermes answers. */
    @Test(timeout = 180_000) fun anOfflineColdStartIntoAChatWithoutACopySaysSo() = withColdPhone(setupDone = true, copy = SavedCopy.None) { vm, fixture ->
        runBlocking { app.cache.write(fixture.scope, "selected-session", "chat-b", protected = true) }
        fixture.refuseConnection = true
        try {
            compose.runOnIdle { vm.connect(fixture.scope.origin) }
            compose.waitUntil(40_000) { vm.chat.value.sessionId == "chat-b" && loadFailedShown() }
            assertFalse("no endless skeleton: ${describe(vm, fixture)}", skeletonShown())
            assertNotCalledEmpty(vm, fixture)
            var waited = false
            val watch = CoroutineScope(Dispatchers.Main.immediate).launch { vm.chat.collect { waited = waited || it.reading } }
            try {
                compose.onNodeWithTag("chat-load-failed").assertIsDisplayed()
                tapRetry()
                val settled = runCatching { compose.waitUntil(40_000) { waited && !vm.ui.value.loading && !selecting(vm) && loadFailedShown() } }.isSuccess
                assertTrue("Retry waits, then says so again: waited=$waited failedShown=${loadFailedShown()} skeleton=${skeletonShown()} ${describe(vm, fixture)}", settled)
            } finally { watch.cancel() }
        } finally { fixture.refuseConnection = false }
        compose.runOnIdle { vm.connect(fixture.scope.origin) }
        theTappedChatOpensAndStays(vm, fixture)
    }

    /** Row 231: Beacon's chat could not be read: it is not taken for one made on this phone, or the next start would call it empty. */
    @Test(timeout = 150_000) fun beaconsChatThatCouldNotBeReadIsNotTakenForANewOne() = withColdPhone(setupDone = true, copy = SavedCopy.None) { vm, fixture ->
        closedInChatB(vm, fixture, beacon = true)
        fixture.onHistoryRead = { throw java.io.IOException("Synthetic broken read") }
        try {
            compose.runOnIdle { vm.connect(fixture.scope.origin) }
            compose.waitUntil(40_000) { vm.chat.value.sessionId == "chat-b" && !vm.ui.value.loading && !selecting(vm) && loadFailedShown() }
            assertNotCalledEmpty(vm, fixture)
            assertNull("no mark of a new chat is kept", runBlocking { app.cache.read(fixture.scope.session("chat-b"), "client-created-shell") })
        } finally { fixture.onHistoryRead = null }
        tapRetry()
        theTappedChatOpensAndStays(vm, fixture)
    }

    /** Row 231: Retry while a photo is still being prepared keeps the photo in the box. */
    @Test(timeout = 150_000) fun retryKeepsAPhotoThatIsBeingPrepared() = retryKeepsThePhoto(beacon = false)
    @Test(timeout = 150_000) fun retryInBeaconsChatKeepsAPhotoThatIsBeingPrepared() = retryKeepsThePhoto(beacon = true)

    private fun retryKeepsThePhoto(beacon: Boolean) = withColdPhone(setupDone = true, copy = SavedCopy.None) { vm, fixture ->
        closedInChatB(vm, fixture, beacon)
        fixture.onHistoryRead = { throw java.io.IOException("Synthetic broken read") }
        val held = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val photo = java.io.File.createTempFile("retry-photo-", ".png", java.io.File(app.cacheDir, "exports").apply { mkdirs() })
        photo.outputStream().use { android.graphics.Bitmap.createBitmap(32, 32, android.graphics.Bitmap.Config.ARGB_8888).compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
        try {
            compose.runOnIdle { vm.connect(fixture.scope.origin) }
            compose.waitUntil(40_000) { vm.chat.value.sessionId == "chat-b" && vm.ui.value.connected && !vm.ui.value.loading && !selecting(vm) && loadFailedShown() }
            vm.attachmentReadGateForTest = { held.complete(Unit); release.await() }
            compose.runOnIdle { vm.upload(androidx.core.content.FileProvider.getUriForFile(app, app.packageName + ".files", photo)) }
            runBlocking { withTimeout(10_000) { held.await() } }
            fixture.onHistoryRead = null
            tapRetry()
            theTappedChatOpensAndStays(vm, fixture)
            assertEquals("still being prepared: ${describe(vm, fixture)}", 1, vm.attachmentPreparation.value.size)
            release.complete(Unit)
            compose.waitUntil(20_000) { vm.attachments.value.size == 1 && vm.attachmentPreparation.value.isEmpty() }
            assertFalse("nothing asks for it again: '${vm.ui.value.notice}'", vm.ui.value.notice.contains("The chat changed"))
        } finally {
            release.complete(Unit); vm.attachmentReadGateForTest = null; fixture.onHistoryRead = null; photo.delete()
        }
    }

    /** Row 231: a chat this phone made and never used is empty, with or without Hermes. */
    @Test(timeout = 120_000) fun anOfflineColdStartIntoAnEmptyChatMadeHereShowsItEmpty() = withColdPhone(setupDone = true, copy = SavedCopy.None) { vm, fixture ->
        runBlocking {
            app.cache.write(fixture.scope, "selected-session", "chat-b", protected = true)
            app.cache.write(fixture.scope.session("chat-b"), "client-created-shell", "1", protected = true)
        }
        fixture.refuseConnection = true
        try {
            compose.runOnIdle { vm.connect(fixture.scope.origin) }
            compose.waitUntil(40_000) { vm.chat.value.sessionId == "chat-b" && vm.chat.value.projectionReady && !vm.ui.value.loading }
            compose.waitForIdle()
            assertFalse("no skeleton: ${describe(vm, fixture)}", skeletonShown())
            assertFalse("nothing failed: ${describe(vm, fixture)}", loadFailedShown())
        } finally { fixture.refuseConnection = false }
    }

    /** Row 147: a folded phone starts at home, and the empty chat it had made is gone on Hermes. Another is made, and home stays. */
    @Test(timeout = 120_000) fun homeStaysWhenTheSavedNewChatIsGone() = withColdPhone(setupDone = true, copy = SavedCopy.None) { vm, fixture ->
        compose.waitForIdle()
        // The app names its layout only once a page is drawn, which is after this.
        org.junit.Assume.assumeTrue("home is a folded phone's", app.resources.configuration.screenWidthDp < 600)
        runBlocking {
            app.cache.write(fixture.scope, "selected-session", "new-8", protected = true)
            app.cache.write(fixture.scope.session("new-8"), "client-created-shell", "1", protected = true)
        }
        compose.runOnIdle { vm.toggleSessions(true) }
        startUp(vm, fixture, wizard = false)
        opensAnotherEmptyChat(vm, fixture, than = "new-8")
        compose.waitForIdle()
        assertTrue("the new chat came over home: ${describe(vm, fixture)}", vm.ui.value.showSessions)
        compose.onNodeWithTag("navigation-menu").assertIsDisplayed()
    }

    /** Row 231: Hermes is there and the first read fails: the page says so in the chat's place, and Retry loads the chat. */
    @Test(timeout = 150_000) fun retryLoadsAChatWhoseFirstReadFailed() = withColdPhone(setupDone = true) { vm, fixture ->
        chatBCannotBeRead(vm, fixture)
        tapRetry()
        theTappedChatOpensAndStays(vm, fixture)
        assertFalse(loadFailedShown())
    }

    /** Rows 231, 498: the chat was deleted on Hermes meanwhile: Retry says so, on the list. */
    @Test(timeout = 150_000) fun retryOnAChatThatIsGoneSaysThatItIsDeleted() = withColdPhone(setupDone = true) { vm, fixture ->
        chatBCannotBeRead(vm, fixture)
        fixture.deleteOnHermes("chat-b")
        tapRetry()
        saysThatItIsDeleted(vm, fixture)
    }

    /** Rows 217, 498: Refresh beside a line, on a chat that was deleted on Hermes meanwhile, says so too. */
    @Test(timeout = 150_000) fun refreshOnAChatThatIsGoneSaysThatItIsDeleted() = withColdPhone(setupDone = true) { vm, fixture ->
        openHistoryOverChatA(vm, fixture)
        compose.onNodeWithTag("history-row:chat-b").performClick()
        theTappedChatOpensAndStays(vm, fixture)
        compose.runOnIdle { fixture.deleteOnHermes("chat-b"); vm.refreshOpenPage() }
        saysThatItIsDeleted(vm, fixture)
    }

    /** Row 498: the chat he is reading is deleted on the computer: the list says so. */
    @Test(timeout = 150_000) fun aChatDeletedWhileHeReadsItSaysSo() = withColdPhone(setupDone = true) { vm, fixture ->
        openHistoryOverChatA(vm, fixture)
        compose.onNodeWithTag("history-row:chat-b").performClick()
        theTappedChatOpensAndStays(vm, fixture)
        fixture.deleteOnHermes("chat-b")
        saysThatItIsDeleted(vm, fixture)
    }

    /** Rows 231, 498: with words of his in the box the chat stays, says that it is gone and offers them a new chat. */
    @Test(timeout = 150_000) fun retryOnAChatThatIsGoneKeepsHisWords() = withColdPhone(setupDone = true) { vm, fixture ->
        chatBCannotBeRead(vm, fixture)
        compose.runOnIdle { vm.composer(TextFieldValue("Written before it was deleted")) }
        fixture.deleteOnHermes("chat-b")
        tapRetry()
        val card = runCatching { compose.waitUntil(30_000) { compose.onAllNodes(androidx.compose.ui.test.hasTestTag("move-to-new-chat")).fetchSemanticsNodes().isNotEmpty() } }.isSuccess
        assertTrue("the page says that the chat is gone: ${describe(vm, fixture)} notice='${vm.ui.value.notice}'", card)
        compose.onNodeWithTag("move-to-new-chat").assertIsDisplayed()
        assertEquals("Chat unavailable · draft kept", vm.chat.value.status)
        assertEquals("Written before it was deleted", vm.composer.value.text)
        assertFalse("and no longer that it could not be loaded", loadFailedShown())
    }

    private fun chatBCannotBeRead(vm: BeaconViewModel, fixture: NativeExperienceFixture) {
        openHistoryOverChatA(vm, fixture)
        fixture.onHistoryRead = { throw java.io.IOException("Synthetic broken read") }
        forgetTheCopyOfChatB(fixture)
        try {
            compose.onNodeWithTag("history-row:chat-b").performClick()   // the read fails at once
            compose.waitUntil(30_000) { vm.chat.value.sessionId == "chat-b" && !selecting(vm) && loadFailedShown() }
            assertNotCalledEmpty(vm, fixture)
        } finally { fixture.onHistoryRead = null }
    }

    /** Row 498, way 4: a slow store alone makes the tapped chat late, never lost. */
    @Test(timeout = 120_000) fun aChatTappedWhileTheStoreIsSlowOpens() = withColdPhone(setupDone = true) { vm, fixture ->
        openHistoryOverChatA(vm, fixture)
        whileTheStoreIsHeld { tapChatB(vm, fixture); Thread.sleep(1_000) }
        theTappedChatOpensAndStays(vm, fixture)
    }

    /** Row 498: Hermes does not come back. The tapped chat opens from its saved copy, and stays when Hermes answers again. */
    @Test(timeout = 150_000) fun aChatTappedBeforeAReconnectThatFailsOpensItsSavedCopy() = withColdPhone(setupDone = true) { vm, fixture ->
        saveACopyOfChatB(fixture)
        openHistoryOverChatA(vm, fixture)
        fixture.refuseConnection = true
        justAfter(vm, fixture)
        theTappedChatOpensAndStays(vm, fixture, online = false)
        assertTrue("as any chat without a connection: ${describe(vm, fixture)}", vm.chat.value.status.startsWith("Saved copy"))
        fixture.refuseConnection = false
        compose.runOnIdle { vm.connect(fixture.scope.origin) }
        theTappedChatOpensAndStays(vm, fixture)
    }

    /** Row 498: what the caller asked for comes along: the question to jump to waits for Hermes, and the word that the chat stands comes once. */
    @Test(timeout = 120_000) fun whatTheCallerWantedComesAlongAndIsToldOnce() = withColdPhone(setupDone = true) { vm, fixture ->
        saveACopyOfChatB(fixture)
        fixture.canonicalOpenPrompts += JSONObject().put("kind", "clarify").put("prompt_id", "row498-question").put("execution_generation", 7)
            .put("question", "Which synthetic option?").put("choices", JSONArray().put("Amber"))
        openHistoryOverChatA(vm, fixture)
        var told = 0
        val jumps = java.util.concurrent.CopyOnWriteArrayList<String>()
        val watch = CoroutineScope(Dispatchers.Main.immediate).launch { vm.promptFocus.collect { focus -> focus?.let { jumps += "${it.first.session} ${it.second}" } } }
        try {
            justAfter(vm, fixture, tap = { compose.runOnIdle { vm.tab("Chat"); vm.selectSession("chat-b", focusPromptKind = "clarify", onCachedReady = { told++ }) } })
            theTappedChatOpensAndStays(vm, fixture)
            compose.waitUntil(20_000) { jumps.isNotEmpty() }
            assertEquals("the jump to the question", listOf("chat-b clarify"), jumps.toList())
            assertEquals("the chat stands, said once", 1, told)
        } finally { watch.cancel() }
    }

    @Test(timeout = 120_000) fun theLaterOfTwoTapsWins() = withColdPhone(setupDone = true) { vm, fixture ->
        fixture.addListedChat("chat-c", "Third chat", 1_700_000_000.0)
        try {
            openHistoryOverChatA(vm, fixture)
            whileAReconnectEnds(vm, fixture, then = { compose.runOnIdle { vm.tab("Chat"); vm.openById("chat-c") } })
            theTappedChatOpensAndStays(vm, fixture, "chat-c", "Synthetic question for Third chat")
        } finally { forgetChatC(fixture) }
    }

    @Test(timeout = 120_000) fun aNewChatAfterTheTapWins() = withColdPhone(setupDone = true) { vm, fixture ->
        openHistoryOverChatA(vm, fixture)
        whileAReconnectEnds(vm, fixture, then = { compose.runOnIdle { vm.newChat() } })
        chatBNeverOpens(vm, fixture) { vm.ui.value.connected && !vm.ui.value.newChatOpening }
    }

    @Test(timeout = 120_000) fun anotherProfileAfterTheTapWins() = withColdPhone(setupDone = true) { vm, fixture ->
        openHistoryOverChatA(vm, fixture)
        whileAReconnectEnds(vm, fixture, then = { compose.runOnIdle { vm.switchProfile("coder") } })
        chatBNeverOpens(vm, fixture) { vm.ui.value.profile == "coder" && vm.client?.scope?.profile == "coder" }
    }

    @Test(timeout = 150_000) fun signingOutDropsTheTappedChatAlsoForTheNextSignIn() = withColdPhone(setupDone = true) { vm, fixture ->
        val auth = runBlocking { app.auth.read(fixture.scope.origin) }
        openHistoryOverChatA(vm, fixture)
        whileAReconnectEnds(vm, fixture, then = { compose.runOnIdle { vm.logout() } })
        chatBNeverOpens(vm, fixture) { !vm.ui.value.authenticated && vm.client == null }
        runBlocking { app.auth.persist(auth) }
        compose.runOnIdle { vm.connect(fixture.scope.origin) }
        chatBNeverOpens(vm, fixture) { vm.ui.value.authenticated && vm.ui.value.connected }
    }

    /** Row 498: a chat tapped from a shortcut does not go through the tabs. What an earlier visit to the assistant left behind does not take him from it later. */
    @Test(timeout = 120_000) fun aLeftoverWayBackFromTheAssistantDoesNotTakeHimFromTheTappedChat() = withColdPhone(setupDone = true) { vm, fixture ->
        openHistoryOverChatA(vm, fixture)
        compose.runOnIdle {
            BeaconViewModel::class.java.getDeclaredMethod("setAssistantReturn", JSONObject::class.java).apply { isAccessible = true }
                .invoke(vm, JSONObject().put("profile", fixture.scope.profile).put("session", "chat-a"))
        }
        justAfter(vm, fixture, tap = { compose.runOnIdle { vm.openById("chat-b") } })
        theTappedChatOpensAndStays(vm, fixture)
        compose.runOnIdle { vm.tab("Chat") }
        theTappedChatOpensAndStays(vm, fixture)
    }

    /** Row 503: every state the Chat tab went through from [tap] until chat [id] stands with its rows. [drawable]: only those a frame could draw, not the steps of one change. */
    private fun statesUntilOpen(vm: BeaconViewModel, fixture: NativeExperienceFixture, id: String, row: String, drawable: Boolean = false, tap: () -> Unit): List<String> {
        val states = java.util.concurrent.CopyOnWriteArrayList<String>()
        val watch = CoroutineScope(if (drawable) Dispatchers.Main else Dispatchers.Main.immediate).launch {
            kotlinx.coroutines.flow.combine(vm.ui, vm.chat) { ui, chat -> "${ui.profile}/${ui.tab} chat='${chat.sessionId}' title='${chat.title}' private=${chat.privateChat} rows=${chat.messages.size} ready=${chat.projectionReady}" }
                .collect { if (it != states.lastOrNull()) states += it }
        }
        try {
            compose.runOnIdle { tap() }
            val opened = runCatching { compose.waitUntil(30_000) { vm.chat.value.run { sessionId == id && projectionReady && messages.any { it.text.startsWith(row) } } && !selecting(vm) } }.isSuccess
            assertTrue("the chat opens: ${describe(vm, fixture)}. States: $states", opened)
        } finally { watch.cancel() }
        android.util.Log.i("Row503", states.joinToString("\n"))
        return states
    }
    private fun noNewChatPage(states: List<String>) =
        assertEquals("no New chat page on the way, nor its heading over the chat: $states", emptyList<String>(), states.filter { "/Chat " in it && ("chat=''" in it || "title='New conversation'" in it) })

    private fun withAChatOfCoder(vm: BeaconViewModel, fixture: NativeExperienceFixture, block: (chat: Scope) -> Unit) {
        val chat = fixture.scope.copy(profile = "coder").session("coder-503")
        fun forget() = runBlocking { listOf("session", "draft", "running-turn").forEach { app.cache.delete(chat, it) } }
        fixture.addProfileConversation("coder", chat.session, "Coder chat")
        try {
            openHistoryOverChatA(vm, fixture)
            // Hermes takes its time to confirm the other profile, so what stands meanwhile can be seen.
            fixture.profileReadDelayMs = 1_500
            block(chat)
        } finally { fixture.profileReadDelayMs = 0; forget() }
    }
    private fun rowOf(chat: Scope) = JSONObject().put("session_id", chat.session).put("profile", chat.profile).put("title", "Coder chat")

    /** Row 503: a chat of another profile, never opened on this phone. No New chat page, and no empty chat made for it on Hermes. */
    @Test(timeout = 120_000) fun aChatOfAnotherProfileOpensWithoutANewChatPage() = withColdPhone(setupDone = true) { vm, fixture ->
        withAChatOfCoder(vm, fixture) { chat ->
            fun creates() = fixture.requests.count { it.string("method") == "session.create" }
            val before = creates()
            val states = statesUntilOpen(vm, fixture, chat.session, "Synthetic conversation for coder") { vm.openConversation(rowOf(chat)) }
            noNewChatPage(states)
            assertEquals("and no empty chat is made on Hermes", before, creates())
        }
    }

    /** Row 467: he types in a chat, gives its profile another name and opens the chat again. */
    // Needs BeaconViewModel.profileRenamed, which 1.2.10 has not: its red run takes a later app.
    @Test(timeout = 120_000) fun wordsInAChatStayWhenItsProfileIsRenamed() = withColdPhone(setupDone = true) { vm, fixture ->
        withAChatOfCoder(vm, fixture) { chat ->
            fixture.profileReadDelayMs = 0
            val renamed = chat.copy(profile = "writer")
            fun open(it: Scope) = statesUntilOpen(vm, fixture, it.session, "Synthetic conversation for") { vm.openConversation(rowOf(it)) }
            try {
                open(chat)
                compose.waitUntil(30_000) { vm.client?.scope?.profile == "coder" && vm.ui.value.connected && vm.chat.value.projectionReady }
                compose.runOnIdle { vm.composer(TextFieldValue("Words I have not sent")) }
                compose.runOnIdle {
                    assertEquals("Words I have not sent", vm.composer.value.text)
                    fixture.notificationProfiles = listOf("default", "writer")
                    fixture.addProfileConversation("writer", chat.session, "Coder chat")
                    vm.profileRenamed("coder", "writer")
                }
                compose.waitUntil(30_000) { vm.ui.value.run { profile == "writer" && connected } && vm.client?.scope?.profile == "writer" && !selecting(vm) }
                open(renamed)
                val kept = runCatching { compose.waitUntil(10_000) { vm.composer.value.text == "Words I have not sent" } }.isSuccess
                assertTrue("his words are in the chat: '${vm.composer.value.text}', ${describe(vm, fixture)}", kept)
                capture("renamed-chat")
                compose.runOnIdle { vm.toggleSessions(true) }
                capture("renamed-list")
            } finally { forgetProfile(renamed) }
        }
    }

    /** Row 467: he has words in a chat of coder and the app ends. [change] is what the computer does to that profile meanwhile, and [then] looks at the next start. */
    private fun afterARestart(assistant: String = "coder", before: (BeaconViewModel) -> Unit = {}, change: (NativeExperienceFixture, Scope) -> Unit, then: (next: BeaconViewModel, fixture: NativeExperienceFixture, renamed: Scope) -> Unit) = withColdPhone(setupDone = true, copy = SavedCopy.None) { vm, fixture ->
        withAChatOfCoder(vm, fixture) { chat ->
            fixture.profileReadDelayMs = 0
            val renamed = chat.copy(profile = "writer")
            val restarted = ViewModelStore()
            try {
                statesUntilOpen(vm, fixture, chat.session, "Synthetic conversation for") { vm.openConversation(rowOf(chat)) }
                compose.waitUntil(30_000) { vm.client?.scope?.profile == "coder" && vm.ui.value.connected && vm.chat.value.projectionReady }
                compose.runOnIdle { vm.composer(TextFieldValue("Words I have not sent")) }
                compose.waitUntil(10_000) { runBlocking { app.cache.read(chat, "draft") }?.contains("Words I have not sent") == true }
                change(fixture, chat)
                compose.runOnUiThread { vm.client?.closeNative(); clear() }
                runBlocking { app.preferences.edit { it[stringPreferencesKey("origin")] = ""; it[stringPreferencesKey("assistant_profile")] = assistant } }
                val next = compose.runOnUiThread {
                    ViewModelProvider(restarted, viewModelFactory { initializer { BeaconViewModel(app, SavedStateHandle()) } })[BeaconViewModel::class.java]
                }
                compose.waitUntil(10_000) { !next.ui.value.restoringSession }
                compose.runOnIdle {
                    next.profileSwitchClientFactoryForTest = { auth -> fixture.freshClientFor(auth, app.auth) }
                    flow<AppState>(next, "_ui").value = next.ui.value.copy(setupWizard = false, setupComplete = true, tab = "Chat")
                    restartedModel.value = next
                    before(next)
                }
                compose.runOnIdle { next.connect(fixture.scope.origin) }
                settle(next, fixture)
                then(next, fixture, renamed)
            } finally {
                compose.runOnUiThread { restartedModel.value = null; restarted.clear() }
                fixture.formerNames = emptyMap(); fixture.deviceListReply = null; fixture.goneProfiles = emptySet()
                forgetProfile(renamed); forgetProfile(chat)
            }
        }
    }
    private fun writerIsItsNewName(fixture: NativeExperienceFixture, chat: Scope) {
        fixture.notificationProfiles = listOf("default", "writer")
        fixture.formerNames = mapOf("writer" to listOf("coder"))
        fixture.addProfileConversation("writer", chat.session, "Coder chat")
    }
    private fun hisWordsAreIn(next: BeaconViewModel, fixture: NativeExperienceFixture, renamed: Scope) {
        statesUntilOpen(next, fixture, renamed.session, "Synthetic conversation for") { next.openConversation(rowOf(renamed)) }
        val kept = runCatching { compose.waitUntil(10_000) { next.composer.value.text == "Words I have not sent" } }.isSuccess
        assertTrue("his words are in the chat: '${next.composer.value.text}', ${describe(next, fixture)}", kept)
    }
    private fun stillSignedIn(next: BeaconViewModel, fixture: NativeExperienceFixture) {
        assertTrue("he is signed in, in the profile Hermes has: profile=${next.ui.value.profile} step=${next.ui.value.setupStep} ${describe(next, fixture)}",
            next.ui.value.run { authenticated && connected && !signInLapsed && profile == "default" } && next.client?.scope?.profile == "default")
        assertEquals("and the phone keeps his sign-in", fixture.scope.owner, app.auth.read(fixture.scope.origin).owner)
        assertNotEquals("the gone profile's words are not in this one's box", "Words I have not sent", next.composer.value.text)
    }
    private fun beaconOpensIn(profile: String, next: BeaconViewModel, fixture: NativeExperienceFixture) {
        compose.runOnIdle { next.openAssistant() }
        val open = runCatching { compose.waitUntil(30_000) { next.ui.value.run { tab == "Beacon" && this.profile == profile && !beaconOpening && beaconError.isBlank() } && next.isBeaconConversation() && next.chat.value.projectionReady } }.isSuccess
        assertTrue("Beacon opens in $profile: beaconOpening=${next.ui.value.beaconOpening} beaconError='${next.ui.value.beaconError}' profile=${next.ui.value.profile} ${describe(next, fixture)}", open)
    }
    private fun savedAssistant() = runBlocking { app.preferences.data.first() }[stringPreferencesKey("assistant_profile")]

    /** Row 467: the app ends right after Hermes gave the profile its new name, so nothing on the phone has followed yet. The next start brings his words along.
     *  An app that knows nothing of the new name takes its saved sign-in for another account's and does not connect again. */
    @Test(timeout = 180_000) fun aRenameCutOffByAClosedAppIsFinishedAtTheNextStart() = afterARestart(change = ::writerIsItsNewName) { next, fixture, renamed ->
        val landed = next.ui.value.profile
        hisWordsAreIn(next, fixture, renamed)
        assertEquals("the profile he had open opens under its new name", "writer", landed)
        assertEquals("and the assistant is still in it", "writer", runBlocking { app.preferences.data.first() }[stringPreferencesKey("assistant_profile")])
    }

    /** Row 467: the profile he had open was deleted on the computer while the app was closed. That is no reason to sign in again. */
    @Test(timeout = 180_000) fun aProfileDeletedWhileTheAppWasClosedDoesNotSignHimOut() = afterARestart(assistant = "default",
        change = { fixture, _ -> fixture.notificationProfiles = listOf("default") }) { next, fixture, _ -> stillSignedIn(next, fixture) }

    /** Row 467: Hermes cannot say at the start what became of the profile. He stays signed in, and his words come along once it can. */
    @Test(timeout = 180_000) fun aNewNameThatIsNotKnownAtTheStartIsFollowedLater() = afterARestart(assistant = "default",
        change = { fixture, chat -> writerIsItsNewName(fixture, chat); fixture.deviceListReply = { 503 to json("detail" to "Synthetic plugin start") } }) { next, fixture, renamed ->
        stillSignedIn(next, fixture)
        fixture.deviceListReply = null
        compose.runOnIdle { next.connect(fixture.scope.origin) }
        val moved = runCatching { compose.waitUntil(30_000) { runBlocking { app.cache.read(renamed, "draft") }?.contains("Words I have not sent") == true } }.isSuccess
        assertTrue("his words are under the new name: ${describe(next, fixture)}", moved)
        settle(next, fixture)
        hisWordsAreIn(next, fixture, renamed)
    }

    /** Row 467: the assistant's own profile was deleted while the app was closed. Beacon opens in the built-in one, on every visit. */
    @Test(timeout = 180_000) fun beaconOpensAfterTheAssistantsProfileWasDeleted() = afterARestart(
        change = { fixture, _ -> fixture.notificationProfiles = listOf("default") }) { next, fixture, _ ->
        repeat(2) {
            beaconOpensIn("default", next, fixture)
            compose.runOnIdle { next.tab("Chat") }
        }
        assertEquals("Hermes may still say a new name, so the setting stays", "coder", savedAssistant())
    }

    /** Row 467: he was in Beacon when the app closed. The start shows the built-in profile, never the sign-in page, and the phone keeps no sign-in for the deleted one. */
    @Test(timeout = 180_000) fun aStartInBeaconLeavesItsDeletedProfile() {
        val shown = java.util.concurrent.CopyOnWriteArrayList<String>()
        afterARestart(before = { next ->
            flow<AppState>(next, "_ui").value = next.ui.value.copy(tab = "Beacon")
            next.beforeClientInstallForTest = { shown += next.ui.value.run { "$authenticated $profile" } }
        }, change = { fixture, _ -> coderIsDeleted(fixture) }) { next, fixture, _ ->
            assertEquals("before Hermes has confirmed the start", "true default", shown.first())
            beaconOpensIn("default", next, fixture)
            assertEquals("default", app.auth.read(fixture.scope.origin).profile)
        }
    }

    /** Row 467: the same, while he has a third profile open. */
    @Test(timeout = 180_000) fun beaconOpensFromAThirdProfileAfterTheAssistantsWasDeleted() = afterARestart(assistant = "writer",
        change = { _, _ -> }) { next, fixture, _ ->
        assertEquals("the chats are in coder", "coder", next.ui.value.profile)
        beaconOpensIn("default", next, fixture)
    }

    /** Row 467: Beacon opened in the built-in profile while Hermes could not say the new name. Once it can, Beacon opens under that. */
    @Test(timeout = 180_000) fun beaconGoesToTheNewNameOnceItIsKnown() = afterARestart(
        change = { fixture, chat -> writerIsItsNewName(fixture, chat); fixture.deviceListReply = { 503 to json("detail" to "Synthetic plugin start") } }) { next, fixture, _ ->
        beaconOpensIn("default", next, fixture)
        fixture.deviceListReply = null
        compose.runOnIdle { next.connect(fixture.scope.origin) }
        val followed = runCatching { compose.waitUntil(30_000) { savedAssistant() == "writer" } }.isSuccess
        assertTrue("the setting has the new name: ${savedAssistant()} ${describe(next, fixture)}", followed)
        settle(next, fixture)
        beaconOpensIn("writer", next, fixture)
    }

    /** Row 467: the assistant's profile is deleted on the computer while the app runs. */
    private fun coderIsDeleted(fixture: NativeExperienceFixture) { fixture.notificationProfiles = listOf("default"); fixture.goneProfiles = setOf("coder") }
    private fun theAssistantIsInCoder(vm: BeaconViewModel) {
        runBlocking { app.preferences.edit { it[stringPreferencesKey("assistant_profile")] = "coder" } }
        compose.waitUntil(10_000) { vm.preferences.value.assistantProfile == "coder" }
    }
    @Test(timeout = 150_000) fun beaconOpensAfterItsProfileWasDeletedWhileTheAppRuns() = withColdPhone(setupDone = true) { vm, fixture ->
        startUp(vm, fixture, wizard = false)
        theAssistantIsInCoder(vm)
        coderIsDeleted(fixture)
        repeat(2) {
            beaconOpensIn("default", vm, fixture)
            compose.runOnIdle { vm.tab("Chat") }
        }
    }
    @Test(timeout = 120_000) fun aRefusedBeaconProfileRestoresTheProfileWithoutLeavingSettings() = withColdPhone(setupDone = true) { vm, fixture ->
        startUp(vm, fixture, wizard = false)
        theAssistantIsInCoder(vm)
        fixture.profileReadDelayMs = 3_000
        fixture.profileCatalogUnavailable = true
        try {
            compose.runOnIdle { vm.tab("Beacon") }
            compose.waitUntil(10_000) { vm.ui.value.profile == "coder" }
            compose.runOnIdle { vm.more("Appearance") }
            compose.waitUntil(15_000) { vm.client?.scope == fixture.scope && vm.ui.value.profile == fixture.scope.profile }
            assertEquals("More", vm.ui.value.tab)
            assertEquals("Appearance", vm.ui.value.morePage)
            assertEquals(fixture.scope.profile, runBlocking { app.auth.read(fixture.scope.origin).profile })
        } finally { fixture.profileReadDelayMs = 0; fixture.profileCatalogUnavailable = false }
    }

    /** Beacon has its own profile. Offline he taps Chat; once connected again his chats' profile is open, not Beacon's. */
    @Test(timeout = 150_000) fun theWayBackFromBeaconOutlivesALostLine() = withColdPhone(setupDone = true) { vm, fixture ->
        startUp(vm, fixture, wizard = false)
        theAssistantIsInCoder(vm)
        beaconOpensIn("coder", vm, fixture)
        fixture.refuseConnection = true
        compose.runOnIdle { vm.connect(fixture.scope.origin) }
        compose.waitUntil(30_000) { vm.client == null && !vm.ui.value.loading }
        compose.runOnIdle { vm.tab("Chat") }
        compose.waitForIdle()
        fixture.refuseConnection = false
        compose.runOnIdle { vm.connect(fixture.scope.origin) }
        val back = runCatching { compose.waitUntil(30_000) { vm.ui.value.run { connected && !loading && profile == "default" } } }.isSuccess
        assertTrue("his chats' profile, not ${vm.ui.value.profile}", back)
    }
    /** Row 467: the same, and it is the profile he has open. He chose it before he opened Beacon, or leaving Beacon would take him back to the other one. */
    @Test(timeout = 150_000) fun beaconOpensAfterTheOpenProfileWasDeletedWhileTheAppRuns() = withColdPhone(setupDone = true) { vm, fixture ->
        startUp(vm, fixture, wizard = false)
        theAssistantIsInCoder(vm)
        compose.runOnIdle { vm.switchProfile("coder") }
        compose.waitUntil(30_000) { vm.client?.scope?.profile == "coder" && vm.ui.value.connected && vm.ui.value.profile == "coder" }
        settle(vm, fixture)
        beaconOpensIn("coder", vm, fixture)
        coderIsDeleted(fixture)
        compose.runOnIdle { vm.tab("More") }
        beaconOpensIn("default", vm, fixture)
    }

    /** Row 467: the same, and this phone knows Beacon's chat there but holds no copy of it, so its page shows no error of Beacon's. */
    @Test(timeout = 150_000) fun beaconOpensAfterTheOpenProfileWasDeletedWithoutACopyOfItsChat() = withColdPhone(setupDone = true) { vm, fixture ->
        startUp(vm, fixture, wizard = false)
        theAssistantIsInCoder(vm)
        compose.runOnIdle { vm.switchProfile("coder") }
        compose.waitUntil(30_000) { vm.client?.scope?.profile == "coder" && vm.ui.value.connected && vm.ui.value.profile == "coder" }
        settle(vm, fixture)
        runBlocking { app.cache.write(fixture.scope.copy(profile = "coder"), "beacon-session", GONE, protected = true) }
        coderIsDeleted(fixture)
        beaconOpensIn("default", vm, fixture)
    }

    /** Row 467: the line drops while Beacon opens. That says nothing about the profile, so whoever waits for Beacon does not wait for the list of profiles too. */
    @Test(timeout = 150_000) fun aLostLineWhileBeaconOpensAsksForNoProfiles() = withColdPhone(setupDone = true) { vm, fixture ->
        startUp(vm, fixture, wizard = false)
        settle(vm, fixture)
        fun asked() = fixture.requests.count { it.string("path") == "/api/profiles" }
        val before = asked()
        var failed = false
        val watch = CoroutineScope(Dispatchers.Main.immediate).launch { vm.ui.collect { failed = failed || it.beaconError.isNotBlank() } }
        try {
            fixture.assistantLookup = 404 to json("detail" to "No chat is registered")
            fixture.loseNextRequestOf = "session.create"
            compose.runOnIdle { vm.openAssistant() }
            compose.waitUntil(30_000) { failed }
            settle(vm, fixture)
            assertEquals("Beacon's failed opening asks for no profiles: ${describe(vm, fixture)}", before, asked())
        } finally { watch.cancel(); fixture.assistantLookup = null; fixture.loseNextRequestOf = null }
        beaconOpensIn("default", vm, fixture)
    }

    /** Row 467: the assistant's profile is gone for good. What he had not sent in Beacon, with its file, stands in Beacon's box in the built-in profile, once. */
    @Test(timeout = 180_000) fun unsentWordsOfADeletedAssistantComeAlong() = withColdPhone(setupDone = true) { vm, fixture ->
        startUp(vm, fixture, wizard = false)
        theAssistantIsInCoder(vm)
        beaconOpensIn("coder", vm, fixture)
        val chat = fixture.scope.copy(profile = "coder").session(vm.chat.value.sessionId)
        val file = dev.hermes.android.data.stagedChatFile(java.io.File.createTempFile("row467", ".txt", app.cacheDir).apply { writeText("Row 467") }, "note.txt", "text/plain", chat.key).getJSONObject("file")
        try {
            compose.runOnIdle { vm.composer(TextFieldValue("Words for my assistant")); flow<List<JSONObject>>(vm, "_attachments").value = listOf(file) }
            compose.waitUntil(10_000) { runBlocking { app.cache.read(chat, "draft") }.orEmpty().run { "Words for my assistant" in this && "note.txt" in this } }
            coderIsDeleted(fixture)
            // Hermes said the same more than 90 seconds ago.
            val names = vm.javaClass.getDeclaredField("unclaimedProfiles").apply { isAccessible = true }.get(vm) as dev.hermes.android.data.UnclaimedProfiles
            compose.runOnIdle {
                names.listed(listOf("default")); names.nobody(chat.copy(session = "").key, android.os.SystemClock.elapsedRealtime() - 100_000)
                vm.connect(fixture.scope.origin)
            }
            val moved = runCatching { compose.waitUntil(30_000) { savedAssistant() == "default" } }.isSuccess
            assertTrue("the setting moves: ${savedAssistant()} ${describe(vm, fixture)}", moved)
            settle(vm, fixture)
            repeat(2) {
                beaconOpensIn("default", vm, fixture)
                compose.waitUntil(10_000) { vm.composer.value.text.isNotBlank() }
                assertEquals("Words for my assistant", vm.composer.value.text)
                assertEquals("its file is this chat's now", listOf(fixture.scope.session(vm.chat.value.sessionId).key), vm.attachments.value.map { it.getString("scope_key") })
                assertTrue("nothing waits a second time", vm.chat.value.queued.isEmpty())
                compose.runOnIdle { vm.tab("More") }
            }
            assertTrue("nothing was sent", fixture.requests.none { it.string("method") == "prompt.submit" })
        } finally { fixture.goneProfiles = emptySet(); forgetProfile(chat) }
    }

    /** Row 467: the profile he had open is gone, and the assistant is in another one that still stands. */
    @Test(timeout = 180_000) fun aDeletedProfileLeavesTheAssistantWhereItIs() = afterARestart(assistant = "writer",
        change = { fixture, _ -> fixture.notificationProfiles = listOf("default", "writer") }) { next, fixture, _ ->
        stillSignedIn(next, fixture)
        assertEquals("the assistant stays in its profile", "writer", next.preferences.value.assistantProfile)
        beaconOpensIn("writer", next, fixture)
    }

    /** Row 467: a gone profile never lets another account, or a refused sign-in, in. */
    private fun theSignInEnds(refuse: (NativeExperienceFixture) -> Unit) = afterARestart(
        change = { fixture, _ -> fixture.notificationProfiles = listOf("default"); refuse(fixture) }) { next, fixture, _ ->
        assertTrue("he has to sign in: step=${next.ui.value.setupStep} ${describe(next, fixture)}", !next.ui.value.connected && !next.ui.value.authenticated && next.client == null)
        assertNotEquals("his words are not on screen", "Words I have not sent", next.composer.value.text)
    }
    @Test(timeout = 180_000) fun aGoneProfileDoesNotLetAnotherAccountIn() = theSignInEnds { it.signedInOwner = "another-owner" }
    @Test(timeout = 180_000) fun aGoneProfileDoesNotKeepARefusedSignIn() = theSignInEnds { it.webappRefusesSignIn = true }

    /** Row 467: he types on while the phone moves the profile's things to the new name. */
    // Needs BeaconViewModel.profileRenamed, which 1.2.10 has not: its red run takes a later app.
    @Test(timeout = 120_000) fun wordsTypedWhileTheProfileMovesAreInTheChat() = withColdPhone(setupDone = true) { vm, fixture ->
        withAChatOfCoder(vm, fixture) { chat ->
            fixture.profileReadDelayMs = 0
            val renamed = chat.copy(profile = "writer")
            fun open(it: Scope) = statesUntilOpen(vm, fixture, it.session, "Synthetic conversation for") { vm.openConversation(rowOf(it)) }
            try {
                open(chat)
                compose.waitUntil(30_000) { vm.client?.scope?.profile == "coder" && vm.ui.value.connected && vm.chat.value.projectionReady }
                // The move is held where the notifications follow: his saved words are under the new name by then, and the chat is still on screen.
                val held = app.push.javaClass.getDeclaredField("lock").apply { isAccessible = true }.get(app.push)!!
                synchronized(held) {
                    compose.runOnUiThread {
                        vm.composer(TextFieldValue("Before"))
                        fixture.notificationProfiles = listOf("default", "writer")
                        fixture.addProfileConversation("writer", chat.session, "Coder chat")
                        vm.profileRenamed("coder", "writer")
                    }
                    val deadline = System.nanoTime() + 20_000_000_000L
                    while (runBlocking { app.cache.read(renamed, "draft") } == null && System.nanoTime() < deadline) Thread.sleep(10)
                    assertNotNull("his words so far are under the new name", runBlocking { app.cache.read(renamed, "draft") })
                    compose.runOnUiThread { assertEquals("Before", vm.composer.value.text); vm.composer(TextFieldValue("Before and after")) }
                }
                compose.waitUntil(30_000) { vm.ui.value.run { profile == "writer" && connected } && vm.client?.scope?.profile == "writer" && !selecting(vm) }
                open(renamed)
                val kept = runCatching { compose.waitUntil(10_000) { vm.composer.value.text == "Before and after" } }.isSuccess
                assertTrue("all of it is there, once: '${vm.composer.value.text}', ${describe(vm, fixture)}", kept)
            } finally { forgetProfile(renamed) }
        }
    }

    /** Row 467: the profile gets a new name on the computer while the app is open. [act] is his tap, with the chat's new place. */
    private fun renamedOnTheComputer(vm: BeaconViewModel, fixture: NativeExperienceFixture, elsewhere: Boolean = false, act: (chat: Scope, renamed: Scope) -> Unit) = withAChatOfCoder(vm, fixture) { chat ->
        fixture.profileReadDelayMs = 0
        val renamed = chat.copy(profile = "writer")
        try {
            statesUntilOpen(vm, fixture, chat.session, "Synthetic conversation for") { vm.openConversation(rowOf(chat)) }
            compose.waitUntil(30_000) { vm.client?.scope?.profile == "coder" && vm.ui.value.connected && vm.chat.value.projectionReady }
            compose.runOnIdle { vm.composer(TextFieldValue("Words I have not sent")) }
            if (elsewhere) {
                statesUntilOpen(vm, fixture, "chat-a", "") { vm.openConversation(rowOf(fixture.scope.session("chat-a"))) }
                compose.waitUntil(30_000) { vm.client?.scope?.profile == "default" && vm.ui.value.connected && !selecting(vm) }
            }
            fixture.notificationProfiles = listOf("default", "writer")
            fixture.formerNames = mapOf("writer" to listOf("coder"))
            fixture.addProfileConversation("writer", chat.session, "Coder chat")
            act(chat, renamed)
            val kept = runCatching { compose.waitUntil(10_000) { vm.composer.value.text == "Words I have not sent" } }.isSuccess
            assertTrue("his words are in the chat: '${vm.composer.value.text}', ${describe(vm, fixture)}", kept)
        } finally { forgetProfile(renamed) }
    }

    /** The chat has the same id and the same first words under both names, so only the profile says that the tap has done its work. */
    private fun opensUnderTheNewName(vm: BeaconViewModel, fixture: NativeExperienceFixture, chat: Scope, tap: () -> Unit) {
        assertNotEquals("nothing but the tap moves it", "writer", vm.ui.value.profile)
        val states = statesUntilOpen(vm, fixture, chat.session, "Synthetic conversation for", tap = tap)
        val there = runCatching { compose.waitUntil(20_000) { vm.client?.scope?.profile == "writer" && vm.ui.value.profile == "writer" && vm.chat.value.sessionId == chat.session && !selecting(vm) } }.isSuccess
        assertTrue("the chat opens under the profile's new name: ${describe(vm, fixture)}. States: $states", there)
    }

    @Test(timeout = 120_000) fun aProfileRenamedOnTheComputerHasHisWordsWhenHeTapsItsNewName() = withColdPhone(setupDone = true) { vm, fixture ->
        renamedOnTheComputer(vm, fixture) { chat, renamed ->
            statesUntilOpen(vm, fixture, chat.session, "Synthetic conversation for") { vm.openConversation(rowOf(renamed)) }
            compose.waitUntil(30_000) { vm.client?.scope?.profile == "writer" && vm.ui.value.connected && !selecting(vm) }
        }
    }

    /** Row 467: his list still has the profile's old name when he taps its chat. */
    @Test(timeout = 120_000) fun aTapOnARenamedProfilesOldNameOpensItsChatWithHisWords() = withColdPhone(setupDone = true) { vm, fixture ->
        renamedOnTheComputer(vm, fixture, elsewhere = true) { chat, _ -> opensUnderTheNewName(vm, fixture, chat) { vm.openConversation(rowOf(chat)) } }
    }

    /** Row 467: a talk's state changes in the moment in which the chat has the new name and its rows, with the lines of an earlier talk, are still the old name's. */
    @Test(timeout = 120_000) fun aTalkThatChangesWhileTheProfileMovesLeavesBeaconOpen() = withColdPhone(setupDone = true) { vm, fixture ->
        val said = "Said in an earlier talk"
        fixture.callLines = mapOf("coder-503" to JSONArray().put(json("call_id" to "call-467", "event_id" to "call-467:user:1", "session_id" to "coder-503",
            "role" to "user", "text" to said, "turn_id" to "1", "final" to true)))
        @Suppress("UNCHECKED_CAST")
        val calls = app.calls.javaClass.getDeclaredField("_state").apply { isAccessible = true }.get(app.calls) as MutableStateFlow<dev.hermes.android.voice.CallState>
        val before = calls.value
        fun lines() = vm.chat.value.callMessages.map { it.text }
        try {
            renamedOnTheComputer(vm, fixture, elsewhere = true) { chat, _ ->
                var changed = 0
                // Runs inside the step that gives the chat its new name, before anything is drawn under it.
                val watch = CoroutineScope(Dispatchers.Main.immediate).launch {
                    vm.ui.collect { ui ->
                        if (changed == 0 && ui.profile == "writer" && (any(vm, "sourceScope") as Scope?)?.profile == "writer" && vm.chat.value.raw.string("profile") == "coder") {
                            changed++
                            calls.value = before.copy(routes = listOf(dev.hermes.android.voice.AudioRoute("synthetic-467", "Speaker")))
                        }
                    }
                }
                try { opensUnderTheNewName(vm, fixture, chat) { vm.openConversation(rowOf(chat)) } } finally { watch.cancel() }
                compose.runOnIdle { assertEquals("the talk changed while the old name's rows stood: ${describe(vm, fixture)}", 1, changed) }
                val drawn = runCatching { compose.waitUntil(20_000) { vm.chat.value.raw.string("profile") == "writer" && lines() == listOf(said) } }.isSuccess
                assertTrue("the lines are there under the new name: ${lines()} ${describe(vm, fixture)}", drawn)
            }
        } finally { calls.value = before }
    }

    /** Row 467: the profile with the new name is the assistant's, and he opens Beacon from another one. [settingMoved]: the setting has the new name before the opening finds out. */
    private fun beaconOpensUnderTheNewName(settingMoved: Boolean) = withColdPhone(setupDone = true) { vm, fixture ->
        val setting = stringPreferencesKey("assistant_profile")
        fun lists() = fixture.requests.count { it.string("path") == "/api/profiles" }
        renamedOnTheComputer(vm, fixture, elsewhere = true) { chat, renamed ->
            runBlocking { app.preferences.edit { it[setting] = "coder" } }
            if (settingMoved) fixture.profileReadDelayMs = 1_500
            compose.runOnIdle { vm.openAssistant() }
            if (settingMoved) {
                compose.waitUntil(20_000) { vm.ui.value.run { tab == "Beacon" && profile == "coder" } }
                runBlocking { app.preferences.edit { it[setting] = "writer" } }
            }
            val open = runCatching { compose.waitUntil(30_000) { vm.ui.value.run { tab == "Beacon" && profile == "writer" && !beaconOpening } && vm.client?.scope?.profile == "writer" && vm.isBeaconConversation() && vm.chat.value.projectionReady && !selecting(vm) } }.isSuccess
            fixture.profileReadDelayMs = 0
            assertTrue("Beacon opens under the new name: beaconOpening=${vm.ui.value.beaconOpening} beaconError='${vm.ui.value.beaconError}' profile=${vm.ui.value.profile} lists=${lists()} ${describe(vm, fixture)}", open)
            Thread.sleep(1_000)
            val before = lists()
            Thread.sleep(3_000)
            assertEquals("and the app stays there", before, lists())
            assertEquals("writer" to false, vm.ui.value.run { profile to beaconOpening })
            assertEquals("the setting has the new name", "writer", runBlocking { app.preferences.data.first() }[setting])
            statesUntilOpen(vm, fixture, chat.session, "Synthetic conversation for") { vm.openConversation(rowOf(renamed)) }
        }
    }
    @Test(timeout = 120_000) fun beaconOpensOnceWhenTheAssistantsProfileWasRenamed() = beaconOpensUnderTheNewName(settingMoved = false)
    @Test(timeout = 120_000) fun beaconOpensOnceWhenTheSettingHasTheNewNameFirst() = beaconOpensUnderTheNewName(settingMoved = true)

    private fun standsInWriter(vm: BeaconViewModel, fixture: NativeExperienceFixture, what: String, there: () -> Boolean) {
        val stands = runCatching { compose.waitUntil(40_000) { vm.client?.scope?.profile == "writer" && vm.ui.value.run { profile == "writer" && connected && !newChatOpening } && vm.chat.value.projectionReady && !selecting(vm) && there() } }.isSuccess
        assertTrue("$what: '${vm.composer.value.text}' in ${vm.ui.value.profile}, ${describe(vm, fixture)}", stands)
        Thread.sleep(2_000)
        assertTrue("$what, and it stays: '${vm.composer.value.text}' in ${vm.ui.value.profile}, ${describe(vm, fixture)}", there())
    }
    private fun writersChat(vm: BeaconViewModel, fixture: NativeExperienceFixture, renamed: Scope) {
        fixture.profileReadDelayMs = 0
        statesUntilOpen(vm, fixture, renamed.session, "Synthetic conversation for") { vm.openConversation(rowOf(renamed)) }
    }

    /** Row 467: he taps a chat by the profile's old name and looks at another page before Hermes answers. The page stays, and that chat is the one on the Chat tab. */
    @Test(timeout = 150_000) fun aPageOpenedWhileTheNewNameIsAskedForStays() = withColdPhone(setupDone = true) { vm, fixture ->
        renamedOnTheComputer(vm, fixture, elsewhere = true) { chat, _ ->
            whileTheSwitchRuns(vm, fixture, chat) { vm.tab("More") }
            standsInWriter(vm, fixture, "his page and his chat") { vm.ui.value.tab == "More" && vm.chat.value.sessionId == chat.session }
        }
    }

    /** Row 467: the same, with a new chat he writes in before Hermes answers. */
    @Test(timeout = 150_000) fun aNewChatOpenedWhileTheNewNameIsAskedForKeepsItsWords() = withColdPhone(setupDone = true) { vm, fixture ->
        renamedOnTheComputer(vm, fixture, elsewhere = true) { chat, renamed ->
            whileTheSwitchRuns(vm, fixture, chat) { vm.newChat() }
            compose.waitUntil(3_000) { vm.ui.value.profile == "coder" && vm.ui.value.initialChatReady && vm.chat.value.sessionId.isBlank() }
            compose.runOnIdle { vm.composer(TextFieldValue("Words for a new chat")) }
            standsInWriter(vm, fixture, "his new chat with its words") { vm.chat.value.sessionId.startsWith("new-") && vm.composer.value.text == "Words for a new chat" }
            writersChat(vm, fixture, renamed)
        }
    }

    /**
     * The rows of the phone's database, with their chat and kind, that hold [words], typed no earlier than [since]. [ProjectionCache.read] answers for a private chat from memory.
     * Of any account and kind, but only what was written since then: thousands of rows of earlier cases take longer to decrypt than a case has.
     */
    private fun rowsWith(words: String, since: Long): List<String> = buildList {
        android.database.sqlite.SQLiteDatabase.openDatabase(app.getDatabasePath("hermes-projections.db").path, null, android.database.sqlite.SQLiteDatabase.OPEN_READONLY).use { db ->
            // A larger row does not fit Android's cursor; no box here is near that size.
            db.rawQuery("SELECT key, scope, encrypted FROM projections WHERE updated >= $since AND length(encrypted) < 1000000", null).use { row ->
                while (row.moveToNext()) {
                    val key = row.getString(0)
                    val text = runCatching { String(app.cipher.decrypt(row.getBlob(2), key)) }.getOrDefault("")
                    if (words in text) add("${listOf("draft", "initial-draft", "session", "screens").firstOrNull { key.endsWith(":${it.digest()}") } ?: key} of ${row.getString(1)}")
                }
            }
        }
    }

    /** Row 467: he sends the words of a new chat to the profile by its old name. */
    private fun wordsGoToTheProfile(private: Boolean) = withColdPhone(setupDone = true) { vm, fixture ->
        renamedOnTheComputer(vm, fixture, elsewhere = true) { _, renamed ->
            compose.runOnIdle { if (private) vm.newPrivateChat() else vm.newChat() }
            compose.waitUntil(30_000) { vm.chat.value.run { sessionId.startsWith("new-") && projectionReady && privateChat == private } && !vm.ui.value.newChatOpening && !selecting(vm) }
            val since = System.currentTimeMillis()
            val words = "Words of ${java.util.UUID.randomUUID()} for the other profile"
            compose.runOnIdle { vm.composer(TextFieldValue(words)); vm.chooseComposerProfile("coder") }
            standsInWriter(vm, fixture, "the words are in the profile's new chat") {
                !vm.composerDestination.value.working && vm.chat.value.run { sessionId.startsWith("new-") && privateChat == private } && vm.composer.value.text == words
            }
            // As when he leaves the app.
            runBlocking(Dispatchers.Main) { vm.checkpointNow() }
            if (private) assertEquals("private words are not saved", emptyList<String>(), rowsWith(words, since))
            else assertTrue("ordinary words are saved", rowsWith(words, since).isNotEmpty())
            writersChat(vm, fixture, renamed)
        }
    }
    /** The other profile's box has words too, and both together are too long for one message: his stay in the chat he left. */
    @Test(timeout = 150_000) fun wordsTooLongForTheOtherProfilesBoxAreNotLost() = withColdPhone(setupDone = true) { vm, fixture ->
        startUp(vm, fixture, wizard = false)
        runBlocking { app.cache.write(fixture.scope.copy(profile = "coder"), "initial-draft", Draft("a ".repeat(15_000).trim()).encode(), protected = true) }
        compose.runOnIdle { vm.newChat() }
        compose.waitUntil(30_000) { vm.chat.value.run { sessionId.startsWith("new-") && projectionReady } && !vm.ui.value.newChatOpening && !selecting(vm) }
        val left = fixture.scope.session(vm.chat.value.sessionId)
        val words = "b ".repeat(20_000).trim()
        compose.runOnIdle { vm.composer(TextFieldValue(words)); vm.chooseComposerProfile("coder") }
        compose.waitUntil(60_000) { !vm.composerDestination.value.working }
        assertEquals("coder", vm.ui.value.profile)
        val kept = runBlocking { app.cache.read(left, "draft") }?.let(Draft::decodeStored)?.text.orEmpty()
        assertTrue("his words are in neither box", words in kept || words in vm.composer.value.text)
    }
    @Test(timeout = 150_000) fun wordsForARenamedProfileComeAlong() = wordsGoToTheProfile(private = false)
    @Test(timeout = 150_000) fun privateWordsForARenamedProfileComeAlong() = wordsGoToTheProfile(private = true)

    /** Row 467: he opened Bot Mode from the profile's chat, and it gets its new name before he leaves Bot Mode from another bot. */
    @Test(timeout = 150_000) fun leavingBotModeGoesToTheProfilesNewName() = withColdPhone(setupDone = true) { vm, fixture ->
        renamedOnTheComputer(vm, fixture) { chat, _ ->
            val names = fixture.notificationProfiles; val former = fixture.formerNames
            fixture.notificationProfiles = listOf("default", "coder"); fixture.formerNames = emptyMap()
            compose.runOnIdle { vm.toggleBotMode() }
            compose.waitUntil(20_000) { vm.ui.value.run { botModeEnabled && !botModeSwitching } && vm.botMode.state.value.run { bots.isNotEmpty() && !loading } }
            compose.runOnIdle { vm.openBot(vm.botMode.state.value.bots.first { it.profile == "default" }) }
            compose.waitUntil(30_000) { vm.client?.scope?.profile == "default" && vm.botMode.state.value.run { activeBot?.profile == "default" && !loading } }
            fixture.notificationProfiles = names; fixture.formerNames = former
            compose.runOnIdle { vm.toggleBotMode() }
            standsInWriter(vm, fixture, "back in his chat") { !vm.ui.value.botModeEnabled && vm.chat.value.sessionId == chat.session }
        }
    }

    /** Row 467: the renamed profile is neither the one he has open nor the assistant's. The start follows it after it has connected, before he opens it. */
    @Test(timeout = 180_000) fun theConnectBringsAnotherProfilesWordsToItsNewName() = withColdPhone(setupDone = true) { vm, fixture ->
        renamedOnTheComputer(vm, fixture, elsewhere = true) { _, renamed ->
            compose.runOnIdle { vm.connect(fixture.scope.origin) }
            val moved = runCatching { compose.waitUntil(30_000) { runBlocking { app.cache.read(renamed, "draft") }?.contains("Words I have not sent") == true } }.isSuccess
            assertTrue("his words are under the new name: ${describe(vm, fixture)}", moved)
            assertEquals("and he is where he was", "default", vm.ui.value.profile)
            compose.waitUntil(30_000) { vm.ui.value.connected && !vm.ui.value.loading && !selecting(vm) }
            writersChat(vm, fixture, renamed)
        }
    }

    /** Row 467: the first press on the side button starts Beacon's call, also when it finds out that the assistant's profile has a new name. */
    @Test(timeout = 150_000) fun theFirstPressCallsBeaconUnderTheNewName() = aPressCallsBeacon { vm, fixture, press ->
        renamedOnTheComputer(vm, fixture, elsewhere = true) { _, renamed ->
            theAssistantIsInCoder(vm)
            press("writer")
            writersChat(vm, fixture, renamed)
        }
    }
    /** Row 467: the same after its profile was deleted: one press, no line that it did not open in time. */
    @Test(timeout = 150_000) fun theFirstPressCallsBeaconAfterItsProfileWasDeleted() = aPressCallsBeacon { vm, fixture, press ->
        startUp(vm, fixture, wizard = false)
        theAssistantIsInCoder(vm)
        coderIsDeleted(fixture)
        press("default")
    }
    /** Row 467: Beacon was open in the profile when it was deleted. The press is refused, and Beacon opens where the assistant is now, so the next one calls. */
    @Test(timeout = 150_000) fun aRefusedCallInADeletedProfileOpensBeaconAgain() = aPressCallsBeacon { vm, fixture, press ->
        startUp(vm, fixture, wizard = false)
        theAssistantIsInCoder(vm)
        beaconOpensIn("coder", vm, fixture)
        coderIsDeleted(fixture)
        press("coder")
        val open = runCatching { compose.waitUntil(30_000) { vm.ui.value.run { tab == "Beacon" && profile == "default" && !beaconOpening } && vm.isBeaconConversation() } }.isSuccess
        assertTrue("Beacon opens in default by itself: profile=${vm.ui.value.profile} beaconOpening=${vm.ui.value.beaconOpening} isBeacon=${vm.isBeaconConversation()} refused=${fixture.rejectedRequests.map { it.string("path") }.distinct()} beaconError='${vm.ui.value.beaconError}' ${describe(vm, fixture)}", open)
        press("default")
    }
    private fun aPressCallsBeacon(act: (vm: BeaconViewModel, fixture: NativeExperienceFixture, press: (String) -> Unit) -> Unit) = withColdPhone(setupDone = true) { vm, fixture ->
        InstrumentationRegistry.getInstrumentation().uiAutomation.grantRuntimePermission(app.packageName, android.Manifest.permission.RECORD_AUDIO)
        // As in aCallOfARenamedProfileIsAnsweredAndHisWordsFollow: Hermes says it has a key but sends no token, so no voice provider is reached.
        val voice = dev.hermes.android.data.VoiceKeyStore(app)
        org.junit.Assume.assumeFalse("needs a phone without a voice key", voice.hasKey(voice.settings(fixture.scope.profile).provider))
        val flags = app.getSharedPreferences(dev.hermes.android.data.VoiceKeyStore.PREFS, android.content.Context.MODE_PRIVATE)
        val before = flags.getString("hermes-keys", null)
        fixture.hasVoiceKeys = true
        val asked = java.util.concurrent.CopyOnWriteArrayList<String>()
        val watch = CoroutineScope(Dispatchers.Main.immediate).launch { vm.voiceCallRequest.collect { it?.let { request -> asked += request.scope.profile } } }
        try {
            act(vm, fixture) { profile ->
                asked.clear()
                compose.runOnIdle { vm.callBeacon() }
                val called = runCatching { compose.waitUntil(30_000) { asked.isNotEmpty() } }.isSuccess
                assertTrue("the press becomes a call: notice='${vm.ui.value.notice}' beaconError='${vm.ui.value.beaconError}' ${describe(vm, fixture)}", called)
                assertEquals(profile, asked.first())
                compose.waitUntil(30_000) { !app.calls.state.value.active && app.calls.service == null }
            }
        } finally { watch.cancel(); flags.edit().putString("hermes-keys", before).commit() }
    }

    private fun withANoticeFromBeforeTheRename(elsewhere: Boolean) = withColdPhone(setupDone = true) { vm, fixture ->
        val refs = fixture.refs("coder", "coder-503")
        val source = refs.string("source_ref")
        val event = "row467-notice"
        val service = dev.hermes.android.push.KeepConnectedService
        val original = service.clientFactoryForTest
        try {
            service.clientFactoryForTest = { auth, store -> fixture.freshClientFor(auth, store) }
            renamedOnTheComputer(vm, fixture, elsewhere) { chat, _ ->
                assertTrue(app.push.bindKeepConnectedSource(chat.copy(session = ""), source))
                // The notice as it reached the phone; Hermes has it under the profile's new name by now.
                fixture.incomingNotification = JSONObject(refs.toString()).put("seq", 1).put("event_id", event).put("owner_id", fixture.scope.owner).put("profile", "writer")
                    .put("kind", "completion").put("state", "finished").put("session_id", chat.session).put("reason", "Row 467")
                opensUnderTheNewName(vm, fixture, chat) { vm.handlePush(source, event) }
            }
        } finally {
            service.clientFactoryForTest = original
            app.getSharedPreferences("push-binding", android.content.Context.MODE_PRIVATE).edit().remove("source:${source.digest()}").commit()
        }
    }
    @Test(timeout = 120_000) fun anEarlierNoticeOfARenamedProfileOpensItsChat() = withANoticeFromBeforeTheRename(elsewhere = false)
    @Test(timeout = 120_000) fun anEarlierNoticeOfARenamedProfileOpensItsChatFromAnotherChat() = withANoticeFromBeforeTheRename(elsewhere = true)

    /** Row 467: Keep connected rang a call of the profile, as the release does, and then the profile got its new name. No Beacon is visible here, so no live call starts. */
    private fun withARingFromBeforeTheRename(vm: BeaconViewModel, fixture: NativeExperienceFixture, act: (chat: Scope, source: String, event: String) -> Unit) {
        val refs = fixture.refs("coder", "coder-503")
        val source = refs.string("source_ref")
        val event = java.util.UUID.randomUUID().toString()
        val service = dev.hermes.android.push.KeepConnectedService
        val original = service.clientFactoryForTest
        val prefs = app.getSharedPreferences(service.PREFS, android.content.Context.MODE_PRIVATE)
        val before = prefs.all.toMap()
        val visible = app.calls.uiVisible
        try {
            service.clientFactoryForTest = { auth, store -> fixture.freshClientFor(auth, store) }
            app.calls.uiVisible = false
            renamedOnTheComputer(vm, fixture) { chat, _ ->
                val account = chat.copy(session = "")
                prefs.edit().putBoolean(service.KEY_ENABLED, true).putString(service.KEY_ORIGIN, account.origin).putString(service.KEY_OWNER, account.owner)
                    .putString(service.KEY_NATIVE_PROVIDER, account.nativeProvider).commit()
                val until = System.currentTimeMillis() / 1000 + 40
                val ring = JSONObject(refs.toString()).put("seq", 1).put("event_id", event).put("callback_id", event).put("owner_id", account.owner).put("profile", chat.profile)
                    .put("kind", "incoming_call").put("state", "pending").put("conversation_id", chat.session).put("session_id", chat.session).put("expires_at", until)
                val token = checkNotNull(app.push.prepareKeepConnectedCall(account, ring, System.currentTimeMillis(), android.os.SystemClock.elapsedRealtime())) { "Keep connected takes the call" }
                assertTrue("the call rings", app.push.saveInvitation(dev.hermes.android.voice.IncomingCall(source, event, until, actionToken = token), receiptRequired = true))
                fixture.incomingNotification = JSONObject(ring.toString()).put("profile", "writer")
                act(chat, source, event)
                // Without a voice key on this phone an answered call would ring on; here it is over.
                app.push.discardInvitation(source, event)
            }
        } finally {
            app.push.discardInvitation(source, event)
            app.calls.uiVisible = visible
            service.clientFactoryForTest = original
            prefs.edit().clear().apply {
                before.forEach { (key, value) -> when (value) {
                    is Boolean -> putBoolean(key, value)
                    is String -> putString(key, value)
                    is Long -> putLong(key, value)
                    is Int -> putInt(key, value)
                } }
            }.commit()
            app.getSharedPreferences("push-binding", android.content.Context.MODE_PRIVATE).edit().remove("source:${source.digest()}").commit()
        }
    }
    private fun posted(fixture: NativeExperienceFixture, event: String, action: String) =
        fixture.requests.any { it.string("method") == "POST" && it.string("path").endsWith("/callbacks/$event/$action") }

    @Test(timeout = 120_000) fun aCallOfARenamedProfileIsAnsweredAndHisWordsFollow() = withColdPhone(setupDone = true) { vm, fixture ->
        InstrumentationRegistry.getInstrumentation().uiAutomation.grantRuntimePermission(app.packageName, android.Manifest.permission.RECORD_AUDIO)
        // Without a key anywhere the app opens the key page and Hermes hears nothing. Hermes says it has one but sends no token, so nothing can be opened at a voice provider.
        val voice = dev.hermes.android.data.VoiceKeyStore(app)
        org.junit.Assume.assumeFalse("needs a phone without a voice key", voice.hasKey(voice.settings(fixture.scope.profile).provider))
        val flags = app.getSharedPreferences(dev.hermes.android.data.VoiceKeyStore.PREFS, android.content.Context.MODE_PRIVATE)
        val before = flags.getString("hermes-keys", null)
        fixture.hasVoiceKeys = true
        try { withARingFromBeforeTheRename(vm, fixture) { chat, source, event ->
            opensUnderTheNewName(vm, fixture, chat) { vm.handlePush(source, event, "answer") }
            val answered = runCatching { compose.waitUntil(20_000) { posted(fixture, event, "answer") } }.isSuccess
            assertTrue("Hermes gets the answer: call='${app.calls.state.value.error}', ${describe(vm, fixture)}", answered)
            compose.waitUntil(20_000) { !app.calls.state.value.active }
            assertNull("no call runs", app.calls.service)
        } } finally { flags.edit().putString("hermes-keys", before).commit() }
    }

    @Test(timeout = 120_000) fun aCallOfARenamedProfileIsDeclined() = withColdPhone(setupDone = true) { vm, fixture ->
        withARingFromBeforeTheRename(vm, fixture) { _, source, event ->
            runBlocking { dev.hermes.android.voice.declineIncoming(app, source, event) }
            assertTrue("Hermes hears of it", posted(fixture, event, "decline"))
            assertNull("and it rings no more", app.push.invitation(source, event))
        }
    }

    private fun forgetProfile(chat: Scope) = runBlocking {
        for (id in (1..8).map { "new-$it" } + chat.session) listOf("session", "draft", "running-turn", "client-created-shell").forEach { app.cache.delete(chat.copy(session = id), it) }
        listOf("selected-session", "conversation-index", UNSENT_CHATS_KIND, "initial-draft", "new-chat-shell", "new-chat-attempt", "chat-glances", "beacon-session", "beacon-opening").forEach { app.cache.delete(chat.copy(session = ""), it) }
    }

    /** Row 503: with a saved copy its messages stand before Hermes has answered. */
    @Test(timeout = 120_000) fun aChatOfAnotherProfileStandsAtOnceFromItsSavedCopy() = withColdPhone(setupDone = true) { vm, fixture ->
        withAChatOfCoder(vm, fixture) { chat ->
            runBlocking { app.cache.write(chat, "session", staleSnapshot(fixture).put("session_id", chat.session).put("profile", chat.profile).toString()) }
            val states = statesUntilOpen(vm, fixture, chat.session, "Synthetic conversation for coder") { vm.openConversation(rowOf(chat)) }
            noNewChatPage(states)
            assertTrue("its saved messages stand first, and nothing can be sent yet: $states", states.any { "chat='${chat.session}'" in it && "rows=0" !in it && "ready=false" in it })
        }
    }

    /** Row 503: the receipt of an ended call opens its chat by the same way. */
    @Test(timeout = 120_000) fun anEndedCallOfAnotherProfileOpensWithoutANewChatPage() = withColdPhone(setupDone = true) { vm, fixture ->
        withAChatOfCoder(vm, fixture) { chat ->
            noNewChatPage(statesUntilOpen(vm, fixture, chat.session, "Synthetic conversation for coder") {
                vm.tab("Tasks")
                vm.openEndedCall(dev.hermes.android.voice.CallState(callId = "call-503", conversationScope = chat))
            })
            assertEquals("on the Chat tab", "Chat", vm.ui.value.tab)
        }
    }

    /** Row 503: Hermes refuses the switch to the call's chat. He is back on the page he came from. */
    @Test(timeout = 120_000) fun aRefusedSwitchGoesBackToThePageHeCameFrom() = withColdPhone(setupDone = true) { vm, fixture ->
        withAChatOfCoder(vm, fixture) { chat ->
            fixture.profileCatalogUnavailable = true
            try {
                compose.runOnIdle { vm.tab("Tasks"); vm.openEndedCall(dev.hermes.android.voice.CallState(callId = "call-503", conversationScope = chat)) }
                compose.waitUntil(20_000) { vm.ui.value.error.isNotBlank() && vm.ui.value.profile == fixture.scope.profile }
                assertEquals("the page and its chat: ${describe(vm, fixture)}", "Tasks" to "chat-a", vm.ui.value.tab to vm.chat.value.sessionId)
            } finally { fixture.profileCatalogUnavailable = false }
        }
    }

    /** Row 498: he types on while this phone still reads the other profile's page, and Hermes refuses the switch. Every letter stands, with the cursor where he left it. */
    @Test(timeout = 120_000) fun aRefusedSwitchKeepsWhatHeTypedAfterTheTap() = withColdPhone(setupDone = true) { vm, fixture ->
        withAChatOfCoder(vm, fixture) {
            fixture.profileCatalogUnavailable = true
            val typed = TextFieldValue("Typed on after the tap", TextRange(8))
            try {
                compose.runOnIdle {
                    vm.composer(TextFieldValue("Typed"))
                    vm.switchProfile("coder")
                    assertEquals("his page still stands: ${describe(vm, fixture)}", fixture.scope.profile, vm.ui.value.profile)
                    vm.composer(typed)
                }
                compose.waitUntil(20_000) { vm.ui.value.profile == "coder" }
                compose.waitUntil(20_000) { vm.ui.value.error.isNotBlank() && vm.ui.value.profile == fixture.scope.profile }
                assertEquals("his chat and all his letters: ${describe(vm, fixture)}", "chat-a" to typed, vm.chat.value.sessionId to vm.composer.value)
            } finally { fixture.profileCatalogUnavailable = false }
        }
    }

    /**
     * Row 498: he opens a new page while this phone still reads the other profile's, and Hermes refuses the switch. The old chat stands with the words of the tap, or the page
     * with its own. What he wrote on the page is never in the old chat's box. Private words come back in the next private chat, and are saved nowhere.
     */
    private fun aRefusedSwitchKeepsThePageApart(private: Boolean) = withColdPhone(setupDone = true) { vm, fixture ->
        withAChatOfCoder(vm, fixture) {
            // The Private chat switch stands over an empty chat only.
            if (private) {
                compose.runOnIdle { vm.newChat() }
                compose.waitUntil(30_000) { vm.chat.value.run { sessionId.startsWith("new-") && projectionReady } && !vm.ui.value.newChatOpening && !selecting(vm) }
            }
            val old = fixture.scope.session(vm.chat.value.sessionId)
            val since = System.currentTimeMillis()
            val words = "Written on the page ${java.util.UUID.randomUUID()}"
            fixture.profileCatalogUnavailable = true
            try {
                compose.runOnIdle {
                    vm.composer(TextFieldValue("Typed"))
                    vm.switchProfile("coder")
                    if (private) vm.newPrivateChat() else vm.newChat()
                    assertEquals("his new page stands, still in the old profile: ${describe(vm, fixture)}", Triple(old.profile, "", private),
                        Triple(vm.ui.value.profile, vm.chat.value.sessionId, vm.chat.value.privateChat))
                    vm.composer(TextFieldValue(words))
                }
                compose.waitUntil(20_000) { vm.ui.value.profile == "coder" }
                compose.waitUntil(20_000) { vm.ui.value.error.isNotBlank() && vm.ui.value.profile == old.profile }
                compose.waitUntil(20_000) { !vm.ui.value.newChatOpening && !selecting(vm) }
                // As when he leaves the app.
                runBlocking(Dispatchers.Main) { vm.checkpointNow() }
                val box = runBlocking { app.cache.read(old, "draft") }?.let { Draft.decode(it).text }.orEmpty()
                assertFalse("the old chat's box has what he wrote on the page: ${describe(vm, fixture)}", words in box)
                val stands = vm.chat.value.privateChat to vm.composer.value.text
                if (vm.chat.value.sessionId == old.session) assertEquals("the old chat with the words of the tap: ${describe(vm, fixture)}", false to "Typed", stands)
                else assertEquals("the page he opened with its own words: ${describe(vm, fixture)}", private to words, stands)
                if (private) {
                    compose.runOnIdle { vm.newPrivateChat() }
                    val back = runCatching { compose.waitUntil(30_000) { vm.chat.value.privateChat && words in vm.composer.value.text && !vm.ui.value.newChatOpening && !selecting(vm) } }.isSuccess
                    assertTrue("the next private chat has his words: '${vm.composer.value.text}' ${describe(vm, fixture)}", back)
                    runBlocking(Dispatchers.Main) { vm.checkpointNow() }
                    assertEquals("private words are not saved", emptyList<String>(), rowsWith(words, since))
                }
            } finally { fixture.profileCatalogUnavailable = false }
        }
    }
    @Test(timeout = 120_000) fun aRefusedSwitchKeepsANewPageApart() = aRefusedSwitchKeepsThePageApart(private = false)
    @Test(timeout = 120_000) fun aRefusedSwitchKeepsAPrivatePageApart() = aRefusedSwitchKeepsThePageApart(private = true)

    /** Row 498: this phone cannot read which chat the other profile had open. His page, its client and his words stay, and what he types is saved with his chat. */
    @Test(timeout = 120_000) fun aSwitchThisPhoneCannotReadLeavesHisPage() = withColdPhone(setupDone = true) { vm, fixture ->
        withAChatOfCoder(vm, fixture) { chat ->
            compose.runOnIdle { vm.composer(TextFieldValue("Typed before")) }
            whileTheStoreCannotRead(chat.copy(session = ""), "selected-session") {
                compose.runOnIdle { vm.switchProfile("coder") }
                compose.waitUntil(20_000) { vm.ui.value.error.isNotBlank() }
            }
            assertEquals("his page and its client: ${describe(vm, fixture)}", listOf("default", "default", "chat-a", "Typed before"),
                listOf(vm.ui.value.profile, vm.client?.scope?.profile, vm.chat.value.sessionId, vm.composer.value.text))
            compose.runOnIdle { vm.composer(TextFieldValue("Typed before and after")) }
            val saved = runCatching { compose.waitUntil(10_000) { savedBoxes(fixture, "chat-a") == listOf("Typed before and after") } }.isSuccess
            assertTrue("saved with his chat: ${savedBoxes(fixture, "chat-a")}", saved)
        }
    }

    /** Row 498: his words stand on a chat that is gone, and a notice of another profile opens. What he still types on the old page is not saved as that profile's. */
    @Test(timeout = 120_000) fun aNoticeWithinTheSameAccountKeepsUnfinishedSetup() = withColdPhone(setupDone = true) { vm, fixture ->
        withAChatOfCoder(vm, fixture) { chat ->
            fixture.profileReadDelayMs = 0
            withANoticeOfChatC(vm, fixture, chat) { tap ->
                compose.runOnIdle {
                    flow<AppState>(vm, "_ui").value = vm.ui.value.copy(setupWizard = true, setupComplete = false, setupStep = "voice-key")
                    tap()
                }
                compose.waitUntil(30_000) { vm.ui.value.profile == chat.profile && any(vm, "pushOpening") == null }
                assertTrue(vm.ui.value.setupWizard)
                assertEquals("voice-key", vm.ui.value.setupStep)
            }
        }
    }

    @Test(timeout = 120_000) fun aRefusedNoticeHereLeavesTheInstalledChatWritable() = refusedNoticeHere(pinned = false)
    @Test(timeout = 120_000) fun aPrunedNoticeHereLeavesTheInstalledChatWritable() = refusedNoticeHere(pinned = true)

    private fun refusedNoticeHere(pinned: Boolean) = withColdPhone(setupDone = true) { vm, fixture ->
        openHistoryOverChatA(vm, fixture)
        withANoticeOfChatC(vm, fixture) {
            val original = vm.client
            val reached = CompletableDeferred<Unit>()
            val install = CompletableDeferred<Unit>()
            fixture.incomingNotification!!.put("kind", "incoming_call").put("state", "expired")
            try {
                compose.runOnIdle {
                    vm.beforeClientInstallForTest = { reached.complete(Unit); install.await() }
                    vm.handlePush("row498-notice-source", "row498-notice", kind = "incoming_call")
                }
                runBlocking { withTimeout(20_000) { reached.await() } }
                whileTheStoreIsHeld {
                    install.complete(Unit)
                    compose.waitUntil(10_000) { vm.client !== original && vm.client?.scope == fixture.scope }
                    compose.runOnIdle {
                        assertFalse(vm.chat.value.projectionReady)
                        vm.handlePush("row498-notice-source", "refused-here", pinnedRequestId = if (pinned) "gone" else null)
                    }
                }
                compose.waitUntil(30_000) { any(vm, "pushOpening") == null }
                assertEquals("only an unpinned refusal tries the full open", if (pinned) 1 else 2,
                    fixture.requests.count { it.string("path").endsWith("/notifications/events/refused-here") })
                if (pinned) assertEquals(PROMPT_ENDED_NOTICE, vm.ui.value.notice) else assertTrue(vm.ui.value.error.isNotBlank())
                compose.waitUntil(30_000) { vm.chat.value.run { sessionId == "chat-c" && projectionReady } }
                assertEquals(fixture.scope.session("chat-c"), vm.authenticatedScope())
                compose.runOnIdle {
                    vm.composer(TextFieldValue("After the refusal"))
                    assertEquals("After the refusal", vm.composer.value.text)
                    vm.send()
                }
                goesOutOnce(vm, fixture, "After the refusal")
            } finally { install.complete(Unit); compose.runOnIdle { vm.beforeClientInstallForTest = null } }
        }
    }

    @Test(timeout = 120_000) fun aNoticeKeepsItsListedHeadingUntilTheChatReadReturns() = withColdPhone(setupDone = true) { vm, fixture ->
        openHistoryOverChatA(vm, fixture)
        withANoticeOfChatC(vm, fixture) {
            fixture.incomingNotification!!.put("kind", "incoming_call").put("state", "expired")
            fixture.holdMessagesOf = "chat-c"
            forgetChatC(fixture) // Beacon may have read the listed chat ahead before its reads were held.
            try {
                compose.runOnIdle {
                    vm.beforeClientInstallForTest = {
                        fixture.holdNextSessionList.set(true)
                        flow<AppState>(vm, "_ui").value = vm.ui.value.copy(sessions = listOf(json("session_id" to "chat-c", "title" to "Listed heading")))
                    }
                    vm.handlePush("row498-notice-source", "row498-notice", kind = "incoming_call")
                }
                assertTrue(fixture.messagesHeld.await(20, java.util.concurrent.TimeUnit.SECONDS))
                val opening = runCatching { compose.waitUntil(5_000) { vm.chat.value.run { sessionId == "chat-c" && reading } } }.isSuccess
                assertTrue("chat-c is being read; " + vm.chat.value.run { "id=$sessionId reading=$reading title=$title rows=${messages.size} saved=${raw.length()} status=$status" }, opening)
                assertEquals("Listed heading", vm.chat.value.title)
            } finally {
                fixture.releaseMessages.countDown()
                fixture.releaseSessionList.countDown()
                compose.runOnIdle { vm.beforeClientInstallForTest = null }
            }
            compose.waitUntil(20_000) { vm.chat.value.projectionReady && vm.chat.value.title == "Third chat" }
        }
    }

    @Test(timeout = 120_000) fun theSecondNoticeWaitsForItsOwnProfileOnScreen() = secondNotice()
    @Test(timeout = 120_000) fun aPrunedSecondNoticeFinishesTheInstalledProfile() = secondNotice(pruned = true)
    @Test(timeout = 120_000) fun aFailedSecondBootstrapFinishesTheInstalledProfile() = secondNotice(failBootstrap = true)

    private fun secondNotice(pruned: Boolean = false, failBootstrap: Boolean = false) = withColdPhone(setupDone = true) { vm, fixture ->
        withAChatOfCoder(vm, fixture) { chat ->
            fixture.profileReadDelayMs = 0
            withANoticeOfChatC(vm, fixture, chat) { tap ->
                val reached = CompletableDeferred<Unit>()
                val install = CompletableDeferred<Unit>()
                try {
                    compose.runOnIdle {
                        vm.beforeClientInstallForTest = { if (reached.complete(Unit)) install.await() }
                        tap()
                    }
                    runBlocking { withTimeout(20_000) { reached.await() } }
                    whileTheStoreIsHeld {
                        install.complete(Unit)
                        compose.waitUntil(10_000) { vm.client?.scope?.profile == chat.profile }
                        compose.runOnIdle {
                            assertEquals(fixture.scope.profile, vm.ui.value.profile)
                            if (failBootstrap) fixture.cue = { path ->
                                if (path == "/api/auth/me") 503 to JSONObject().put("detail", "Synthetic bootstrap refusal") else null
                            }
                            if (pruned) vm.handlePush("row498-notice-source", "missing-second-notice", pinnedRequestId = "gone") else tap()
                        }
                    }
                    compose.waitUntil(30_000) { any(vm, "pushOpening") == null }
                    if (pruned) assertEquals(PROMPT_ENDED_NOTICE, vm.ui.value.notice)
                    if (failBootstrap) {
                        assertTrue(vm.ui.value.error.isNotBlank())
                        fixture.cue = null
                    }
                    assertEquals(chat.profile, vm.ui.value.profile)
                    assertEquals(chat.copy(session = ""), vm.client?.scope)
                    assertEquals(chat.profile, vm.ui.value.bootstrap.string("profile"))
                    assertFalse(vm.ui.value.setupWizard || vm.ui.value.signInLapsed)
                    compose.waitUntil(30_000) { vm.chat.value.sessionId == chat.session && vm.chat.value.projectionReady }
                    assertEquals(chat, vm.authenticatedScope())
                } finally { fixture.cue = null; install.complete(Unit); compose.runOnIdle { vm.beforeClientInstallForTest = null } }
            }
        }
    }

    @Test(timeout = 120_000) fun aNoticeHereClosesOnlyCompletedSetup() = withColdPhone(setupDone = true) { vm, fixture ->
        openHistoryOverChatA(vm, fixture)
        val client = vm.client
        withANoticeOfChatC(vm, fixture) { tap ->
            compose.runOnIdle { vm.reopenSetupWizard(); assertTrue(vm.ui.value.setupWizard) }
            awaitSavedSetup(active = true)
            compose.runOnIdle { tap() }
            compose.waitUntil(20_000) { vm.chat.value.sessionId == "chat-c" && any(vm, "pushOpening") == null }
            assertFalse(vm.ui.value.setupWizard)
            awaitSavedSetup(active = false)
            compose.runOnIdle {
                flow<AppState>(vm, "_ui").value = vm.ui.value.copy(setupWizard = true, setupComplete = false, setupStep = "voice-key")
                tap()
            }
            compose.waitUntil(20_000) { any(vm, "pushOpening") == null }
            assertTrue(vm.ui.value.setupWizard)
            assertEquals("voice-key", vm.ui.value.setupStep)
            assertTrue(vm.client === client)
        }
    }

    private fun awaitSavedSetup(active: Boolean) = compose.waitUntil(10_000) {
        val prefs = runBlocking { app.preferences.data.first() }
        prefs[booleanPreferencesKey("setup_active")] == active &&
            prefs[stringPreferencesKey("setup_step")] == (if (active) "connect" else "done") &&
            (prefs[stringPreferencesKey("setup_origin")] != null) == active
    }

    @Test(timeout = 120_000) fun aFullNoticeAlsoClosesReopenedSetupOnDisk() = withColdPhone(setupDone = true) { vm, fixture ->
        withAChatOfCoder(vm, fixture) { chat ->
            withANoticeOfChatC(vm, fixture, chat) { tap ->
                compose.runOnIdle { vm.reopenSetupWizard() }
                awaitSavedSetup(active = true)
                compose.runOnIdle { tap() }
                compose.waitUntil(30_000) { vm.ui.value.profile == chat.profile && any(vm, "pushOpening") == null }
                assertFalse(vm.ui.value.setupWizard)
                awaitSavedSetup(active = false)
            }
        }
    }

    @Test(timeout = 120_000) fun aNewerNoticeHereWinsAgainstASlowOtherProfile() = withColdPhone(setupDone = true) { vm, fixture ->
        withAChatOfCoder(vm, fixture) { chat ->
            fixture.profileReadDelayMs = 0
            withANoticeOfChatC(vm, fixture, chat) { earlier ->
                fixture.holdNextNoticeDetail.set(true)
                val first = compose.runOnIdle { earlier(); any(vm, "pushOpening") as Job }
                try {
                    assertTrue(fixture.noticeDetailHeld.await(20, java.util.concurrent.TimeUnit.SECONDS))
                    val held = fixture.incomingNotification
                    withANoticeOfChatC(vm, fixture, fixture.scope.session("chat-b"), "newer-notice-source") { later ->
                        compose.runOnIdle { later() }
                        compose.waitUntil(20_000) { vm.chat.value.sessionId == "chat-b" && any(vm, "pushOpening") == null }
                    }
                    fixture.incomingNotification = held
                } finally { fixture.releaseNoticeDetail.countDown() }
                compose.waitUntil(20_000) { first.isCompleted }
                assertEquals(fixture.scope, vm.client?.scope)
                assertEquals("chat-b", vm.chat.value.sessionId)
            }
        }
    }

    @Test(timeout = 150_000) fun aNoticeOfAnotherProfileSavesNoWordsOfAChatThatCannotOpen() = withColdPhone(setupDone = true) { vm, fixture ->
        withAChatOfCoder(vm, fixture) { chat ->
            val foreign = chat.copy(session = "chat-b")
            val reached = CompletableDeferred<Unit>()
            val install = CompletableDeferred<Unit>()
            fun opens(id: String, shown: () -> Boolean) {
                compose.runOnIdle { vm.openById(id) }
                assertSoon("$id opens", vm, fixture) { vm.chat.value.sessionId == id && shown() && !selecting(vm) }
            }
            withANoticeOfChatC(vm, fixture, chat) { tapNotice ->
                try {
                    opens("chat-b") { vm.chat.value.projectionReady }
                    compose.runOnIdle { vm.composer(TextFieldValue("Written before it was deleted")) }
                    opens("chat-a") { vm.chat.value.projectionReady }
                    fixture.deleteOnHermes("chat-b")
                    opens("chat-b") { vm.chat.value.confirmedDeleted }
                    assertEquals("Chat unavailable · draft kept", vm.chat.value.status)
                    compose.runOnIdle {
                        vm.beforeClientInstallForTest = { if (reached.complete(Unit)) install.await() }
                        tapNotice()
                    }
                    runBlocking { withTimeout(20_000) { reached.await() } }
                    whileTheStoreIsHeld {
                        install.complete(Unit)
                        compose.waitUntil(10_000) { vm.client?.scope?.profile == "coder" }
                        compose.runOnIdle {
                            assertEquals("the old page still stands: ${describe(vm, fixture)}", "chat-b", vm.chat.value.sessionId)
                            vm.composer(TextFieldValue("Written before it was deleted, and on"))
                        }
                        // Past the pause before a save.
                        Thread.sleep(500)
                    }
                    theTappedChatOpensAndStays(vm, fixture, chat.session, "Synthetic conversation for coder")
                    assertNull("nothing of it is the other profile's", runBlocking { app.cache.read(foreign, "draft") })
                    assertEquals("what he had written stays with his chat", listOf("Written before it was deleted"), savedBoxes(fixture, "chat-b"))
                } finally {
                    install.complete(Unit)
                    compose.runOnIdle { vm.beforeClientInstallForTest = null }
                    runBlocking { app.cache.delete(foreign, "draft") }
                }
            }
        }
    }

    /** 110: Beacon was closed, and a bubble or a notice of another profile opens it. The start it ends is no failed one, so no bar says Hermes is out of reach. */
    @Test(timeout = 120_000) fun aNoticeThatEndsTheStartShowsNoOfflineBar() = withColdPhone(setupDone = true) { vm, fixture ->
        withAChatOfCoder(vm, fixture) { chat ->
            iconPreferences(fixture)
            fixture.profileReadDelayMs = 0
            val started = CompletableDeferred<Unit>(); val ended = CompletableDeferred<Unit>(); val go = CompletableDeferred<Unit>()
            val next = compose.runOnIdle { iconStart(fixture).also { model ->
                model.startsHome = false; openSection.value = ""
                model.beforeClientInstallForTest = { if (started.complete(Unit)) awaitCancellation() }
                model.beforeDeferredConnectForTest = { ended.complete(Unit); go.await() }
            } }
            withANoticeOfChatC(next, fixture, chat) { tap ->
                compose.waitUntil("the start is under way", 20_000) { started.isCompleted }
                compose.runOnIdle { tap() }
                compose.waitUntil("the notice ends the start", 20_000) { ended.isCompleted && !next.ui.value.loading }
                assertFalse("the start is over before the notice's chat stands", next.ui.value.connected)
                Thread.sleep(1_500); compose.waitForIdle()
                var bar = compose.onAllNodesWithTag("beacon-offline-banner").fetchSemanticsNodes().isNotEmpty()
                go.complete(Unit)
                compose.waitUntil(30_000) {
                    bar = bar || compose.onAllNodesWithTag("beacon-offline-banner").fetchSemanticsNodes().isNotEmpty()
                    next.ui.value.connected && next.chat.value.sessionId == chat.session
                }
                assertFalse("the bar on the way to the chat", bar)
            }
        }
    }

    /** Row 498: this phone cannot read whether Bot Mode was on. The notice of another profile still opens its chat, with a box he can type in. */
    @Test(timeout = 120_000) fun aNoticeOpensItsChatWhenBotModeCannotBeRead() = withColdPhone(setupDone = true) { vm, fixture ->
        withAChatOfCoder(vm, fixture) { chat -> withANoticeOfChatC(vm, fixture, chat) { tapNotice ->
            whileTheStoreCannotRead(fixture.scope.copy(profile = "default", session = ""), "bot-mode-return") {
                compose.runOnIdle(tapNotice)
                theTappedChatOpensAndStays(vm, fixture, chat.session, "Synthetic conversation for coder")
            }
        } }
    }

    /** The tapped chat of the other profile stands and Hermes has not confirmed the switch yet: [then] is what he does there. */
    private fun whileTheSwitchRuns(vm: BeaconViewModel, fixture: NativeExperienceFixture, chat: Scope, then: () -> Unit) {
        fixture.profileReadDelayMs = 4_000
        compose.runOnIdle { vm.openConversation(rowOf(chat)) }
        compose.waitUntil(20_000) { vm.ui.value.profile == "coder" && vm.chat.value.sessionId == chat.session }
        compose.runOnIdle { assertFalse("nothing can be sent before Hermes has confirmed", vm.chat.value.projectionReady); then() }
    }

    /** A profile never opened on this phone, whose first chat Hermes has not made yet: what he types there outlives a look at another chat. */
    @Test(timeout = 150_000) fun wordsTypedBeforeTheFirstChatOfAProfileAreKept() = withColdPhone(setupDone = true) { vm, fixture ->
        withAChatOfCoder(vm, fixture) { chat ->
            fixture.holdCreateAcknowledgement = true
            try {
                compose.runOnIdle { vm.switchProfile("coder") }
                hermesHoldsItsAnswer(vm, fixture)
                compose.onNodeWithTag("message-input").performTextReplacement("Typed on the new page")
                compose.waitForIdle()
                assertEquals("no chat stands yet: ${describe(vm, fixture)}", "" to "Typed on the new page", vm.chat.value.sessionId to vm.composer.value.text)
                compose.runOnIdle { vm.openById(chat.session) }
                theTappedChatOpensAndStays(vm, fixture, chat.session, "Synthetic conversation for coder")
            } finally { fixture.releaseCreateAcknowledgement() }
            compose.runOnIdle { vm.newChat() }
            opensAnotherEmptyChat(vm, fixture, than = "")
            assertEquals("his words are there: ${describe(vm, fixture)}", "Typed on the new page", vm.composer.value.text)
        }
    }

    /** ... and New chat tapped in that other chat before Hermes has answered: the page comes at once and takes the chat Hermes is making. */
    @Test(timeout = 150_000) fun newChatTappedWhileTheFirstOneIsStillMadeOpensThatOne() = newChatTakesTheOneStillMade(taps = 1)
    /** ... also when he looks at that chat once more and taps New chat again. */
    @Test(timeout = 150_000) fun newChatTappedTwiceWhileTheFirstOneIsStillMadeOpensThatOne() = newChatTakesTheOneStillMade(taps = 2)
    private fun newChatTakesTheOneStillMade(taps: Int) = withColdPhone(setupDone = true) { vm, fixture ->
        withAChatOfCoder(vm, fixture) { chat ->
            fun creates() = fixture.requests.count { it.string("method") == "session.create" }
            fixture.holdCreateAcknowledgement = true
            val shown = ArrayList<String>()
            var asked = 0
            try {
                compose.runOnIdle { vm.switchProfile("coder") }
                hermesHoldsItsAnswer(vm, fixture)
                compose.onNodeWithTag("message-input").performTextReplacement("Typed on the new page")
                asked = creates()
                repeat(taps) {
                    compose.runOnIdle { vm.openById(chat.session) }
                    theTappedChatOpensAndStays(vm, fixture, chat.session, "Synthetic conversation for coder")
                    compose.runOnIdle { vm.newChat(); shown += vm.chat.value.sessionId }
                }
            } finally { fixture.releaseCreateAcknowledgement() }
            opensAnotherEmptyChat(vm, fixture, than = "")
            assertEquals("the page came with each tap", List(taps) { "" }, shown)
            assertEquals("Hermes was asked for no other chat", asked, creates())
            assertEquals("his words are there: ${describe(vm, fixture)}", "Typed on the new page", vm.composer.value.text)
        }
    }

    /** New chat is asked for over chat A and Hermes holds its answer. [made] says how often a chat was asked for, and which new ones Hermes has. */
    private fun whileANewChatIsMade(vm: BeaconViewModel, fixture: NativeExperienceFixture, private: Boolean = false, opens: (BeaconViewModel) -> Unit = { if (private) it.newPrivateChat() else it.newChat() }, block: (asked: () -> Int, made: () -> Set<String>) -> Unit) {
        openHistoryOverChatA(vm, fixture)
        val before = fixture.sessions.keys.toSet()
        fun creates() = fixture.requests.count { it.string("method") == "session.create" }
        val asked = creates()
        fixture.holdCreateAcknowledgement = true
        try {
            compose.runOnIdle { opens(vm) }
            hermesHoldsItsAnswer(vm, fixture)
            block({ creates() - asked }, { fixture.sessions.keys - before })
        } finally { fixture.releaseCreateAcknowledgement() }
    }
    /** Ask Beacon on a result in the Inbox, with the page of the new chat behind it. */
    private fun asksFromTheInbox(vm: BeaconViewModel) {
        val item = dev.hermes.android.data.NativeInboxItem("chat-b", "job-1", "Synthetic delivery", 1_700_000_000.0, "Synthetic preview line", unread = false, running = false)
        try {
            compose.runOnIdle { vm.tab("Tasks"); vm.storeData(INBOX_DATA_KEY, inboxJson(dev.hermes.android.data.NativeInboxPage(listOf(item), 0))); openSection.value = "Inbox" }
            compose.onNodeWithTag("inbox-ask:chat-b").performClick()
        } finally { compose.runOnIdle { openSection.value = "" } }
    }
    /** Row 498: he left the page of a new chat for Tasks before Hermes had made it, and asks about a result there. The quoted words stand in that chat, and Hermes makes no other. */
    @Test(timeout = 150_000) fun askingFromTheInboxWhileANewChatIsMadeQuotesInThatChat() = withColdPhone(setupDone = true) { vm, fixture ->
        whileANewChatIsMade(vm, fixture) { asked, _ ->
            asksFromTheInbox(vm)
            fixture.releaseCreateAcknowledgement()
            opensAnotherEmptyChat(vm, fixture, than = "")
            assertSoon("the quoted words stand in the box", vm, fixture) { "> Synthetic preview line" in vm.composer.value.text }
            assertEquals("one chat was asked for", 1, asked())
        }
    }
    /** ... and Hermes' answer never comes: the card stands at once, his quoted words beside it, and Retry asks for the chat Hermes made after all. */
    @Test(timeout = 150_000) fun aNewChatWhoseAnswerIsLostShowsTheCardAtOnceAndRetryOpensThatChat() = withColdPhone(setupDone = true) { vm, fixture ->
        whileANewChatIsMade(vm, fixture) { asked, made ->
            asksFromTheInbox(vm)
            fixture.dropHeldAcknowledgements()
            theCardStands(vm, fixture)
            assertSoon("the quoted words stand beside the card", vm, fixture) { "> Synthetic preview line" in vm.composer.value.text }
            assertEquals("Hermes was not asked a second time before Retry", 1, asked())
            compose.runOnIdle { vm.retryInitialChat() }
            opensAnotherEmptyChat(vm, fixture, than = "")
            assertEquals("Hermes has one new chat: ${describe(vm, fixture)}", setOf(vm.chat.value.sessionId), made())
            assertTrue("the words came along: ${describe(vm, fixture)}", "> Synthetic preview line" in vm.composer.value.text)
        }
    }
    /** ... New chat tapped again in another chat, and the connection is made anew before Hermes answered: the page gets the chat Hermes made for the first tap. */
    @Test(timeout = 150_000) fun aReconnectWhileTheNextNewPageWaitsLeavesNoSecondChat() = withColdPhone(setupDone = true) { vm, fixture ->
        whileANewChatIsMade(vm, fixture) { _, made ->
            compose.runOnIdle { vm.openById("chat-b") }
            theTappedChatOpensAndStays(vm, fixture)
            compose.runOnIdle { vm.newChat() }
            fixture.holdCreateAcknowledgement = false
            compose.runOnIdle { vm.connect(fixture.scope.origin) }
            opensAnotherEmptyChat(vm, fixture, than = "")
            assertEquals("Hermes has one new chat: ${describe(vm, fixture)}", setOf(vm.chat.value.sessionId), made())
        }
    }
    /** ... Hermes refused the first chat at the start, and he got one with New chat and wrote in it. A thread he asks for on a later page that could not open is the only chat made then. */
    @Test(timeout = 180_000) fun aRefusedFirstChatIsNotAskedForAgainWithALaterThread() = withColdPhone(setupDone = true) { vm, fixture ->
        fixture.failNextCreate = 500 to "Synthetic refusal"
        startUp(vm, fixture, wizard = false)
        theCardStands(vm, fixture)
        compose.runOnIdle { vm.openById("chat-b") }
        theTappedChatOpensAndStays(vm, fixture)
        compose.runOnIdle { vm.newChat() }
        opensAnotherEmptyChat(vm, fixture, than = "")
        val first = vm.chat.value.sessionId
        compose.runOnIdle { vm.composer(TextFieldValue("Hello")); vm.send() }
        goesOutOnce(vm, fixture, "Hello")
        fixture.failNextCreate = 500 to "Synthetic refusal"
        compose.runOnIdle { vm.newChat() }
        theCardStands(vm, fixture)
        fun creates() = fixture.requests.count { it.string("method") == "session.create" }
        val asked = creates()
        compose.runOnIdle { vm.newThread("Synthetic trip") }
        opensAnotherEmptyChat(vm, fixture, than = first)
        assertSoon("the thread he named", vm, fixture) { vm.chat.value.title == "Synthetic trip" }
        assertEquals("one chat was asked for: ${describe(vm, fixture)}", asked + 1, creates())
    }
    /** ... Hermes' answer about the first chat was lost, so Beacon knows no empty chat. New chat here in a project asks for that project's chat alone, with the words of the page. */
    @Test(timeout = 180_000) fun newChatHereAfterALostFirstChatAsksForTheProjectsChatOnly() = withColdPhone(setupDone = true) { vm, fixture ->
        fixture.loseNextCreateAnswer = true
        startUp(vm, fixture, wizard = false)
        theCardStands(vm, fixture)
        compose.runOnIdle { vm.composer(TextFieldValue("Typed on the page")) }
        val before = fixture.sessions.keys.toSet()
        fun creates() = fixture.requests.filter { it.string("method") == "session.create" }.map { it.getJSONObject("params").string("project_id") }
        val asked = creates().size
        fixture.holdCreateAcknowledgement = true
        try {
            compose.runOnIdle { vm.more("Projects"); vm.newChat(JSONObject().put("project_id", "p_synthetic").put("workspace", "C:/synthetic-workspace")) }
            hermesHoldsItsAnswer(vm, fixture)
            assertEquals("the project's chat is what Hermes is asked for", listOf("p_synthetic"), creates().drop(asked))
        } finally { fixture.releaseCreateAcknowledgement() }
        opensAnotherEmptyChat(vm, fixture, than = "")
        val id = vm.chat.value.sessionId
        assertEquals("one chat more: ${describe(vm, fixture)}", setOf(id), fixture.sessions.keys - before)
        assertEquals("his words stand in it", "Typed on the page", vm.composer.value.text)
        assertSoon("and in no other box", vm, fixture) { savedBoxes(fixture, id) == listOf("Typed on the page") }
    }
    /** ... a thread he made from a page that could not open holds a message that was not sent, or words he typed. New chat leaves them there. */
    @Test(timeout = 180_000) fun aMessageThatWaitsInAThreadStaysThereAfterNewChat() = aThreadKeepsWhatHeLeftInIt("", listOf(QueuedMessage("Not sent in the thread", state = "settled", outcome = "cancelled")))
    @Test(timeout = 180_000) fun wordsLeftInAThreadStayThereAfterNewChat() = aThreadKeepsWhatHeLeftInIt("Typed in the thread", emptyList())
    /** As Beacon does it: a message that waits is on the phone before the open chat shows it. */
    private fun waitsIn(vm: BeaconViewModel, fixture: NativeExperienceFixture, rows: List<QueuedMessage>) {
        runBlocking { app.cache.changeBox(fixture.scope.session(vm.chat.value.sessionId)) { (it ?: Draft()).copy(queued = rows) } }
        compose.runOnIdle { flow<ChatState>(vm, "_chat").value = vm.chat.value.copy(queued = rows) }
    }
    private fun aThreadKeepsWhatHeLeftInIt(words: String, rows: List<QueuedMessage>) = withColdPhone(setupDone = true) { vm, fixture ->
        openHistoryOverChatA(vm, fixture)
        fixture.failNextCreate = 500 to "Synthetic refusal"
        compose.runOnIdle { vm.newChat() }
        theCardStands(vm, fixture)
        compose.runOnIdle { vm.newThread("Synthetic trip") }
        opensAnotherEmptyChat(vm, fixture, than = "")
        val thread = vm.chat.value.sessionId
        waitsIn(vm, fixture, rows)
        compose.runOnIdle { vm.composer(TextFieldValue(words)); vm.openById("chat-b") }
        theTappedChatOpensAndStays(vm, fixture)
        fun waitsInTheThread() = runBlocking { app.cache.read(fixture.scope.session(thread), "draft") }?.let(Draft::decode).let { it?.text.orEmpty() to it?.queued.orEmpty().map(QueuedMessage::text) }
        val left = words to rows.map { it.text }
        assertEquals("the thread holds it", left, waitsInTheThread())
        compose.runOnIdle { vm.newChat() }
        opensAnotherEmptyChat(vm, fixture, than = thread)
        assertEquals("nothing of it in the new chat: ${describe(vm, fixture)}", "" to emptyList<String>(), vm.composer.value.text to vm.chat.value.queued.map { it.text })
        assertEquals("the thread keeps it", left, waitsInTheThread())
    }
    /** Hermes lost the empty chat and its messages already lie in the page's box for the next one: a message he removes in that moment is gone there too, the other one stays. */
    @Test(timeout = 150_000) fun aMessageRemovedWhileItsLostChatIsReplacedDoesNotComeBack() = withColdPhone(setupDone = true) { vm, fixture ->
        val rows = listOf("Removed", "Kept").map { QueuedMessage(it, state = "settled", outcome = "cancelled") }
        openHistoryOverChatA(vm, fixture)
        waitsIn(vm, fixture, rows)
        runBlocking { app.cache.changeBox(fixture.scope) { Draft("Typed words", queued = rows) } }
        lateinit var removing: Job
        compose.runOnIdle { removing = vm.removeQueued(rows.first().id) }
        runBlocking { withTimeout(15_000) { removing.join() } }
        val page = runBlocking { app.cache.read(fixture.scope, "initial-draft") }?.let(Draft::decode)
        assertEquals("Typed words" to listOf("Kept"), page?.text to page?.queued?.map { it.text })
    }
    /** ... the Private chat switch tapped twice while a new chat is made opens one private chat, and nothing says that it failed. */
    @Test(timeout = 150_000) fun thePrivateSwitchTappedTwiceOnTheNewPageOpensOnePrivateChat() = withColdPhone(setupDone = true) { vm, fixture ->
        whileANewChatIsMade(vm, fixture) { asked, _ ->
            compose.runOnIdle { vm.newPrivateChat(); vm.newPrivateChat() }
            fixture.releaseCreateAcknowledgement()
            assertSoon("the private chat stands", vm, fixture) { vm.chat.value.run { privateChat && sessionId.startsWith("new-") && projectionReady } && !vm.ui.value.newChatOpening }
            Thread.sleep(1_000)
            assertEquals("no line, and one private chat: ${describe(vm, fixture)}", "" to 2, vm.ui.value.notice to asked())
        }
    }
    /** ... New chat here in a project, tapped twice before Hermes answers, opens one chat, and nothing says that it failed. */
    @Test(timeout = 150_000) fun newChatHereTappedTwiceOpensOneChat() = withColdPhone(setupDone = true) { vm, fixture ->
        openHistoryOverChatA(vm, fixture)
        fun creates() = fixture.requests.count { it.string("method") == "session.create" }
        val asked = creates()
        fixture.holdCreateAcknowledgement = true
        try {
            compose.runOnIdle { vm.more("Projects") }
            repeat(2) { compose.runOnIdle { vm.newChat(JSONObject().put("project_id", "p_synthetic").put("workspace", "C:/synthetic-workspace")) } }
            hermesHoldsItsAnswer(vm, fixture)
        } finally { fixture.releaseCreateAcknowledgement() }
        opensAnotherEmptyChat(vm, fixture, than = "")
        Thread.sleep(1_000)
        assertEquals("no line, and one chat: ${describe(vm, fixture)}", "" to asked + 1, vm.ui.value.notice to creates())
    }
    /** ... New chat here in a second project, before the first one's chat stands: that one opens, and one line says that the second did not. */
    @Test(timeout = 150_000) fun newChatHereInASecondProjectMeanwhileSaysThatItDidNotOpen() = withColdPhone(setupDone = true) { vm, fixture ->
        openHistoryOverChatA(vm, fixture)
        fun creates() = fixture.requests.filter { it.string("method") == "session.create" }.map { it.getJSONObject("params").string("project_id") }
        val asked = creates().size
        fixture.holdCreateAcknowledgement = true
        try {
            compose.runOnIdle { vm.more("Projects") }
            for (project in listOf("p_synthetic", "p_other")) compose.runOnIdle { vm.newChat(JSONObject().put("project_id", project).put("workspace", "C:/synthetic-workspace")) }
            hermesHoldsItsAnswer(vm, fixture)
        } finally { fixture.releaseCreateAcknowledgement() }
        opensAnotherEmptyChat(vm, fixture, than = "")
        assertSoon("one line says so", vm, fixture) { vm.ui.value.notice == INITIAL_CREATE_FAILED }
        assertEquals("one chat, the first project's: ${describe(vm, fixture)}", listOf("p_synthetic"), creates().drop(asked))
    }
    /** ... he sends on that page and looks at Tasks before Hermes made the chat: he is told that it did not go, and the words are in the box. */
    @Test(timeout = 150_000) fun aSendLeftForAnotherTabSaysThatItDidNotGo() = withColdPhone(setupDone = true) { vm, fixture ->
        whileANewChatIsMade(vm, fixture) { _, _ ->
            compose.runOnIdle { vm.composer(TextFieldValue("Hello")); vm.send() }
            compose.waitUntil(5_000) { vm.chat.value.uncertain.isNotBlank() }
            compose.runOnIdle { vm.tab("Tasks") }
            fixture.releaseCreateAcknowledgement()
            assertSoon("he is told", vm, fixture) { vm.ui.value.notice == "Not sent. Your draft is kept." }
            compose.runOnIdle { vm.tab("Chat") }
            assertSoon("the words are in the box", vm, fixture) { vm.composer.value.text == "Hello" }
            assertEquals("and did not go out", emptyList<String>(), submitted(fixture))
        }
    }
    /** ... he sends on that page and asks for a thread or a project's chat before Hermes made the new one: the message does not go out there. He is told, and the words are in its box. */
    @Test(timeout = 150_000) fun aSendThatWaitsForTheNewChatNeverGoesOutInAThread() = aWaitingSendStaysUnsent { vm -> vm.tab("Chat"); vm.newThread("Synthetic trip") }
    @Test(timeout = 150_000) fun aSendThatWaitsForTheNewChatNeverGoesOutInAProjectsChat() =
        aWaitingSendStaysUnsent { vm -> vm.more("Projects"); vm.newChat(JSONObject().put("project_id", "p_synthetic").put("workspace", "C:/synthetic-workspace")) }
    /** ... and what he sends on the page of a thread or a project's chat does not go out in the plain one that New chat opens. */
    @Test(timeout = 150_000) fun aSendThatWaitsForAThreadNeverGoesOutInTheNewChat() = aWaitingSendStaysUnsent({ vm -> vm.newThread("Synthetic trip") }) { vm -> vm.openNewChat() }
    @Test(timeout = 150_000) fun aSendThatWaitsForAProjectsChatNeverGoesOutInTheNewChat() =
        aWaitingSendStaysUnsent({ vm -> vm.newChat(JSONObject().put("project_id", "p_synthetic").put("workspace", "C:/synthetic-workspace")) }) { vm -> vm.openNewChat() }
    /** ... also when the thread could not open and his Send asks for it again. */
    @Test(timeout = 150_000) fun aSendOverTheCardOfAThreadNeverGoesOutInTheNewChat() = withColdPhone(setupDone = true) { vm, fixture ->
        openHistoryOverChatA(vm, fixture)
        fixture.failNextCreate = 500 to "Synthetic refusal"
        try {
            compose.runOnIdle { vm.newThread("Synthetic trip") }
            theCardStands(vm, fixture)
            fixture.holdCreateAcknowledgement = true
            compose.runOnIdle { vm.composer(TextFieldValue("Hello")); vm.send() }
            hermesHoldsItsAnswer(vm, fixture)
            compose.runOnIdle { vm.tab("Chat"); vm.newChat() }
            fixture.releaseCreateAcknowledgement()
            opensAnotherEmptyChat(vm, fixture, than = "")
            staysUnsent(vm, fixture)
        } finally { fixture.failNextCreate = null; fixture.releaseCreateAcknowledgement() }
    }
    /** ... or when he looked at another page first, so that his Send on the card asks for a plain chat. */
    @Test(timeout = 150_000) fun aSendOverTheCardOfAThreadAfterALookAtAnotherPageStaysUnsent() = withColdPhone(setupDone = true) { vm, fixture ->
        openHistoryOverChatA(vm, fixture)
        fixture.failNextCreate = 500 to "Synthetic refusal"
        try {
            compose.runOnIdle { vm.newThread("Synthetic trip") }
            theCardStands(vm, fixture)
            // With an empty chat remembered, coming back opens that one and the card is gone.
            compose.runOnIdle { (any(vm, "initialShells") as MutableMap<*, *>).clear(); vm.tab("Tasks") }
            compose.runOnIdle { vm.tab("Chat") }
            theCardStands(vm, fixture)
            compose.runOnIdle { vm.composer(TextFieldValue("Hello")); vm.send() }
            opensAnotherEmptyChat(vm, fixture, than = "")
            staysUnsent(vm, fixture)
        } finally { fixture.failNextCreate = null }
    }
    private fun staysUnsent(vm: BeaconViewModel, fixture: NativeExperienceFixture) {
        assertSoon("the words are in its box, and he is told", vm, fixture) { vm.composer.value.text == "Hello" && vm.ui.value.notice == "Not sent. Your draft is kept." }
        Thread.sleep(2_000)
        assertEquals("nothing went out", emptyList<String>(), submitted(fixture))
    }
    private fun aWaitingSendStaysUnsent(first: (BeaconViewModel) -> Unit = { it.newChat() }, asks: (BeaconViewModel) -> Unit) = withColdPhone(setupDone = true) { vm, fixture ->
        whileANewChatIsMade(vm, fixture, opens = first) { _, _ ->
            compose.runOnIdle { vm.composer(TextFieldValue("Hello")); vm.send() }
            compose.waitUntil(5_000) { vm.chat.value.uncertain.isNotBlank() }
            var atTheTap = "" to ""
            compose.runOnIdle { asks(vm); atTheTap = vm.composer.value.text to vm.chat.value.uncertain }
            fixture.releaseCreateAcknowledgement()
            opensAnotherEmptyChat(vm, fixture, than = "")
            staysUnsent(vm, fixture)
            assertEquals("and no bubble stood on the page he asked for", "Hello" to "", atTheTap)
        }
    }
    /** ... nor in the empty chat Beacon opens when he looked at another page while Hermes made the thread, and wrote after coming back. */
    @Test(timeout = 150_000) fun aSendAfterALookAtAnotherPageNeverGoesOutInTheEmptyChat() = withColdPhone(setupDone = true) { vm, fixture ->
        openHistoryOverChatA(vm, fixture, keepsTheEmptyChat = true)
        val empty = fixture.sessions.keys.single { it.startsWith("new-") }
        fixture.holdCreateAcknowledgement = true
        try {
            compose.runOnIdle { vm.newThread("Synthetic trip") }
            hermesHoldsItsAnswer(vm, fixture)
            compose.runOnIdle { vm.tab("Tasks") }
            compose.runOnIdle { vm.tab("Chat") }
            compose.runOnIdle { vm.composer(TextFieldValue("Hello")); vm.send() }
            compose.waitUntil(5_000) { vm.chat.value.uncertain.isNotBlank() }
        } finally { fixture.releaseCreateAcknowledgement() }
        assertSoon("the empty chat opens", vm, fixture) { vm.chat.value.run { sessionId == empty && projectionReady } && !selecting(vm) }
        staysUnsent(vm, fixture)
    }
    /** ... a question he asks from History, with another chat tapped before its own could open, is not put in that chat's box. */
    @Test(timeout = 150_000) fun aQuestionFromHistoryNeverLandsInAnotherChat() = withColdPhone(setupDone = true) { vm, fixture ->
        whileANewChatIsMade(vm, fixture) { _, _ ->
            compose.runOnIdle { vm.askHistory("Asked in History") }
            compose.runOnIdle { vm.openById("chat-b") }
            theTappedChatOpensAndStays(vm, fixture)
            fixture.releaseCreateAcknowledgement()
            assertSoon("one line says so", vm, fixture) { vm.ui.value.notice == INITIAL_CREATE_FAILED }
            assertEquals("nothing in the box of the chat he opened: ${describe(vm, fixture)}", "chat-b" to "", vm.chat.value.sessionId to vm.composer.value.text)
        }
    }
    /** A thread deleted before Hermes ever listed it stays away: Beacon's own row for it goes with the chat. */
    @Test(timeout = 150_000) fun aThreadDeletedBeforeHermesListsItStaysAway() = aThreadGoneBeforeHermesListsItStaysAway { vm, fixture, thread ->
        runBlocking { withTimeout(30_000) { compose.runOnIdle { vm.conversationAction(thread, "/api/session/delete") }.join() } }
        assertTrue("Hermes deleted it: ${describe(vm, fixture)}", !fixture.sessions.containsKey(thread))
    }
    /** ... also deleted from the menu of the open chat, */
    @Test(timeout = 150_000) fun aThreadDeletedInItsOwnMenuStaysAway() = aThreadGoneBeforeHermesListsItStaysAway { vm, fixture, thread ->
        runBlocking { withTimeout(30_000) { compose.runOnIdle { vm.action("/api/session/delete", JSONObject().put("session_id", thread), refresh = false) }.join() } }
        assertTrue("Hermes deleted it: ${describe(vm, fixture)}", !fixture.sessions.containsKey(thread))
    }
    /** ... or gone on Hermes, once a tap on its row has shown that: lost before its first message, or deleted on the computer after it. */
    @Test(timeout = 180_000) fun aThreadHermesLostStaysAwayAfterATap() = aThreadGoneOnHermesStaysAway(begun = false)
    @Test(timeout = 180_000) fun aThreadDeletedOnTheComputerStaysAwayAfterATap() = aThreadGoneOnHermesStaysAway(begun = true)
    private fun aThreadGoneOnHermesStaysAway(begun: Boolean) = aThreadGoneBeforeHermesListsItStaysAway { vm, fixture, thread ->
        compose.runOnIdle { vm.openById("chat-b") }
        theTappedChatOpensAndStays(vm, fixture)
        // The mark of a chat this phone made ends with its first message.
        if (begun) runBlocking { app.cache.delete(fixture.scope.session(thread), "client-created-shell") }
        fixture.deleteOnHermes(thread)
        compose.runOnIdle { vm.openById(thread) }
        assertSoon("the tap takes its row away", vm, fixture) { !selecting(vm) && vm.ui.value.sessions.none { sessionRowId(it) == thread } }
    }
    private fun aThreadGoneBeforeHermesListsItStaysAway(goes: (BeaconViewModel, NativeExperienceFixture, String) -> Unit) = withColdPhone(setupDone = true) { vm, fixture ->
        openHistoryOverChatA(vm, fixture)
        fixture.sessionListFailures = mapOf(fixture.scope.profile to (503 to "Synthetic outage"))
        // As Hermes does in every resume; Delete asks for it.
        fixture.listsHeldMessages = true
        compose.runOnIdle { vm.tab("Chat"); vm.newThread("Synthetic trip") }
        opensAnotherEmptyChat(vm, fixture, than = "")
        val thread = vm.chat.value.sessionId
        fun listed() = vm.ui.value.sessions.any { sessionRowId(it) == thread }
        assertSoon("the thread stands in History", vm, fixture) { listed() }
        goes(vm, fixture, thread)
        fixture.sessionListFailures = emptyMap()
        runBlocking { withTimeout(30_000) { compose.runOnIdle { vm.refreshSessions() }.join() } }
        compose.waitForIdle()
        assertTrue("Hermes' list was read", vm.ui.value.sessions.any { sessionRowId(it) == "chat-a" })
        assertTrue("the deleted thread does not come back: ${describe(vm, fixture)}", !listed())
    }
    /** A project's new chat with words in its box, or a [waiting] message, which Hermes lists from its first message on. [leave] goes to another chat. */
    @Suppress("UNCHECKED_CAST")
    private fun aProjectsChat(vm: BeaconViewModel, fixture: NativeExperienceFixture, asked: () -> Unit = {}): String {
        fixture.hidesEmptyChats = true
        compose.runOnIdle { vm.more("Projects"); vm.newChat(JSONObject().put("project_id", "p_synthetic").put("workspace", "C:/synthetic-workspace")) }
        asked()
        opensAnotherEmptyChat(vm, fixture, than = "")
        return vm.chat.value.sessionId
    }
    private fun wordsLeftInAProjectsChat(vm: BeaconViewModel, fixture: NativeExperienceFixture, waiting: QueuedMessage? = null, leave: () -> Unit): String {
        val id = aProjectsChat(vm, fixture)
        if (waiting == null) compose.runOnIdle { vm.composer(TextFieldValue("Left there")) } else waitsIn(vm, fixture, listOf(waiting))
        compose.runOnIdle(leave)
        assertSoon("he is in another chat", vm, fixture) { vm.chat.value.run { sessionId != id && sessionId.isNotBlank() && projectionReady } && !selecting(vm) }
        return id
    }
    private fun BeaconViewModel.lists(id: String) = ui.value.sessions.any { sessionRowId(it) == id }
    private fun readsTheList(vm: BeaconViewModel) = runBlocking { withTimeout(30_000) { compose.runOnIdle { vm.refreshSessions() }.join() } }

    @Test(timeout = 240_000) fun undoKeepsTheDraftInItsOwnProjectChatAcrossNewChatAndRestart() = withColdPhone(setupDone = true) { vm, fixture ->
        openHistoryOverChatA(vm, fixture, keepsTheEmptyChat = true)
        val id = fixture.sessions.keys.single { it.startsWith("new-") }
        val title = "Synthetic project budget"
        val project = "p_synthetic"
        val scope = fixture.scope.session(id)
        val photo = json("id" to "00000000-0000-4000-8000-000000000540", "name" to "Synthetic.png", "mime" to "image/png",
            "state" to "ready", "scope_key" to scope.key,
            "staged_base64" to "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAIAAACQd1PeAAAADElEQVR4nGOwzooCAAHjAQDNwnQXAAAAAElFTkSuQmCC")
        val saved = Draft("Leave this here", 5, 5, attachments = listOf(photo))
        fixture.hidesEmptyChats = true
        fixture.hermesProjectMembership = true
        fixture.messageMenuRevision = 4
        fixture.persistCanonicalUserRows = true
        fixture.sessions.getValue(id).apply {
            getJSONObject("info").put("title", title).put("title_source", "llm").put("project_id", project)
            put("messages", JSONArray(listOf(json("role" to "user", "text" to "Previous question", "row_id" to 54001L),
                json("role" to "assistant", "text" to "Previous answer", "row_id" to 54002L))))
        }
        runBlocking { app.cache.edit { saveBox(scope, saved) } }
        readsTheList(vm)
        compose.onNodeWithTag("history-row:$id").performClick()
        assertSoon("the project chat opens with its exchange and draft", vm, fixture) {
            vm.chat.value.sessionId == id && vm.chat.value.messages.size == 2 && vm.composer.value.text == saved.text && !selecting(vm)
        }
        fixture.holdEveryHistoryFor = id
        try {
            compose.runOnIdle { vm.openUndoForm(); vm.submitForm() }
            assertSoon("Hermes has rewound the chat while the phone's read waits", vm, fixture) {
                fixture.historyReadHeld.count == 0L && fixture.snapshot(id).rows("messages").isEmpty()
            }
            readsTheList(vm)
            assertEquals("the old History row stands until the empty snapshot arrives", 1, vm.ui.value.sessions.count { sessionRowId(it) == id })
        } finally {
            fixture.holdEveryHistoryFor = null
            fixture.releaseHeldHistory.countDown()
        }
        assertSoon("Hermes applied Undo to the only exchange", vm, fixture) {
            fixture.snapshot(id).rows("messages").isEmpty() && vm.chat.value.messages.isEmpty() && !selecting(vm)
        }
        compose.runOnIdle { vm.newChat() }
        opensAnotherEmptyChat(vm, fixture, than = id)
        assertEquals("the new page has its own empty draft", "", vm.composer.value.text)
        assertTrue("the new page did not take the photo", vm.attachments.value.isEmpty())
        readsTheList(vm)
        assertEquals("one row keeps the old title and project", title to project,
            vm.ui.value.sessions.single { sessionRowId(it) == id }.let { it.string("title") to it.string("project_id") })
        val restarted = ViewModelStore()
        try {
            val next = closedAndStartedAgain(vm, fixture, restarted) {}
            readsTheList(next)
            assertTrue("the original row survives a cold start", next.lists(id))
            for (profile in listOf("coder", fixture.scope.profile)) {
                val switch = compose.runOnIdle { next.switchProfile(profile) }
                runBlocking { withTimeout(30_000) { switch.join() } }
                assertSoon("the profile has changed to $profile", next, fixture) { next.client?.scope?.profile == profile && !selecting(next) }
            }
            readsTheList(next)
            assertTrue("the original row survives switching profiles", next.lists(id))
            signsOutAndIn(next, fixture)
            readsTheList(next)
            assertSoon("the original row survives signing in again", next, fixture) { next.lists(id) }
            // Signing out starts setup over; its remaining pages stand over the list.
            compose.runOnIdle { next.finishSetupWizard(keepConnected = false); next.toggleSessions(true) }
            compose.onNodeWithTag("navigation-menu").performScrollToNode(hasText(title))
            compose.onNodeWithText(title).performClick()
            assertSoon("the original draft and caret are back", next, fixture) {
                next.chat.value.sessionId == id && !selecting(next) && next.composer.value == TextFieldValue(saved.text, TextRange(5))
            }
            assertEquals(saved.attachments.map { it.string("id") }, next.attachments.value.map { it.string("id") })
            compose.runOnIdle { next.send() }
            assertSoon("Send uses the original conversation", next, fixture) {
                fixture.requests.any { it.string("method") == "prompt.submit" && it.optJSONObject("params")?.string("session_id") == id }
            }
            assertSoon("Hermes holds a message in the original chat again", next, fixture) { fixture.snapshot(id).rows("messages").isNotEmpty() }
            readsTheList(next)
            assertFalse("Hermes' listed row supersedes the local row", next.ui.value.sessions.single { sessionRowId(it) == id }.optBoolean("unsent"))
        } finally { compose.runOnUiThread { restartedModel.value = null; restarted.clear() } }
    }

    @Test(timeout = 180_000) fun confirmedUndoClosesAndKeepsTheDraftWhenTheTranscriptReadFails() = withColdPhone(setupDone = true) { vm, fixture ->
        fixture.hidesEmptyChats = true
        fixture.hermesProjectMembership = true
        fixture.messageMenuRevision = 4
        fixture.persistCanonicalUserRows = true
        val rows = dev.hermes.android.ui.rowsForOneReply()
        val point = dev.hermes.android.ui.threePoints().last()
        fixture.sessions.getValue("chat-a").apply {
            getJSONObject("info").put("title", "Synthetic Undo").put("title_source", "llm").put("project_id", "p_synthetic")
            put("messages", JSONArray(rows))
        }
        fixture.rewindTargetTimestamp = rows.first().opt("timestamp")
        fixture.rollbackRpc = { method, _ -> when (method) {
            "rollback.list" -> json("enabled" to true, "checkpoints" to JSONArray().put(
                json("hash" to point.hash, "message" to point.message, "timestamp" to point.timestamp)),
                "undo_hint" to json("files" to JSONArray(point.files), "text" to "Synthetic undo hint"))
            "rollback.diff" -> json("stat" to point.stat, "diff" to point.diff)
            else -> null
        } }
        openHistoryOverChatA(vm, fixture)
        compose.onNodeWithTag("history-row:chat-a").performClick()
        assertSoon("the saved exchange is open from History", vm, fixture) {
            vm.chat.value.sessionId == "chat-a" && vm.chat.value.messages.size == 2 && !selecting(vm)
        }
        compose.runOnIdle {
            vm.composer(TextFieldValue("Keep this draft"))
            vm.openUndoForm()
        }
        fixture.refuseRewoundMessagesFor = "chat-a"
        try {
            compose.onNodeWithText("Undo").performClick()
            assertSoon("the read behind Undo is waiting", vm, fixture) { fixture.historyReadHeld.count == 0L }
            assertSoon("the receipt closes the form, removes the turn and asks about files", vm, fixture) {
                vm.form.value == null && vm.chat.value.messages.isEmpty() &&
                    compose.onAllNodes(androidx.compose.ui.test.hasTestTag("file-changes-row")).fetchSemanticsNodes().isNotEmpty()
            }
        } finally {
            fixture.releaseHeldHistory.countDown()
        }
        compose.onNodeWithText("Changed them").assertDoesNotExist()
        compose.runOnIdle { vm.newChat() }
        opensAnotherEmptyChat(vm, fixture, than = "chat-a")
        assertEquals("", vm.composer.value.text)
        readsTheList(vm)
        assertEquals("the old conversation still owns the draft", 1, vm.ui.value.sessions.count { sessionRowId(it) == "chat-a" && it.optBoolean("unsent") })
    }

    private fun externalEmptyHistory(draft: String, archived: Boolean = false) = withColdPhone(setupDone = true) { vm, fixture ->
        fixture.hidesEmptyChats = true
        openHistoryOverChatA(vm, fixture)
        compose.onNodeWithTag("history-row:chat-a").performClick()
        assertSoon("the original chat is shown", vm, fixture) { vm.chat.value.sessionId == "chat-a" && !selecting(vm) }
        compose.runOnIdle { vm.composer(TextFieldValue(draft)); vm.toggleSessions(true) }
        compose.onNodeWithTag("history-row:chat-b").performClick()
        assertSoon("the other chat is shown", vm, fixture) { vm.chat.value.sessionId == "chat-b" && !selecting(vm) }
        fixture.sessions.getValue("chat-a").apply {
            put("messages", JSONArray())
            if (archived) getJSONObject("info").put("archived", true).put("hidden", true)
        }
        readsTheList(vm)
        compose.runOnIdle { vm.toggleSessions(true) }
        if (draft.isNotEmpty() && !archived) {
            assertEquals(1, vm.ui.value.sessions.count { sessionRowId(it) == "chat-a" && it.optBoolean("unsent") })
            compose.onNodeWithTag("history-row:chat-a").performClick()
            assertSoon("the saved draft reopens from its own row", vm, fixture) {
                vm.chat.value.sessionId == "chat-a" && vm.chat.value.messages.isEmpty() && vm.composer.value.text == draft && !selecting(vm)
            }
        } else compose.onNodeWithTag("history-row:chat-a").assertDoesNotExist()
    }

    @Test(timeout = 180_000) fun externallyEmptiedChatKeepsItsDraftRowBeforeReopen() =
        externalEmptyHistory("Return to this draft")

    @Test(timeout = 180_000) fun externallyEmptiedChatWithAnEmptyBoxLeavesHistory() =
        externalEmptyHistory("")

    @Test(timeout = 180_000) fun externallyArchivedEmptyChatDoesNotRegainAnOrdinaryDraftRow() =
        externalEmptyHistory("Keep this draft archived", archived = true)

    @Test(timeout = 180_000) fun anOpenedChatEmptiedElsewhereGetsItsOwnRowForTheSavedDraft() = withColdPhone(setupDone = true) { vm, fixture ->
        openHistoryOverChatA(vm, fixture)
        compose.runOnIdle { vm.composer(TextFieldValue("Words for chat A only")); vm.openById("chat-b") }
        assertSoon("the draft has been saved on leaving", vm, fixture) { vm.chat.value.sessionId == "chat-b" && !selecting(vm) }
        fixture.hidesEmptyChats = true
        fixture.sessions.getValue("chat-a").put("messages", JSONArray())
        compose.runOnIdle { vm.openById("chat-a") }
        assertSoon("the opened chat is empty and the draft is back", vm, fixture) {
            vm.chat.value.sessionId == "chat-a" && vm.chat.value.raw.optInt("message_count", -1) == 0 &&
                vm.composer.value.text == "Words for chat A only" && !selecting(vm)
        }
        compose.runOnIdle { vm.openById("chat-b") }
        assertSoon("the other chat is open", vm, fixture) { vm.chat.value.sessionId == "chat-b" && !selecting(vm) }
        readsTheList(vm)
        assertTrue("the emptied chat still has its own History row", vm.lists("chat-a"))
    }
    /** Row 498: words he leaves in a project's empty chat keep its row in History, over Hermes' list and a restart; a tap brings him back to them. With the box empty the row goes. */
    @Test(timeout = 240_000) fun wordsLeftInAProjectsEmptyChatKeepItInHistory() = withColdPhone(setupDone = true) { vm, fixture ->
        openHistoryOverChatA(vm, fixture)
        val id = wordsLeftInAProjectsChat(vm, fixture) { vm.openById("chat-b") }
        assertTrue("its row stands: ${describe(vm, fixture)}", vm.lists(id))
        readsTheList(vm)
        assertTrue("after Hermes' list too: ${describe(vm, fixture)}", vm.lists(id))
        runBlocking { withTimeout(30_000) { compose.runOnIdle { vm.clearEmptyChats(allProfiles = false) }.join() } }
        assertTrue("Clear empty chats leaves it: ${describe(vm, fixture)}", vm.lists(id) && fixture.sessions.containsKey(id))
        compose.waitUntil(10_000) { runBlocking { app.cache.read(fixture.scope, "conversation-index") }.orEmpty().contains(id) }
        val restarted = ViewModelStore()
        try {
            val next = closedAndStartedAgain(vm, fixture, restarted) {}
            readsTheList(next)
            assertTrue("after a restart: ${describe(next, fixture)}", next.lists(id))
            compose.runOnIdle { next.openById(id) }
            assertSoon("a tap brings back the chat and its words", next, fixture) { next.chat.value.sessionId == id && next.composer.value.text == "Left there" && !selecting(next) }
            compose.runOnIdle { next.composer(TextFieldValue("")) }
            compose.runOnIdle { next.openById("chat-b") }
            assertSoon("he is in another chat", next, fixture) { next.chat.value.sessionId == "chat-b" && !selecting(next) }
            assertTrue("nothing waits there, so the row is gone: ${describe(next, fixture)}", !next.lists(id))
            readsTheList(next)
            assertTrue("and stays away: ${describe(next, fixture)}", !next.lists(id))
        } finally { compose.runOnUiThread { restartedModel.value = null; restarted.clear() } }
    }
    /** ... also when Android ends Beacon before Hermes' list is read again. */
    @Test(timeout = 240_000) fun wordsLeftInAProjectsChatKeepItsRowWhenBeaconEndsRightAfter() = beaconEndsAfterAProjectsChatWithWords { _, _, _, restart ->
        val (next, id) = restart()
        assertTrue("its row stands", next.lists(id))
        readsTheList(next)
        assertTrue("after Hermes' list too", next.lists(id))
        compose.runOnIdle { next.openById(id) }
        compose.waitUntil(30_000) { next.chat.value.sessionId == id && next.composer.value.text == "Left there" && !selecting(next) }
    }
    /** ... three days later too, when nothing the phone saved of Hermes' is left. */
    @Test(timeout = 240_000) fun wordsLeftInAProjectsChatKeepItsRowForDays() = beaconEndsAfterAProjectsChatWithWords { _, _, _, restart ->
        val db = dev.hermes.android.data.ProjectionCache::class.java.getDeclaredField("db").apply { isAccessible = true }.get(app.cache) as dev.hermes.android.data.ProjectionDb
        db.openHelper.writableDatabase.execSQL("UPDATE projections SET updated = updated - 259200000 WHERE protected = 0")
        val (next, id) = restart()
        assertTrue("its row stands", next.lists(id))
        readsTheList(next)
        assertTrue("after Hermes' list too", next.lists(id))
        compose.runOnIdle { next.openById(id) }
        compose.waitUntil(30_000) { next.chat.value.sessionId == id && next.composer.value.text == "Left there" && !selecting(next) }
    }
    /** ... in a profile he has not opened since Beacon started, under All profiles. */
    @Test(timeout = 180_000) fun wordsLeftInAnotherProfilesChatHaveTheirRowUnderAllProfiles() = withColdPhone(setupDone = true) { vm, fixture ->
        openHistoryOverChatA(vm, fixture)
        val chat = fixture.scope.copy(profile = "coder").session("new-8")
        runBlocking { app.cache.edit { saveBox(chat, Draft("Left there")); saveUnsentRow(chat, JSONObject().put("session_id", "new-8").put("profile", "coder").put("title", "New conversation").put("unsent", true)) } }
        runBlocking { withTimeout(30_000) { compose.runOnIdle { vm.refreshSessions(allProfiles = true) }.join() } }
        assertTrue("its row stands: ${describe(vm, fixture)}", vm.lists("new-8"))
        runBlocking { app.cache.edit { saveBox(chat, Draft()) } }
        runBlocking { withTimeout(30_000) { compose.runOnIdle { vm.refreshSessions(allProfiles = true) }.join() } }
        assertTrue("the box was emptied: no row: ${describe(vm, fixture)}", !vm.lists("new-8"))
    }
    /** ... written late, for a chat Hermes lists by now: Hermes' row stands alone after a restart. */
    @Test(timeout = 180_000) fun aLateRowOfBeaconsOwnGivesWayToHermesRow() = withColdPhone(setupDone = true) { vm, fixture ->
        openHistoryOverChatA(vm, fixture)
        readsTheList(vm)
        val title = vm.ui.value.sessions.single { sessionRowId(it) == "chat-b" }.string("title")
        val chat = fixture.scope.session("chat-b")
        runBlocking { app.cache.edit { saveBox(chat, Draft("Left there")); saveUnsentRow(chat, JSONObject().put("session_id", "chat-b").put("title", "Late row").put("unsent", true)) } }
        val restarted = ViewModelStore()
        try {
            val next = closedAndStartedAgain(vm, fixture, restarted) {}
            assertEquals("one row, Hermes' own: ${describe(next, fixture)}", listOf(title to false),
                next.ui.value.sessions.filter { sessionRowId(it) == "chat-b" }.map { it.string("title") to it.optBoolean("unsent") })
            assertSoon("Beacon's is off the phone", next, fixture) { !ownRowSaved(fixture, "chat-b") }
        } finally { compose.runOnUiThread { restartedModel.value = null; restarted.clear() } }
    }
    /** ... renamed and pinned while this run has not read it yet: on the phone it takes both. */
    @Test(timeout = 180_000) fun aRowOnThePhoneAloneTakesItsNewNameAndPin() = withColdPhone(setupDone = true) { vm, fixture ->
        withAChatOfCoder(vm, fixture) { chat ->
            val coder = chat.copy(session = "")
            runBlocking { app.cache.edit { saveBox(chat, Draft("Left there")); saveUnsentRow(chat, rowOf(chat).put("unsent", true)) } }
            try {
                for ((path, change) in listOf("/api/session/rename" to JSONObject().put("title", "Synthetic name"), "/api/session/pin" to JSONObject().put("pinned", true)))
                    runBlocking { withTimeout(30_000) { compose.runOnIdle { vm.conversationAction(chat.session, path, change, profile = "coder") }.join() } }
                assertSoon("the saved row has both", vm, fixture) {
                    savedUnsentRows(runBlocking { app.cache.read(coder, UNSENT_CHATS_KIND) }).map { it.string("title") to it.optBoolean("pinned") } == listOf("Synthetic name" to true)
                }
            } finally { runBlocking { app.cache.delete(coder, UNSENT_CHATS_KIND) } }
        }
    }
    /** ... and archived, deleted or sent before that, Beacon's own row does not come back. */
    @Test(timeout = 240_000) fun aProjectsChatArchivedBeforeBeaconEndsHasNoRow() = goneBeforeBeaconEnds { vm, _, id ->
        runBlocking { withTimeout(30_000) { compose.runOnIdle { vm.conversationAction(id, "/api/session/archive", JSONObject().put("archived", true)) }.join() } }
    }
    @Test(timeout = 240_000) fun aProjectsChatDeletedBeforeBeaconEndsHasNoRow() = goneBeforeBeaconEnds { vm, _, id ->
        runBlocking { withTimeout(30_000) { compose.runOnIdle { vm.conversationAction(id, "/api/session/delete") }.join() } }
    }
    @Test(timeout = 240_000) fun aProjectsChatSentBeforeBeaconEndsHasNoRowOfItsOwn() = goneBeforeBeaconEnds(atOnce = false) { vm, fixture, id ->
        compose.runOnIdle { vm.openById(id) }
        assertSoon("the chat opens with its words", vm, fixture) { vm.chat.value.sessionId == id && vm.composer.value.text == "Left there" && !selecting(vm) }
        // Like Hermes: the turn that starts puts his message in the chat's history.
        fixture.persistCanonicalUserRows = true
        compose.runOnIdle { vm.send() }
        assertSoon("his words go out", vm, fixture) { submitted(fixture) == listOf("Left there") }
        // The reply still runs when Beacon ends: until it is over the phone keeps a copy of the message, as one Hermes took.
        assertSoon("and nothing is left to send", vm, fixture) {
            runBlocking { app.cache.readMany(fixture.scope.session(id), listOf("draft", "pending")) }.let { saved ->
                "pending" !in saved && saved["draft"]?.let(Draft::decodeStored).let { it == null || it.text.isBlank() && it.attachments.isEmpty() && it.goalEdit == null && it.queued.all { row -> row.state == "accepted" } }
            }
        }
    }
    /** ... sent, but Hermes still holds the message when Beacon ends, and then does not run it: his words and their row are there at the next start. */
    @Test(timeout = 240_000) fun aProjectsChatWhoseMessageComesBackUnsentKeepsItsRow() = beaconEndsAfterAProjectsChatWithWords { vm, fixture, id, restart ->
        compose.runOnIdle { vm.openById(id) }
        assertSoon("the chat opens with its words", vm, fixture) { vm.chat.value.sessionId == id && vm.composer.value.text == "Left there" && !selecting(vm) }
        fixture.queueNextCanonicalSubmission.set(true)
        compose.runOnIdle { vm.send() }
        assertSoon("Hermes holds his message", vm, fixture) { vm.chat.value.queued.any { it.text == "Left there" && it.state == "accepted" } && vm.composer.value.text.isEmpty() }
        assertTrue("its row stays on the phone", ownRowSaved(fixture, id))
        fixture.setCanonicalAdmission(vm.chat.value.queued.single { it.text == "Left there" }.admissionId, "terminal", "cancelled")
        val (next, _) = restart()
        readsTheList(next)
        assertTrue("its row stands: ${describe(next, fixture)}", next.lists(id))
        compose.runOnIdle { next.openById(id) }
        assertSoon("with his words", next, fixture) { next.chat.value.sessionId == id && (next.composer.value.text == "Left there" || next.chat.value.queued.any { it.text == "Left there" }) }
        assertTrue("sent once", submitted(fixture) == listOf("Left there"))
    }
    /** ... sent on a slow line, and he goes to another chat before Hermes answers: his words are on their way, and its row stands until they are there, also when Beacon ends. */
    @Test(timeout = 240_000) fun aProjectsChatWithWordsOnTheirWayKeepsItsRowWhenBeaconEnds() = beaconEndsAfterAProjectsChatWithWords { vm, fixture, id, restart ->
        compose.runOnIdle { vm.openById(id) }
        assertSoon("the chat opens with its words", vm, fixture) { vm.chat.value.sessionId == id && vm.composer.value.text == "Left there" && !selecting(vm) }
        sendsAndLooksElsewhere(vm, fixture)
        assertTrue("its row stands: ${describe(vm, fixture)}", vm.lists(id))
        assertTrue("on the phone too", ownRowSaved(fixture, id))
        val (next, _) = restart()
        readsTheList(next)
        assertTrue("and at the next start: ${describe(next, fixture)}", next.lists(id))
    }
    /** ... the first message in it, refused while he is elsewhere: his words are back in its box, and its row leads there. */
    @Test(timeout = 240_000) fun aProjectsChatWhoseFirstMessageIsRefusedWhileHeIsElsewhereHasARow() = withColdPhone(setupDone = true) { vm, fixture ->
        openHistoryOverChatA(vm, fixture)
        fixture.hidesEmptyChats = true
        compose.runOnIdle { vm.more("Projects"); vm.newChat(JSONObject().put("project_id", "p_synthetic").put("workspace", "C:/synthetic-workspace")) }
        opensAnotherEmptyChat(vm, fixture, than = "")
        val id = vm.chat.value.sessionId
        compose.runOnIdle { vm.composer(TextFieldValue("Left there")) }
        sendsAndLooksElsewhere(vm, fixture)
        fixture.releasePromptAcknowledgement()
        assertSoon("refused, his words are back in its box", vm, fixture) {
            runBlocking { app.cache.read(fixture.scope.session(id), "draft") }?.let(Draft::decodeStored)?.queued.orEmpty().any { it.text == "Left there" && it.state == "settled" }
        }
        readsTheList(vm)
        assertTrue("its row stands: ${describe(vm, fixture)}", vm.lists(id))
        assertSoon("on the phone too", vm, fixture) { ownRowSaved(fixture, id) }
        compose.runOnIdle { vm.openById(id) }
        assertSoon("a tap brings him to his words", vm, fixture) { vm.chat.value.sessionId == id && vm.chat.value.queued.any { it.text == "Left there" } }
    }
    /** Hermes will refuse "Left there", but its answer is held back. */
    private fun sendsAndLooksElsewhere(vm: BeaconViewModel, fixture: NativeExperienceFixture) {
        fixture.refusePromptText = "Left there"
        fixture.holdPromptAcknowledgement = true
        compose.runOnIdle { vm.send() }
        assertSoon("his words are on their way", vm, fixture) { vm.composer.value.text.isEmpty() && fixture.hasHeldAcknowledgement() }
        compose.runOnIdle { vm.openById("chat-b") }
        assertSoon("he is in another chat", vm, fixture) { vm.chat.value.run { sessionId == "chat-b" && projectionReady } && !selecting(vm) }
    }
    /** ... renamed or archived in the list of all profiles, it stands after a restart as he left it. */
    @Test(timeout = 240_000) fun aProjectsChatChangedUnderAllProfilesStaysChangedWhenBeaconEnds() = beaconEndsAfterAProjectsChatWithWords { vm, fixture, id, restart ->
        fixture.sessionListFailures = emptyMap()
        fun savedNames() = ownRowsSaved(fixture).filter { sessionRowId(it) == id }.map { it.string("title") }
        readsTheList(vm)
        runBlocking { withTimeout(30_000) { compose.runOnIdle { vm.refreshSessions(allProfiles = true) }.join() } }
        assertTrue("its row stands under All profiles: ${describe(vm, fixture)}", vm.lists(id))
        runBlocking { withTimeout(30_000) { compose.runOnIdle { vm.conversationAction(id, "/api/session/rename", JSONObject().put("title", "Synthetic name")) }.join() } }
        assertSoon("the saved list has the new name", vm, fixture) { savedNames() == listOf("Synthetic name") }
        val (next, _) = restart()
        readsTheList(next)
        assertEquals("the new name, once", listOf("Synthetic name"), next.ui.value.sessions.filter { sessionRowId(it) == id }.map { it.string("title") })
        runBlocking { withTimeout(30_000) { compose.runOnIdle { next.refreshSessions(allProfiles = true) }.join() } }
        runBlocking { withTimeout(30_000) { compose.runOnIdle { next.conversationAction(id, "/api/session/archive", JSONObject().put("archived", true)) }.join() } }
        assertSoon("archived, the saved list lets it go", next, fixture) { savedNames().isEmpty() }
    }
    /** ... archived and brought back with Undo, its row stands again, over Hermes' list and a restart; with the box emptied meanwhile it does not. */
    @Test(timeout = 240_000) fun aProjectsChatBackFromTheArchiveKeepsItsRow() = beaconEndsAfterAProjectsChatWithWords { vm, fixture, id, restart ->
        fixture.sessionListFailures = emptyMap()
        readsTheList(vm)
        fun archive(on: BeaconViewModel) = runBlocking { withTimeout(30_000) { compose.runOnIdle { on.conversationAction(id, "/api/session/archive", JSONObject().put("archived", true), done = "Archived") }.join() } }
        archive(vm)
        assertSoon("archived, the phone lets it go", vm, fixture) { !ownRowSaved(fixture, id) }
        assertTrue("Undo is offered", vm.archiveUndo.value != null)
        compose.runOnIdle { vm.undoArchive() }
        compose.waitUntil(30_000) { vm.conversationPending.value.isEmpty() }
        readsTheList(vm)
        assertTrue("its row stands again: ${describe(vm, fixture)}", vm.lists(id))
        assertSoon("on the phone too", vm, fixture) { ownRowSaved(fixture, id) }
        val (next, _) = restart()
        readsTheList(next)
        assertTrue("and after a restart: ${describe(next, fixture)}", next.lists(id))
        archive(next)
        compose.runOnIdle { next.openById(id) }
        compose.waitUntil(30_000) { next.chat.value.sessionId == id && next.composer.value.text == "Left there" && !selecting(next) }
        compose.runOnIdle { next.composer(TextFieldValue("")); next.openById("chat-b") }
        compose.waitUntil(30_000) { next.chat.value.sessionId == "chat-b" && !selecting(next) }
        assertTrue("the chat itself is still there", fixture.sessions.containsKey(id))
        runBlocking { withTimeout(30_000) { compose.runOnIdle { next.conversationAction(id, "/api/session/archive", JSONObject().put("archived", false)) }.join() } }
        readsTheList(next)
        assertTrue("without words no row of Beacon's own: ${describe(next, fixture)}", next.ui.value.sessions.none { sessionRowId(it) == id && it.optBoolean("unsent") })
    }
    /** ... with a message from another device in it Hermes lists the chat, seen under All profiles only. Archived then, it does not come back after a restart either. */
    @Test(timeout = 240_000) fun aProjectsChatHermesListsByNowStaysArchivedWhenBeaconEnds() = goneBeforeBeaconEnds { vm, fixture, id ->
        fixture.sessions.getValue(id).getJSONArray("messages").put(JSONObject().put("role", "user").put("text", "Synthetic words from another device").put("row_id", 1))
        fixture.sessionListFailures = emptyMap()
        runBlocking { withTimeout(30_000) { compose.runOnIdle { vm.refreshSessions(allProfiles = true) }.join() } }
        assertTrue("Hermes lists it: ${describe(vm, fixture)}", vm.ui.value.sessions.any { sessionRowId(it) == id && !it.optBoolean("unsent") })
        runBlocking { withTimeout(30_000) { compose.runOnIdle { vm.conversationAction(id, "/api/session/archive", JSONObject().put("archived", true)) }.join() } }
    }
    /** [atOnce]: the phone lets its row go before Beacon ends, not only once Hermes lists the chat. */
    private fun goneBeforeBeaconEnds(atOnce: Boolean = true, goes: (BeaconViewModel, NativeExperienceFixture, String) -> Unit) = beaconEndsAfterAProjectsChatWithWords { vm, fixture, id, restart ->
        goes(vm, fixture, id)
        if (atOnce) assertSoon("the saved list lets it go", vm, fixture) { !ownRowSaved(fixture, id) }
        val (next, _) = restart()
        assertTrue("no row of Beacon's own", next.ui.value.sessions.none { sessionRowId(it) == id && it.optBoolean("unsent") })
        readsTheList(next)
        assertTrue("nor after Hermes' list", next.ui.value.sessions.none { sessionRowId(it) == id && it.optBoolean("unsent") })
        assertSoon("nor on the phone", next, fixture) { !ownRowSaved(fixture, id) }
        assertTrue("and nothing went out twice: ${submitted(fixture)}", submitted(fixture).size <= 1)
    }
    private fun ownRowsSaved(fixture: NativeExperienceFixture) = savedUnsentRows(runBlocking { app.cache.read(fixture.scope, UNSENT_CHATS_KIND) })
    private fun ownRowSaved(fixture: NativeExperienceFixture, id: String) = ownRowsSaved(fixture).any { sessionRowId(it) == id }
    /** Hermes' list cannot be read from before he leaves the chat until Beacon starts again. */
    private fun beaconEndsAfterAProjectsChatWithWords(then: (BeaconViewModel, NativeExperienceFixture, String, () -> Pair<BeaconViewModel, String>) -> Unit) = withColdPhone(setupDone = true) { vm, fixture ->
        openHistoryOverChatA(vm, fixture)
        fixture.listsHeldMessages = true
        fixture.sessionListFailures = mapOf(fixture.scope.profile to (503 to "Synthetic outage"))
        val id = wordsLeftInAProjectsChat(vm, fixture) { vm.openById("chat-b") }
        assertSoon("the saved list has its row", vm, fixture) { ownRowSaved(fixture, id) }
        val restarted = ViewModelStore()
        try { then(vm, fixture, id) { closedAndStartedAgain(vm, fixture, restarted) { fixture.sessionListFailures = emptyMap() } to id } }
        finally { compose.runOnUiThread { restartedModel.value = null; restarted.clear() } }
    }
    /** Row 498: his words stand in a project's chat he never left for another one. [goes] is the way out; its row leads back to them. */
    private fun theWayBackAfter(goes: ViewModelStore.(BeaconViewModel, NativeExperienceFixture, String, ViewModelStore) -> BeaconViewModel) = withColdPhone(setupDone = true) { vm, fixture ->
        openHistoryOverChatA(vm, fixture)
        val id = aProjectsChat(vm, fixture)
        compose.runOnIdle { vm.composer(TextFieldValue("Left there")) }
        assertSoon("his words are on the phone", vm, fixture) { runBlocking { app.cache.read(fixture.scope.session(id), "draft") }?.let(Draft::decodeStored)?.text == "Left there" }
        val restarted = ViewModelStore()
        try {
            val next = goes(vm, fixture, id, restarted)
            readsTheList(next)
            assertTrue("its row stands: ${describe(next, fixture)}", next.lists(id))
            compose.runOnIdle { next.openById(id) }
            assertSoon("a tap brings him to his words", next, fixture) {
                next.chat.value.sessionId == id && !next.chat.value.confirmedDeleted && !selecting(next) && (next.composer.value.text == "Left there" || next.chat.value.queued.any { it.text == "Left there" })
            }
        } finally { compose.runOnUiThread { restartedModel.value = null; restarted.clear() } }
    }
    /** ... Beacon ends, and the next start opens another chat, as a tap on a notice does. */
    @Test(timeout = 240_000) fun wordsInAProjectsChatHaveTheirRowWhenBeaconStartsOnAnotherChat() = theWayBackAfter { vm, fixture, _, restarted ->
        closedAndStartedAgain(vm, fixture, restarted) { runBlocking { app.cache.write(fixture.scope, "selected-session", "chat-b", protected = true) } }
    }
    /** ... he sent them and Hermes said "queued". Beacon ends with that chat open, and Hermes does not run the message. */
    @Test(timeout = 240_000) fun aMessageThatComesBackInAProjectsChatHeNeverLeftHasItsRow() = theWayBackAfter { vm, fixture, _, restarted ->
        fixture.queueNextCanonicalSubmission.set(true)
        compose.runOnIdle { vm.send() }
        assertSoon("Hermes holds his message", vm, fixture) { vm.chat.value.queued.any { it.text == "Left there" && it.state == "accepted" } && vm.composer.value.text.isEmpty() }
        fixture.setCanonicalAdmission(vm.chat.value.queued.single { it.text == "Left there" }.admissionId, "terminal", "cancelled")
        closedAndStartedAgain(vm, fixture, restarted) {}.also { next ->
            compose.runOnIdle { next.openById("chat-b") }
            theTappedChatOpensAndStays(next, fixture)
        }
    }
    /** ... he signs out with that chat open, and in again. */
    @Test(timeout = 240_000) fun wordsInAProjectsChatHaveTheirRowAfterASignOut() = theWayBackAfter { vm, fixture, _, _ -> signsOutAndIn(vm, fixture) }
    /** ... and Hermes keeps no row of a chat before its first message (an older one, or the empty chat was cleared on the computer): the tap does not call it deleted. */
    @Test(timeout = 240_000) fun wordsInAProjectsChatHermesDoesNotKnowHaveTheirRowAfterASignOut() = theWayBackAfter { vm, fixture, id, _ ->
        fixture.unsavedRows += id
        // From another chat: the one he signs out in opens by itself again, and this run still knows that it made it.
        compose.runOnIdle { vm.openById("chat-b") }
        theTappedChatOpensAndStays(vm, fixture)
        signsOutAndIn(vm, fixture)
    }
    private fun signsOutAndIn(vm: BeaconViewModel, fixture: NativeExperienceFixture): BeaconViewModel {
        val auth = signsOut(vm, fixture)
        runBlocking { app.auth.persist(auth) }
        startUp(vm, fixture, wizard = false)
        settle(vm, fixture)
        return vm
    }
    private fun signsOut(vm: BeaconViewModel, fixture: NativeExperienceFixture): AuthContext {
        val auth = runBlocking { app.auth.read(fixture.scope.origin) }
        runBlocking { withTimeout(30_000) { compose.runOnIdle { vm.logout() }.also { it.start() }.join() } }
        assertSoon("he is signed out", vm, fixture) { !vm.ui.value.authenticated && vm.client == null }
        return auth
    }
    /** Row 498: words he only typed in an ordinary new chat, which has no row. He signs out, and Beacon ends before he signs in again: that chat opens, with them. */
    @Test(timeout = 180_000) fun wordsInANewChatAreThereAfterASignOutAndANewStart() = withColdPhone(setupDone = true) { vm, fixture ->
        val id = anOrdinaryNewChat(vm, fixture)
        compose.runOnIdle { vm.composer(TextFieldValue("Left there")) }
        assertSoon("his words are on the phone", vm, fixture) { runBlocking { app.cache.read(fixture.scope.session(id), "draft") }?.let(Draft::decodeStored)?.text == "Left there" }
        val auth = signsOut(vm, fixture)
        val restarted = ViewModelStore()
        try {
            val next = closedAndStartedAgain(vm, fixture, restarted) { runBlocking { app.auth.persist(auth) } }
            assertSoon("his words are there", next, fixture) { next.composer.value.text == "Left there" && next.chat.value.sessionId == id && !selecting(next) }
        } finally { compose.runOnUiThread { restartedModel.value = null; restarted.clear() } }
    }
    /** Row 498: ... Android ends Beacon, and he comes back by a notice of another chat. New chat still has his words. */
    @Test(timeout = 180_000) fun wordsInANewChatAreThereAfterAStartByANotice() = withColdPhone(setupDone = true) { vm, fixture ->
        val id = anOrdinaryNewChat(vm, fixture)
        compose.runOnIdle { vm.composer(TextFieldValue("Left there")) }
        assertSoon("his words are on the phone", vm, fixture) { runBlocking { app.cache.read(fixture.scope.session(id), "draft") }?.let(Draft::decodeStored)?.text == "Left there" }
        val restarted = ViewModelStore()
        try {
            val next = closedAndMadeAgain(vm, fixture, restarted) {}
            withANoticeOfChatC(next, fixture) { tapNotice ->
                compose.runOnIdle { tapNotice() }
                theTappedChatOpensAndStays(next, fixture, "chat-c", "Synthetic question for Third chat")
                compose.runOnIdle { next.newChat() }
                opensAnotherEmptyChat(next, fixture, than = "")
                assertEquals("his words are there: ${describe(next, fixture)}", "Left there", next.composer.value.text)
            }
        } finally { compose.runOnUiThread { restartedModel.value = null; restarted.clear() } }
    }
    /** Row 498: 1.2.10 remembered a project's chat as the empty one New chat opens, and gave it no row. After the update his words stay in it, and New chat's page is empty. */
    @Test(timeout = 240_000) fun wordsInAnOlderBeaconsProjectsChatStandOnceAfterNewChat() = theWayBackAfter { vm, fixture, id, restarted ->
        val next = closedAndStartedAgain(vm, fixture, restarted) { runBlocking {
            app.cache.write(fixture.scope, "new-chat-shell", id, protected = true); app.cache.delete(fixture.scope, UNSENT_CHATS_KIND)
        } }
        assertEquals("the start opens it: ${describe(next, fixture)}", id to "Left there", next.chat.value.sessionId to next.composer.value.text)
        compose.runOnIdle { next.newChat() }
        opensAnotherEmptyChat(next, fixture, than = id)
        assertEquals("the new page has none of them: ${describe(next, fixture)}", "", next.composer.value.text)
        next
    }
    /** ... he goes to Bot Mode from an empty project's chat, and Beacon ends in a bot's chat. Back out of Bot Mode he writes in it: from then on its row stands. */
    @Test(timeout = 240_000) fun wordsInAProjectsChatFromBotModeHaveTheirRow() = withColdPhone(setupDone = true) { vm, fixture ->
        openHistoryOverChatA(vm, fixture)
        val id = aProjectsChat(vm, fixture)
        val restarted = ViewModelStore()
        try {
            compose.runOnIdle { vm.toggleBotMode() }
            assertSoon("Bot Mode opens", vm, fixture) { vm.ui.value.run { botModeEnabled && !botModeSwitching } }
            val next = closedAndStartedAgain(vm, fixture, restarted) { runBlocking { app.cache.write(fixture.scope, "selected-session", "chat-b", protected = true) } }
            assertSoon("nothing was in it, so its row left the phone", next, fixture) { !ownRowSaved(fixture, id) }
            compose.runOnIdle { next.toggleBotMode() }
            assertSoon("back out of Bot Mode its chat opens", next, fixture) { !next.ui.value.botModeEnabled && next.chat.value.run { sessionId == id && projectionReady } && !selecting(next) }
            compose.runOnIdle { next.composer(TextFieldValue("Left there")); next.openById("chat-b") }
            theTappedChatOpensAndStays(next, fixture)
            readsTheList(next)
            assertTrue("its row stands: ${describe(next, fixture)}", next.lists(id))
            assertTrue("on the phone too", ownRowSaved(fixture, id))
            compose.runOnIdle { next.openById(id) }
            assertSoon("a tap brings him to his words", next, fixture) { next.chat.value.sessionId == id && next.composer.value.text == "Left there" && !selecting(next) }
        } finally {
            runBlocking { app.cache.delete(fixture.scope.copy(profile = "default"), "bot-mode-return") }
            compose.runOnUiThread { restartedModel.value = null; restarted.clear() }
        }
    }
    /** ... Hermes' list stands while the boxes behind Beacon's own rows are still read. */
    @Test(timeout = 180_000) fun theListNeverWaitsForABox() = withColdPhone(setupDone = true) { vm, fixture ->
        openHistoryOverChatA(vm, fixture)
        val chat = fixture.scope.session(wordsLeftInAProjectsChat(vm, fixture) { vm.openById("chat-b") })
        readsTheList(vm)
        val asked = java.util.concurrent.CountDownLatch(1)
        val answered = java.util.concurrent.CountDownLatch(1)
        app.cache.readKindsForTest = { scope, kinds -> if (scope == chat && "pending" in kinds) { asked.countDown(); answered.await(30, java.util.concurrent.TimeUnit.SECONDS) } }
        try {
            fixture.addListedChat("chat-c", "Third chat", System.currentTimeMillis() / 1000.0 + 60)
            compose.runOnIdle { vm.refreshSessions() }
            assertSoon("the new chat is listed", vm, fixture, timeoutMs = 10_000) { vm.lists("chat-c") }
            assertTrue("his row stands beside it", vm.lists(chat.session))
            assertTrue("his box is asked after that", asked.await(10, java.util.concurrent.TimeUnit.SECONDS))
        } finally { answered.countDown(); app.cache.readKindsForTest = null; forgetChatC(fixture) }
    }
    /** ... a project's chat he makes while the rows on the phone are still read keeps its own. */
    @Test(timeout = 180_000) fun aProjectsChatMadeWhileTheSavedRowsAreReadKeepsItsRow() = withColdPhone(setupDone = true) { vm, fixture ->
        openHistoryOverChatA(vm, fixture)
        val asked = java.util.concurrent.CountDownLatch(1)
        val answered = java.util.concurrent.CountDownLatch(1)
        app.cache.readKindsForTest = { scope, kinds ->
            if (scope == fixture.scope && kinds == listOf(UNSENT_CHATS_KIND) && asked.count > 0) { asked.countDown(); answered.await(60, java.util.concurrent.TimeUnit.SECONDS) }
        }
        try {
            // A list read still at its bookkeeping would be handed back as the answer.
            compose.waitUntil(20_000) { (any(vm, "indexFetch") as? kotlinx.coroutines.Job)?.isActive != true }
            // As right after a sign-in: this run has not read them yet.
            val read = compose.runOnIdle { (any(vm, "ownRowsRead") as MutableMap<*, *>).clear(); vm.refreshSessions() }
            assertTrue("the rows on the phone are read", asked.await(20, java.util.concurrent.TimeUnit.SECONDS))
            // Hermes makes the chat beside that read; its own row is saved right after it.
            val before = fixture.requests.count { it.string("method") == "session.create" }
            val id = aProjectsChat(vm, fixture) {
                assertSoon("Hermes makes the chat", vm, fixture) { fixture.requests.count { it.string("method") == "session.create" } > before }
                answered.countDown()
            }
            compose.runOnIdle { vm.openById("chat-b") }
            assertSoon("he is in another chat", vm, fixture) { vm.chat.value.run { sessionId == "chat-b" && projectionReady } && !selecting(vm) }
            runBlocking { withTimeout(30_000) { read.join() } }
            readsTheList(vm)
            Thread.sleep(1_000)
            assertTrue("its row is on the phone: ${describe(vm, fixture)}", ownRowSaved(fixture, id))
        } finally { answered.countDown(); app.cache.readKindsForTest = null }
    }
    /** ... under All profiles he taps a chat of another profile, and from there another one of this profile. */
    @Test(timeout = 240_000) fun wordsInAProjectsChatHaveTheirRowAfterAChatOfAnotherProfile() = theWayBackAfter { vm, fixture, _, _ ->
        val chat = fixture.scope.copy(profile = "coder").session("coder-503")
        fixture.addProfileConversation("coder", chat.session, "Coder chat")
        try {
            statesUntilOpen(vm, fixture, chat.session, "Synthetic conversation for coder") { vm.openConversation(rowOf(chat)) }
            compose.runOnIdle { vm.openConversation(rowOf(fixture.scope.session("chat-b"))) }
            theTappedChatOpensAndStays(vm, fixture)
            settle(vm, fixture)
        } finally { runBlocking { listOf("session", "draft", "running-turn").forEach { app.cache.delete(chat, it) } } }
        vm
    }
    /** ... a thread Hermes could not save at once is in no list of its own: with his words in it its row is there after a restart too, and emptied it stays a thread in the list. */
    @Test(timeout = 240_000) fun aThreadHermesDoesNotListKeepsItsRowWhileHisWordsStandInIt() = withColdPhone(setupDone = true) { vm, fixture ->
        openHistoryOverChatA(vm, fixture)
        fixture.hidesEmptyChats = true
        fixture.refusesReserve = true
        compose.runOnIdle { vm.tab("Chat"); vm.newThread("Synthetic trip") }
        opensAnotherEmptyChat(vm, fixture, than = "")
        val thread = vm.chat.value.sessionId
        compose.runOnIdle { vm.composer(TextFieldValue("Left there")); vm.openById("chat-b") }
        theTappedChatOpensAndStays(vm, fixture)
        val restarted = ViewModelStore()
        try {
            val next = closedAndStartedAgain(vm, fixture, restarted) {}
            readsTheList(next)
            assertTrue("its row stands after a restart: ${describe(next, fixture)}", next.lists(thread))
            compose.runOnIdle { next.openById(thread) }
            assertSoon("a tap brings him to his words", next, fixture) { next.chat.value.sessionId == thread && next.composer.value.text == "Left there" && !selecting(next) }
            compose.runOnIdle { next.composer(TextFieldValue("")); next.openById("chat-b") }
            theTappedChatOpensAndStays(next, fixture)
            readsTheList(next)
            assertTrue("emptied, the thread stays in the list: ${describe(next, fixture)}", next.lists(thread))
        } finally { compose.runOnUiThread { restartedModel.value = null; restarted.clear() } }
    }
    /** ... deleted in its own menu, words in the box and all, it stays away: a project's chat, or a thread. */
    @Test(timeout = 180_000) fun anOpenProjectsChatWithWordsDeletedStaysAway() =
        anOpenChatWithWordsDeletedStaysAway { vm -> vm.more("Projects"); vm.newChat(JSONObject().put("project_id", "p_synthetic").put("workspace", "C:/synthetic-workspace")) }
    @Test(timeout = 180_000) fun anOpenThreadWithWordsDeletedStaysAway() = anOpenChatWithWordsDeletedStaysAway { vm -> vm.tab("Chat"); vm.newThread("Synthetic trip") }
    private fun anOpenChatWithWordsDeletedStaysAway(asks: (BeaconViewModel) -> Unit) = withColdPhone(setupDone = true) { vm, fixture ->
        openHistoryOverChatA(vm, fixture)
        fixture.hidesEmptyChats = true
        fixture.listsHeldMessages = true
        compose.runOnIdle { asks(vm) }
        opensAnotherEmptyChat(vm, fixture, than = "")
        val id = vm.chat.value.sessionId
        compose.runOnIdle { vm.composer(TextFieldValue("Left there")) }
        runBlocking { withTimeout(30_000) { compose.runOnIdle { vm.action("/api/session/delete", JSONObject().put("session_id", id), refresh = false) }.join() } }
        compose.runOnIdle { vm.newChat() }
        opensAnotherEmptyChat(vm, fixture, than = id)
        assertTrue("no row at once: ${describe(vm, fixture)}", !vm.lists(id))
        readsTheList(vm)
        assertTrue("nor after Hermes' list: ${describe(vm, fixture)}", !vm.lists(id) && !fixture.sessions.containsKey(id))
    }
    /** ... renamed in History it keeps the new name over Hermes' list. Archived while it is open, it does not come back when he leaves it. */
    @Test(timeout = 180_000) fun aProjectsChatWithWordsKeepsItsNewNameAndStaysArchived() = withColdPhone(setupDone = true) { vm, fixture ->
        openHistoryOverChatA(vm, fixture)
        val id = wordsLeftInAProjectsChat(vm, fixture) { vm.openById("chat-b") }
        runBlocking { withTimeout(30_000) { compose.runOnIdle { vm.conversationAction(id, "/api/session/rename", JSONObject().put("title", "Synthetic name")) }.join() } }
        readsTheList(vm)
        assertEquals("the new name: ${describe(vm, fixture)}", listOf("Synthetic name"), vm.ui.value.sessions.filter { sessionRowId(it) == id }.map { it.string("title") })
        compose.runOnIdle { vm.openById(id) }
        assertSoon("the chat opens with its words", vm, fixture) { vm.chat.value.sessionId == id && vm.composer.value.text == "Left there" && !selecting(vm) }
        runBlocking { withTimeout(30_000) { compose.runOnIdle { vm.conversationAction(id, "/api/session/archive", JSONObject().put("archived", true)) }.join() } }
        compose.runOnIdle { vm.openById("chat-b") }
        assertSoon("he is in another chat", vm, fixture) { vm.chat.value.sessionId == "chat-b" && !selecting(vm) }
        assertTrue("archived, it is not listed: ${describe(vm, fixture)}", !vm.lists(id))
    }
    /** ... archived with his words, Clear empty chats under Archived takes the empty chat beside it, and not this one. */
    @Test(timeout = 180_000) fun clearEmptyChatsLeavesAnArchivedChatWithWords() = withColdPhone(setupDone = true) { vm, fixture ->
        openHistoryOverChatA(vm, fixture)
        val id = wordsLeftInAProjectsChat(vm, fixture) { vm.openById("chat-b") }
        runBlocking { withTimeout(30_000) { compose.runOnIdle { vm.conversationAction(id, "/api/session/archive", JSONObject().put("archived", true)) }.join() } }
        fixture.addListedChat("empty-237", "Empty chat", 1_700_000_000.0)
        fixture.sessions.getValue("empty-237").put("messages", org.json.JSONArray())
        // Hermes lists both under Archived.
        for (chat in listOf(id, "empty-237")) fixture.sessions.getValue(chat).getJSONObject("info").put("archived", true)
        runBlocking { withTimeout(30_000) { compose.runOnIdle { vm.clearEmptyChats(allProfiles = false, archived = true) }.join() } }
        assertTrue("the empty one goes: ${describe(vm, fixture)}", !fixture.sessions.containsKey("empty-237"))
        assertTrue("his stays: ${describe(vm, fixture)}", fixture.sessions.containsKey(id))
        compose.runOnIdle { vm.openById(id) }
        assertSoon("with his words", vm, fixture) { vm.chat.value.sessionId == id && vm.composer.value.text == "Left there" && !selecting(vm) }
    }
    /** ... deleted from there, it stays away. */
    @Test(timeout = 180_000) fun aProjectsChatWithWordsDeletedInHistoryStaysAway() = withColdPhone(setupDone = true) { vm, fixture ->
        openHistoryOverChatA(vm, fixture)
        val id = wordsLeftInAProjectsChat(vm, fixture) { vm.openById("chat-b") }
        assertTrue("its row stands: ${describe(vm, fixture)}", vm.lists(id))
        fixture.listsHeldMessages = true
        runBlocking { withTimeout(30_000) { compose.runOnIdle { vm.conversationAction(id, "/api/session/delete") }.join() } }
        readsTheList(vm)
        assertTrue("the deleted chat does not come back: ${describe(vm, fixture)}", !vm.lists(id) && !fixture.sessions.containsKey(id))
    }
    /** ... with only a message that was not sent it has its row too. Has Hermes forgotten the chat at the tap, that message stands once in a new chat, and the row is gone. */
    @Test(timeout = 180_000) fun aForgottenProjectsChatGivesItsWaitingMessageToANewOne() = withColdPhone(setupDone = true) { vm, fixture ->
        openHistoryOverChatA(vm, fixture)
        val id = wordsLeftInAProjectsChat(vm, fixture, QueuedMessage("Waited there", state = "unknown")) { vm.newChat() }
        assertTrue("its row stands: ${describe(vm, fixture)}", vm.lists(id))
        compose.runOnIdle { vm.openById("chat-b") }
        assertSoon("he is in another chat", vm, fixture) { vm.chat.value.sessionId == "chat-b" && !selecting(vm) }
        fixture.deleteOnHermes(id)
        compose.runOnIdle { vm.openById(id) }
        opensAnotherEmptyChat(vm, fixture, than = id)
        assertSoon("his message is there, once", vm, fixture) { vm.chat.value.queued.map { it.text } == listOf("Waited there") }
        assertEquals("and did not go out by itself", emptyList<String>(), submitted(fixture))
        assertTrue("the row is gone: ${describe(vm, fixture)}", !vm.lists(id))
    }
    /** ... and if Hermes lost the open one and refuses his Send, New chat leaves the words behind its row: a tap brings them to a new chat, and the row is gone. */
    @Test(timeout = 180_000) fun wordsRefusedInALostProjectsChatComeBackByItsRow() = withColdPhone(setupDone = true) { vm, fixture ->
        openHistoryOverChatA(vm, fixture)
        fixture.hidesEmptyChats = true
        compose.runOnIdle { vm.more("Projects"); vm.newChat(JSONObject().put("project_id", "p_synthetic").put("workspace", "C:/synthetic-workspace")) }
        opensAnotherEmptyChat(vm, fixture, than = "")
        val id = vm.chat.value.sessionId
        compose.runOnIdle {
            vm.composer(TextFieldValue("Left there"))
            // The Send has to ask Hermes for the chat again.
            vm.client?.closeNative()
            fixture.storageUnavailableOnResume = id
            fixture.deleteOnHermes(id)
            vm.send()
        }
        assertSoon("Hermes refuses it, his words are kept", vm, fixture) { vm.chat.value.run { sessionId == id && status == "Chat unavailable · draft kept" } }
        compose.runOnIdle { vm.newChat() }
        opensAnotherEmptyChat(vm, fixture, than = id)
        assertTrue("its row stands: ${describe(vm, fixture)}", vm.lists(id))
        val next = vm.chat.value.sessionId
        compose.runOnIdle { vm.openById(id) }
        fun words() = (listOf(vm.composer.value.text) + vm.chat.value.queued.map { it.text }).filter(String::isNotBlank)
        assertSoon("a tap brings them to a new chat, once", vm, fixture) { vm.chat.value.run { sessionId.startsWith("new-") && sessionId != id } && !selecting(vm) && words() == listOf("Left there") }
        assertEquals("and they did not go out by themselves", emptyList<String>(), submitted(fixture))
        assertTrue("the row is gone: ${describe(vm, fixture)} before=$next", !vm.lists(id))
    }
    /** ... had it messages, and Hermes lost it and refuses the next one, the chat is no live one any more: it stands under the deleted chats, with that message. */
    @Test(timeout = 240_000) fun wordsRefusedInADeletedProjectsChatStandUnderTheDeletedChats() = withColdPhone(setupDone = true) { vm, fixture ->
        openHistoryOverChatA(vm, fixture)
        val id = aProjectsChat(vm, fixture)
        fixture.persistCanonicalUserRows = true
        fixture.persistTerminalMessages = true
        // No list of Hermes' comes in between.
        fixture.sessionListFailures = mapOf(fixture.scope.profile to (503 to "Synthetic outage"))
        compose.runOnIdle { vm.composer(TextFieldValue("First words")); vm.send() }
        assertSoon("the reply runs", vm, fixture) { submitted(fixture) == listOf("First words") && vm.chat.value.streamId.isNotBlank() && fixture.activeRuntimeForTest() != null }
        fixture.setCanonicalAdmission(fixture.canonicalAdmissions.keys.maxByOrNull { it.substringAfter('-').toInt() }!!, "terminal", "completed")
        fixture.emitNativeEvent("message.complete", JSONObject().put("status", "completed").put("text", "Synthetic reply"))
        assertSoon("the reply is there", vm, fixture) { vm.chat.value.run { streamId.isBlank() && uncertain.isBlank() && messages.any { it.text == "Synthetic reply" } } }
        compose.runOnIdle {
            vm.composer(TextFieldValue("Left there"))
            vm.client?.closeNative()
            fixture.storageUnavailableOnResume = id
            fixture.deleteOnHermes(id)
            vm.send()
        }
        assertSoon("Hermes refuses it, his words are kept", vm, fixture) { vm.chat.value.run { sessionId == id && status == "Chat unavailable · draft kept" && queued.any { it.text == "Left there" } } }
        assertSoon("it stands under the deleted chats", vm, fixture) { vm.ui.value.localDeletedChats.any { sessionRowId(it) == id } }
        assertTrue("and has no other row: ${describe(vm, fixture)}", !vm.lists(id) && !ownRowSaved(fixture, id))
        fixture.sessionListFailures = emptyMap()
        compose.runOnIdle { vm.newChat() }
        opensAnotherEmptyChat(vm, fixture, than = id)
        compose.runOnIdle { vm.openConversation(vm.ui.value.localDeletedChats.first { sessionRowId(it) == id }) }
        assertSoon("a tap brings him to his words", vm, fixture) { vm.chat.value.run { sessionId == id && confirmedDeleted && queued.any { it.text == "Left there" } } }
        assertEquals("and they did not go out", listOf("First words"), submitted(fixture))
    }
    /** ... in an ordinary new chat, his first message refused: its row stands and leads there, beside the next New chat and after a restart. */
    @Test(timeout = 240_000) fun aRefusedFirstMessageInANewChatHasARow() = withColdPhone(setupDone = true) { vm, fixture ->
        val id = anOrdinaryNewChat(vm, fixture)
        fixture.refusePromptText = "Left there"
        compose.runOnIdle { vm.composer(TextFieldValue("Left there")); vm.send() }
        assertSoon("his message is not sent", vm, fixture) { vm.chat.value.queued.any { it.text == "Left there" && it.state == "settled" } }
        compose.runOnIdle { vm.openById("chat-b") }
        theTappedChatOpensAndStays(vm, fixture)
        readsTheList(vm)
        assertEquals("one row: ${describe(vm, fixture)}", listOf("New conversation"), vm.ui.value.sessions.filter { sessionRowId(it) == id }.map { it.string("title") })
        // Beacon reads the list by itself every 10 s, with up to three questions; by the fourth the first read is through.
        val reads = fixture.sessionListQueries.size
        compose.waitUntil(60_000) { fixture.sessionListQueries.size >= reads + 4 }
        assertTrue("and stays over that: ${describe(vm, fixture)}", vm.lists(id) && ownRowSaved(fixture, id))
        compose.runOnIdle { vm.newChat() }
        opensAnotherEmptyChat(vm, fixture, than = id)
        assertTrue("the next new chat is empty", vm.chat.value.queued.isEmpty() && vm.composer.value.text.isEmpty())
        val restarted = ViewModelStore()
        try {
            val next = closedAndStartedAgain(vm, fixture, restarted) {}
            readsTheList(next)
            assertTrue("its row stands after a restart: ${describe(next, fixture)}", next.lists(id))
            compose.runOnIdle { next.openById(id) }
            assertSoon("a tap brings him to his message", next, fixture) { next.chat.value.run { sessionId == id && projectionReady && queued.any { it.text == "Left there" } } && !selecting(next) }
            compose.runOnIdle { next.newChat() }
            opensAnotherEmptyChat(next, fixture, than = id)
            readsTheList(next)
            assertTrue("and beside one more new chat", next.lists(id))
        } finally { compose.runOnUiThread { restartedModel.value = null; restarted.clear() } }
    }
    /** ... New chat right over the refused message opens another chat: the tap is never without an answer, and the message stays in its own. */
    @Test(timeout = 180_000) fun newChatOverARefusedFirstMessageOpensAnotherOne() = withColdPhone(setupDone = true) { vm, fixture ->
        val id = anOrdinaryNewChat(vm, fixture)
        fixture.refusePromptText = "Left there"
        compose.runOnIdle { vm.composer(TextFieldValue("Left there")); vm.send() }
        assertSoon("his message is not sent", vm, fixture) { vm.chat.value.queued.any { it.text == "Left there" && it.state == "settled" } }
        compose.runOnIdle { vm.newChat() }
        opensAnotherEmptyChat(vm, fixture, than = id)
        assertTrue("the next new chat is empty", vm.chat.value.queued.isEmpty() && vm.composer.value.text.isEmpty())
        readsTheList(vm)
        assertTrue("its row stands: ${describe(vm, fixture)}", vm.lists(id))
        compose.runOnIdle { vm.openById(id) }
        assertSoon("a tap brings him to his message", vm, fixture) { vm.chat.value.run { sessionId == id && queued.any { it.text == "Left there" } } }
    }
    /** ... refused only after he tapped New chat, while it was still on its way. */
    @Test(timeout = 180_000) fun aFirstMessageRefusedAfterTheNextNewChatHasARow() = withColdPhone(setupDone = true) { vm, fixture ->
        val id = anOrdinaryNewChat(vm, fixture)
        fixture.refusePromptText = "Left there"
        fixture.holdPromptAcknowledgement = true
        compose.runOnIdle { vm.composer(TextFieldValue("Left there")); vm.send() }
        assertSoon("his words are on their way", vm, fixture) { vm.composer.value.text.isEmpty() && fixture.hasHeldAcknowledgement() }
        assertTrue("a send on its way makes no row of its own", !ownRowSaved(fixture, id))
        compose.runOnIdle { vm.newChat() }
        opensAnotherEmptyChat(vm, fixture, than = id)
        fixture.releasePromptAcknowledgement()
        assertSoon("refused, his words are back in its box", vm, fixture) {
            runBlocking { app.cache.read(fixture.scope.session(id), "draft") }?.let(Draft::decodeStored)?.queued.orEmpty().any { it.text == "Left there" && it.state == "settled" }
        }
        readsTheList(vm)
        assertTrue("its row stands: ${describe(vm, fixture)}", vm.lists(id))
        compose.runOnIdle { vm.openById(id) }
        assertSoon("a tap brings him to his message", vm, fixture) { vm.chat.value.run { sessionId == id && queued.any { it.text == "Left there" } } }
    }
    /** ... it waits for a connection, and goes out: then the one row is Hermes' own. */
    @Test(timeout = 180_000) fun aWaitingFirstMessageInANewChatHasARowUntilHermesListsIt() = withColdPhone(setupDone = true) { vm, fixture ->
        val id = anOrdinaryNewChat(vm, fixture)
        fixture.persistCanonicalUserRows = true
        waitsIn(vm, fixture, listOf(QueuedMessage("Left there", outcome = OFFLINE_OUTCOME)))
        compose.runOnIdle { vm.openById("chat-b") }
        assertSoon("its row stands", vm, fixture) { vm.chat.value.sessionId == "chat-b" && vm.lists(id) }
        compose.runOnIdle { vm.drainOfflineOutbox() }
        assertSoon("his words go out", vm, fixture) { submitted(fixture) == listOf("Left there") }
        assertSoon("nothing waits any more", vm, fixture) {
            runBlocking { app.cache.read(fixture.scope.session(id), "draft") }?.let(Draft::decodeStored)?.queued.orEmpty().none { it.state == "queued" }
        }
        readsTheList(vm)
        assertSoon("Hermes' row takes over", vm, fixture) {
            vm.ui.value.sessions.filter { sessionRowId(it) == id }.map { it.optBoolean("unsent") } == listOf(false) && !ownRowSaved(fixture, id)
        }
    }
    /** An empty chat of a plain New chat, which Hermes does not list. */
    private fun anOrdinaryNewChat(vm: BeaconViewModel, fixture: NativeExperienceFixture): String {
        openHistoryOverChatA(vm, fixture)
        fixture.hidesEmptyChats = true
        compose.runOnIdle { vm.newChat() }
        opensAnotherEmptyChat(vm, fixture, than = "")
        return vm.chat.value.sessionId
    }
    /** ... a private chat never gets a row. */
    @Test(timeout = 150_000) fun wordsLeftInAPrivateChatMakeNoRow() = withColdPhone(setupDone = true) { vm, fixture ->
        openHistoryOverChatA(vm, fixture)
        compose.runOnIdle { vm.newPrivateChat() }
        assertSoon("the private chat opens", vm, fixture) { vm.chat.value.run { privateChat && sessionId.isNotBlank() && projectionReady } && !vm.ui.value.newChatOpening && !selecting(vm) }
        val id = vm.chat.value.sessionId
        compose.runOnIdle { vm.composer(TextFieldValue("Secret words")) }
        compose.runOnIdle { vm.openById("chat-b") }
        assertSoon("he is in another chat", vm, fixture) { vm.chat.value.sessionId == "chat-b" && !selecting(vm) }
        assertTrue("no row that was not there: ${describe(vm, fixture)}", vm.ui.value.sessions.none { it.optBoolean("unsent") } && !vm.lists(id))
    }
    /** ... the empty chat Beacon remembers could not open, so its page has the card. New chat here in a project opens that project's chat, not the empty one. */
    @Test(timeout = 180_000) fun newChatHereOverTheCardOfTheEmptyChatOpensTheProjectsChat() = withColdPhone(setupDone = true) { vm, fixture ->
        var empty = ""
        whileANewChatIsMade(vm, fixture) { _, made ->
            compose.runOnIdle { vm.tab("Tasks") }
            fixture.releaseCreateAcknowledgement()
            assertSoon("the empty chat is remembered", vm, fixture) { !vm.ui.value.newChatOpening && runBlocking { app.cache.read(fixture.scope, "new-chat-shell") } in made() }
            empty = made().single()
        }
        fixture.historyRefusalCode = 503
        try {
            compose.runOnIdle { vm.tab("Chat") }
            theCardStands(vm, fixture)
        } finally { fixture.historyRefusalCode = null }
        compose.runOnIdle { vm.more("Projects"); vm.newChat(JSONObject().put("project_id", "p_synthetic").put("workspace", "C:/synthetic-workspace")) }
        opensAnotherEmptyChat(vm, fixture, than = "")
        assertNotEquals("the project's own chat: ${describe(vm, fixture)}", empty, vm.chat.value.sessionId)
    }
    /** ... New thread, tapped in another chat meanwhile, opens as that thread, once. */
    @Test(timeout = 150_000) fun aThreadAskedForInAnotherChatWhileANewChatIsMadeOpens() = withColdPhone(setupDone = true) { vm, fixture ->
        whileANewChatIsMade(vm, fixture) { asked, _ ->
            compose.runOnIdle { vm.openById("chat-b") }
            theTappedChatOpensAndStays(vm, fixture)
            compose.runOnIdle { vm.newThread("Synthetic trip") }
            fixture.releaseCreateAcknowledgement()
            opensAnotherEmptyChat(vm, fixture, than = "")
            assertEquals("the thread he named: ${describe(vm, fixture)}", "Synthetic trip", vm.chat.value.title)
            assertEquals("the new chat and the thread, no third", 2, asked())
        }
    }
    /** ... New chat tapped once more on that page: his message goes out in the chat that opens, and no empty one comes over it while the page still reads on a slow line. */
    @Test(timeout = 150_000) fun aMessageSentAfterASecondNewChatTapKeepsItsChat() = withColdPhone(canonical = false, setupDone = true) { vm, fixture ->
        whileANewChatIsMade(vm, fixture) { asked, _ ->
            compose.runOnIdle { vm.newChat() }
            fixture.restDelayMs = 3_000
            try {
                fixture.releaseCreateAcknowledgement()
                compose.waitUntil(20_000) { vm.chat.value.run { sessionId.startsWith("new-") && projectionReady } }
                val chat = vm.chat.value.sessionId
                compose.runOnIdle { vm.composer(TextFieldValue("First words")); vm.send() }
                assertSoon("Hermes has his message", vm, fixture) { chat !in (any(vm, "initialShells") as Map<*, *>).values }
                assertTrue("the page still reads: ${describe(vm, fixture)}", selecting(vm))
                compose.waitUntil(60_000) { !selecting(vm) }
                Thread.sleep(500); compose.waitForIdle()
                assertEquals("he stays with his message, and Hermes makes no other chat: ${describe(vm, fixture)}", chat to 1, vm.chat.value.sessionId to asked())
            } finally { fixture.restDelayMs = 0 }
        }
    }
    /** ... and New chat tapped in the list after he sent there opens another one. */
    @Test(timeout = 150_000) fun aNewChatTapAfterAMessageOpensAnotherChat() = aNewChatTapAfterAMessage(reads = false)
    /** ... also once Hermes has made the first one and its page still reads. */
    @Test(timeout = 150_000) fun aNewChatTapAfterAMessageOnAPageThatStillReadsOpensAnotherChat() = aNewChatTapAfterAMessage(reads = true)
    private fun aNewChatTapAfterAMessage(reads: Boolean) = withColdPhone(setupDone = true) { vm, fixture ->
        whileANewChatIsMade(vm, fixture) { asked, made ->
            val first = made().single()
            val reading = CompletableDeferred<Unit>()
            val goOn = CompletableDeferred<Unit>()
            fixture.persistCanonicalUserRows = true
            compose.runOnIdle { vm.composer(TextFieldValue("First words")); vm.send() }
            compose.waitUntil(5_000) { vm.chat.value.uncertain.isNotBlank() }
            if (reads) vm.restoreReadGateForTest = { if (it.session == first && reading.complete(Unit)) goOn.await() }
            fixture.restDelayMs = 3_000
            try {
                if (reads) {
                    fixture.releaseCreateAcknowledgement()
                    compose.waitUntil(20_000) { reading.isCompleted }
                    assertTrue("his page stands and still reads: ${describe(vm, fixture)}", vm.chat.value.sessionId == first && selecting(vm))
                }
                compose.runOnIdle { vm.toggleSessions(true) }
                compose.onNodeWithTag("navigation-new-chat").performClick()
                compose.waitForIdle()
                assertFalse("the list closes in the tap", vm.ui.value.showSessions)
                goOn.complete(Unit)
                fixture.releaseCreateAcknowledgement()
                goesOutOnce(vm, fixture, "First words")
                assertSoon("another, empty chat opens", vm, fixture, 60_000) {
                    !selecting(vm) && vm.chat.value.run { projectionReady && messages.isEmpty() && uncertain.isBlank() && sessionId == (made() - first).singleOrNull() }
                }
                assertEquals("Hermes was asked for the two he wanted", 2, asked())
                assertTrue("his message stands in the chat he sent it in", "First words" in fixture.sessions.getValue(first).getJSONArray("messages").toString())
            } finally { goOn.complete(Unit); vm.restoreReadGateForTest = null; fixture.restDelayMs = 0 }
        }
    }
    /** ... New thread waits for the chat that is being made. Has he opened another chat by then, one line says that the thread did not open. */
    @Test(timeout = 150_000) fun aThreadThatCouldNotOpenAnyMoreSaysSo() = withColdPhone(setupDone = true) { vm, fixture ->
        whileANewChatIsMade(vm, fixture) { asked, _ ->
            compose.runOnIdle { vm.tab("Chat"); vm.newThread("Synthetic trip") }
            compose.runOnIdle { vm.openById("chat-b") }
            theTappedChatOpensAndStays(vm, fixture)
            fixture.releaseCreateAcknowledgement()
            assertSoon("one line says so", vm, fixture) { vm.ui.value.notice == INITIAL_CREATE_FAILED }
            assertEquals("he stays where he is, and no thread is made: ${describe(vm, fixture)}", "chat-b" to 1, vm.chat.value.sessionId to asked())
        }
    }
    /** ... the Private chat switch, turned on in another chat meanwhile: a private chat opens without the words of the ordinary page, and those wait for the next New chat. */
    @Test(timeout = 150_000) fun thePrivateSwitchInAnotherChatWhileANewChatIsMadeOpensAPrivateChat() = withColdPhone(setupDone = true) { vm, fixture ->
        whileANewChatIsMade(vm, fixture) { _, _ ->
            compose.runOnIdle { vm.composer(TextFieldValue("Typed on the ordinary page")) }
            compose.runOnIdle { vm.openById("chat-b") }
            theTappedChatOpensAndStays(vm, fixture)
            compose.runOnIdle { vm.newPrivateChat() }
            fixture.releaseCreateAcknowledgement()
            opensAnotherEmptyChat(vm, fixture, than = "")
            assertEquals("a private chat, with nothing in its box: ${describe(vm, fixture)}", true to "", vm.chat.value.privateChat to vm.composer.value.text)
            val private = vm.chat.value.sessionId
            compose.runOnIdle { vm.newChat() }
            opensAnotherEmptyChat(vm, fixture, than = private)
            assertEquals("the ordinary page has its words: ${describe(vm, fixture)}", false to "Typed on the ordinary page", vm.chat.value.privateChat to vm.composer.value.text)
        }
    }
    /** ... turned on twice, with another chat in between: Hermes makes one private chat. */
    @Test(timeout = 150_000) fun thePrivateSwitchTurnedOnTwiceMakesOnePrivateChat() = withColdPhone(setupDone = true) { vm, fixture ->
        whileANewChatIsMade(vm, fixture, private = true) { asked, _ ->
            compose.runOnIdle { vm.openById("chat-b") }
            theTappedChatOpensAndStays(vm, fixture)
            compose.runOnIdle { vm.newPrivateChat() }
            fixture.releaseCreateAcknowledgement()
            opensAnotherEmptyChat(vm, fixture, than = "")
            assertTrue("a private chat: ${describe(vm, fixture)}", vm.chat.value.privateChat)
            assertEquals("one chat was asked for", 1, asked())
        }
    }
    /** ... something shared to a new chat meanwhile lands in that chat, not in Beacon's. */
    @Test(timeout = 150_000) fun aShareIntoANewChatWhileOneIsMadeLandsInIt() = aShareIntoANewChatWhileOneIsMade(sent = false)
    /** ... and after a message he sent there: that one goes out in its chat, and the share gets another. */
    @Test(timeout = 150_000) fun aShareIntoANewChatAfterAMessageLandsInAnotherOne() = aShareIntoANewChatWhileOneIsMade(sent = true)
    private fun aShareIntoANewChatWhileOneIsMade(sent: Boolean) = withColdPhone(setupDone = true) { vm, fixture ->
        val account = fixture.scope.copy(profile = "", session = "")
        val share = dev.hermes.android.share.SharedDraft(java.util.UUID.randomUUID().toString(), dev.hermes.android.share.ShareTarget.NewChat, fixture.scope.profile,
            Draft("Synthetic shared words"), System.currentTimeMillis())
        whileANewChatIsMade(vm, fixture) { asked, made ->
            val first = made().single()
            fixture.persistCanonicalUserRows = true
            runBlocking { app.cache.saveSharedDraft(account, share) }
            if (sent) {
                compose.runOnIdle { vm.composer(TextFieldValue("First words")); vm.send() }
                compose.waitUntil(5_000) { vm.chat.value.uncertain.isNotBlank() }
            }
            try {
                compose.runOnIdle { vm.deliverShared(open = true, shareId = share.id) }
                // The share is read from the phone first; only then it asks for its chat.
                Thread.sleep(1_000); compose.waitForIdle()
                fixture.releaseCreateAcknowledgement()
                if (sent) goesOutOnce(vm, fixture, "First words")
                opensAnotherEmptyChat(vm, fixture, than = if (sent) first else "")
                assertSoon("the shared words stand in the box", vm, fixture) { "Synthetic shared words" in vm.composer.value.text }
                assertEquals("on the Chat tab, in a new chat: ${describe(vm, fixture)}", "Chat" to if (sent) 2 else 1, vm.ui.value.tab to asked())
                if (sent) assertTrue("his message stands in the chat he sent it in", "First words" in fixture.sessions.getValue(first).getJSONArray("messages").toString())
            } finally { runBlocking { app.cache.delete(account, dev.hermes.android.share.sharedDraftKind(share.id)) } }
        }
    }
    /** ... a message he sent on that page before he left it stands in the new page's box, and Send there sends it, once. */
    @Test(timeout = 150_000) fun theSameWordsCanBeSentAgainOnTheNextNewPage() = withColdPhone(setupDone = true) { vm, fixture ->
        whileANewChatIsMade(vm, fixture) { _, _ ->
            compose.runOnIdle { vm.composer(TextFieldValue("Hello")); vm.send() }
            compose.waitUntil(5_000) { vm.chat.value.uncertain.isNotBlank() }
            compose.runOnIdle { vm.openById("chat-b") }
            theTappedChatOpensAndStays(vm, fixture)
            compose.runOnIdle { vm.newChat() }
            assertEquals("the words stand on the page: ${describe(vm, fixture)}", "Hello", vm.composer.value.text)
            compose.runOnIdle { vm.send() }
            fixture.releaseCreateAcknowledgement()
            goesOutOnce(vm, fixture, "Hello")
            assertFalse("he is not told that it was not sent: '${vm.ui.value.notice}'", vm.ui.value.notice.startsWith("Not sent"))
        }
    }

    /** ... and when Hermes cannot make that chat, the box is not locked: Send asks again, and his message goes out once. */
    @Test(timeout = 150_000) fun aFailedFirstChatOfAProfileLeavesTheBoxOpen() = withColdPhone(setupDone = true) { vm, fixture ->
        withAChatOfCoder(vm, fixture) {
            fixture.failNextCreate = 500 to "Synthetic refusal"
            compose.runOnIdle { vm.switchProfile("coder") }
            theCardStands(vm, fixture)
            compose.onNodeWithTag("message-input").assertIsEnabled().performTextReplacement("Hello")
            compose.runOnIdle { vm.send() }
            goesOutOnce(vm, fixture, "Hello")
        }
    }

    /** ... and New chat tapped while the switch still runs: the older saved box is not painted over what he types there. */
    @Test(timeout = 150_000) fun theEndOfASwitchKeepsWhatHeTypedOnNewChat() = withColdPhone(setupDone = true) { vm, fixture ->
        withAChatOfCoder(vm, fixture) { chat ->
            runBlocking { app.cache.write(chat.copy(session = ""), "initial-draft", Draft("Left before").encode(), protected = true) }
            fixture.profileReadDelayMs = 4_000
            compose.runOnIdle { vm.switchProfile("coder") }
            compose.waitUntil(20_000) { vm.ui.value.profile == "coder" && vm.chat.value.sessionId.isBlank() }
            compose.runOnIdle { vm.newChat(); vm.composer(TextFieldValue("Typed instead")) }
            opensAnotherEmptyChat(vm, fixture, than = "")
            settle(vm, fixture)
            assertEquals("what he typed stands: ${describe(vm, fixture)}", "Typed instead", vm.composer.value.text)
        }
    }

    /** Row 503: another chat of that profile tapped while the switch still runs is the later wish. */
    @Test(timeout = 150_000) fun aLaterTapDuringTheSwitchWins() = withColdPhone(setupDone = true) { vm, fixture ->
        withAChatOfCoder(vm, fixture) { chat ->
            val later = chat.copy(session = "coder-later")
            fixture.addProfileConversation("coder", later.session, "Later coder chat")
            try {
                whileTheSwitchRuns(vm, fixture, chat) { vm.openById(later.session) }
                theTappedChatOpensAndStays(vm, fixture, later.session, "Synthetic conversation for coder")
            } finally { runBlocking { listOf("session", "draft").forEach { app.cache.delete(later, it) } } }
        }
    }

    /** Row 503: he looks at another page while the switch runs. That page stays, and the chat he tapped is still the one on the Chat tab. */
    @Test(timeout = 150_000) fun anotherPageDuringTheSwitchKeepsTheTappedChat() = withColdPhone(setupDone = true) { vm, fixture ->
        withAChatOfCoder(vm, fixture) { chat ->
            val last = chat.copy(session = "coder-last")
            fixture.addProfileConversation("coder", last.session, "Last coder chat")
            runBlocking { app.cache.write(last.copy(session = ""), "selected-session", last.session, protected = true) }
            try {
                whileTheSwitchRuns(vm, fixture, chat) { vm.tab("Tasks") }
                compose.waitUntil(40_000) { vm.client?.scope?.profile == "coder" && vm.ui.value.connected && vm.chat.value.projectionReady && !selecting(vm) }
                Thread.sleep(2_000)
                assertEquals("his page and his chat: ${describe(vm, fixture)}", "Tasks" to chat.session, vm.ui.value.tab to vm.chat.value.sessionId)
            } finally { runBlocking { listOf("session", "draft").forEach { app.cache.delete(last, it) } } }
        }
    }

    /** The Chat tab holds a new chat that could not open, so nothing stands there, and he is on the board. */
    private fun onTheBoardOverAnEmptyChatTab(vm: BeaconViewModel, fixture: NativeExperienceFixture) {
        fixture.loseNextCreateAnswer = true
        compose.runOnIdle { vm.newChat() }
        compose.waitUntil(20_000) { vm.ui.value.newChatError.isNotBlank() && !vm.ui.value.newChatOpening }
        compose.runOnIdle { vm.tab("Tasks") }
        assertEquals("nothing stands on the Chat tab: ${describe(vm, fixture)}", "", vm.chat.value.sessionId)
    }

    /** Row 503: a card's From line leads to a chat of another profile. The board stays until that chat stands, and Back still leads to the board. */
    @Test(timeout = 150_000) fun aCardsChatOfAnotherProfileOpensWithoutANewChatPage() = withColdPhone(setupDone = true) { vm, fixture ->
        withAChatOfCoder(vm, fixture) { chat ->
            onTheBoardOverAnEmptyChatTab(vm, fixture)
            val states = statesUntilOpen(vm, fixture, chat.session, "Synthetic conversation for coder", drawable = true) { vm.openFromBoard(rowOf(chat)) }
            noNewChatPage(states)
            assertEquals("the way back to the board", fixture.scope, vm.boardReturn.value)
        }
    }

    /** Row 503: Hermes refuses that switch: he is back on the board. */
    @Test(timeout = 120_000) fun aCardsChatThatCannotOpenLeavesHimOnTheBoard() = withColdPhone(setupDone = true) { vm, fixture ->
        withAChatOfCoder(vm, fixture) { chat ->
            onTheBoardOverAnEmptyChatTab(vm, fixture)
            fixture.profileCatalogUnavailable = true
            try {
                compose.runOnIdle { vm.openFromBoard(rowOf(chat)) }
                compose.waitUntil(20_000) { vm.ui.value.error.isNotBlank() && vm.ui.value.profile == fixture.scope.profile }
                assertEquals("the board: ${describe(vm, fixture)}", "Tasks", vm.ui.value.tab)
            } finally { fixture.profileCatalogUnavailable = false }
        }
    }

    /** Row 503: a new chat is still opening, and Hermes refuses the switch to a chat of another profile. The page asks for its chat again, and New chat can be tapped. */
    @Test(timeout = 150_000) fun aRefusedSwitchOverAnOpeningNewChatOpensItAgain() = withColdPhone(setupDone = true) { vm, fixture ->
        withAChatOfCoder(vm, fixture) { chat ->
            fixture.holdCreateAcknowledgement = true
            try {
                compose.runOnIdle { vm.newChat() }
                theSwitchIsRefused(vm, fixture, chat)
            } finally { fixture.profileCatalogUnavailable = false; fixture.releaseCreateAcknowledgement() }
        }
    }

    /** Row 503: the same over the first chat that Beacon opens by itself. It is asked for once more by the same request, so Hermes has one new chat. */
    @Test(timeout = 150_000) fun aRefusedSwitchOverBeaconsOwnFirstChatOpensItAgain() = withColdPhone(setupDone = true, copy = SavedCopy.None) { vm, fixture ->
        val chat = fixture.scope.copy(profile = "coder").session("coder-503")
        fixture.addProfileConversation("coder", chat.session, "Coder chat")
        runBlocking { app.cache.delete(fixture.scope, "selected-session") }
        fixture.holdCreateAcknowledgement = true
        try {
            startUp(vm, fixture, wizard = false)
            fixture.profileReadDelayMs = 1_500
            theSwitchIsRefused(vm, fixture, chat)
            assertEquals("one new chat on Hermes: ${describe(vm, fixture)}", 1, fixture.sessions.keys.count { it.startsWith("new-") })
        } finally {
            fixture.profileReadDelayMs = 0; fixture.profileCatalogUnavailable = false; fixture.releaseCreateAcknowledgement()
            runBlocking { listOf("session", "draft", "running-turn").forEach { app.cache.delete(chat, it) } }
        }
    }

    /** A new chat is on its way, he taps [chat] of another profile and Hermes refuses that switch: the new chat opens. */
    private fun theSwitchIsRefused(vm: BeaconViewModel, fixture: NativeExperienceFixture, chat: Scope) {
        hermesHoldsItsAnswer(vm, fixture)
        // The first answer stays on its way; the next create is answered.
        fixture.holdCreateAcknowledgement = false
        fixture.profileCatalogUnavailable = true
        compose.runOnIdle { vm.openConversation(rowOf(chat)) }
        compose.waitUntil(20_000) { vm.ui.value.profile == "coder" }
        compose.waitUntil(20_000) { vm.ui.value.profile == fixture.scope.profile }
        fixture.profileCatalogUnavailable = false
        val opened = runCatching { compose.waitUntil(30_000) { vm.chat.value.run { sessionId.startsWith("new-") && projectionReady } && !vm.ui.value.newChatOpening && !selecting(vm) } }.isSuccess
        assertTrue("the new chat opens: ${describe(vm, fixture)}", opened)
    }

    /** Row 503: and so is New chat. */
    @Test(timeout = 150_000) fun newChatDuringTheSwitchWins() = withColdPhone(setupDone = true) { vm, fixture ->
        withAChatOfCoder(vm, fixture) { chat ->
            whileTheSwitchRuns(vm, fixture, chat) { vm.newChat() }
            val opened = runCatching { compose.waitUntil(40_000) { vm.client?.scope?.profile == "coder" && vm.chat.value.sessionId.startsWith("new-") && vm.chat.value.projectionReady && !vm.ui.value.newChatOpening && !selecting(vm) } }.isSuccess
            Thread.sleep(2_000)
            assertTrue("his new chat stands: ${describe(vm, fixture)}", opened && vm.chat.value.sessionId.startsWith("new-"))
            assertFalse("the profile by its one name: ${destinationLine()}", "(coder)" in destinationLine().orEmpty())
        }
    }

    /** Row 503: the chat that was open in the other profile never shows on the way. */
    @Test(timeout = 120_000) fun theLastChatOfTheOtherProfileNeverShows() = withColdPhone(setupDone = true) { vm, fixture ->
        withAChatOfCoder(vm, fixture) { chat ->
            val last = chat.copy(session = "coder-last")
            fixture.addProfileConversation("coder", last.session, "Last coder chat")
            runBlocking { app.cache.write(chat.copy(session = ""), "selected-session", last.session, protected = true) }
            try {
                val states = statesUntilOpen(vm, fixture, chat.session, "Synthetic conversation for coder") { vm.openConversation(rowOf(chat)) }
                assertFalse("only the tapped chat: $states", states.any { "chat='${last.session}'" in it })
                assertTrue("under its own title from the start: $states", states.first { "chat='${chat.session}'" in it }.contains("title='Coder chat'"))
            } finally { runBlocking { listOf("session", "draft").forEach { app.cache.delete(last, it) } } }
        }
    }

    /** Row 503: a private chat of the other profile is private in every state, and never the chat the next start opens. */
    @Test(timeout = 120_000) fun aPrivateChatOfAnotherProfileIsPrivateFromItsFirstState() = withColdPhone(setupDone = true) { vm, fixture ->
        withAChatOfCoder(vm, fixture) { coder ->
            // An id of its own: the phone's mark of a private chat cannot be taken back.
            val chat = coder.copy(session = "coder-private-503")
            fixture.addProfileConversation("coder", chat.session, "Coder chat")
            assertTrue(runBlocking { app.privateChats.mark(chat) })
            val states = statesUntilOpen(vm, fixture, chat.session, "Synthetic conversation for coder") { vm.openConversation(rowOf(chat)) }
            assertEquals("private in every state", emptyList<String>(), states.filter { "chat='${chat.session}'" in it && "private=true" !in it })
            assertNotEquals("not the chat the next start opens", chat.session, runBlocking { app.cache.read(chat.copy(session = ""), "selected-session") })
        }
    }

    /** Row 503: a chat Hermes no longer has ends as in the same profile: on the chat list. */
    @Test(timeout = 120_000) fun aChatOfAnotherProfileThatIsGoneEndsOnTheList() = withColdPhone(setupDone = true) { vm, fixture ->
        withAChatOfCoder(vm, fixture) { chat ->
            fixture.deleteOnHermes(chat.session)
            whileTheSwitchRuns(vm, fixture, chat) { assertFalse("the list made room for the chat", vm.ui.value.showSessions) }
            compose.waitUntil(40_000) { vm.client?.scope?.profile == "coder" && vm.ui.value.showSessions && vm.chat.value.sessionId != chat.session }
            saysThatItIsDeleted(vm, fixture)
        }
    }
    /** A tapped chat is gone and has none of his words: its page never comes, the list stands, and one line on screen says why (upright and unfolded). */
    private fun saysThatItIsDeleted(vm: BeaconViewModel, fixture: NativeExperienceFixture) {
        val line = androidx.compose.ui.test.hasText("This chat was deleted.") and androidx.compose.ui.test.hasAnyAncestor(androidx.compose.ui.test.hasTestTag("native-feedback"))
        assertSoon("a line says that it is deleted", vm, fixture) { compose.onAllNodes(line).fetchSemanticsNodes().isNotEmpty() }
        compose.onNode(line).assertIsDisplayed()
        // The new composer opens behind the list, and an open drawer stays open over it.
        assertSoon("the new chat stands behind it", vm, fixture) { vm.chat.value.sessionId.isNotBlank() && !vm.ui.value.newChatOpening }
        assertTrue("and the list stands: ${describe(vm, fixture)}", vm.ui.value.showSessions)
    }

    /** Row 503: Hermes refuses the switch. The chat tapped for it is forgotten: going to that profile by hand later shows its own last chat. */
    @Test(timeout = 150_000) fun aRefusedSwitchForgetsTheTappedChat() = withColdPhone(setupDone = true) { vm, fixture ->
        withAChatOfCoder(vm, fixture) { chat ->
            val last = chat.copy(session = "coder-last")
            fixture.addProfileConversation("coder", last.session, "Last coder chat")
            runBlocking { app.cache.write(chat.copy(session = ""), "selected-session", last.session, protected = true) }
            try {
                fixture.profileCatalogUnavailable = true
                compose.runOnIdle { vm.openConversation(rowOf(chat)) }
                compose.waitUntil(20_000) { vm.ui.value.profile == fixture.scope.profile && vm.chat.value.sessionId == "chat-a" && vm.ui.value.error.isNotBlank() }
                fixture.profileCatalogUnavailable = false
                val states = statesUntilOpen(vm, fixture, last.session, "Synthetic conversation for coder") { vm.switchProfile("coder") }
                assertFalse("the chat of the refused switch stays closed: $states", states.any { "chat='${chat.session}'" in it })
            } finally {
                fixture.profileCatalogUnavailable = false
                runBlocking { listOf("session", "draft").forEach { app.cache.delete(last, it) } }
            }
        }
    }

    /** Row 503: a notification puts its chat on the screen by a way of its own. */
    @Test(timeout = 120_000) fun aNotificationOpensItsChatWithoutANewChatPage() = withColdPhone(setupDone = true) { vm, fixture ->
        withANoticeOfChatC(vm, fixture) { tapNotice ->
            openHistoryOverChatA(vm, fixture)
            noNewChatPage(statesUntilOpen(vm, fixture, "chat-c", "Synthetic question for Third chat", tap = tapNotice))
        }
    }

    /** Row 488: Hermes shortened a long chat, so History carries its newest id and Hermes answers under its first one. */
    @Test(timeout = 180_000) fun aCompactedChatFromHistoryAnswersStopsAndSettles() = withColdPhone(setupDone = true) { vm, fixture ->
        fixture.addListedChat("chat-c", "Third chat", System.currentTimeMillis() / 1000.0 + 60)
        try {
            openHistoryOverChatA(vm, fixture)
            aCompactedChatWorks(vm, fixture) { compose.onNodeWithTag("history-row:chat-c").performClick() }
        } finally { forgetChatC(fixture) }
    }

    /**
     * Row 488: ... and Hermes' receipt for the message without an answer comes late, so Beacon asks for that answer again. It is the same request to the
     * letter, which Hermes answers with the message it holds: his words go in once.
     */
    @Test(timeout = 180_000) fun aCompactedChatWhoseReceiptIsLateGetsTheMessageOnce() = withColdPhone(setupDone = true) { vm, fixture ->
        fixture.addListedChat("chat-c", "Third chat", System.currentTimeMillis() / 1000.0 + 60)
        try {
            openHistoryOverChatA(vm, fixture)
            aCompactedChatWorks(vm, fixture, lateReceipt = true) { compose.onNodeWithTag("history-row:chat-c").performClick() }
        } finally { forgetChatC(fixture) }
    }

    /** Row 488: ... and takes a file, which names the chat by its first id as the words do. */
    @Test(timeout = 180_000) fun aFileGoesOutInACompactedChat() = withColdPhone(setupDone = true) { vm, fixture ->
        val file = File(app.cacheDir, "exports/compacted-${System.nanoTime()}.txt")
        fixture.addListedChat("chat-c", "Third chat", System.currentTimeMillis() / 1000.0 + 60)
        fixture.firstIds["chat-c"] = FIRST_ID_OF_C
        fixture.stagedFileRelay = true
        fun calls(method: String) = fixture.requests.filter { it.string("method") == method }.map { it.getJSONObject("params").string("session_id") }
        try {
            openHistoryOverChatA(vm, fixture)
            compose.onNodeWithTag("history-row:chat-c").performClick()
            theTappedChatOpensAndStays(vm, fixture, "chat-c", "Synthetic question for Third chat")
            compose.waitUntil(15_000) { vm.preferences.value.busySendLoaded }
            attach(vm, fixture, file)
            compose.runOnIdle { vm.composer(TextFieldValue("Words with a file")) }
            compose.onNodeWithTag("message-send").assertIsEnabled().performClick()
            runCatching { compose.waitUntil(30_000) { calls("prompt.submit").isNotEmpty() } }
            assertEquals("the file and the words go out once: ${describe(vm, fixture)}", listOf(FIRST_ID_OF_C) to listOf(FIRST_ID_OF_C), calls("file.attach") to calls("prompt.submit"))
        } finally { file.delete(); forgetChatC(fixture) }
    }

    /** Row 488: and so does a notification. */
    @Test(timeout = 180_000) fun aCompactedChatFromANotificationAnswersStopsAndSettles() = withColdPhone(setupDone = true) { vm, fixture ->
        withANoticeOfChatC(vm, fixture) { tapNotice ->
            openHistoryOverChatA(vm, fixture)
            compose.runOnIdle { vm.toggleSessions(false) }
            aCompactedChatWorks(vm, fixture) { compose.runOnIdle { tapNotice() } }
        }
    }

    /** Row 488: what the chat asks beside its messages reaches Hermes too, by the id Hermes takes, also before he wrote anything. */
    @Test(timeout = 180_000) fun aCompactedChatIsCaughtUpBeforeAnythingIsSent() = withColdPhone(setupDone = true) { vm, fixture ->
        fixture.addListedChat("chat-c", "Third chat", System.currentTimeMillis() / 1000.0 + 60)
        fixture.firstIds["chat-c"] = FIRST_ID_OF_C
        fun asked(method: String) = fixture.requests.filter { it.string("method") == method }.map { it.getJSONObject("params").string("session_id") }
        try {
            openHistoryOverChatA(vm, fixture)
            compose.onNodeWithTag("history-row:chat-c").performClick()
            theTappedChatOpensAndStays(vm, fixture, "chat-c", "Synthetic question for Third chat")
            compose.runOnIdle { vm.catchMeUp("chat-c", "Synthetic words") }
            compose.waitUntil(20_000) { !vm.catchUp.value.loading }
            assertEquals("asked as ${asked("llm.oneshot")}", "", vm.catchUp.value.failure)
            assertTrue(vm.catchUp.value.lines.isNotEmpty())
            kotlinx.coroutines.runBlocking { vm.rollbackDiff("chat-c", "synthetic-point") }
            assertEquals(listOf(FIRST_ID_OF_C), asked("rollback.diff"))
        } finally { forgetChatC(fixture) }
    }

    private fun aCompactedChatWorks(vm: BeaconViewModel, fixture: NativeExperienceFixture, lateReceipt: Boolean = false, open: () -> Unit) {
        fixture.firstIds["chat-c"] = FIRST_ID_OF_C
        fixture.persistCanonicalUserRows = true
        fixture.persistTerminalMessages = true
        fun calls(method: String) = fixture.requests.filter { it.string("method") == method }.map { it.getJSONObject("params") }
        fun admission() = fixture.canonicalAdmissions.keys.maxByOrNull { it.substringAfter('-').toInt() }!!
        fun shown(words: String) = chatTimelineMessages(vm.chat.value.messages, vm.chat.value.queued).count { it.text == words }
        fun send(words: String) {
            compose.runOnIdle { vm.composer(TextFieldValue(words)) }
            compose.onNodeWithTag("message-send").assertIsEnabled().performClick()
            runCatching { compose.waitUntil(20_000) { calls("prompt.submit").any { it.string("text") == words } } }
            assertEquals("Hermes gets the message, for the chat as Hermes names it: ${describe(vm, fixture)}", listOf(FIRST_ID_OF_C),
                calls("prompt.submit").filter { it.string("text") == words }.map { it.string("session_id") })
        }
        fun replyRuns() = compose.waitUntil(20_000) { vm.chat.value.streamId == FIRST_ID_OF_C && fixture.activeRuntimeForTest() == FIRST_ID_OF_C }
        fun replyEnds(outcome: String, text: String) {
            fixture.setCanonicalAdmission(admission(), "terminal", outcome)
            fixture.emitNativeEvent("message.complete", json("status" to outcome, "text" to text))
            compose.waitUntil(20_000) { vm.chat.value.streamId.isBlank() }
        }
        open()
        theTappedChatOpensAndStays(vm, fixture, "chat-c", "Synthetic question for Third chat")
        compose.waitUntil(15_000) { vm.preferences.value.busySendLoaded }

        send("Words for the shortened chat")
        replyRuns()
        replyEnds("completed", "Answer in the shortened chat")
        compose.waitUntil(20_000) { shown("Answer in the shortened chat") == 1 }
        assertEquals("the answer is in the chat he opened: ${describe(vm, fixture)}", "chat-c", vm.chat.value.sessionId)
        assertEquals("his message stands once", 1, shown("Words for the shortened chat"))

        send("A question he stops")
        replyRuns()
        compose.waitUntil(15_000) { compose.onAllNodes(androidx.compose.ui.test.hasTestTag("message-stop")).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("message-stop").assertIsDisplayed().performClick()
        compose.waitUntil(15_000) { calls("session.interrupt").isNotEmpty() }
        assertEquals("Stop reaches the reply", FIRST_ID_OF_C, calls("session.interrupt").single().string("session_id"))
        Thread.sleep(1_000); compose.waitForIdle()
        assertEquals("Hermes confirmed the stop", "", vm.ui.value.error)
        replyEnds("interrupted", "Stopped part")

        // The answer to this one never comes. He looks at another chat and comes back: Hermes' receipt says that it has the message.
        val unclear = "A message without an answer to it"
        fixture.persistCanonicalUserRows = false
        fixture.holdPromptAcknowledgement = true
        send(unclear)
        compose.waitUntil(15_000) { fixture.hasHeldAcknowledgement() }
        fixture.nativeTurnStatus = "idle"
        compose.runOnIdle { vm.openById("chat-a") }
        compose.waitUntil(30_000) { vm.chat.value.sessionId == "chat-a" && vm.chat.value.projectionReady && !selecting(vm) }
        fixture.nativeTurnStatus = "working"
        val receipt = java.util.concurrent.CountDownLatch(1)
        if (lateReceipt) {
            fixture.holdPromptAcknowledgement = false // The first answer stays lost; the second request gets one.
            fixture.receiptGateFor = admission()
            fixture.receiptGate = receipt
        }
        compose.runOnIdle { vm.openById("chat-c") }
        if (lateReceipt) try {
            val again = runCatching { compose.waitUntil(25_000) { calls("prompt.submit").count { it.string("text") == unclear } > 1 } }.isSuccess
            assertTrue("Beacon asks for the answer again: held receipts=${fixture.receiptsHeld.get()} ${describe(vm, fixture)}", again)
        } finally { fixture.receiptGate = null; receipt.countDown() }
        compose.waitUntil(30_000) { vm.chat.value.sessionId == "chat-c" && vm.chat.value.projectionReady && !selecting(vm) }
        runCatching { compose.waitUntil(30_000) { calls("prompt.receipt").any { it.string("admission_id") == admission() } && vm.chat.value.uncertain.isBlank() } }
        assertEquals("Hermes is asked about the message", setOf(FIRST_ID_OF_C), calls("prompt.receipt").filter { it.string("admission_id") == admission() }.map { it.string("session_id") }.toSet())
        assertEquals("and the message is no longer unclear: ${describe(vm, fixture)}", "", vm.chat.value.uncertain)
        replyRuns()
        fixture.persistCanonicalUserRow(admission())
        replyEnds("completed", "Answer to the unclear one")
        compose.waitUntil(20_000) { shown("Answer to the unclear one") == 1 }
        fixture.dropHeldAcknowledgements()
        Thread.sleep(3_000); compose.waitForIdle()
        // Beacon may ask for a lost answer again. To Hermes that is one message only when the chat, the id and everything else in it are the same.
        val requests = calls("prompt.submit").filter { it.string("text") !in setOf("Words for the shortened chat", "A question he stops") }
            .map { params -> params.keys().asSequence().sorted().joinToString { "$it=${params.opt(it)}" } }
        assertEquals("one message for Hermes: $requests ${describe(vm, fixture)}", 1, requests.distinct().size)
        assertTrue("with his words: $requests", "text=$unclear" in requests.first())
        assertEquals("and stands once: ${describe(vm, fixture)}", 1, shown(unclear))
        assertEquals("chat-c", vm.chat.value.sessionId)
    }

    /** Row 503, the control: a chat of the same profile opens as it always did. */
    @Test(timeout = 120_000) fun aChatOfTheSameProfileOpensAsBefore() = withColdPhone(setupDone = true) { vm, fixture ->
        openHistoryOverChatA(vm, fixture)
        noNewChatPage(statesUntilOpen(vm, fixture, "chat-b", "Keep the literal") { vm.tab("Chat"); vm.openConversation(JSONObject().put("session_id", "chat-b").put("profile", fixture.scope.profile)) })
    }

    /** Row 498: the tapped chat was deleted elsewhere. It is asked for once more by the reconnect, and never again. */
    @Test(timeout = 150_000) fun aTappedChatThatIsGoneIsNotAskedForAtEveryReconnect() = withColdPhone(setupDone = true) { vm, fixture ->
        openHistoryOverChatA(vm, fixture)
        whileAReconnectEnds(vm, fixture, then = { fixture.deleteOnHermes("chat-b") })
        fun reads() = fixture.requests.count { it.string("path").startsWith("/api/sessions/chat-b") }
        compose.waitUntil(30_000) { vm.ui.value.connected && !vm.ui.value.loading && !selecting(vm) && reads() > 0 }
        Thread.sleep(2_000)
        val asked = reads()
        val client = vm.client
        compose.runOnIdle { vm.connect(fixture.scope.origin) }
        compose.waitUntil(30_000) { vm.client != null && vm.client !== client && vm.ui.value.connected && !vm.ui.value.loading && !selecting(vm) }
        Thread.sleep(2_000)
        assertEquals("no more reads of the chat that is gone: ${describe(vm, fixture)}", asked, reads())
    }

    /** Row 498: a private chat comes back as a private one, never as the chat the next start opens. */
    @Test(timeout = 120_000) fun aTappedPrivateChatStaysPrivate() = withColdPhone(setupDone = true) { vm, fixture ->
        // An id of its own: the phone's mark of a private chat cannot be taken back, and other cases use chat-b.
        val id = "chat-private-498"
        fixture.addListedChat(id, "Private chat", 1_700_000_000.0)
        assertTrue(runBlocking { app.privateChats.mark(fixture.scope.session(id)) })
        openHistoryOverChatA(vm, fixture)
        whileAReconnectEnds(vm, fixture, tap = { compose.runOnIdle { vm.tab("Chat"); vm.openById(id) } })
        theTappedChatOpensAndStays(vm, fixture, id, "Synthetic question for Private chat")
        assertTrue("still private: ${describe(vm, fixture)}", vm.chat.value.privateChat)
        assertNotEquals("not the chat the next start opens", id, runBlocking { app.cache.read(fixture.scope, "selected-session") })
    }

    /** Row 498: a notification tapped after the chat is the later wish. */
    @Test(timeout = 120_000) fun aNotificationTappedAfterTheChatWins() = withColdPhone(setupDone = true) { vm, fixture ->
        withANoticeOfChatC(vm, fixture) { tapNotice ->
            openHistoryOverChatA(vm, fixture)
            // The notice opens on the same connection, so what began is its question to Hermes.
            fixture.holdNextNoticeDetail.set(true)
            try { justAfter(vm, fixture, then = tapNotice, begun = { fixture.noticeDetailHeld.count == 0L }) } finally { fixture.releaseNoticeDetail.countDown() }
            theTappedChatOpensAndStays(vm, fixture, "chat-c", "Synthetic question for Third chat")
        }
    }

    /** Row 498: and a chat tapped while a notification is still opening its own is later than that. */
    @Test(timeout = 120_000) fun aChatTappedWhileANotificationOpensWins() = aChatTappedWhileANotificationOpens()

    /** Row 498, with row 295: ... also when he has gone on to Settings, which stays in front of him. */
    @Test(timeout = 120_000) fun aChatTappedWhileANotificationOpensWinsBehindSettings() = aChatTappedWhileANotificationOpens("Appearance", { vm, _ -> vm.more("Appearance") })

    /** ... and there another profile's page goes on working, with the form and the file he has open. */
    @Test(timeout = 120_000) fun aChatTappedWhileANotificationOpensLeavesAnotherProfilesPageWorking() = aChatTappedWhileANotificationOpens("Memory", { vm, fixture ->
        vm.more("Profiles"); vm.openSettingsProfileTool("coder", "Memory")
        vm.openForm(dev.hermes.android.ui.ActionForm("Synthetic form", "", listOf(dev.hermes.android.ui.Field("name"))))
        flow<EditorState>(vm, "_editor").value = EditorState(fixture.scope, "notes.txt", TextFieldValue("Synthetic file words"), opened = true)
    }) { vm, fixture ->
        assertSoon("the page has no profile to work on: restoring=${vm.settingsProfileRestoring.value} '${vm.settingsProfileRestoreError.value}'", vm, fixture) {
            vm.settingsProfileClient()?.scope?.profile == "coder" && vm.settingsProfile.value == "coder" && !vm.settingsProfileRestoring.value }
        assertEquals("Synthetic form", vm.form.value?.title)
        assertEquals("notes.txt" to "Synthetic file words", vm.editor.value.run { path to text.text })
    }

    private fun aChatTappedWhileANotificationOpens(page: String = "", goThere: (BeaconViewModel, NativeExperienceFixture) -> Unit = { _, _ -> },
        there: (BeaconViewModel, NativeExperienceFixture) -> Unit = { _, _ -> }) = withColdPhone(setupDone = true) { vm, fixture ->
        withANoticeOfChatC(vm, fixture) { tapNotice ->
            openHistoryOverChatA(vm, fixture)
            fixture.holdNextNoticeDetail.set(true)
            try {
                compose.runOnIdle { tapNotice() }
                assertTrue("the notice asks for its chat", fixture.noticeDetailHeld.await(20, java.util.concurrent.TimeUnit.SECONDS))
                compose.runOnIdle { vm.tab("Chat"); vm.openById("chat-b"); goThere(vm, fixture) }
                compose.waitUntil(20_000) { vm.ui.value.morePage == page }
            } finally { fixture.releaseNoticeDetail.countDown() }
            theTappedChatOpensAndStays(vm, fixture)
            assertEquals("he is taken off his page: ${describe(vm, fixture)}", (if (page.isBlank()) "Chat" else "More") to page, vm.ui.value.run { tab to morePage })
            there(vm, fixture)
        }
    }

    /** Row 498, with row 295: he goes on to Settings and the line drops before the tapped chat is on the page. */
    @Test(timeout = 120_000) fun aChatTappedBeforeSettingsAndAReconnectOpens() = withColdPhone(setupDone = true) { vm, fixture ->
        openHistoryOverChatA(vm, fixture)
        justAfter(vm, fixture, then = { vm.more("Appearance"); vm.connect(fixture.scope.origin) })
        theTappedChatOpensAndStays(vm, fixture)
        assertEquals("he is taken off his page: ${describe(vm, fixture)}", "More" to "Appearance", vm.ui.value.run { tab to morePage })
    }

    /** Row 498: a New chat asked for after a look at Settings is the later wish. */
    @Test(timeout = 120_000) fun aNewChatAfterSettingsWinsOverTheTappedChat() = withColdPhone(setupDone = true) { vm, fixture ->
        openHistoryOverChatA(vm, fixture)
        whileAReconnectEnds(vm, fixture, then = { compose.runOnIdle { vm.more("Appearance"); vm.newChat() } })
        chatBNeverOpens(vm, fixture) { vm.ui.value.connected && !vm.ui.value.newChatOpening }
    }

    /** Row 498, with row 497: a call on its way in the open chat sees no change of chat in a reconnect; one asked for in chat A ends once, when chat B comes. */
    @Test(timeout = 150_000) fun aCallOnItsWaySeesTheChangeOfChatOnce() = withColdPhone(setupDone = true) { vm, fixture ->
        openHistoryOverChatA(vm, fixture)
        // The press waits here as it does right after End, so no microphone, service or voice provider is touched.
        @Suppress("UNCHECKED_CAST")
        val starting = dev.hermes.android.voice.CallController::class.java.getDeclaredField("starting").apply { isAccessible = true }.get(app.calls) as MutableStateFlow<Boolean>
        val chats = java.util.concurrent.CopyOnWriteArrayList<String>()
        fun press(id: String): Job { compose.runOnIdle { vm.requestCall(vm.client!!, id) }; return any(vm, "callPress") as Job }
        val watch = CoroutineScope(Dispatchers.Main.immediate).launch { vm.chat.collect { if (chats.lastOrNull() != it.sessionId) chats += it.sessionId } }
        try {
            starting.value = true
            val first = press("chat-a")
            justAfter(vm, fixture)
            theTappedChatOpensAndStays(vm, fixture)
            assertEquals("one change of chat", listOf("chat-a", "chat-b"), chats.toList())
            assertTrue("the call asked for in chat A is over", first.isCancelled && vm.callAsked.value == null)
            val second = press("chat-b")
            val client = vm.client
            compose.runOnIdle { vm.connect(fixture.scope.origin) }
            compose.waitUntil(30_000) { vm.client != null && vm.client !== client && vm.ui.value.connected && !vm.ui.value.loading && !selecting(vm) }
            assertEquals("the reconnect changes no chat", listOf("chat-a", "chat-b"), chats.toList())
            assertTrue("the same press still waits, for chat B", second.isActive && any(vm, "callPress") === second && vm.callAsked.value == "chat-b")
        } finally {
            watch.cancel()
            compose.runOnUiThread { (any(vm, "callPress") as Job?)?.cancel() }
            starting.value = false
        }
    }

    /**
     * Row 498, way 3: the phone cannot save what stands in the old chat's box, over an older saved draft, nor the open file. The tapped chat opens, the
     * owner is told, and the newest words and the file's text are still there.
     */
    @Test(timeout = 150_000) fun aFailedDraftSaveNeitherStopsTheTappedChatNorLosesTheWords() = withColdPhone(setupDone = true) { vm, fixture ->
        val older = "Synthetic words the phone saved"
        val words = "Synthetic words the phone cannot save"
        val chatA = fixture.scope.session("chat-a")
        openHistoryOverChatA(vm, fixture)
        compose.runOnIdle { vm.composer(TextFieldValue(older)) }
        compose.waitUntil(15_000) { runBlocking { app.cache.read(chatA, "draft") }?.contains(older) == true }
        val said = java.util.concurrent.CopyOnWriteArrayList<String>()
        val watch = CoroutineScope(Dispatchers.Main.immediate).launch { vm.ui.collect { ui -> if (ui.notice.isNotBlank() && ui.notice != said.lastOrNull()) said += ui.notice } }
        try {
            whileChatACannotSave(fixture, "draft", "editor:notes.txt") {
                compose.runOnIdle {
                    vm.composer(TextFieldValue(words))
                    flow<EditorState>(vm, "_editor").value = EditorState(chatA, "notes.txt", TextFieldValue("Synthetic file words"), serverText = "Before", opened = true, readId = 498)
                }
                compose.onNodeWithTag("history-row:chat-b").performClick()
                theTappedChatOpensAndStays(vm, fixture)
                assertEquals("he is told: ${describe(vm, fixture)}", listOf("Couldn't save on this phone."), said.toList())
                assertEquals("the file keeps its text", "Synthetic file words", vm.editor.value.text.text)
            }
            compose.runOnIdle { vm.openById("chat-a") }
            compose.waitUntil(30_000) { vm.chat.value.sessionId == "chat-a" && vm.chat.value.projectionReady && !selecting(vm) }
            assertEquals("the newest words are still in chat A's box", words, vm.composer.value.text)
        } finally { watch.cancel(); runBlocking { app.cache.delete(chatA, "editor:notes.txt") } }
    }

    /** Chat A holds [older] on the phone and [newer] only in memory, and chat B is open; the phone can save again. */
    private fun leaveChatAWithUnsavedWords(vm: BeaconViewModel, fixture: NativeExperienceFixture, older: String, newer: String, beforeTheTap: () -> Unit = {}) {
        val chatA = fixture.scope.session("chat-a")
        openHistoryOverChatA(vm, fixture)
        compose.runOnIdle { vm.composer(TextFieldValue(older)) }
        compose.waitUntil(15_000) { runBlocking { app.cache.read(chatA, "draft") }?.contains(older) == true }
        whileChatACannotSave(fixture, "draft") {
            compose.runOnIdle { vm.composer(TextFieldValue(newer)) }
            beforeTheTap()
            compose.onNodeWithTag("history-row:chat-b").performClick()
            theTappedChatOpensAndStays(vm, fixture)
        }
        assertFalse("the phone still holds the older words", runBlocking { app.cache.read(chatA, "draft") }.orEmpty().contains(newer))
    }

    /** Row 498, audit S1: a waiting message of the chat he left goes out. The older words in the store do not replace the newer ones in memory. */
    @Test(timeout = 150_000) fun aWaitingMessageThatGoesOutLeavesTheUnsavedWordsAlone() = withColdPhone(setupDone = true) { vm, fixture ->
        val chatA = fixture.scope.session("chat-a")
        leaveChatAWithUnsavedWords(vm, fixture, "Synthetic older words", "Synthetic newest words")
        runBlocking { app.cache.changeBox(chatA) { it?.copy(queued = listOf(QueuedMessage("Synthetic waiting message", outcome = OFFLINE_OUTCOME))) } }
        compose.runOnIdle { vm.drainOfflineOutbox() }
        compose.waitUntil(30_000) { runBlocking { app.cache.read(chatA, "draft") }?.let(Draft::decodeStored)?.queued?.none { it.state == "queued" } == true }
        compose.waitForIdle()
        compose.runOnIdle { vm.openById("chat-a") }
        compose.waitUntil(30_000) { vm.chat.value.sessionId == "chat-a" && vm.chat.value.projectionReady && !selecting(vm) }
        assertEquals("the newest words are in chat A's box", "Synthetic newest words", vm.composer.value.text)
    }

    /** Row 498: Hermes refuses that waiting message because the chat is for reading only. Its words come back beside the unsaved ones; neither is lost. */
    @Test(timeout = 150_000) fun wordsHermesGivesBackStandBesideTheUnsavedOnes() = withColdPhone(setupDone = true) { vm, fixture ->
        val chatA = fixture.scope.session("chat-a")
        val waiting = "Synthetic waiting message"
        leaveChatAWithUnsavedWords(vm, fixture, "Synthetic older words", "Synthetic newest words")
        fixture.sessionReadOnlyPromptText = waiting
        runBlocking { app.cache.changeBox(chatA) { it?.copy(queued = listOf(QueuedMessage(waiting, outcome = OFFLINE_OUTCOME))) } }
        compose.runOnIdle { vm.drainOfflineOutbox() }
        compose.waitUntil(30_000) { runBlocking { app.cache.read(chatA, "draft") }?.let(Draft::decodeStored)?.queued?.isEmpty() == true }
        compose.waitForIdle()
        compose.runOnIdle { vm.openById("chat-a") }
        compose.waitUntil(30_000) { vm.chat.value.sessionId == "chat-a" && vm.chat.value.projectionReady && !selecting(vm) }
        assertEquals("both stand in chat A's box", "$waiting\n\nSynthetic newest words", vm.composer.value.text)
    }

    /** Row 498, audit S2: Beacon goes to the background once the phone can save again. The words of the chat he left are saved then. */
    @Test(timeout = 150_000) fun unsavedWordsOfAChatHeLeftAreSavedWhenBeaconGoesToTheBackground() = withColdPhone(setupDone = true) { vm, fixture ->
        val chatA = fixture.scope.session("chat-a")
        leaveChatAWithUnsavedWords(vm, fixture, "Synthetic older words", "Synthetic newest words")
        compose.runOnIdle { vm.foreground(false) }
        compose.waitUntil(15_000) { runBlocking { app.cache.read(chatA, "draft") }?.contains("Synthetic newest words") == true }
    }

    /** Row 498, audit round 2: he left Beacon and came back before the tap. The words are still known as unsaved, so they are saved later all the same. */
    @Test(timeout = 180_000) fun unsavedWordsAreNotForgottenByAReturnToBeacon() = withColdPhone(setupDone = true) { vm, fixture ->
        val chatA = fixture.scope.session("chat-a")
        leaveChatAWithUnsavedWords(vm, fixture, "Synthetic older words", "Synthetic newest words") {
            compose.runOnIdle { vm.foreground(false) }
            Thread.sleep(1_000)
            compose.runOnIdle { vm.foreground(true) }
            compose.waitUntil(30_000) { vm.ui.value.connected && !vm.ui.value.loading && !selecting(vm) }
            Thread.sleep(2_000)
        }
        compose.runOnIdle { vm.foreground(false) }
        compose.waitUntil(15_000) { runBlocking { app.cache.read(chatA, "draft") }?.contains("Synthetic newest words") == true }
    }

    /** Words stand on the private page, whose chat Hermes refused to make; [leave] takes him to [chat]. Its box is empty, and the switch brings the words back. */
    private fun privateWordsSurvive(vm: BeaconViewModel, fixture: NativeExperienceFixture, chat: String, row: String, leave: () -> Unit) {
        val words = "Synthetic private words"
        startUp(vm, fixture, wizard = false)
        settle(vm, fixture)
        compose.runOnIdle { vm.newChat() }
        compose.waitUntil(30_000) { vm.chat.value.sessionId.startsWith("new-") && vm.chat.value.projectionReady && !vm.ui.value.newChatOpening && !selecting(vm) }
        fixture.failNextPrivateCreate = 500 to "Synthetic refusal"
        compose.onNodeWithTag("private-chat-toggle").performClick()
        compose.waitUntil(20_000) { !vm.ui.value.newChatOpening && vm.ui.value.newChatError.isNotBlank() }
        compose.runOnIdle { vm.composer(TextFieldValue(words)) }
        leave()
        theTappedChatOpensAndStays(vm, fixture, chat, row)
        assertEquals("the chat gets none of the private words", "", vm.composer.value.text)
        compose.runOnIdle { vm.newPrivateChat() }
        compose.waitUntil(30_000) { vm.chat.value.privateChat && vm.composer.value.text == words && !vm.ui.value.newChatOpening && !selecting(vm) }
        assertFalse("nothing private is saved in the chat", runBlocking { app.cache.read(fixture.scope.session(chat), "draft") }.orEmpty().contains(words))
    }

    /**
     * Row 498: New chat is asked for over chat A, and the line breaks before Hermes' answer arrives. [failsFirst]: the phone notices it before it
     * reconnects. The reconnect comes back to that new chat with its words, never to chat A, and Hermes holds one new chat.
     * [retries]: he taps Retry twice while Hermes has not answered the reconnect yet. [away]: he looked at another page before that, which ends
     * the first wish, so Retry asks for a new chat of its own. [standing]: New chat opens the empty chat Beacon already has, and Hermes' answer about
     * that one is on its way; with [failsFirst] the line is dead at the tap, his words are in that chat already, and he gets that chat and them back.
     */
    private fun newChatSurvivesABrokenLine(vm: BeaconViewModel, fixture: NativeExperienceFixture, private: Boolean, failsFirst: Boolean, retries: Boolean = false, away: Boolean = false, standing: Boolean = false) {
        val words = "Synthetic words for the new chat"
        val wordsInIt = standing && failsFirst
        openHistoryOverChatA(vm, fixture, keepsTheEmptyChat = standing, wordsInIt = if (wordsInIt) words else "")
        val before = fixture.sessions.keys.toSet()
        if (!standing) fixture.holdCreateAcknowledgement = true else if (failsFirst) fixture.refuseConnection = true else fixture.sessionReadDelayMs = 5_000
        try {
            compose.runOnIdle { if (private) vm.newPrivateChat() else vm.newChat() }
            if (!standing) hermesHoldsItsAnswer(vm, fixture)
            if (!wordsInIt) compose.runOnIdle { vm.composer(TextFieldValue(words)) }
            val shown = java.util.concurrent.CopyOnWriteArrayList<String>()
            val watch = CoroutineScope(Dispatchers.Main.immediate).launch { vm.chat.collect { shown += "'${it.sessionId}' private=${it.privateChat}" } }
            try {
                if (failsFirst) {
                    if (!standing) fixture.dropHeldAcknowledgements()
                    compose.waitUntil(15_000) { !vm.ui.value.newChatOpening }
                    fixture.refuseConnection = false
                }
                // The first answer stays on its way; the next create is answered.
                fixture.holdCreateAcknowledgement = false
                if (retries) fixture.identityReadDelayMs = 5_000
                compose.runOnIdle {
                    if (standing && !failsFirst) assertTrue("Hermes has not answered yet: ${describe(vm, fixture)}", vm.ui.value.newChatOpening)
                    vm.connect(fixture.scope.origin)
                }
                fixture.sessionReadDelayMs = 0
                if (retries) {
                    compose.waitUntil(15_000) { vm.client == null }
                    if (away) { compose.runOnIdle { vm.tab("Tasks") }; compose.runOnIdle { vm.tab("Chat") } }
                    compose.runOnIdle { vm.retryInitialChat(); vm.retryInitialChat() }
                    compose.runOnIdle {
                        assertNull("Hermes has not answered yet", vm.client)
                        assertTrue("the page says that the chat opens: ${describe(vm, fixture)}", vm.ui.value.newChatOpening && vm.ui.value.newChatError.isBlank())
                    }
                    fixture.identityReadDelayMs = 0
                }
                val opened = runCatching { compose.waitUntil(30_000) { vm.ui.value.connected && vm.chat.value.run { sessionId.startsWith("new-") && projectionReady } && !selecting(vm) } }.isSuccess
                assertTrue("the new chat opens: ${describe(vm, fixture)}. Seen: $shown", opened)
            } finally { watch.cancel() }
            assertEquals("its words stand: ${describe(vm, fixture)}", words, vm.composer.value.text)
            assertEquals("and chat A never comes back: $shown", emptyList<String>(), shown.filter { "'chat-a'" in it })
            assertEquals("private from the first state to the last: $shown", emptyList<String>(), shown.filterNot { it.endsWith("private=$private") })
            if (standing) {
                assertEquals("the empty chat he has", before.single { it.startsWith("new-") }, vm.chat.value.sessionId)
                assertEquals("and no other", before, fixture.sessions.keys.toSet())
            } else if (!away) assertEquals("one new chat on Hermes", 1, (fixture.sessions.keys - before).size)
        } finally { fixture.refuseConnection = false; fixture.sessionReadDelayMs = 0; fixture.identityReadDelayMs = 0; fixture.releaseCreateAcknowledgement() }
    }
    @Test(timeout = 150_000) fun retryAfterALookAtAnotherPageWaitsForTheNewChat() = withColdPhone(setupDone = true) { vm, fixture -> newChatSurvivesABrokenLine(vm, fixture, private = false, failsFirst = true, retries = true, away = true) }

    private fun hermesHoldsItsAnswer(vm: BeaconViewModel, fixture: NativeExperienceFixture) =
        assertSoon("Hermes was asked and holds its answer", vm, fixture, 15_000) { fixture.hasHeldAcknowledgement() }

    /** ... also when he looked at another page after the failure: Retry opens his words. */
    @Test(timeout = 150_000) fun retryAfterALookAtAnotherPageOpensHisWordsInTheEmptyChat() = withColdPhone(setupDone = true) { vm, fixture -> newChatSurvivesABrokenLine(vm, fixture, private = false, failsFirst = true, retries = true, away = true, standing = true) }

    /** New chat over chat A, with "Left before" in the empty chat. [meanwhile] happens on the new page: Hermes answers late, or with [broken] the line is dead. He ends in that chat with [box]. */
    private fun whileTheEmptyChatOpens(vm: BeaconViewModel, fixture: NativeExperienceFixture, box: String, broken: Boolean = false, meanwhile: () -> Unit): String {
        openHistoryOverChatA(vm, fixture, keepsTheEmptyChat = true, wordsInIt = "Left before")
        val before = fixture.sessions.keys.toSet()
        val empty = before.single { it.startsWith("new-") }
        if (broken) fixture.refuseConnection = true else fixture.sessionReadDelayMs = 5_000
        try {
            compose.runOnIdle {
                vm.newChat()
                assertTrue("the page is empty and opens: '${vm.composer.value.text}' ${describe(vm, fixture)}", vm.composer.value.text.isEmpty() && vm.ui.value.newChatOpening)
            }
            meanwhile()
            if (!broken) compose.runOnIdle { assertEquals("the chat does not stand yet: ${describe(vm, fixture)}", "", vm.chat.value.sessionId) }
            fixture.sessionReadDelayMs = 0
            val opened = runCatching { compose.waitUntil(30_000) { vm.chat.value.run { sessionId == empty && projectionReady } && !vm.ui.value.newChatOpening && !selecting(vm) } }.isSuccess
            assertTrue("the empty chat he has opens: ${describe(vm, fixture)}", opened)
            assertEquals("his words: ${describe(vm, fixture)}", box, vm.composer.value.text)
            assertEquals("and no other chat", before, fixture.sessions.keys.toSet())
        } finally { fixture.sessionReadDelayMs = 0; fixture.refuseConnection = false }
        return empty
    }

    private fun attach(vm: BeaconViewModel, fixture: NativeExperienceFixture, source: File) {
        source.apply { parentFile?.mkdirs(); writeText("Synthetic text of $name") }
        compose.runOnIdle { vm.upload(androidx.core.content.FileProvider.getUriForFile(app, app.packageName + ".files", source)) }
        val attached = runCatching { compose.waitUntil(15_000) { vm.attachments.value.any { it.string("name") == source.name && it.optBoolean("staged_file") } } }.isSuccess
        assertTrue("${source.name} is in the box: ${vm.attachments.value}. ${describe(vm, fixture)}", attached)
    }

    /** Row 498: the empty chat holds his words, and he types others on the new page before it opens. Both stand in that chat, the old ones first. */
    @Test(timeout = 150_000) fun wordsTypedBeforeTheEmptyChatOpensStandBelowTheOnesHeLeftThere() = withColdPhone(setupDone = true) { vm, fixture ->
        whileTheEmptyChatOpens(vm, fixture, "Left before\n\nTyped meanwhile") { compose.runOnIdle { vm.composer(TextFieldValue("Typed meanwhile")) } }
    }

    /** Row 498: he sends them before it opens. They go out once, in that chat, and never come back into the box. */
    @Test(timeout = 150_000) fun aMessageSentBeforeTheEmptyChatOpensLeavesOnlyTheWordsHeLeftThere() = withColdPhone(setupDone = true) { vm, fixture ->
        fun submits() = submissions(fixture)
        val empty = whileTheEmptyChatOpens(vm, fixture, "Left before") {
            compose.runOnIdle { vm.composer(TextFieldValue("Hello")); vm.send() }
            compose.waitUntil(5_000) { vm.chat.value.uncertain.isNotBlank() }
        }
        val sent = runCatching { compose.waitUntil(20_000) { submits().isNotEmpty() } }.isSuccess
        assertTrue("the message goes out: ${describe(vm, fixture)}", sent)
        Thread.sleep(3_000)
        assertEquals("once", listOf("Hello"), submits().map { it.string("text") })
        assertTrue("in that chat", submits().single().string("session_id") in listOf(empty, fixture.sessions.getValue(empty).string("session_id")))
        assertEquals("the box holds only what he left: ${describe(vm, fixture)}", "Left before", vm.composer.value.text)
    }

    /** Row 498: ... and that chat turns out to be deleted on Hermes while it opens. Beacon opens another; the message goes out there, and the words he left stand in its box. */
    @Test(timeout = 150_000) fun aMessageSentBeforeADeletedEmptyChatOpensGoesOutInTheOther() = withColdPhone(setupDone = true) { vm, fixture ->
        openHistoryOverChatA(vm, fixture, keepsTheEmptyChat = true, wordsInIt = "Left before")
        val empty = fixture.sessions.keys.single { it.startsWith("new-") }
        fixture.sessionReadDelayMs = 5_000
        try {
            compose.runOnIdle { vm.newChat() }
            compose.runOnIdle { vm.composer(TextFieldValue("Hello")); vm.send() }
            compose.waitUntil(30_000) { vm.chat.value.sessionId == empty }
            fixture.deleteOnHermes(empty)
        } finally { fixture.sessionReadDelayMs = 0 }
        goesOutOnce(vm, fixture, "Hello")
        assertTrue("in another chat: ${describe(vm, fixture)}", vm.chat.value.sessionId.let { it.startsWith("new-") && it != empty })
        assertEquals("the box holds only what he left: ${describe(vm, fixture)}", "Left before", vm.composer.value.text)
    }

    /** Row 498: a new chat has taken his words, and he taps another chat while this phone still empties the page's box. They stand in the new chat alone. */
    @Test(timeout = 150_000) fun aTapWhileANewChatTakesHisWordsLeavesNoneOnThePage() = withColdPhone(setupDone = true) { vm, fixture ->
        openHistoryOverChatA(vm, fixture)
        val words = "Typed on the new page"
        var made = ""
        fixture.holdCreateAcknowledgement = true
        try {
            compose.runOnIdle { vm.newChat() }
            hermesHoldsItsAnswer(vm, fixture)
            compose.runOnIdle { vm.composer(TextFieldValue(words)) }
            compose.waitUntil(10_000) { savedBoxes(fixture, "none") == listOf(words) }
            atTheStoreStep(start = { fixture.releaseCreateAcknowledgement() }, there = {
                made = vm.chat.value.sessionId
                made.startsWith("new-") && fixture.scope.session(made).key in any(vm, "persistedDrafts") as Map<*, *>
            }) { compose.runOnIdle { vm.openById("chat-b") } }
        } finally { fixture.releaseCreateAcknowledgement() }
        theTappedChatOpensAndStays(vm, fixture)
        assertEquals("the page: ${describe(vm, fixture)}", "", ((any(vm, "drafts") as Map<*, *>)[fixture.scope.key] as Draft?)?.text.orEmpty())
        assertEquals("the new chat alone has them", listOf(words), savedBoxes(fixture, made))
    }

    /** The boxes the phone holds for the new chat page and for chat [id]: what is there after Android ended Beacon. */
    private fun savedBoxes(fixture: NativeExperienceFixture, id: String): List<String> = runBlocking {
        listOf(fixture.scope to "initial-draft", fixture.scope.session(id) to "draft").mapNotNull { (scope, kind) -> app.cache.read(scope, kind) }.map { Draft.decode(it).text }.filter(String::isNotBlank)
    }

    /** Android ends Beacon, and he opens it again: a new model on what this phone saved. [closed] runs in between. */
    private fun ViewModelStore.closedAndStartedAgain(vm: BeaconViewModel, fixture: NativeExperienceFixture, restarted: ViewModelStore, closed: () -> Unit) =
        closedAndMadeAgain(vm, fixture, restarted, closed).also { next -> startUp(next, fixture, wizard = false); settle(next, fixture) }
    /** ... and nothing has connected it yet. */
    private fun ViewModelStore.closedAndMadeAgain(vm: BeaconViewModel, fixture: NativeExperienceFixture, restarted: ViewModelStore, closed: () -> Unit): BeaconViewModel {
        compose.runOnUiThread { vm.client?.closeNative(); clear() }
        closed()
        runBlocking { app.preferences.edit { it[stringPreferencesKey("origin")] = "" } }
        val next = compose.runOnUiThread { ViewModelProvider(restarted, viewModelFactory { initializer { BeaconViewModel(app, SavedStateHandle()) } })[BeaconViewModel::class.java] }
        compose.waitUntil(10_000) { !next.ui.value.restoringSession }
        compose.runOnIdle {
            next.profileSwitchClientFactoryForTest = { auth -> fixture.freshClientFor(auth, app.auth) }
            flow<AppState>(next, "_ui").value = next.ui.value.copy(setupWizard = false, setupComplete = true, tab = "Chat")
            restartedModel.value = next
        }
        return next
    }

    /**
     * Row 498: ... and Beacon is closed before Hermes made the new chat. The next start opens chat A; the message and the words after it are not lost: New chat
     * brings them at the tap, once, above what he types there.
     */
    @Test(timeout = 180_000) fun aMessageThatWaitedForItsNewChatStandsInTheNextOneAfterAClosedBeacon() = withColdPhone(setupDone = true) { vm, fixture ->
        openHistoryOverChatA(vm, fixture)
        val restarted = ViewModelStore()
        fixture.holdCreateAcknowledgement = true
        try {
            compose.runOnIdle { vm.newChat() }
            hermesHoldsItsAnswer(vm, fixture)
            compose.runOnIdle { vm.composer(TextFieldValue("Hello")); vm.send() }
            compose.waitUntil(5_000) { vm.chat.value.uncertain.isNotBlank() }
            compose.runOnIdle { vm.composer(TextFieldValue("Next")) }
            val kept = runCatching { compose.waitUntil(5_000) { savedBoxes(fixture, "") == listOf("Hello\n\nNext") } }.isSuccess
            assertTrue("the phone holds both: ${savedBoxes(fixture, "")}. ${describe(vm, fixture)}", kept)
            val next = closedAndStartedAgain(vm, fixture, restarted) { fixture.releaseCreateAcknowledgement() }
            assertEquals("the start opens the last chat: ${describe(next, fixture)}", "chat-a" to "", next.chat.value.sessionId to next.composer.value.text)
            compose.runOnIdle {
                next.newChat()
                // The very first page he sees has them, so nothing he does there can go over them.
                assertEquals("they stand there at the tap: ${describe(next, fixture)}", "Hello\n\nNext", next.composer.value.text)
                next.composer(TextFieldValue(next.composer.value.text + "\n\nTyped at once"))
            }
            opensAnotherEmptyChat(next, fixture, than = "")
            assertEquals("all of it stands in the box: ${describe(next, fixture)}", "Hello\n\nNext\n\nTyped at once", next.composer.value.text)
            assertEquals("and nothing went out by itself", emptyList<String>(), submitted(fixture))
            assertTrue("saved, once: ${savedBoxes(fixture, next.chat.value.sessionId)}", runCatching {
                compose.waitUntil(5_000) { savedBoxes(fixture, next.chat.value.sessionId) == listOf("Hello\n\nNext\n\nTyped at once") } }.isSuccess)
        } finally {
            fixture.releaseCreateAcknowledgement()
            compose.runOnUiThread { restartedModel.value = null; restarted.clear() }
        }
    }

    /** Row 498: ... and this phone cannot save its record when the chat stands (its storage is full). The message goes back into the box, nothing goes out, and Send works once there is room. */
    @Test(timeout = 150_000) fun aMessageWhoseRecordCannotBeSavedStandsInTheBoxAgain() = withColdPhone(setupDone = true) { vm, fixture ->
        openHistoryOverChatA(vm, fixture)
        fixture.holdCreateAcknowledgement = true
        val db = (dev.hermes.android.data.ProjectionCache::class.java.getDeclaredField("db").apply { isAccessible = true }.get(app.cache) as dev.hermes.android.data.ProjectionDb).openHelper.writableDatabase
        try {
            compose.runOnIdle { vm.newChat() }
            hermesHoldsItsAnswer(vm, fixture)
            compose.runOnIdle { vm.composer(TextFieldValue("Hello")); vm.send() }
            compose.waitUntil(5_000) { vm.chat.value.uncertain.isNotBlank() }
            // Without a next message the sent words never left the box.
            compose.runOnIdle { vm.composer(TextFieldValue("Next")) }
            db.execSQL("CREATE TRIGGER no_room_for_a_record BEFORE INSERT ON projections WHEN NEW.`key` LIKE '%:${"pending".digest()}' BEGIN SELECT RAISE(ABORT, 'no room'); END")
            fixture.releaseCreateAcknowledgement()
            opensAnotherEmptyChat(vm, fixture, than = "")
            val back = runCatching { compose.waitUntil(15_000) { vm.composer.value.text == "Hello\n\nNext" && vm.chat.value.uncertain.isBlank() } }.isSuccess
            assertTrue("his message is back in the box: ${describe(vm, fixture)}", back)
            assertEquals("and did not go out", emptyList<String>(), submitted(fixture))
        } finally {
            db.execSQL("DROP TRIGGER IF EXISTS no_room_for_a_record")
            fixture.releaseCreateAcknowledgement()
        }
        compose.runOnIdle { vm.send() }
        goesOutOnce(vm, fixture, "Hello\n\nNext")
    }

    /** Row 498: ... also when a private chat that Hermes refuses comes in between, and he turns the switch off or taps New chat there. */
    private fun waitingWordsOutliveARefusedPrivateChat(back: BeaconViewModel.() -> Unit) = withColdPhone(setupDone = true) { vm, fixture ->
        openHistoryOverChatA(vm, fixture)
        val restarted = ViewModelStore()
        fixture.holdCreateAcknowledgement = true
        try {
            compose.runOnIdle { vm.newChat() }
            hermesHoldsItsAnswer(vm, fixture)
            compose.runOnIdle { vm.composer(TextFieldValue("Hello")); vm.send() }
            assertTrue("the phone holds it: ${savedBoxes(fixture, "")}", runCatching { compose.waitUntil(5_000) { savedBoxes(fixture, "") == listOf("Hello") } }.isSuccess)
            val next = closedAndStartedAgain(vm, fixture, restarted) { fixture.releaseCreateAcknowledgement() }
            assertEquals("the start opens the last chat: ${describe(next, fixture)}", "chat-a" to "", next.chat.value.sessionId to next.composer.value.text)
            fixture.failNextPrivateCreate = 500 to "Synthetic refusal"
            compose.runOnIdle { next.newPrivateChat() }
            theCardStands(next, fixture)
            assertEquals("a private page shows nothing of it", true to "", next.chat.value.privateChat to next.composer.value.text)
            compose.runOnIdle { next.back() }
            opensAnotherEmptyChat(next, fixture, than = "")
            assertEquals("his message stands in the box: ${describe(next, fixture)}", false to "Hello", next.chat.value.privateChat to next.composer.value.text)
            assertEquals("and nothing went out by itself", emptyList<String>(), submitted(fixture))
            assertTrue("saved, once: ${savedBoxes(fixture, next.chat.value.sessionId)}",
                runCatching { compose.waitUntil(5_000) { savedBoxes(fixture, next.chat.value.sessionId) == listOf("Hello") } }.isSuccess)
        } finally {
            fixture.releaseCreateAcknowledgement()
            compose.runOnUiThread { restartedModel.value = null; restarted.clear() }
        }
    }
    @Test(timeout = 180_000) fun aWaitingMessageOutlivesTheSwitchOffARefusedPrivateChat() = waitingWordsOutliveARefusedPrivateChat { leavePrivateChat() }
    @Test(timeout = 180_000) fun aWaitingMessageOutlivesNewChatOnARefusedPrivateChat() = waitingWordsOutliveARefusedPrivateChat { newChat() }

    /** Row 498: ... and Beacon is closed while Hermes still looks for that chat. The message had gone nowhere, so it stands in the box at the next start, once, above the words he left. */
    @Test(timeout = 180_000) fun aMessageSentBeforeTheEmptyChatOpensOutlivesAClosedBeacon() = withColdPhone(setupDone = true) { vm, fixture ->
        openHistoryOverChatA(vm, fixture, keepsTheEmptyChat = true, wordsInIt = "Left before")
        val empty = fixture.sessions.keys.single { it.startsWith("new-") }
        val restarted = ViewModelStore()
        fixture.sessionReadDelayMs = 5_000
        try {
            compose.runOnIdle { vm.newChat() }
            compose.runOnIdle { vm.composer(TextFieldValue("Hello")); vm.send() }
            compose.waitUntil(30_000) { vm.chat.value.sessionId == empty }
            val kept = runCatching { compose.waitUntil(4_000) { savedBoxes(fixture, empty) == listOf("Hello\n\nLeft before") } }.isSuccess
            assertEquals("Hermes has not got it yet", emptyList<String>(), submitted(fixture))
            assertTrue("the phone holds both, once: ${savedBoxes(fixture, empty)}. ${describe(vm, fixture)}", kept)
            val next = closedAndStartedAgain(vm, fixture, restarted) { fixture.sessionReadDelayMs = 0 }
            assertEquals("both stand in the box: ${describe(next, fixture)}", empty to "Hello\n\nLeft before", next.chat.value.sessionId to next.composer.value.text)
            assertEquals("and nothing went out by itself", emptyList<String>(), submitted(fixture))
        } finally {
            fixture.sessionReadDelayMs = 0
            compose.runOnUiThread { restartedModel.value = null; restarted.clear() }
        }
    }

    /** Row 498: ... also when he types the next message while Hermes makes the chat. Once the first one is out, the phone holds only the next. */
    @Test(timeout = 150_000) fun aMessageThatWaitsForItsNewChatIsSavedBesideTheNextOne() = withColdPhone(setupDone = true) { vm, fixture ->
        openHistoryOverChatA(vm, fixture)
        fixture.holdCreateAcknowledgement = true
        try {
            compose.runOnIdle { vm.newChat() }
            hermesHoldsItsAnswer(vm, fixture)
            compose.runOnIdle { vm.composer(TextFieldValue("Hello")); vm.send() }
            compose.waitUntil(5_000) { vm.chat.value.uncertain.isNotBlank() }
            compose.runOnIdle { vm.composer(TextFieldValue("Next")) }
            val kept = runCatching { compose.waitUntil(5_000) { savedBoxes(fixture, "") == listOf("Hello\n\nNext") } }.isSuccess
            assertTrue("the phone holds both: ${savedBoxes(fixture, "")}. ${describe(vm, fixture)}", kept)
        } finally { fixture.releaseCreateAcknowledgement() }
        goesOutOnce(vm, fixture, "Hello")
        assertEquals("the next one waits in the box: ${describe(vm, fixture)}", "Next", vm.composer.value.text)
        assertEquals("and alone on the phone", listOf("Next"), savedBoxes(fixture, vm.chat.value.sessionId))
    }

    /** Row 498: he looks at another page while it opens and comes back. */
    @Test(timeout = 150_000) fun aLookAtAnotherPageKeepsTheWordsInTheEmptyChat() = withColdPhone(setupDone = true) { vm, fixture ->
        val empty = whileTheEmptyChatOpens(vm, fixture, "Left before") { compose.runOnIdle { vm.tab("Tasks") }; compose.runOnIdle { vm.tab("Chat") } }
        // The empty box of the page once went over them on the phone too.
        assertTrue("saved too", runCatching { compose.waitUntil(10_000) { "Left before" in runBlocking { app.cache.read(fixture.scope.session(empty), "draft") }.orEmpty() } }.isSuccess)
    }

    /** ... also when it could not open, and the line is back before he comes back. */
    @Test(timeout = 150_000) fun comingBackAfterAFailedNewChatOpensHisWordsInTheEmptyChat() = withColdPhone(setupDone = true) { vm, fixture ->
        whileTheEmptyChatOpens(vm, fixture, "Left before", broken = true) {
            compose.waitUntil(15_000) { !vm.ui.value.newChatOpening && vm.ui.value.newChatError.isNotBlank() }
            compose.runOnIdle { vm.tab("Tasks") }
            fixture.refuseConnection = false
            compose.runOnIdle { vm.tab("Chat") }
        }
    }

    /** Row 498: the empty chat holds words and a file, and he brings others from chat A by the Private chat switch, on and off again. Both stand there, each once. */
    @Test(timeout = 150_000) fun aBoxBroughtThroughThePrivateSwitchJoinsTheOneInTheEmptyChat() = withColdPhone(setupDone = true) { vm, fixture ->
        val files = listOf("left", "brought").map { File(app.cacheDir, "exports/$it-${System.nanoTime()}.txt") }
        try {
            startUp(vm, fixture, wizard = false)
            settle(vm, fixture)
            val empty = vm.chat.value.sessionId
            assertTrue("the empty chat is open: ${describe(vm, fixture)}", empty.startsWith("new-"))
            compose.runOnIdle { vm.composer(TextFieldValue("Left before")) }
            attach(vm, fixture, files[0])
            compose.runOnIdle { vm.openById("chat-a") }
            compose.waitUntil(30_000) { vm.chat.value.sessionId == "chat-a" && vm.chat.value.projectionReady && !selecting(vm) }
            compose.runOnIdle { vm.composer(TextFieldValue("Brought along")) }
            attach(vm, fixture, files[1])
            compose.runOnIdle { vm.newPrivateChat() }
            compose.waitUntil(30_000) { vm.chat.value.run { privateChat && sessionId.isNotBlank() && projectionReady } && !vm.ui.value.newChatOpening && !selecting(vm) }
            assertEquals("the switch takes the box of chat A along", "Brought along", vm.composer.value.text)
            compose.runOnIdle { vm.leavePrivateChat() }
            val opened = runCatching { compose.waitUntil(30_000) { vm.chat.value.run { !privateChat && sessionId == empty && projectionReady } && !vm.ui.value.newChatOpening && !selecting(vm) } }.isSuccess
            assertTrue("the empty chat he has opens: ${describe(vm, fixture)}", opened)
            assertEquals("all words, each once, the old ones first", "Left before\n\nBrought along", vm.composer.value.text)
            val scope = fixture.scope.session(empty)
            assertEquals("both files, and they belong to this chat", files.map { "Synthetic text of ${it.name}" }.sorted(),
                vm.attachments.value.map { dev.hermes.android.data.ChatAttachmentStore.file(it, scope)?.readText() ?: "not readable: $it" }.sorted())
        } finally { files.forEach { it.delete() }; dev.hermes.android.data.ChatAttachmentStore.deleteAll(vm.attachments.value) }
    }

    private fun theCardStands(vm: BeaconViewModel, fixture: NativeExperienceFixture) =
        assertSoon("the page says that the chat could not open", vm, fixture, 15_000) { !vm.ui.value.newChatOpening && vm.ui.value.newChatError.isNotBlank() }
    private fun opensAnotherEmptyChat(vm: BeaconViewModel, fixture: NativeExperienceFixture, than: String) =
        assertSoon("another empty chat opens", vm, fixture) { vm.chat.value.run { sessionId.startsWith("new-") && sessionId != than && projectionReady } && !vm.ui.value.newChatOpening && !selecting(vm) }
    /** What Hermes was given to answer. An answer that is asked for again is the same request once more, not a second message. */
    private fun submissions(fixture: NativeExperienceFixture) = fixture.requests.filter { it.string("method") == "prompt.submit" }.map { it.getJSONObject("params") }.distinctBy { it.toString() }
    private fun submitted(fixture: NativeExperienceFixture) = submissions(fixture).map { it.string("text") }
    private fun goesOutOnce(vm: BeaconViewModel, fixture: NativeExperienceFixture, words: String) {
        val sent = runCatching { compose.waitUntil(30_000) { submitted(fixture).isNotEmpty() } }.isSuccess
        assertTrue("the message goes out: ${describe(vm, fixture)}", sent)
        Thread.sleep(3_000); compose.waitForIdle()
        assertTrue("once, with his words: ${submitted(fixture)}", submitted(fixture).size == 1 && words in submitted(fixture).single())
    }

    /** Hermes cannot answer for a moment, so [newChat] ends on the card. He looks at another page, comes back to the card, and the empty chat is deleted on Hermes meanwhile. */
    private fun theEmptyChatIsDeletedBehindTheCard(vm: BeaconViewModel, fixture: NativeExperienceFixture, newChat: () -> Unit): String {
        val empty = fixture.sessions.keys.filter { it.startsWith("new-") }.minByOrNull { it.substringAfter('-').toInt() }!!
        fixture.historyRefusalCode = 503
        compose.runOnIdle(newChat)
        theCardStands(vm, fixture)
        compose.runOnIdle { vm.tab("Tasks") }
        compose.runOnIdle { vm.tab("Chat") }
        theCardStands(vm, fixture)
        fixture.deleteOnHermes(empty)
        fixture.historyRefusalCode = null
        return empty
    }

    /** Row 503: Send on that card. While Beacon makes the other chat his words stay in their bubble; what he adds is the next message. */
    @Test(timeout = 150_000) fun aMessageSentFromTheCardOfADeletedChatStaysOutOfTheBox() = withColdPhone(setupDone = true) { vm, fixture ->
        openHistoryOverChatA(vm, fixture, keepsTheEmptyChat = true)
        val gone = theEmptyChatIsDeletedBehindTheCard(vm, fixture) { vm.newChat() }
        fixture.holdCreateAcknowledgement = true
        try {
            compose.runOnIdle { vm.composer(TextFieldValue("Hello")); vm.send() }
            hermesHoldsItsAnswer(vm, fixture)
            // He types after what the field shows.
            compose.runOnIdle { vm.composer(TextFieldValue((vm.composerBase() + " Next").trim())) }
        } finally { fixture.releaseCreateAcknowledgement() }
        goesOutOnce(vm, fixture, "Hello")
        opensAnotherEmptyChat(vm, fixture, than = gone)
        assertEquals("the sent words are not in the box: ${describe(vm, fixture)}", "Next", vm.composer.value.text)
    }

    /** ... with a file he brought along by the Private chat switch: it goes out with its message, also when he types the next one meanwhile. */
    @Test(timeout = 150_000) fun aFileSentFromTheCardOfADeletedChatGoesOutInTheOther() = withColdPhone(setupDone = true) { vm, fixture ->
        val file = File(app.cacheDir, "exports/brought-${System.nanoTime()}.txt")
        try {
            openHistoryOverChatA(vm, fixture, keepsTheEmptyChat = true)
            compose.runOnIdle { vm.composer(TextFieldValue("Brought along")) }
            attach(vm, fixture, file)
            compose.runOnIdle { vm.newPrivateChat() }
            compose.waitUntil(30_000) { vm.chat.value.run { privateChat && sessionId.isNotBlank() && projectionReady } && !vm.ui.value.newChatOpening && !selecting(vm) }
            val gone = theEmptyChatIsDeletedBehindTheCard(vm, fixture) { vm.leavePrivateChat() }
            assertEquals("his box stands on the card", listOf("Brought along", file.name), listOf(vm.composer.value.text) + vm.attachments.value.map { it.string("name") })
            fixture.holdCreateAcknowledgement = true
            try {
                compose.runOnIdle { vm.send() }
                hermesHoldsItsAnswer(vm, fixture)
                compose.runOnIdle { vm.composer(TextFieldValue("Next")) }
            } finally { fixture.releaseCreateAcknowledgement() }
            goesOutOnce(vm, fixture, "Brought along")
            assertEquals("with its file", listOf(file.name), fixture.attachedFiles.toList())
            opensAnotherEmptyChat(vm, fixture, than = gone)
            assertEquals("the next message waits in the box, without that file", "Next" to 0, vm.composer.value.text to vm.attachments.value.size)
        } finally { file.delete(); dev.hermes.android.data.ChatAttachmentStore.deleteAll(vm.attachments.value) }
    }

    /** Row 498: the empty chat held his words when it was deleted. Retry opens another chat with them. */
    @Test(timeout = 150_000) fun retryBringsTheWordsOfADeletedEmptyChat() = withColdPhone(setupDone = true) { vm, fixture ->
        openHistoryOverChatA(vm, fixture, keepsTheEmptyChat = true, wordsInIt = "Left before")
        val gone = theEmptyChatIsDeletedBehindTheCard(vm, fixture) { vm.newChat() }
        compose.runOnIdle { vm.retryInitialChat() }
        opensAnotherEmptyChat(vm, fixture, than = gone)
        assertEquals("his words: ${describe(vm, fixture)}", "Left before", vm.composer.value.text)
    }

    /** ... and a message he sends from the card goes out alone; the old words stay in the box. */
    @Test(timeout = 150_000) fun aMessageSentFromTheCardLeavesTheWordsOfADeletedEmptyChat() = withColdPhone(setupDone = true) { vm, fixture ->
        openHistoryOverChatA(vm, fixture, keepsTheEmptyChat = true, wordsInIt = "Left before")
        val gone = theEmptyChatIsDeletedBehindTheCard(vm, fixture) { vm.newChat() }
        compose.runOnIdle { vm.composer(TextFieldValue("Hello")); vm.send() }
        goesOutOnce(vm, fixture, "Hello")
        assertEquals("without the old words", listOf("Hello"), submitted(fixture))
        opensAnotherEmptyChat(vm, fixture, than = gone)
        assertEquals("they stand in the box: ${describe(vm, fixture)}", "Left before", vm.composer.value.text)
    }

    /** Row 295: chat A holds his words and a file when it is deleted on Hermes. Its page says that it is gone, and offers a new chat for them. */
    private fun onADeletedChatWithHisBox(step: ViewModelStore.(BeaconViewModel, NativeExperienceFixture, File) -> BeaconViewModel) = withColdPhone(setupDone = true) { first, fixture ->
        var vm = first
        val file = File(app.cacheDir, "exports/kept-${System.nanoTime()}.txt")
        fun opens(chat: String, shown: () -> Boolean) {
            compose.runOnIdle { vm.openById(chat) }
            assertSoon("$chat opens", vm, fixture) { vm.chat.value.sessionId == chat && shown() && !selecting(vm) }
        }
        try {
            startUp(vm, fixture, wizard = false)
            settle(vm, fixture)
            opens("chat-a") { vm.chat.value.projectionReady }
            compose.runOnIdle { vm.composer(TextFieldValue("Written before it was deleted")) }
            attach(vm, fixture, file)
            opens("chat-b") { vm.chat.value.projectionReady }
            fixture.deleteOnHermes("chat-a")
            opens("chat-a") { vm.chat.value.confirmedDeleted }
            assertEquals("Chat unavailable · draft kept", vm.chat.value.status)
            vm = step(vm, fixture, file)
            val scope = fixture.scope.session(vm.chat.value.sessionId)
            assertEquals("his words: ${describe(vm, fixture)}", "Written before it was deleted", vm.composer.value.text)
            assertEquals("and his file, which belongs to this chat", listOf("Synthetic text of ${file.name}"),
                vm.attachments.value.map { dev.hermes.android.data.ChatAttachmentStore.file(it, scope)?.readText() ?: "not readable: $it" })
            assertEquals("nothing was sent", emptyList<String>(), submitted(fixture))
            val boxes = runBlocking { listOf(fixture.scope to "initial-draft", fixture.scope.session("chat-a") to "draft", scope to "draft").map { (chat, kind) -> app.cache.read(chat, kind)?.let(Draft::decode) ?: Draft() } }
            assertEquals("the phone keeps both in this chat alone", listOf("" to 0, "" to 0, "Written before it was deleted" to 1), boxes.map { it.text to it.attachments.size })
        } finally { file.delete(); dev.hermes.android.data.ChatAttachmentStore.deleteAll(vm.attachments.value) }
    }
    @Test(timeout = 150_000) fun moveToANewChatTakesTheBoxOfADeletedChat() = onADeletedChatWithHisBox { vm, fixture, file ->
        fixUxShot("295-move-to-a-new-chat")
        compose.onNodeWithTag("move-to-new-chat").assertIsDisplayed().assertTextEquals("Move to a new chat").assertHeightIsAtLeast(48.dp).performClick()
        opensAnotherEmptyChat(vm, fixture, than = "chat-a")
        // The old chat has nothing of his any more, and is no longer there to open.
        compose.runOnIdle { vm.openById("chat-a") }
        saysThatItIsDeleted(vm, fixture)
        fixUxShot("295-this-chat-was-deleted")
        opensAnotherEmptyChat(vm, fixture, than = "chat-a")
        hisBoxStands(vm, fixture, file)
        vm
    }
    private fun hisBoxStands(vm: BeaconViewModel, fixture: NativeExperienceFixture, file: File) = assertEquals("his box stands on the card: ${describe(vm, fixture)}",
        listOf("Written before it was deleted", file.name), listOf(vm.composer.value.text) + vm.attachments.value.map { it.string("name") })
    /** Hermes makes no chat at first: both stand on the page with the card. [meanwhile] he leaves it, or Beacon closes; the chat he gets in the end has both. */
    private fun fromTheCardOfADeletedChat(meanwhile: ViewModelStore.(BeaconViewModel, NativeExperienceFixture, File) -> BeaconViewModel) = onADeletedChatWithHisBox { vm, fixture, file ->
        fixture.sessions.keys.filter { it.startsWith("new-") }.forEach(fixture::deleteOnHermes)
        fixture.failNextCreate = 500 to "Synthetic refusal"
        compose.onNodeWithTag("move-to-new-chat").performClick()
        theCardStands(vm, fixture)
        hisBoxStands(vm, fixture, file)
        meanwhile(vm, fixture, file).also { opensAnotherEmptyChat(it, fixture, than = "chat-a") }
    }
    @Test(timeout = 150_000) fun retryMakesTheNewChatForTheBoxOfADeletedChat() = fromTheCardOfADeletedChat { vm, _, _ -> compose.runOnIdle { vm.retryInitialChat() }; vm }
    /** ... also when Hermes refuses the first Retry too. */
    @Test(timeout = 150_000) fun retryTwiceKeepsTheBoxOfADeletedChatOnce() = fromTheCardOfADeletedChat { vm, fixture, file ->
        fixture.failNextCreate = 500 to "Synthetic refusal"
        compose.runOnIdle { vm.retryInitialChat() }
        compose.waitUntil(15_000) { fixture.failNextCreate == null }
        theCardStands(vm, fixture)
        hisBoxStands(vm, fixture, file)
        compose.runOnIdle { vm.retryInitialChat() }
        vm
    }
    @Test(timeout = 180_000) fun aLookAtAnotherProfileKeepsTheBoxOfADeletedChat() = fromTheCardOfADeletedChat { vm, fixture, _ ->
        looksAtAnotherProfile(vm, fixture)
        vm
    }
    private fun looksAtAnotherProfile(vm: BeaconViewModel, fixture: NativeExperienceFixture) {
        for (profile in listOf("coder", "default")) {
            compose.runOnIdle { vm.switchProfile(profile) }
            compose.waitUntil(30_000) { vm.client?.scope?.profile == profile && vm.ui.value.run { connected && !loading } && !selecting(vm) }
            settle(vm, fixture)
        }
        if (!vm.chat.value.sessionId.startsWith("new-")) compose.runOnIdle { vm.newChat() }
    }
    /** Row 498: the lost chat is the empty one this phone made, with his words and a file in it. The same look at another profile leaves him both. */
    @Test(timeout = 180_000) fun aLookAtAnotherProfileKeepsTheFileOfALostEmptyChat() = withColdPhone(setupDone = true) { vm, fixture ->
        val file = File(app.cacheDir, "exports/lost-${System.nanoTime()}.txt")
        try {
            startUp(vm, fixture, wizard = false)
            settle(vm, fixture)
            compose.runOnIdle { vm.composer(TextFieldValue("Left before")) }
            attach(vm, fixture, file)
            compose.runOnIdle { vm.openById("chat-a") }
            compose.waitUntil(30_000) { vm.chat.value.run { sessionId == "chat-a" && projectionReady } && !selecting(vm) }
            val gone = theEmptyChatIsDeletedBehindTheCard(vm, fixture) { vm.newChat() }
            fixture.failNextCreate = 500 to "Synthetic refusal"
            compose.runOnIdle { vm.retryInitialChat() }
            compose.waitUntil(15_000) { fixture.failNextCreate == null }
            theCardStands(vm, fixture)
            looksAtAnotherProfile(vm, fixture)
            opensAnotherEmptyChat(vm, fixture, than = gone)
            val scope = fixture.scope.session(vm.chat.value.sessionId)
            assertEquals("his words: ${describe(vm, fixture)}", "Left before", vm.composer.value.text)
            assertEquals("and his file, which belongs to this chat", listOf("Synthetic text of ${file.name}"),
                vm.attachments.value.map { dev.hermes.android.data.ChatAttachmentStore.file(it, scope)?.readText() ?: "not readable: $it" })
        } finally { file.delete(); dev.hermes.android.data.ChatAttachmentStore.deleteAll(vm.attachments.value) }
    }
    /** ... and the old chat, whose box is empty now, is no reason to lose them: he clears the empty chats and taps that chat again. The list and a line come, and the empty chat behind them has his box. */
    @Test(timeout = 180_000) fun aLookAtTheDeletedChatAndClearEmptyChatsKeepItsBox() = fromTheCardOfADeletedChat { vm, fixture, _ ->
        fixture.addListedChat("empty-295", "Empty chat", 1_700_000_000.0)
        fixture.sessions.getValue("empty-295").put("messages", org.json.JSONArray())
        compose.runOnIdle { vm.clearEmptyChats(allProfiles = false) }
        compose.waitUntil(15_000) { !fixture.sessions.containsKey("empty-295") }
        compose.runOnIdle { vm.openById("chat-a") }
        saysThatItIsDeleted(vm, fixture)
        vm
    }
    private fun withARestart(run: (ViewModelStore) -> Unit) {
        val store = ViewModelStore()
        try { run(store) } finally { compose.runOnUiThread { restartedModel.value = null; store.clear() } }
    }
    @Test(timeout = 180_000) fun aClosedBeaconKeepsTheBoxOfADeletedChat() = withARestart { store -> fromTheCardOfADeletedChat { vm, fixture, _ ->
        closedAndStartedAgain(vm, fixture, store) {}.also { next -> if (!next.chat.value.sessionId.startsWith("new-")) compose.runOnIdle { next.newChat() } }
    } }
    /** ... and closed between the save of the new chat's box and the end of its opening: both stand there once, also after the next New chat. */
    @Test(timeout = 180_000) fun aBeaconClosedWhileTheNewChatTakesTheBoxKeepsItOnce() = withARestart { store -> onADeletedChatWithHisBox { vm, fixture, _ ->
        val opening = kotlinx.coroutines.CompletableDeferred<Scope>()
        compose.runOnIdle { vm.restoreReadGateForTest = { chat -> if (chat.session.startsWith("new-") && opening.complete(chat)) kotlinx.coroutines.awaitCancellation() } }
        compose.runOnIdle { vm.newChat() }
        assertSoon("the new chat opens", vm, fixture) { opening.isCompleted }
        val next = closedAndStartedAgain(vm, fixture, store) {}
        assertEquals("the start opens it: ${describe(next, fixture)}", opening.getCompleted().session, next.chat.value.sessionId)
        compose.runOnIdle { next.newChat() }
        opensAnotherEmptyChat(next, fixture, than = "chat-a")
        next
    } }

    /** Row 498: after a restart the empty chat takes the words that wait on the new chat page: they are saved in it before the page's saved box goes. */
    @Test(timeout = 180_000) fun theEmptyChatSavesThePagesWordsBeforeThePageLosesThem() = withARestart { store -> withColdPhone(setupDone = true) { vm, fixture ->
        startUp(vm, fixture, wizard = false)
        settle(vm, fixture)
        compose.runOnIdle { vm.newChat() }
        opensAnotherEmptyChat(vm, fixture, than = "chat-a")
        val empty = fixture.scope.session(vm.chat.value.sessionId)
        compose.runOnIdle { vm.openById("chat-a") }
        compose.waitUntil(30_000) { vm.chat.value.run { sessionId == "chat-a" && projectionReady } && !selecting(vm) }
        val next = closedAndStartedAgain(vm, fixture, store) {
            // A real start has no copy in memory; one here makes the chat ready early, and any save then reaches it.
            app.cache.forgetRecentSession(empty)
            runBlocking { app.cache.write(fixture.scope, "initial-draft", Draft("Waits on the page").encode(), protected = true) }
        }
        assertEquals("the start opens the old chat: ${describe(next, fixture)}", "chat-a", next.chat.value.sessionId)
        val opening = kotlinx.coroutines.CompletableDeferred<Unit>()
        val release = kotlinx.coroutines.CompletableDeferred<Unit>()
        try {
            compose.runOnIdle { next.restoreReadGateForTest = { if (it == empty && opening.complete(Unit)) release.await() }; next.newChat() }
            assertTrue("the empty chat opens: ${describe(next, fixture)}", runCatching { compose.waitUntil(30_000) { opening.isCompleted } }.isSuccess)
            assertNull("the page's saved box is gone", runBlocking { app.cache.read(fixture.scope, "initial-draft") })
            assertEquals("and the chat has it", "Waits on the page", runBlocking { app.cache.read(empty, "draft") }?.let(Draft::decode)?.text)
        } finally { release.complete(Unit); compose.runOnIdle { next.restoreReadGateForTest = null } }
    } }

    /** Row 498: Retry of a message from a deleted chat goes out in a new chat, and the words he left in the empty chat stand in his next New chat. */
    @Test(timeout = 150_000) fun retryFromADeletedChatKeepsTheWordsOfTheEmptyChat() {
        val waiting = QueuedMessage("Waiting in the deleted chat")
        withColdPhone(setupDone = true, goneDraft = Draft(queued = listOf(waiting))) { vm, fixture ->
            startUp(vm, fixture, wizard = false)
            compose.waitUntil(15_000) { vm.chat.value.confirmedDeleted && !selecting(vm) }
            compose.runOnIdle { vm.newChat() }
            opensAnotherEmptyChat(vm, fixture, than = GONE)
            val empty = vm.chat.value.sessionId
            compose.runOnIdle { vm.composer(TextFieldValue("Left before")) }
            // A new chat would now start with another model, so the empty one is no longer as good as new.
            fixture.profileModel = "other-model"
            compose.runOnIdle { vm.openById(GONE) }
            compose.waitUntil(30_000) { vm.chat.value.sessionId == GONE && vm.chat.value.confirmedDeleted && !selecting(vm) }
            compose.onNodeWithTag("queue-retry:${waiting.id}").performClick()
            goesOutOnce(vm, fixture, waiting.text)
            val sentIn = vm.chat.value.sessionId
            assertTrue("in a chat of its own: ${describe(vm, fixture)}", sentIn.startsWith("new-") && sentIn != empty)
            compose.runOnIdle { vm.newChat() }
            opensAnotherEmptyChat(vm, fixture, than = sentIn)
            assertEquals("his words: ${describe(vm, fixture)}", "Left before", vm.composer.value.text)
        }
    }

    /** Row 498: he left words and a file in the empty chat, and [meanwhile] it stopped being one that New chat opens again. New chat opens another one with both. */
    private fun newChatBringsTheBox(meanwhile: BeaconViewModel.(NativeExperienceFixture, String) -> Unit, look: (NativeExperienceFixture, String) -> Unit = { _, _ -> }) = withColdPhone(setupDone = true) { vm, fixture ->
        val file = File(app.cacheDir, "exports/left-${System.nanoTime()}.txt")
        try {
            startUp(vm, fixture, wizard = false)
            settle(vm, fixture)
            val gone = vm.chat.value.sessionId
            assertTrue("the empty chat is open: ${describe(vm, fixture)}", gone.startsWith("new-"))
            compose.runOnIdle { vm.composer(TextFieldValue("Left before")) }
            attach(vm, fixture, file)
            compose.runOnIdle { vm.openById("chat-a") }
            compose.waitUntil(30_000) { vm.chat.value.sessionId == "chat-a" && vm.chat.value.projectionReady && !selecting(vm) }
            vm.meanwhile(fixture, gone)
            compose.runOnIdle { vm.newChat() }
            opensAnotherEmptyChat(vm, fixture, than = gone)
            assertEquals("his words: ${describe(vm, fixture)}", "Left before", vm.composer.value.text)
            val scope = fixture.scope.session(vm.chat.value.sessionId)
            assertEquals("and his file, which belongs to this chat", listOf("Synthetic text of ${file.name}"),
                vm.attachments.value.map { dev.hermes.android.data.ChatAttachmentStore.file(it, scope)?.readText() ?: "not readable: $it" })
            look(fixture, scope.session)
        } finally { file.delete(); dev.hermes.android.data.ChatAttachmentStore.deleteAll(vm.attachments.value) }
    }
    @Test(timeout = 150_000) fun newChatBringsTheBoxOfADeletedEmptyChat() = newChatBringsTheBox({ fixture, old -> fixture.deleteOnHermes(old) })
    @Test(timeout = 150_000) fun newChatBringsTheBoxWhenTheDefaultModelChanged() = newChatBringsTheBox({ fixture, _ -> fixture.profileModel = "other-model" }) { fixture, opened ->
        assertEquals("the new chat has the new default model", "other-model", fixture.sessions.getValue(opened).getJSONObject("info").string("model"))
    }
    /** ... and so does the box of an empty chat he picked another model or level for. The pick stays with that chat. */
    @Test(timeout = 150_000) fun newChatBringsTheBoxButNotTheModelHePicked() = newChatBringsTheBox({ fixture, old -> fixture.sessions.getValue(old).getJSONObject("info").put("model", "other-model") }) { fixture, opened ->
        assertEquals("the new chat has the default model", fixture.profileModel, fixture.sessions.getValue(opened).getJSONObject("info").string("model"))
    }
    @Test(timeout = 150_000) fun newChatBringsTheBoxButNotTheLevelHePicked() = newChatBringsTheBox({ fixture, old -> fixture.sessions.getValue(old).getJSONObject("info").put("reasoning_effort", "xhigh") }) { fixture, opened ->
        assertNotEquals("the new chat has the default level", "xhigh", fixture.sessions.getValue(opened).getJSONObject("info").string("reasoning_effort"))
    }
    /** ... and "Never ask" stays with the old chat: the new one asks, and its page says so. */
    @Test(timeout = 150_000) fun newChatBringsTheBoxButNotNeverAsk() = newChatBringsTheBox({ fixture, old ->
        fixture.sessions.getValue(old).put("model_config", """{"yolo_mode":true}""").getJSONObject("info").put("yolo", true)
    }) { fixture, opened ->
        assertTrue("Hermes keeps no Never ask for it", "yolo_mode\":true" !in fixture.sessions.getValue(opened).optString("model_config"))
        compose.waitUntil(15_000) { compose.onAllNodesWithContentDescription("Approvals: Ask for risky ones").fetchSemanticsNodes().isNotEmpty() }
    }

    /** ... and an empty chat that Hermes cannot read never closes New chat for him: another one opens with his words, also when making it fails the first time. */
    private fun anUnreadableEmptyChatGivesHisWordsToTheNext(vm: BeaconViewModel, fixture: NativeExperienceFixture, createFails: Boolean) {
        openHistoryOverChatA(vm, fixture, keepsTheEmptyChat = true, wordsInIt = "Left before")
        val before = fixture.sessions.keys.toSet()
        val old = before.single { it.startsWith("new-") }
        fixture.historyRefusalCode = 500
        if (createFails) fixture.failNextCreate = 500 to "Synthetic refusal"
        compose.runOnIdle { vm.newChat() }
        if (createFails) {
            theCardStands(vm, fixture)
            assertEquals("no chat was made", before, fixture.sessions.keys.toSet())
            assertEquals("his words stand on the page: ${describe(vm, fixture)}", "Left before", vm.composer.value.text)
            compose.runOnIdle { vm.retryInitialChat() }
        }
        val made = runCatching { compose.waitUntil(15_000) { (fixture.sessions.keys - before).isNotEmpty() } }.isSuccess
        assertTrue("Hermes makes another chat: ${describe(vm, fixture)}", made)
        fixture.historyRefusalCode = null
        opensAnotherEmptyChat(vm, fixture, than = old)
        assertEquals("one new chat", 1, (fixture.sessions.keys - before).size)
        assertEquals("his words: ${describe(vm, fixture)}", "Left before", vm.composer.value.text)
    }
    @Test(timeout = 150_000) fun anUnreadableEmptyChatNeverClosesNewChat() = withColdPhone(setupDone = true) { vm, fixture -> anUnreadableEmptyChatGivesHisWordsToTheNext(vm, fixture, createFails = false) }
    @Test(timeout = 150_000) fun anUnreadableEmptyChatGivesHisWordsToTheChatRetryMakes() = withColdPhone(setupDone = true) { vm, fixture -> anUnreadableEmptyChatGivesHisWordsToTheNext(vm, fixture, createFails = true) }

    /** Row 498: a plain New chat over chat A opens the empty chat Beacon already has: Hermes is asked about that chat and makes no other. */
    @Test(timeout = 150_000) fun aPlainNewChatOpensTheEmptyChatItHas() = withColdPhone(setupDone = true) { vm, fixture ->
        openHistoryOverChatA(vm, fixture, keepsTheEmptyChat = true)
        val empty = fixture.sessions.keys.single { it.startsWith("new-") }
        val before = fixture.requests.size
        compose.runOnIdle { vm.newChat() }
        val opened = runCatching { compose.waitUntil(15_000) { vm.chat.value.run { sessionId == empty && projectionReady } && !vm.ui.value.newChatOpening && !selecting(vm) } }.isSuccess
        val shells = BeaconViewModel::class.java.getDeclaredField("initialShells").apply { isAccessible = true }.get(vm)
        val asked = fixture.requests.drop(before).map { "${it.string("method")} ${it.string("path")} ${it.optJSONObject("params")?.string("session_id").orEmpty()}" }
        val state = "empty chat '$empty', kept $shells, Hermes was asked $asked. ${describe(vm, fixture)}"
        android.util.Log.i("ColdStaleChat", "NEW_CHAT_REUSE opened=$opened $state")
        assertTrue("the empty chat opens: $state", opened)
        assertTrue("Hermes is asked about it: $state", asked.any { empty in it })
        assertTrue("and for no other: $state", asked.none { "session.create" in it })
    }

    /** The line over the box: profile and project; null while it is not there. */
    private fun destinationLine(): String? = compose.onAllNodes(androidx.compose.ui.test.hasTestTag("composer-destination-open")).fetchSemanticsNodes().firstOrNull()
        ?.config?.getOrNull(SemanticsProperties.Text)?.joinToString(" ") { it.text }

    /** From the tap to the open page the avatar and the project go from "not known" to the right one, never over a wrong one. */
    @Test(timeout = 150_000) fun theNewChatPageNeverCorrectsItselfWhileItOpens() = withColdPhone(setupDone = true) { vm, fixture ->
        openHistoryOverChatA(vm, fixture, keepsTheEmptyChat = true)
        val empty = fixture.sessions.keys.single { it.startsWith("new-") }
        val lines = LinkedHashSet<String>(); val avatars = LinkedHashSet<String>()
        fun look() {
            destinationLine()?.let(lines::add)
            val pixels = compose.onNodeWithTag("chat-header-avatar", useUnmergedTree = true).captureToImage().toPixelMap()
            // Inside the circle, above its letter. The letter colours are solid; anything else is the theme's quiet surface.
            val colour = pixels[pixels.width / 2, pixels.height / 5].toArgb()
            avatars += if (avatarPalette.any { it.toInt() == colour }) Integer.toHexString(colour) else "quiet"
        }
        fixture.sessionReadDelayMs = 3_000
        try {
            compose.runOnIdle { vm.tab("Chat"); vm.newChat() }
            compose.waitUntil(5_000) { vm.chat.value.sessionId.isBlank() }
            look()
            assertTrue("seen while it opens: ${describe(vm, fixture)}", vm.ui.value.newChatOpening)
            dev.hermes.android.ui.fixUxShot("503-opening")
            compose.waitUntil(20_000) { look(); vm.chat.value.run { sessionId == empty && projectionReady } && !vm.ui.value.newChatOpening }
        } finally { fixture.sessionReadDelayMs = 0 }
        runCatching { compose.waitUntil(10_000) { look(); lines.last().endsWith(" · Travel") } }
        assertEquals("the avatar: $avatars", listOf("quiet", Integer.toHexString(chatAvatarSpec("", empty).color.toInt())), avatars.toList())
        assertEquals("the line over the box: $lines", listOf(lines.first().substringBefore(" · "), lines.first().substringBefore(" · ") + " · Travel"), lines.toList())
    }

    /** A new chat that fails says so once, on its card, and the card keeps the page's side margin. */
    @Test(timeout = 120_000) fun aNewChatThatFailsSaysItOnceOnItsCard() = withColdPhone(setupDone = true) { vm, fixture ->
        openHistoryOverChatA(vm, fixture)
        fixture.failNextCreate = 500 to "Synthetic refusal"
        compose.runOnIdle { vm.tab("Chat"); vm.newChat() }
        compose.waitUntil(15_000) { vm.ui.value.newChatError.isNotBlank() && !vm.ui.value.newChatOpening }
        compose.onNodeWithText("Couldn't open the chat.").assertIsDisplayed()
        dev.hermes.android.ui.fixUxShot("503-failed")
        assertEquals("nothing beside the card: ${describe(vm, fixture)}", "", vm.ui.value.error)
        val card = compose.onNodeWithTag("first-chat-card", useUnmergedTree = true).getUnclippedBoundsInRoot()
        assertTrue("the card keeps a margin: $card", card.left >= 16.dp)
    }

    /** Row 498: the same way while the line breaks, his usual one. */
    @Test(timeout = 150_000) fun aReconnectComesBackToTheEmptyChatHeHas() = withColdPhone(setupDone = true) { vm, fixture -> newChatSurvivesABrokenLine(vm, fixture, private = false, failsFirst = false, standing = true) }
    @Test(timeout = 150_000) fun aReconnectComesBackToHisWordsInTheEmptyChat() = withColdPhone(setupDone = true) { vm, fixture -> newChatSurvivesABrokenLine(vm, fixture, private = false, failsFirst = true, standing = true) }

    /** Row 498: New chat waits for the connection and he taps chat B instead. B opens, and New chat can be tapped again. */
    @Test(timeout = 150_000) fun aChatTappedWhileANewChatWaitsLeavesNewChatUsable() = withColdPhone(setupDone = true) { vm, fixture ->
        openHistoryOverChatA(vm, fixture)
        fixture.holdCreateAcknowledgement = true
        try {
            compose.runOnIdle { vm.newChat() }
            hermesHoldsItsAnswer(vm, fixture)
            fixture.identityReadDelayMs = 5_000
            compose.runOnIdle { vm.connect(fixture.scope.origin) }
            compose.waitUntil(15_000) { vm.client == null }
            compose.runOnIdle {
                assertTrue("the page says that the chat opens: ${describe(vm, fixture)}", vm.ui.value.newChatOpening)
                vm.openById("chat-b")
            }
            fixture.identityReadDelayMs = 0
            theTappedChatOpensAndStays(vm, fixture)
            assertFalse("New chat can be tapped again: ${describe(vm, fixture)}", vm.ui.value.newChatOpening)
        } finally { fixture.identityReadDelayMs = 0; fixture.releaseCreateAcknowledgement() }
    }

    /** Row 498: Hermes stays out of reach. The app's own attempts leave the failed new chat's line and Retry as they are; the chat opens once Hermes answers. */
    @Test(timeout = 150_000) fun theAppsOwnAttemptsDoNotFlipAFailedNewChat() = withColdPhone(setupDone = true) { vm, fixture ->
        openHistoryOverChatA(vm, fixture)
        fixture.loseNextCreateAnswer = true
        compose.runOnIdle { vm.newChat() }
        compose.waitUntil(15_000) { vm.ui.value.newChatError.isNotBlank() && !vm.ui.value.newChatOpening }
        val failed = false to vm.ui.value.newChatError
        val shown = java.util.concurrent.CopyOnWriteArrayList<Pair<Boolean, String>>()
        val watch = CoroutineScope(Dispatchers.Main.immediate).launch { vm.ui.collect { shown += it.newChatOpening to it.newChatError } }
        fixture.refuseConnection = true
        try {
            repeat(2) {
                val attempt = compose.runOnIdle { vm.connect(fixture.scope.origin) }
                runBlocking { withTimeout(30_000) { attempt.join() } }
                assertNull("Hermes is out of reach", vm.client)
            }
            compose.runOnIdle { }
            assertEquals("the line and its Retry stay: ${describe(vm, fixture)}", setOf(failed), shown.toSet())
        } finally { watch.cancel(); fixture.refuseConnection = false }
        compose.runOnIdle { vm.connect(fixture.scope.origin) }
        compose.waitUntil(40_000) { vm.chat.value.run { sessionId.startsWith("new-") && projectionReady } && !vm.ui.value.newChatOpening && !selecting(vm) }
    }

    /** Row 498: a new chat waits for the connection, he looks at Tasks and comes back, and Hermes stays away. The page says so and offers Retry, never nothing. */
    @Test(timeout = 150_000) fun aLookAtAnotherPageDuringAFailedReconnectLeavesTheLineAndRetry() = withColdPhone(setupDone = true) { vm, fixture ->
        openHistoryOverChatA(vm, fixture)
        fixture.holdCreateAcknowledgement = true
        try {
            compose.runOnIdle { vm.newChat() }
            hermesHoldsItsAnswer(vm, fixture)
            fixture.refuseConnection = true
            val after = runBlocking {
                withTimeout(30_000) {
                    withContext(Dispatchers.Main) {
                        val attempt = vm.connect(fixture.scope.origin)
                        while (vm.client != null || !vm.ui.value.newChatOpening) yield()
                        assertTrue("the reconnect is still running", attempt.isActive)
                        vm.tab("Tasks")
                        vm.tab("Chat")
                        attempt.join()
                        vm.ui.value
                    }
                }
            }
            assertTrue("the page says that the chat did not open: ${describe(vm, fixture)}", after.newChatError.isNotBlank() && !after.newChatOpening)
        } finally { fixture.refuseConnection = false; fixture.releaseCreateAcknowledgement() }
    }

    /** Row 498: setup opens while a new chat is still opening, and he leaves it again. New chat can be tapped. */
    private fun setupLeavesNewChatUsable(vm: BeaconViewModel, fixture: NativeExperienceFixture, openSetup: () -> Unit) {
        openHistoryOverChatA(vm, fixture)
        fixture.holdCreateAcknowledgement = true
        try {
            compose.runOnIdle { vm.newChat() }
            hermesHoldsItsAnswer(vm, fixture)
            // The first answer stays on its way; the next create is answered.
            fixture.holdCreateAcknowledgement = false
            compose.runOnIdle {
                openSetup()
                vm.cancelSetupWizard()
                assertFalse("New chat can be tapped again: ${describe(vm, fixture)}", vm.ui.value.newChatOpening)
                vm.newChat()
            }
            val opened = runCatching { compose.waitUntil(30_000) { vm.chat.value.run { sessionId.startsWith("new-") && projectionReady } && !vm.ui.value.newChatOpening && !selecting(vm) } }.isSuccess
            assertTrue("the new chat opens: ${describe(vm, fixture)}", opened)
        } finally { fixture.releaseCreateAcknowledgement() }
    }
    @Test(timeout = 150_000) fun setupOpenedOverAnOpeningNewChatLeavesNewChatUsable() = withColdPhone(setupDone = true) { vm, fixture -> setupLeavesNewChatUsable(vm, fixture) { vm.reopenSetupWizard("https://other.example.com") } }
    @Test(timeout = 150_000) fun aSetupLinkOverAnOpeningNewChatLeavesNewChatUsable() = withColdPhone(setupDone = true) { vm, fixture -> setupLeavesNewChatUsable(vm, fixture) { vm.openSetupLink("beacon://connect?url=https%3A%2F%2Fother.example.com&name=Hermes") } }

    @Test(timeout = 150_000) fun retryDuringAReconnectWaitsForTheNewChat() = withColdPhone(setupDone = true) { vm, fixture -> newChatSurvivesABrokenLine(vm, fixture, private = false, failsFirst = true, retries = true) }
    @Test(timeout = 150_000) fun retryDuringAReconnectWaitsForThePrivateChat() = withColdPhone(setupDone = true) { vm, fixture -> newChatSurvivesABrokenLine(vm, fixture, private = true, failsFirst = true, retries = true) }
    @Test(timeout = 150_000) fun aReconnectComesBackToTheNewChat() = withColdPhone(setupDone = true) { vm, fixture -> newChatSurvivesABrokenLine(vm, fixture, private = false, failsFirst = false) }
    @Test(timeout = 150_000) fun aReconnectComesBackToTheNewChatThatFailed() = withColdPhone(setupDone = true) { vm, fixture -> newChatSurvivesABrokenLine(vm, fixture, private = false, failsFirst = true) }
    @Test(timeout = 150_000) fun aReconnectComesBackToThePrivateChat() = withColdPhone(setupDone = true) { vm, fixture -> newChatSurvivesABrokenLine(vm, fixture, private = true, failsFirst = false) }
    @Test(timeout = 150_000) fun aReconnectComesBackToThePrivateChatThatFailed() = withColdPhone(setupDone = true) { vm, fixture -> newChatSurvivesABrokenLine(vm, fixture, private = true, failsFirst = true) }

    /** Row 498: a new chat could not open, he asks for a thread on that page, and Hermes' answer about it is lost. Retry opens that thread under its name, and Hermes has no second one. */
    @Test(timeout = 150_000) fun retryAfterALostThreadOverTheCardOpensThatThread() = withColdPhone(setupDone = true) { vm, fixture ->
        openHistoryOverChatA(vm, fixture)
        val before = fixture.sessions.keys.toSet()
        fixture.failNextCreate = 500 to "Synthetic refusal"
        try {
            compose.runOnIdle { vm.newChat() }
            theCardStands(vm, fixture)
            fixture.loseNextCreateAnswer = true
            compose.runOnIdle { vm.tab("Chat"); vm.newThread("Synthetic trip") }
            assertSoon("Hermes made the thread", vm, fixture) { (fixture.sessions.keys - before).size == 1 }
            theCardStands(vm, fixture)
            compose.runOnIdle { vm.retryInitialChat() }
            opensAnotherEmptyChat(vm, fixture, than = "")
            assertEquals("the thread he named: ${describe(vm, fixture)}", "Synthetic trip", vm.chat.value.title)
            assertEquals("the one Hermes had made", setOf(vm.chat.value.sessionId), fixture.sessions.keys - before)
        } finally { fixture.failNextCreate = null; fixture.loseNextCreateAnswer = false }
    }
    /** Row 498: Hermes makes the new chat, its answer is lost, and he taps Retry. [gone]: that chat was deleted meanwhile, so Hermes refuses its request for good. */
    private fun retryOpensTheOneNewChat(vm: BeaconViewModel, fixture: NativeExperienceFixture, private: Boolean, gone: Boolean = false) {
        val words = "Synthetic words typed after the failure"
        openHistoryOverChatA(vm, fixture)
        val before = fixture.sessions.keys.toSet()
        fixture.loseNextCreateAnswer = true
        try {
            compose.runOnIdle { if (private) vm.newPrivateChat() else vm.newChat() }
            compose.waitUntil(15_000) { vm.ui.value.newChatError.isNotBlank() && !vm.ui.value.newChatOpening }
            val made = (fixture.sessions.keys - before).single()
            if (gone) fixture.deleteOnHermes(made)
            compose.runOnIdle { vm.composer(TextFieldValue(words)) }
            compose.runOnIdle { vm.retryInitialChat() }
            val opened = runCatching { compose.waitUntil(30_000) { vm.chat.value.run { sessionId.startsWith("new-") && projectionReady } && !selecting(vm) } }.isSuccess
            assertTrue("the new chat opens: ${describe(vm, fixture)}", opened)
            assertEquals("its words stand: ${describe(vm, fixture)}", words, vm.composer.value.text)
            assertEquals("ordinary stays ordinary, private stays private", private, vm.chat.value.privateChat)
            assertEquals("one new chat on Hermes, and it is the open one", setOf(vm.chat.value.sessionId), fixture.sessions.keys - before)
            if (!gone) assertEquals("the chat the first create made", made, vm.chat.value.sessionId)
        } finally { fixture.loseNextCreateAnswer = false }
    }
    @Test(timeout = 150_000) fun retryOpensTheNewChatWhoseAnswerWasLost() = withColdPhone(setupDone = true) { vm, fixture -> retryOpensTheOneNewChat(vm, fixture, private = false) }
    @Test(timeout = 150_000) fun retryOpensThePrivateChatWhoseAnswerWasLost() = withColdPhone(setupDone = true) { vm, fixture -> retryOpensTheOneNewChat(vm, fixture, private = true) }
    @Test(timeout = 150_000) fun retryOpensAFreshChatWhenHermesRefusesTheOldRequest() = withColdPhone(setupDone = true) { vm, fixture -> retryOpensTheOneNewChat(vm, fixture, private = false, gone = true) }

    /** Row 498: New thread while Hermes is out of reach. When the line answers again on the same connection, that thread opens, not a plain chat. */
    @Test(timeout = 150_000) fun aThreadAskedForWithoutALineOpensAsThatThread() = withColdPhone(setupDone = true) { vm, fixture ->
        openHistoryOverChatA(vm, fixture)
        val before = fixture.sessions.keys.toSet()
        val client = vm.client
        fixture.refuseConnection = true
        try {
            compose.runOnIdle { vm.newThread("Synthetic trip") }
            compose.waitUntil(20_000) { vm.ui.value.newChatError.isNotBlank() && !vm.ui.value.newChatOpening && !vm.ui.value.connected }
            assertEquals("nothing was made", before, fixture.sessions.keys.toSet())
        } finally { fixture.refuseConnection = false }
        // Hermes answers again: the list is read, and the app asks for the first chat as it does on a return to it.
        runBlocking { withTimeout(20_000) { compose.runOnIdle { vm.refreshSessions() }.join() } }
        compose.waitUntil(20_000) { vm.ui.value.connected }
        compose.runOnIdle { vm.openInitialChat() }
        val opened = runCatching { compose.waitUntil(40_000) { vm.chat.value.run { sessionId.startsWith("new-") && projectionReady } && !selecting(vm) } }.isSuccess
        assertTrue("a chat opens: ${describe(vm, fixture)}", opened)
        assertSame("on the same connection", client, vm.client)
        assertEquals("it is the thread he named: ${describe(vm, fixture)}", "Synthetic trip", vm.chat.value.title)
        assertEquals("one new chat on Hermes", 1, (fixture.sessions.keys - before).size)
    }

    /** Row 498: a chat tapped after New chat is the later wish. */
    @Test(timeout = 150_000) fun aChatTappedAfterNewChatEndsThatWish() = withColdPhone(setupDone = true) { vm, fixture ->
        openHistoryOverChatA(vm, fixture)
        fixture.holdCreateAcknowledgement = true
        try {
            compose.runOnIdle { vm.newChat() }
            hermesHoldsItsAnswer(vm, fixture)
            compose.runOnIdle { vm.openById("chat-b"); vm.connect(fixture.scope.origin) }
            theTappedChatOpensAndStays(vm, fixture, "chat-b", "Keep the literal")
        } finally { fixture.releaseCreateAcknowledgement() }
    }

    /** Row 498, a guard and not a red: a chat tapped from the private page just as a reconnect starts. */
    @Test(timeout = 150_000) fun privateWordsStayPrivateWhenAReconnectMeetsTheTap() = withColdPhone(setupDone = true) { vm, fixture ->
        privateWordsSurvive(vm, fixture, "chat-b", "Keep the literal") {
            compose.runOnIdle { vm.openById("chat-b"); vm.connect(fixture.scope.origin) }
        }
    }

    /** Row 498: a notification tapped over the private page leads away from it, as a tap in History does. */
    @Test(timeout = 150_000) fun aNotificationOverThePrivatePageKeepsItsWords() = withColdPhone(setupDone = true) { vm, fixture ->
        withANoticeOfChatC(vm, fixture) { tapNotice -> privateWordsSurvive(vm, fixture, "chat-c", "Synthetic question for Third chat", tapNotice) }
    }

    /** Row 498, Root's ruling: a draft that cannot be saved does not stop a notification of the same account either. */
    @Test(timeout = 150_000) fun aNotificationOpensItsChatWhenTheDraftCannotBeSaved() = withColdPhone(setupDone = true) { vm, fixture ->
        val words = "Synthetic words the phone cannot save"
        withANoticeOfChatC(vm, fixture) { tapNotice ->
            openHistoryOverChatA(vm, fixture)
            whileChatACannotSave(fixture, "draft") {
                compose.runOnIdle { vm.composer(TextFieldValue(words)); tapNotice() }
                theTappedChatOpensAndStays(vm, fixture, "chat-c", "Synthetic question for Third chat")
            }
            compose.runOnIdle { vm.openById("chat-a") }
            compose.waitUntil(30_000) { vm.chat.value.sessionId == "chat-a" && vm.chat.value.projectionReady && !selecting(vm) }
            assertEquals("the words are still in chat A's box", words, vm.composer.value.text)
        }
    }

    /** Row 498: a draft that cannot be saved does not stop the reconnect of the same sign-in either, and the words stay in the box. */
    @Test(timeout = 120_000) fun aReconnectGoesOnWhenTheDraftCannotBeSaved() = withColdPhone(setupDone = true) { vm, fixture ->
        val words = "Synthetic words the phone cannot save"
        openHistoryOverChatA(vm, fixture)
        val said = java.util.concurrent.CopyOnWriteArrayList<String>()
        val watch = CoroutineScope(Dispatchers.Main.immediate).launch { vm.ui.collect { ui -> if (ui.notice.isNotBlank() && ui.notice != said.lastOrNull()) said += ui.notice } }
        try {
            whileChatACannotSave(fixture, "draft", message = "database or disk is full") {
                compose.runOnIdle { vm.composer(TextFieldValue(words)) }
                val client = vm.client
                compose.runOnIdle { vm.connect(fixture.scope.origin) }
                compose.waitUntil(30_000) { vm.client != null && vm.client !== client && vm.ui.value.connected && !vm.ui.value.loading && !selecting(vm) }
                assertEquals("the words stand: ${describe(vm, fixture)}", words, vm.composer.value.text)
                assertTrue("he is told that the phone is full: $said", dev.hermes.android.data.PHONE_STORAGE_FULL_ERROR in said)
            }
        } finally { watch.cancel() }
    }

    /**
     * H1b P0-1, related (UX pass): Beacon's own chat was the saved selection (opening Beacon used to save it), so a start on the Chat tab reopened it
     * there, untitled, as "New chat". Beacon's chat opens on Beacon's tab only.
     */
    @Test(timeout = 150_000) fun beaconsChatNeverReopensOnTheChatTabAfterARestart() = withColdPhone(setupDone = true) { _, fixture ->
        fun saveBeaconAsSelection() = runBlocking {
            app.cache.write(fixture.scope, "beacon-session", "chat-b", protected = true)
            app.cache.write(fixture.scope, "selected-session", "chat-b", protected = true)
        }
        saveBeaconAsSelection()
        // The first view model's own start-up settles before the saved state is written for the last time.
        android.os.SystemClock.sleep(1_500); compose.waitForIdle(); saveBeaconAsSelection()
        val restarted = ViewModelStore()
        try {
            lateinit var next: BeaconViewModel
            compose.runOnUiThread { next = ViewModelProvider(restarted, viewModelFactory { initializer { BeaconViewModel(app, SavedStateHandle()) } })[BeaconViewModel::class.java] }
            compose.waitUntil(10_000) { !next.ui.value.restoringSession }
            compose.runOnIdle {
                next.profileSwitchClientFactoryForTest = { auth -> fixture.freshClientFor(auth, app.auth) }
                flow<AppState>(next, "_ui").value = next.ui.value.copy(setupWizard = false, setupComplete = true, tab = "Chat")
                next.connect(fixture.scope.origin)
            }
            compose.waitUntil(30_000) { next.ui.value.authenticated && next.ui.value.connected && !next.ui.value.loading }
            android.os.SystemClock.sleep(1_500); compose.waitForIdle()
            assertNotEquals("Beacon's chat opened on the Chat tab: ${describe(next, fixture)}", "chat-b", next.chat.value.sessionId)
        } finally { compose.runOnUiThread { restarted.clear() } }
    }

    /**
     * r30: the setup page came back after the owner finished it (red once on t10h, evidence/device-sweep-t10h-65.log:447, "Step 3 of 4" although
     * finishSetupWizard had run; also in 1.2.10). connect() reads the page when it starts and used to publish that value with its answer, so a Finish
     * tap while the answer was on its way was undone, and the progress it saved said setup was still active. The order here is the owner's: the page
     * is up, Connect is on its way, they tap Finish, the answer lands.
     */
    @Test(timeout = 180_000) fun theSetupPageAnOwnerFinishedWhileTheLineAnsweredLateStaysFinished() = withColdPhone(setupDone = true) { vm, fixture ->
        val owner = fixture.scope
        val first = compose.runOnIdle { vm.connect(owner.origin) }
        runBlocking { withTimeout(60_000) { first.join() } }
        compose.waitUntil(30_000) { vm.ui.value.authenticated && !vm.ui.value.restoringSession }
        compose.runOnIdle { vm.reopenSetupWizard(owner.origin) }
        assertTrue("the setup page is up while the owner is signed in: ${describe(vm, fixture)}", vm.ui.value.setupWizard && vm.ui.value.authenticated)
        fixture.holdNextAuthResponse.set(true)
        val connecting = compose.runOnIdle { vm.connect(owner.origin) }
        compose.waitUntil(20_000) { fixture.heldAuthRequest.get() != null }
        compose.runOnIdle { vm.finishSetupWizard(keepConnected = false) }
        // Finish saves in a coroutine of its own (saveSetupProgress): the disk is read until it holds.
        assertSoon("Finish saved the step as done", vm, fixture, 10_000) {
            runBlocking { app.preferences.data.first() }.let { it[stringPreferencesKey("setup_step")] == "done" && it[booleanPreferencesKey("setup_active")] != true }
        }
        fixture.releaseHeldAuthResponse.set(true)
        runBlocking { withTimeout(60_000) { connecting.join() } }
        assertFalse("the late answer put the finished setup page back: ${describe(vm, fixture)}", vm.ui.value.setupWizard)
        assertEquals("and it did not put a step back", "done", vm.ui.value.setupStep)
        assertTrue("the chat behind it stays", vm.ui.value.setupComplete)
        // The answer saves what it publishes in a coroutine of its own: the disk is read until it holds still.
        assertSoon("the late answer saved setup as still running", vm, fixture, 10_000) {
            runBlocking { app.preferences.data.first() }.let { it[stringPreferencesKey("setup_step")] == "done" && it[booleanPreferencesKey("setup_active")] != true }
        }
    }

    /**
     * aead-129, Root 30 Nov: a switch to a second account and back must never throw, and the chats A already loaded are read from the cache on the
     * next open. The test records the moment A's saved rows are on screen during the switch back, so the rows it later asserts cannot have come from
     * the fixture's answer alone.
     */
    @Test(timeout = 180_000) fun aSwitchToAnotherAccountAndBackNeverThrowsAndDrawsASavedChatFromTheCache() = withColdPhone(setupDone = true) { vm, first ->
        val other = NativeExperienceFixture("aead-switch-other")
        val firstScope = first.scope
        val chatA = firstScope.session("chat-a")
        val copy = first.snapshot("chat-a").apply { remove("runtime_session_id"); put("profile", firstScope.profile) }
        val savedText = copy.rows("messages").first { it.string("role") == "user" }.string("text")
        // The sign-in for A, kept to sign back in as A: the switch to B writes B's record for the same origin over it, as a real account change does.
        val firstAuth = runBlocking { app.auth.read(firstScope.origin) }
        val otherAuth = other.client.auth.copy(bearer = NativeBearerRecord(
            "fixture-access-b", "fixture-refresh-b", 2_000_000_000L, other.scope.origin, other.scope.owner, other.scope.profile, other.scope.nativeProvider,
        ))
        fun reconnect(fixture: NativeExperienceFixture, auth: AuthContext, ready: () -> Boolean) {
            runBlocking { app.auth.persist(auth) }
            compose.runOnIdle {
                vm.profileSwitchClientFactoryForTest = { next -> fixture.freshClientFor(next, app.auth) }
                vm.connect(fixture.scope.origin)
            }
            compose.waitUntil(40_000) { ready() }
            // The wizard is over on this phone; connect carries whatever it read at start, so the last step is taken as the tour does.
            compose.runOnIdle { vm.finishSetupWizard(keepConnected = false) }
        }
        try {
            runBlocking {
                app.cache.write(firstScope, "selected-session", "chat-a", protected = true)
                app.cache.write(chatA, "session", copy.toString())
                val gone = firstScope.session(GONE)
                app.cache.write(gone, "draft", Draft(queued = listOf(QueuedMessage("Only the first account's words"))).encode(), protected = true)
                app.cache.confirmDeletedHistory(gone, "First account's deleted chat", NativePairing.capture(firstScope)) { true }
            }
            compose.runOnIdle { flow<AppState>(vm, "_ui").value = vm.ui.value.copy(setupWizard = false, setupComplete = true, tab = "Chat") }
            reconnect(first, runBlocking { app.auth.read(firstScope.origin) }) { vm.ui.value.connected && vm.client?.scope == firstScope && vm.chat.value.sessionId == "chat-a" }
            compose.waitUntil(30_000) { vm.chat.value.projectionReady && vm.chat.value.messages.any { it.text == savedText } }
            assertNotNull("A's loaded chat reached disk", runBlocking { app.cache.read(chatA, "session") })
            compose.runOnIdle { vm.refreshSessions() }.let { runBlocking { withTimeout(30_000) { it.join() } } }
            assertTrue(vm.ui.value.localDeletedChats.any { sessionRowId(it) == GONE })

            reconnect(other, otherAuth) { vm.ui.value.connected && vm.client?.scope == other.scope }
            assertEquals("No error on the leg to the second account", "", vm.ui.value.error)
            compose.runOnIdle { vm.refreshSessions() }.let { runBlocking { withTimeout(30_000) { it.join() } } }
            assertTrue(vm.ui.value.localDeletedChats.isEmpty())
            assertEquals("the menu button is there: ${describe(vm, other)} drawer=${vm.ui.value.showSessions} on screen ${compose.onAllNodes(androidx.compose.ui.test.SemanticsMatcher.keyIsDefined(SemanticsProperties.Text), useUnmergedTree = true).fetchSemanticsNodes().take(30).map { it.config[SemanticsProperties.Text] }}", 1,
                compose.onAllNodes(androidx.compose.ui.test.hasTestTag("navigation-toggle")).fetchSemanticsNodes().size)
            compose.onNodeWithTag("navigation-toggle").performClick()
            compose.onNodeWithTag("history-row:$GONE").assertDoesNotExist()
            compose.runOnIdle { vm.toggleSessions(false) }

            // Back to A: the saved rows are read on this phone before its network answer can replace them.
            runBlocking { app.auth.persist(firstAuth) }
            compose.runOnIdle {
                vm.profileSwitchClientFactoryForTest = { next -> first.freshClientFor(next, app.auth) }
                vm.connect(firstScope.origin)
            }
            var cachedBeforeRefresh = false
            var backStates = 0
            compose.waitUntil(30_000) {
                val chat = vm.chat.value
                if (chat.sessionId == "chat-a" && chat.messages.any { it.text == savedText }) cachedBeforeRefresh = true
                val settled = vm.ui.value.connected && vm.client?.scope == firstScope && chat.sessionId == "chat-a" && chat.projectionReady
                if (!settled && ++backStates % 20 == 0) android.util.Log.i("SWITCH_BACK", "state=${describe(vm, first)} cached=$cachedBeforeRefresh")
                settled
            }
            assertTrue("A's chat drew from this phone's cache before Hermes answered", cachedBeforeRefresh)
            val backError = vm.ui.value.error
            assertFalse("No checkpoint or storage error on the way back to A: $backError",
                backError.contains("checkpoint", true) || backError.contains("saved state", true) || backError.contains("decrypt", true))
            assertNotNull("A's chat is still on disk after the switch back", runBlocking { app.cache.read(chatA, "session") })
        } finally {
            other.client.closeNative()
        }
    }
}

/**
 * selectSession with its defaults, found by name: its parameters grow, and these cases also run on older apps, where each must fail at the old fault and not
 * at a call that app does not have.
 */
internal fun BeaconViewModel.openById(id: String) {
    val call = BeaconViewModel::class.java.declaredMethods.single { it.name.startsWith("selectSession") && it.name.endsWith("\$default") }
    // Kotlin's own form: the view model, the id, the other parameters, then a mask with a bit for each one that takes its default (all but the first).
    call.invoke(null, *Array<Any?>(call.parameterCount) { i ->
        when { i == 0 -> this; i == 1 -> id; call.parameterTypes[i] == Boolean::class.javaPrimitiveType -> false; call.parameterTypes[i] == Int::class.javaPrimitiveType -> -2; else -> null }
    })
}
