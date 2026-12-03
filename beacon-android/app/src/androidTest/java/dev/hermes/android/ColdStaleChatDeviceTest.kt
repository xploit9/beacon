package dev.hermes.android

import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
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
import dev.hermes.android.data.confirmDeletedHistory
import dev.hermes.android.data.screenRequest
import dev.hermes.android.ui.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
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

    /** Sample the first draw containing the destination, including its reconnect alternative. A later refresh cannot satisfy it. */
    private fun firstDraw(label: String, destination: (Set<String>) -> Boolean, content: (Set<String>) -> Boolean, navigate: () -> Unit) {
        val view = compose.activity.window.decorView
        val observed = java.util.concurrent.atomic.AtomicReference<Boolean?>(null)
        val markers = java.util.concurrent.atomic.AtomicReference("")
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
                    observed.set(content(values))
                }
                if (observed.get() == null) view.postInvalidateOnAnimation()
            }
        }
        try {
            compose.runOnIdle { view.viewTreeObserver.addOnDrawListener(listener); navigate() }
            compose.waitUntil(20_000) { observed.get() != null }
            assertEquals("First draw of $label [${markers.get()}]", true, observed.get())
        } finally { compose.runOnUiThread { view.viewTreeObserver.removeOnDrawListener(listener) } }
    }

    private companion object {
        const val GONE = "cold-gone-chat"
        const val STALE_ONE = "Synthetic saved prompt one of the deleted chat"
        const val STALE_TWO = "Synthetic saved prompt two of the deleted chat"
        const val OTHER_COPY = "Synthetic saved copy of chat-a"
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T> flow(vm: BeaconViewModel, name: String) = BeaconViewModel::class.java.getDeclaredField(name).apply { isAccessible = true }.get(vm) as MutableStateFlow<T>
    private fun selecting(vm: BeaconViewModel) = (BeaconViewModel::class.java.getDeclaredField("selectionJob").apply { isAccessible = true }.get(vm) as Job?)?.isActive == true
    private fun shell(command: String): String =
        InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command).use { java.io.FileInputStream(it.fileDescriptor).bufferedReader().readText().trim() }

    /** The saved copy of a chat Hermes deleted: two user rows, no assistant row and no title (a chat Hermes had not titled), in the shape `/api/session` returns it. */
    private fun staleSnapshot(fixture: NativeExperienceFixture): JSONObject = fixture.snapshot("chat-a").apply {
        remove("runtime_session_id")
        // A saved copy names its profile (passiveHistory puts it on every projection); the call-transcript projection refuses a copy of another scope.
        put("session_id", GONE); put("stored_session_id", GONE); put("profile", fixture.scope.profile); put("title", ""); put("message_count", 2)
        put("messages", JSONArray().put(json("role" to "user", "text" to STALE_ONE, "row_id" to 1)).put(json("role" to "user", "text" to STALE_TWO, "row_id" to 2)))
    }

    private fun describe(vm: BeaconViewModel, fixture: NativeExperienceFixture): String {
        val chat = vm.chat.value; val ui = vm.ui.value
        return "chat='${chat.sessionId}' title='${chat.title}' rows=${chat.messages.size} status='${chat.status}' projection=${chat.projectionReady} " +
            "connected=${ui.connected} tab=${ui.tab} wizard=${ui.setupWizard} appError='${ui.error}' creates=${fixture.requests.count { it.string("method") == "session.create" }} " +
            "ofTheDeletedChat=${fixture.requests.filter { it.toString().contains(GONE) }.map { "${it.string("method")} ${it.string("path")}" }}"
    }

    /**
     * A phone that was closed with [GONE] open: the saved sign-in (a bearer, so a start restores the saved account), the saved selection and the saved copy.
     * [setupDone]: the wizard is over (a plain cold start) or the debug app's first run, where `finishSetupWizard` follows the sign-in as the visual tour does.
     */
    private fun withColdPhone(canonical: Boolean = true, setupDone: Boolean, sessionReadDelayMs: Long = 0, assistantReturn: String? = null, goneDraft: Draft? = null, copy: SavedCopy = SavedCopy.Readable, block: ViewModelStore.(BeaconViewModel, NativeExperienceFixture) -> Unit) {
        check(!app.calls.state.value.active && app.calls.service == null) { "Never replace an active real call" }
        val fixture = NativeExperienceFixture().apply { canonicalAuthority = canonical; currentRefreshToken = "cold-refresh" }
        val scope = fixture.scope
        val auth = AuthContext(scope.origin, emptyList(), scope.owner, scope.profile, backend = "hermes-dashboard", nativeProvider = scope.nativeProvider,
            bearer = NativeBearerRecord("cold-access", "cold-refresh", 2_000_000_000L, scope.origin, scope.owner, scope.profile, scope.nativeProvider, issuedAt = 200))
        assertEquals("The saved sign-in restores the fixture's own account", scope, auth.scope())
        val prior = runBlocking { app.preferences.data.first() }
        val owners = listOf(scope, scope.copy(profile = "coder"))
        val ownerKinds = listOf("new-chat-shell", "new-chat-attempt", "initial-draft", "selected-session", "conversation-index", "beacon-session", "beacon-opening", "read-invalidated-at", DELETED_HISTORY_KIND)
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
                            else -> BeaconRoot(shown)
                        }
                    } } }
                }
            }
            store.block(vm, fixture)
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
            "Approvals: Don't ask" in words && words.any { it.equals("Fixture Atlas", true) } && words.any { it.equals("high", true) }
        }, navigate)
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
            compose.onNodeWithText("Fixture Atlas", ignoreCase = true, useUnmergedTree = true).assertIsDisplayed()
            compose.onNodeWithText("high", ignoreCase = true, useUnmergedTree = true).assertIsDisplayed()
            firstDraw("MCP servers", { "tools-search" in it || "settings-reconnect" in it }, { "Offline fixture MCP" in it }) { vm.more("MCP servers") }
            compose.onNodeWithText("Offline fixture MCP", useUnmergedTree = true).assertIsDisplayed()
            firstDraw("Health", { "server-health-hero" in it || "settings-reconnect" in it }, { "Hermes 9.8.7" in it }) { vm.more("Health") }
            firstDraw("Logs", { "server-log-lines" in it || "settings-reconnect" in it }, { "7" in it }) { vm.more("Logs") }
            firstDraw("Memory", { "memory-page" in it || "settings-reconnect" in it }, { "Persisted fixture note" in it }) { vm.more("Memory") }
            firstDraw("Server updates", { "server-update-hero" in it || "settings-reconnect" in it }, { it.any { line -> "9.8.7" in line } }) { vm.more("Server updates") }
            firstDraw("File backups", { "File backups" in it && ("No backups yet." in it || "settings-skeleton" in it || "settings-reconnect" in it) },
                { "No backups yet." in it }) { vm.more("Session checkpoints") }
            firstDraw("Session usage", { "usage-page" in it || "settings-reconnect" in it }, { "37" in it && "14" in it }) { vm.more("Session usage") }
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
            firstDraw("Reasoning", { "reasoning-skeleton" in it || "reasoning-level:high" in it }, { "reasoning-level:high" in it && "reasoning-skeleton" !in it }) {
                vm.openCatalog("Reasoning")
            }
            assertFalse(vm.ui.value.connected)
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

    private fun leaveDuringComposerRestore(vm: BeaconViewModel, owner: Scope, whileReading: () -> Unit = {}) {
        val held = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        try {
            val opening = compose.runOnIdle {
                vm.restoreReadGateForTest = { if (it == owner.session(GONE) && held.complete(Unit)) release.await() }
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

    @Test(timeout = 120_000) fun switchingAccountsDuringSavedComposerRestoreDrawsOnlyTheNewAccount() = withColdPhone(setupDone = true) { vm, fixture ->
        val other = NativeExperienceFixture("composer-switch-other")
        val owner = other.scope
        val selection = owner.session(GONE)
        val model = "Second Account Model"
        val words = "Only the second account's saved chat"
        val saved = staleSnapshot(other).put("message_count", 1).put("messages",
            JSONArray().put(json("role" to "user", "text" to words, "row_id" to 1)))
        val otherAuth = other.client.auth.copy(bearer = NativeBearerRecord(
            "composer-access", "composer-refresh", 2_000_000_000L, owner.origin, owner.owner, owner.profile, owner.nativeProvider,
        ))
        val attempts = trackRestoreOwners(vm, fixture, other)
        try {
            withSavedComposerAndSettings(other, model) {
                runBlocking {
                    app.cache.write(owner, "selected-session", GONE, protected = true)
                    app.cache.write(selection, "session", saved.toString())
                }
                leaveDuringComposerRestore(vm, fixture.scope) { runBlocking { app.auth.persist(otherAuth) } }
                compose.runOnIdle {
                    vm.foreground(true)
                    assertFalse(vm.ui.value.loading)
                    assertEquals(listOf(fixture.scope), attempts)
                }
                firstDraw("second account's saved composer", {
                    vm.ui.value.authenticated && vm.authenticatedScope() == selection && "composer-model-effort" in it
                }, { it.any { it.equals(model, true) } && STALE_ONE !in it && STALE_TWO !in it }) { vm.connect(owner.origin) }
                compose.waitUntil(10_000) {
                    !vm.ui.value.loading && !vm.ui.value.restoringSession && vm.chat.value.messages.map { it.text } == listOf(words)
                }
                compose.runOnIdle { assertEquals(listOf(fixture.scope, owner), attempts) }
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
        val client = requireNotNull(vm.client).detached()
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

    @Test(timeout = 120_000) fun aColdDeletedChatClearsOnHistoryConfirmationBeforeLocalCleanup() = withColdPhone(setupDone = true) { vm, fixture ->
        val pointer = "session:${fixture.scope.key}"
        val saved = BeaconViewModel::class.java.getDeclaredField("saved").apply { isAccessible = true }.get(vm) as SavedStateHandle
        val cacheLock = app.cache.javaClass.getDeclaredField("lock").apply { isAccessible = true }.get(app.cache) as kotlinx.coroutines.sync.Mutex
        compose.runOnIdle {
            vm.restoreReadGateForTest = { scope ->
                if (scope == fixture.scope.session(GONE) && vm.client != null && saved.get<String>(pointer) == GONE) fixture.holdHistoryFor = GONE
            }
        }
        var locked = false
        try {
            startUp(vm, fixture, wizard = false)
            compose.waitUntil(5_000) { fixture.historyReadHeld.count == 0L }
            assertEquals(GONE, vm.chat.value.sessionId)
            assertEquals(listOf(STALE_ONE, STALE_TWO), vm.chat.value.messages.map { it.text })
            assertEquals(GONE, compose.runOnUiThread { saved.get<String>(pointer) })
            runBlocking { kotlinx.coroutines.withTimeout(5_000) { cacheLock.lock() } }
            locked = true
            val releasedAt = android.os.SystemClock.elapsedRealtime()
            fixture.releaseHeldHistory.countDown()
            // Local cleanup forgets this in-memory pointer after the exact History 404 and before taking the held cache lock.
            compose.waitUntil(5_000) { compose.runOnUiThread { saved.get<String>(pointer) } == null }
            val confirmedAfterMs = android.os.SystemClock.elapsedRealtime() - releasedAt
            println("COLD_DELETION_CONFIRMED afterReleaseMs=$confirmedAfterMs rows=${vm.chat.value.messages.size} cacheHeld=true")
            assertTrue("the confirmed-deleted transcript clears while local cleanup is held", vm.chat.value.messages.isEmpty())
            assertFalse(vm.chat.value.status.startsWith("Saved copy"))
        } finally {
            fixture.releaseHeldHistory.countDown()
            if (locked) cacheLock.unlock()
        }
        compose.waitUntil(15_000) { vm.chat.value.sessionId != GONE }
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
        startUp(vm, fixture, wizard = false)
        // The tour's own wait before a capture.
        Thread.sleep(2_500)
        compose.waitForIdle()
        capture("slow-hermes-connected")
        val line = compose.onAllNodesWithText("Saved copy · reconnect to update", useUnmergedTree = true).fetchSemanticsNodes().size
        assertTrue("Connected and the open of the saved chat is still waiting for Hermes: ${describe(vm, fixture)}", vm.ui.value.connected && selecting(vm))
        assertEquals("'Saved copy · reconnect to update' is drawn while the app is connected: ${describe(vm, fixture)}", 0, line)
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
                if (!model.ui.value.showSessions) compose.onNodeWithTag("navigation-toggle").performClick()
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
        compose.runOnIdle { vm.selectSession("chat-a") }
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
            runBlocking { withTimeout(10_000) { compose.runOnIdle { vm.refreshSessions() }.join() } }
            assertTrue(vm.ui.value.localDeletedChats.any { sessionRowId(it) == GONE })

            reconnect(other, otherAuth) { vm.ui.value.connected && vm.client?.scope == other.scope }
            assertEquals("No error on the leg to the second account", "", vm.ui.value.error)
            runBlocking { withTimeout(10_000) { compose.runOnIdle { vm.refreshSessions() }.join() } }
            assertTrue(vm.ui.value.localDeletedChats.isEmpty())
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
