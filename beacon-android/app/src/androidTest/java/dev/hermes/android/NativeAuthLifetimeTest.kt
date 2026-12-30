package dev.hermes.android

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.compose.ui.text.input.TextFieldValue
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import dev.hermes.android.core.Draft
import dev.hermes.android.core.digest
import dev.hermes.android.core.json
import dev.hermes.android.data.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import okhttp3.Cookie
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.CoroutineContext

/** Synthetic transport, real ViewModel/keystore store and controlled commit ordering; no shared fixture edits. */
class NativeAuthLifetimeTest {
    private val app get() = ApplicationProvider.getApplicationContext<BeaconApplication>()
    private val old = NativeBearerRecord("old-access", "old-refresh", 100, "https://native.example", "alice", "a", "basic", issuedAt = 1)
    private fun context(token: NativeBearerRecord) = AuthContext(token.origin, emptyList(), token.owner, token.profile, backend = "hermes-dashboard", bearer = token)
    private fun response(request: Request, status: Int, body: String) = Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
        .code(status).message("Synthetic fixture").body(body.toResponseBody("application/json".toMediaType())).build()

    /** Only the first AuthStore dispatch is held; logout and replacement writes can complete normally. */
    private class HoldOneWrite : CoroutineDispatcher() {
        private val armed = AtomicBoolean(true)
        private val held = AtomicReference<Pair<CoroutineContext, Runnable>?>(null)
        val queued = CompletableDeferred<Unit>()
        override fun dispatch(context: CoroutineContext, block: Runnable) {
            if (armed.compareAndSet(true, false)) {
                check(held.compareAndSet(null, context to block))
                queued.complete(Unit)
            } else Dispatchers.IO.dispatch(context, block)
        }
        fun releaseIfHeld(): CountDownLatch? {
            val (context, block) = held.getAndSet(null) ?: return null
            val finished = CountDownLatch(1)
            Dispatchers.IO.dispatch(context, Runnable { try { block.run() } finally { finished.countDown() } })
            return finished
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T> flow(vm: BeaconViewModel, name: String) = BeaconViewModel::class.java.getDeclaredField(name).let {
        it.isAccessible = true; it.get(vm) as MutableStateFlow<T>
    }
    private fun field(vm: BeaconViewModel, name: String, value: Any?) = BeaconViewModel::class.java.getDeclaredField(name).let {
        it.isAccessible = true; it.set(vm, value)
    }
    private fun readField(vm: BeaconViewModel, name: String): Any? = BeaconViewModel::class.java.getDeclaredField(name).let {
        it.isAccessible = true; it.get(vm)
    }

    /** Asks again and again: DataStore 1.1.7's own flow, begun while a write is on its way, never shows that write. */
    private suspend fun awaitSaved(saved: (androidx.datastore.preferences.core.Preferences) -> Boolean) { while (!saved(app.preferences.data.first())) delay(20) }

    private suspend fun withModel(initial: (AuthContext) -> AuthContext = { it }, server: ((okhttp3.OkHttpClient.Builder) -> Unit)? = null, block: suspend (BeaconViewModel, AuthContext) -> Unit) {
        check(BuildConfig.DEBUG && InstrumentationRegistry.getArguments().getString("native_ui_probe") == "1")
        check(!app.calls.state.value.active && app.calls.service == null)
        val previousPreferences = app.preferences.data.first()
        val previousDispatcher = app.auth.ioDispatcher
        val auth = initial(context(old.copy(origin = "https://lifetime-${UUID.randomUUID()}.example")))
        val selected = auth.scope().session("draft-chat")
        val models = ViewModelStore()
        var client: BeaconClient? = null
        try {
            app.preferences.edit { it[stringPreferencesKey("origin")] = "" }
            app.auth.persist(auth)
            // 8a344aec: a client refuses requests once the store's credential epoch has moved past the one it was built at (a stale view),
            // so, as after a real sign-in, it is built from the stored record, not before the write that advances the epoch.
            client = BeaconClient(app.auth.read(auth.origin), app.auth, persistContext = false, configureHttp = server ?: { builder ->
                builder.addInterceptor { chain ->
                    check(chain.request().url.encodedPath in setOf("/api/fs/write-text", "/auth/logout", "/api/sessions"))
                    response(chain.request(), 200, if (chain.request().url.encodedPath == "/api/sessions") """{"sessions":[]}""" else """{"ok":true}""")
                }
                Unit
            })
            val vm = withContext(Dispatchers.Main.immediate) {
                ViewModelProvider(models, viewModelFactory { initializer { BeaconViewModel(app, SavedStateHandle()) } })[BeaconViewModel::class.java].also {
                    field(it, "originGeneration", 100)
                    field(it, "client", client)
                    field(it, "sourceScope", selected)
                    flow<AppState>(it, "_ui").value = AppState(origin = auth.origin, owner = auth.owner, profile = auth.profile, authenticated = true, connected = true, restoringSession = false)
                    flow<ChatState>(it, "_chat").value = ChatState(sessionId = selected.session)
                    flow<TextFieldValue>(it, "_composer").value = TextFieldValue("Private unsent draft")
                }
            }
            block(vm, auth)
        } finally {
            withContext(NonCancellable) {
                withContext(Dispatchers.Main.immediate) { models.clear(); client?.closeNative() }
                (app.auth.ioDispatcher as? HoldOneWrite)?.releaseIfHeld()?.let { check(it.await(5, TimeUnit.SECONDS)) }
                app.auth.ioDispatcher = previousDispatcher
                app.auth.remove(auth.origin)
                for (kind in listOf("draft", "read-invalidated-at")) app.cache.delete(selected, kind)
                for (kind in listOf("read-invalidated-at", "phone-editors", "bot-mode-return", "conversation-index")) app.cache.delete(auth.scope(), kind)
                app.cache.delete(auth.scope().copy(profile = "", session = ""), "screens")
                app.preferences.updateData { previousPreferences }
            }
        }
    }

    private suspend fun lateActionWrite(initial: (AuthContext) -> AuthContext = { it }, replacement: (AuthContext) -> AuthContext?) = withModel(initial) { vm, auth ->
        val queue = HoldOneWrite()
        val staleSuccess = AtomicBoolean()
        app.auth.ioDispatcher = queue
        val action = withContext(Dispatchers.Main.immediate) {
            vm.action("/api/fs/write-text", json("path" to "/notes.md", "content" to "Confirmed mutation"), refresh = false, successNotice = "STALE SUCCESS") { _, _ -> staleSuccess.set(true) }
        }
        queue.queued.await() // The actual action succeeded and passed current(); its disk write has not started.
        withContext(Dispatchers.Main.immediate) { vm.logout() }.join()
        assertEquals(AuthContext(auth.origin, emptyList()), app.auth.read(auth.origin))
        val newer = replacement(auth)
        if (newer != null) app.auth.persist(newer) // Deliberate fresh sign-in must still be allowed after logout.
        queue.releaseIfHeld()!!
        action.join()
        assertEquals(newer ?: AuthContext(auth.origin, emptyList()), app.auth.read(auth.origin))
        assertFalse(staleSuccess.get())
        assertFalse(vm.ui.value.authenticated)
        assertFalse(vm.ui.value.connected)
        assertNotEquals("STALE SUCCESS", vm.ui.value.notice)
        val draft = requireNotNull(app.cache.read(auth.scope().session("draft-chat"), "draft"))
        assertEquals("Private unsent draft", Draft.decode(draft).text)
        if (newer != null && newer.scope() != auth.scope()) assertNull(app.cache.read(newer.scope().session("draft-chat"), "draft"))
    }

    @Test fun queuedSuccessfulActionCannotReviveSignedOutCredentials() = runBlocking {
        withTimeout(15_000) { lateActionWrite { null } }
    }

    @Test fun queuedSuccessfulActionCannotOverwriteAFreshSameAccountLogin() = runBlocking {
        withTimeout(15_000) { lateActionWrite { auth -> auth.copy(profile = "b", bearer = auth.bearer!!.copy(profile = "b", accessToken = "replacement", refreshToken = "replacement-refresh", issuedAt = 2)) } }
    }

    @Test fun queuedSuccessfulActionCannotOverwriteANewIssuerWithTheSameSubject() = runBlocking {
        withTimeout(15_000) { lateActionWrite { auth -> auth.copy(nativeProvider = "oidc", bearer = auth.bearer!!.copy(provider = "oidc", accessToken = "oidc-access", refreshToken = "oidc-refresh", issuedAt = 2)) } }
    }

    /** Row 107: the next person to sign in on this phone never sees what the last one searched for. */
    @Test fun signOutForgetsTheRecentSearches() = runBlocking {
        withTimeout(15_000) { withModel { vm, _ ->
            val key = stringPreferencesKey("history_recent_searches")
            withContext(Dispatchers.Main.immediate) { vm.recordRecentSearch("dentist appointment") }
            awaitSaved { it[key].orEmpty().contains("dentist appointment") }
            assertTrue(vm.recentSearches.value.contains("dentist appointment"))
            withContext(Dispatchers.Main.immediate) { vm.logout() }.join()
            assertEquals("RECENT_SEARCHES_AFTER_SIGN_OUT", emptyList<String>(), vm.recentSearches.value)
            assertEquals("nothing saved for the next start", null, app.preferences.data.first()[key])
        } }
    }

    @Test fun queuedSuccessfulActionCannotOverwriteAnotherOwner() = runBlocking {
        withTimeout(15_000) { lateActionWrite { auth -> auth.copy(owner = "bob", bearer = auth.bearer!!.copy(owner = "bob", accessToken = "bob-access", refreshToken = "bob-refresh", issuedAt = 2)) } }
    }

    @Test fun queuedSuccessfulCookieActionCannotReviveSignedOutCredentials() = runBlocking {
        withTimeout(15_000) {
            lateActionWrite(initial = { auth -> auth.copy(bearer = null, cookies = listOf("__Host-hermes_session_rt=fixture; Path=/; Secure; HttpOnly")) }) { null }
        }
    }

    @Test fun queuedSuccessfulLoopbackActionCannotReviveSignedOutCredentials() = runBlocking {
        withTimeout(15_000) {
            lateActionWrite(initial = { auth -> auth.copy(owner = "local", bearer = null, nativeProvider = "loopback",
                loopbackSession = LoopbackSessionRecord("fixture-loopback", auth.origin, "local", verified = true, persisted = true)) }) { null }
        }
    }

    @Test fun logoutAfterTheWriteButBeforeItsMainContinuationSuppressesStaleSuccess() = runBlocking {
        withTimeout(15_000) { withModel { vm, auth ->
            val queue = HoldOneWrite()
            val staleSuccess = AtomicBoolean()
            app.auth.ioDispatcher = queue
            val action = withContext(Dispatchers.Main.immediate) {
                vm.action("/api/fs/write-text", json("path" to "/notes.md", "content" to "Confirmed mutation"), refresh = false) { _, _ -> staleSuccess.set(true) }
            }
            queue.queued.await()
            val logout = withContext(Dispatchers.Main.immediate) {
                // Main cannot resume action until this block exits; the real IO write completes first.
                assertTrue(queue.releaseIfHeld()!!.await(5, TimeUnit.SECONDS))
                assertEquals(auth.bearer, app.auth.read(auth.origin).bearer)
                vm.logout() // Advances the generation before action's already-enqueued continuation can run.
            }
            action.join(); logout.join()
            assertFalse(staleSuccess.get())
            assertNull(app.auth.read(auth.origin).bearer)
            assertFalse(vm.ui.value.connected)
        } }
    }

    private suspend fun queuedSnapshotKeepsRefresh(issuedAt: Long) = withModel(initial = { auth -> auth.copy(bearer = auth.bearer!!.copy(issuedAt = 200)) }) { vm, auth ->
        val queue = HoldOneWrite()
        val success = AtomicBoolean()
        app.auth.ioDispatcher = queue
        val action = withContext(Dispatchers.Main.immediate) {
            vm.action("/api/fs/write-text", json("path" to "/notes.md", "content" to "Confirmed mutation"), refresh = false) { _, _ -> success.set(true) }
        }
        queue.queued.await()
        val rotated = auth.bearer!!.copy(accessToken = "rotated", refreshToken = "rotated-refresh", issuedAt = issuedAt)
        assertTrue(app.auth.replaceBearer(auth.bearer!!, rotated, app.auth.read(auth.origin).signInAdmission)) // Rotation keeps this admission.
        queue.releaseIfHeld()!!
        action.join()
        assertEquals(rotated, app.auth.read(auth.origin).bearer)
        assertTrue(success.get())
        assertTrue(vm.ui.value.authenticated)
    }

    @Test fun queuedSnapshotKeepsAnExactRefreshWhenIssueSecondsTie() = runBlocking { withTimeout(15_000) { queuedSnapshotKeepsRefresh(200) } }
    @Test fun queuedSnapshotKeepsAnExactRefreshWhenTheClockMovesBack() = runBlocking { withTimeout(15_000) { queuedSnapshotKeepsRefresh(100) } }

    private fun cookieContext(auth: AuthContext) = auth.copy(bearer = null, cookies = listOf(Cookie.Builder()
        .name("__Host-hermes_session_rt").value("fixture-cookie").hostOnlyDomain(auth.origin.toHttpUrl().host).path("/").secure().httpOnly().build().toString()))

    private suspend fun cookieSnapshotCompletion(
        initial: (AuthContext) -> AuthContext = ::cookieContext,
        replacement: ((AuthContext) -> AuthContext)? = null,
        succeeds: Boolean = true,
    ) = withModel(initial) { vm, auth ->
        val queue = HoldOneWrite()
        val completed = AtomicBoolean()
        app.auth.ioDispatcher = queue
        val action = withContext(Dispatchers.Main.immediate) {
            vm.openForm(dev.hermes.android.ui.ActionForm("Edit synthetic note", "/api/fs/write-text", emptyList()))
            vm.action("/api/fs/write-text", json("path" to "/notes.md", "content" to "Confirmed mutation"), refresh = false, successNotice = "Confirmed cookie save") { _, _ ->
                completed.set(true); vm.dismissForm()
            }
        }
        queue.queued.await()
        withContext(Dispatchers.Main.immediate) { vm.refreshSessions(allProfiles = false) }.join()
        assertNotNull("History completed its real snapshot write", app.cache.read(auth.scope(), "conversation-index"))
        val stored = replacement?.invoke(auth) ?: auth
        if (replacement != null) app.auth.persist(stored)
        val version = app.auth.authorityEpoch.readVersion()
        queue.releaseIfHeld()!!
        action.join()
        assertEquals(stored, app.auth.read(auth.origin))
        assertEquals("A snapshot continuation must not change credential authority", version, app.auth.authorityEpoch.readVersion())
        assertEquals(succeeds, completed.get())
        assertEquals(succeeds, vm.form.value == null)
        assertEquals(succeeds, app.cache.read(auth.scope(), "read-invalidated-at") != null)
        if (succeeds) assertEquals("Confirmed cookie save", vm.ui.value.notice)
        else assertTrue(vm.ui.value.notice.contains("Sign-in changed"))
        assertTrue(vm.ui.value.authenticated)
    }

    @Test fun unchangedNativeCookieActionCompletesAfterConcurrentHistorySnapshot() = runBlocking {
        withTimeout(15_000) { cookieSnapshotCompletion() }
    }

    @Test fun cookieContinuationRejectsCredentialCsrfIssuerOwnerProfileAndBackendReplacement() = runBlocking {
        withTimeout(30_000) {
            for (replace in listOf<(AuthContext) -> AuthContext>(
                { it.copy(cookies = it.cookies.map { raw -> raw.replace("fixture-cookie", "replacement-cookie") }) },
                { it.copy(csrf = "replacement-csrf") }, { it.copy(nativeProvider = "oidc") },
                { it.copy(owner = "bob") }, { it.copy(profile = "b") }, { it.copy(backend = "other-backend") },
            )) cookieSnapshotCompletion(replacement = replace, succeeds = false)
        }
    }

    @Test fun cookieContinuationRejectsEmptyNonNativeExpiredAndUnsafeCredentials() = runBlocking {
        withTimeout(30_000) {
            for (cookies in listOf(emptyList(), listOf("tracking=fixture; path=/; secure; httponly"),
                listOf("__Host-hermes_session_rt=fixture; max-age=0; path=/; secure; httponly"),
                listOf("hermes_session_rt=fixture; path=/; httponly"),
                listOf("__Host-hermes_session_rt=; path=/; secure; httponly"),
                listOf("__Host-hermes_session_rt=fixture; path=/; secure"),
                listOf("hermes_session_rt=fixture; path=/other; secure; httponly"))) {
                // An unchanged but unsafe stored context still cannot acknowledge a fenced continuation.
                cookieSnapshotCompletion(initial = { cookieContext(it).copy(cookies = cookies) }, replacement = { it }, succeeds = false)
            }
        }
    }

    private suspend fun withNativeModel(
        initial: (AuthContext) -> AuthContext = { it },
        failAfterRefresh: Boolean = false,
        foreground: Boolean = false,
        block: suspend (BeaconViewModel, AuthContext, NativeExperienceFixture) -> Unit,
    ) {
        check(!dev.hermes.android.push.KeepConnectedService.isEnabled(app) && !app.updates.hasPendingInstall()) { "Run saved-flow controls in an idle preview without Keep connected or a pending install" }
        val fixture = NativeExperienceFixture()
        val clients = mutableListOf<BeaconClient>()
        fun fixtureRequest(request: Request) = request.newBuilder().url(request.url.newBuilder().host("ui-fixture.invalid").build()).build()
        val sockets = object : okhttp3.WebSocket.Factory {
            override fun newWebSocket(request: Request, listener: okhttp3.WebSocketListener) = fixture.newWebSocket(fixtureRequest(request), listener)
        }
        try {
            withModel(initial = { auth -> initial(context(auth.bearer!!.copy(owner = fixture.scope.owner,
                profile = fixture.scope.profile, provider = fixture.scope.nativeProvider, issuedAt = 200))) }) { vm, auth ->
                // Saved reconnects require the foreground. The other controls can skip startup reads.
                field(vm, "foreground", foreground)
                fixture.currentRefreshToken = auth.bearer?.refreshToken.orEmpty()
                if (failAfterRefresh) fixture.forceExpiredAccessToken = auth.bearer!!.accessToken
                vm.profileSwitchClientFactoryForTest = { current ->
                    // An installed client carries the live admission of the record it was built from (REVIEW-DELTA13-129 MUST 3);
                    // a fresh sign-in's context is not the stored record and stays unstamped until its own commit proves one.
                    val stamped = current.takeIf { it.signInAdmission != null }
                        ?: app.auth.read(current.origin).takeIf { it == current }
                        ?: current
                    BeaconClient(stamped, app.auth, sockets, persistContext = false, configureHttp = { builder ->
                        builder.addInterceptor { chain ->
                            val request = chain.request()
                            val loopback = current.loopbackSession
                            check(request.url.host == auth.origin.removePrefix("https://"))
                            if (request.url.encodedPath == "/api/auth/me" && loopback != null) {
                                check(request.header(HERMES_LOOPBACK_SESSION_HEADER) == loopback.token)
                                response(request, 200, """{"user_id":"local","provider":"loopback"}""")
                            } else if (failAfterRefresh && request.url.encodedPath == "/api/auth/me" && request.header("Authorization") != "Bearer ${auth.bearer!!.accessToken}")
                                throw java.io.IOException("Synthetic identity read failed after refresh")
                            else chain.proceed(fixtureRequest(request))
                        }
                        fixture.configureHttp(builder)
                    }).also(clients::add)
                }
                block(vm, auth, fixture)
            }
        } finally { clients.forEach { it.closeNative() }; fixture.client.closeNative() }
    }

    @Test fun profileSwitchPersistsAfterAnInterveningSameAccountHistorySnapshot() = runBlocking {
        withTimeout(20_000) { withNativeModel { vm, auth, _ ->
            val defaultScope = auth.scope()
            val coderScope = defaultScope.copy(profile = "coder")
            val defaultIndex = """{"sessions":[{"id":"default-saved-history","title":"Keep this saved default row"}]}"""
            app.cache.write(defaultScope, "conversation-index", defaultIndex)
            assertNull(app.cache.read(coderScope, "conversation-index"))
            val queue = HoldOneWrite()
            app.auth.ioDispatcher = queue
            try {
                val switching = withContext(Dispatchers.Main.immediate) {
                    field(vm, "client", requireNotNull(vm.profileSwitchClientFactoryForTest).invoke(auth))
                    vm.switchProfile("coder")
                }
                queue.queued.await()
                val history = withContext(Dispatchers.Main.immediate) {
                    assertEquals(coderScope, vm.client?.scope)
                    vm.refreshSessions(allProfiles = false)
                }
                history.join()
                assertNotNull("History persisted for coder before the held profile switch", app.cache.read(coderScope, "conversation-index"))
                assertEquals("History left the previous profile's index intact", defaultIndex, app.cache.read(defaultScope, "conversation-index"))
                assertEquals("History did not save the provisional profile", auth.profile, app.auth.read(auth.origin).profile)
                queue.releaseIfHeld()!!
                switching.join()
                assertEquals("The profile switch left the previous profile's index intact", defaultIndex, app.cache.read(defaultScope, "conversation-index"))
                val stored = app.auth.read(auth.origin)
                assertEquals("coder", stored.profile)
                assertEquals(auth.bearer!!.copy(profile = "coder"), stored.bearer)
                assertEquals("coder", vm.ui.value.profile)
                assertEquals(stored, vm.client?.auth)
                assertFalse(vm.ui.value.notice.contains("Sign-in changed"))
            } finally {
                withContext(NonCancellable) { app.cache.delete(coderScope, "conversation-index") }
            }
        } }
    }

    @Test fun delayedHistorySnapshotKeepsTheNewlySelectedProfile() = runBlocking {
        withTimeout(20_000) { withNativeModel { vm, auth, _ ->
            val queue = HoldOneWrite()
            app.auth.ioDispatcher = queue
            val history = withContext(Dispatchers.Main.immediate) {
                field(vm, "client", requireNotNull(vm.profileSwitchClientFactoryForTest).invoke(auth))
                vm.refreshSessions(allProfiles = false)
            }
            queue.queued.await()
            withContext(Dispatchers.Main.immediate) { vm.switchProfile("coder") }.join()
            assertEquals("coder", app.auth.read(auth.origin).profile)
            queue.releaseIfHeld()!!
            history.join()
            assertEquals("coder", app.auth.read(auth.origin).profile)
            assertEquals("coder", app.auth.read(auth.origin).bearer?.profile)
            assertEquals("coder", vm.client?.auth?.profile)
        } }
    }

    @Test fun delayedHistoryCannotReplaceCookiesRetainedByProfileBootstrapOrReconnect() = runBlocking {
        withTimeout(20_000) { withNativeModel(initial = ::cookieContext, foreground = true) { vm, auth, _ ->
            val queue = HoldOneWrite()
            app.auth.ioDispatcher = queue
            val factory = requireNotNull(vm.profileSwitchClientFactoryForTest)
            val active = factory(auth)
            val history = withContext(Dispatchers.Main.immediate) {
                field(vm, "client", active)
                vm.refreshSessions(allProfiles = false)
            }
            queue.queued.await()
            val rotated = requireNotNull(Cookie.parse(auth.origin.toHttpUrl(), "__Host-hermes_session_rt=rotated-cookie; Path=/; Secure; HttpOnly"))
            // Deliver native response cookies through the real jar before the detached profile bootstrap.
            active.http.cookieJar.saveFromResponse(auth.origin.toHttpUrl().resolve("/api/auth/me")!!, listOf(rotated))
            val version = app.auth.authorityEpoch.readVersion()
            withContext(Dispatchers.Main.immediate) { vm.switchProfile("coder") }.join()
            assertEquals("coder", vm.ui.value.profile)
            assertEquals(listOf(rotated.toString()), app.auth.read(auth.origin).cookies)
            queue.releaseIfHeld()!!
            history.join()
            assertEquals(listOf(rotated.toString()), app.auth.read(auth.origin).cookies)
            assertEquals("coder", app.auth.read(auth.origin).profile)
            assertEquals(version, app.auth.authorityEpoch.readVersion())
            val reconnectCookies = AtomicReference<List<String>>()
            vm.profileSwitchClientFactoryForTest = { current -> reconnectCookies.set(current.cookies); factory(current) }
            withContext(Dispatchers.Main.immediate) { vm.connect(auth.origin) }.join()
            assertEquals(listOf(rotated.toString()), reconnectCookies.get())
            assertEquals(listOf(rotated), vm.client!!.http.cookieJar.loadForRequest(auth.origin.toHttpUrl()))
            assertEquals(listOf(rotated.toString()), app.auth.read(auth.origin).cookies)
            assertTrue(vm.ui.value.authenticated)
        } }
    }

    @Test fun detachedBackgroundProfileResponseRetainsRotatedCookiesWithoutSelectingItsProfile() = runBlocking {
        withTimeout(15_000) { withModel(initial = { cookieContext(it).copy(cookies = listOf("__Host-hermes_session_rt=fixture-cookie; Path=/; Secure; HttpOnly")) }) { _, auth ->
            lateinit var detached: BeaconClient
            val rotated = requireNotNull(Cookie.parse(auth.origin.toHttpUrl(), "__Host-hermes_session_rt=detached-rotation; Path=/; Secure; HttpOnly"))
            val source = BeaconClient(auth, app.auth, persistContext = false, configureHttp = { builder ->
                builder.addInterceptor { chain ->
                    detached.http.cookieJar.saveFromResponse(chain.request().url, listOf(rotated))
                    response(chain.request(), 200, """{"ok":true}""")
                }
            })
            detached = source.detached()
            try {
                val version = app.auth.authorityEpoch.readVersion()
                assertNotNull(app.auth.persistWithAdmissionIfUnchanged(auth.copy(profile = "b"), version, snapshot = true, selectProfileIf = { true }))
                detached.nativeGetForProfile("/api/plugins/beacon/mobile/notifications/events", auth.profile, listOf(auth.profile))
                assertEquals(listOf(rotated.toString()), detached.auth.cookies)
                assertEquals(listOf(rotated.toString()), app.auth.read(auth.origin).cookies)
                assertEquals("b", app.auth.read(auth.origin).profile)
                assertEquals(version, app.auth.authorityEpoch.readVersion())
                assertFalse(app.auth.replaceCookies(auth, auth.cookies, version))
                assertEquals(listOf(rotated.toString()), app.auth.read(auth.origin).cookies)
                assertEquals(auth, source.auth)
            } finally { detached.closeNative(); source.closeNative() }
        } }
    }

    @Test fun downloadAndWorkspaceUploadRetainRotationsAndUseThemOnTheNextRequest() = runBlocking {
        withTimeout(30_000) {
            for (upload in listOf(false, true)) for (status in listOf(200, 503)) withModel(initial = ::cookieContext) { _, auth ->
                val file = java.io.File.createTempFile("cookie-transfer", ".txt", app.cacheDir).apply { writeText("fixture") }
                val path = if (upload) "/api/files/upload-stream" else "/api/fs/download"
                val rotated = requireNotNull(Cookie.parse(auth.origin.toHttpUrl(), "__Host-hermes_session_rt=transfer-rotation; Path=/; Secure; HttpOnly"))
                val sent = mutableListOf<List<Cookie>>()
                lateinit var detached: BeaconClient
                val source = BeaconClient(auth, app.auth, persistContext = false, configureHttp = { builder ->
                    builder.addInterceptor { chain ->
                        val request = chain.request()
                        // Synthetic transport exercises the same jar callbacks as OkHttp's network bridge.
                        sent += detached.http.cookieJar.loadForRequest(request.url)
                        val transfer = request.url.encodedPath == path
                        if (transfer) detached.http.cookieJar.saveFromResponse(request.url, listOf(rotated))
                        response(request, if (transfer) status else 200, """{"ok":true}""")
                    }
                })
                detached = source.detached()
                try {
                    val version = app.auth.authorityEpoch.readVersion()
                    val result = runCatching {
                        if (upload) detached.upload("/api/workspace/upload", file, "fixture.txt", "text/plain", "fixture-session", directory = "/fixture")
                        else detached.copyTo("/api/fs/download", java.io.ByteArrayOutputStream())
                    }
                    if (status == 200) result.getOrThrow() else assertEquals(status, (result.exceptionOrNull() as ApiFailure).status)
                    assertEquals(auth.copy(cookies = listOf(rotated.toString())), app.auth.read(auth.origin))
                    assertEquals(listOf(rotated.toString()), detached.auth.cookies)
                    detached.nativeRequest("/api/files")
                    assertEquals(listOf("fixture-cookie", "transfer-rotation"), sent.map { it.single().value })
                    assertEquals(version, app.auth.authorityEpoch.readVersion())
                    assertFalse(app.auth.replaceCookies(auth, auth.cookies, version))
                } finally { detached.closeNative(); source.closeNative(); file.delete() }
            }
        }
    }

    @Test fun optionalProbeRetainsOnlyNativeSessionCookiesWithoutChangingVerifiedIdentity() = runBlocking {
        withTimeout(30_000) {
            for ((status, owner) in listOf(200 to "alice", 200 to "another-owner", 503 to "alice")) withModel(initial = ::cookieContext) { _, auth ->
                val rotated = requireNotNull(Cookie.parse(auth.origin.toHttpUrl(), "__Host-hermes_session_rt=probe-rotation; Path=/; Secure; HttpOnly"))
                val sent = mutableListOf<List<Cookie>>()
                lateinit var executing: BeaconClient
                val source = BeaconClient(auth, app.auth, persistContext = false, configureHttp = { builder ->
                    builder.addInterceptor { chain ->
                        val request = chain.request()
                        sent += executing.http.cookieJar.loadForRequest(request.url)
                        val probe = request.url.encodedPath == "/api/plugins/beacon/mobile/bootstrap"
                        if (probe) executing.http.cookieJar.saveFromResponse(request.url, listOf(rotated,
                            requireNotNull(Cookie.parse(request.url, "preferences=plugin; Path=/; Secure"))))
                        response(request, if (probe) status else 200, if (probe)
                            """{"contract_version":2,"backend":"hermes-dashboard","owner_id":"$owner","profile":"${auth.profile}"}""" else """{"ok":true}""")
                    }
                })
                val probe = source.detached()
                executing = probe
                try {
                    val projection = probe.probeOptionalFeatures()
                    assertEquals(status == 200 && owner == auth.owner, projection.getString("plugin") == "available")
                    assertEquals(auth.copy(cookies = listOf(rotated.toString())), probe.auth)
                    assertEquals(auth.copy(cookies = listOf(rotated.toString())), app.auth.read(auth.origin))
                    executing = source
                    source.nativeRequest("/api/files")
                    assertEquals(listOf("fixture-cookie", "probe-rotation"), sent.map { it.single().value })
                    assertEquals(auth.copy(cookies = listOf(rotated.toString())), source.auth)
                } finally { probe.closeNative(); source.closeNative() }
            }
        }
    }

    @Test fun detachedCookieRotationReachesTheSourceAndLaterCopiesBeforeTheirNextRequest() = runBlocking {
        withTimeout(15_000) { withModel(initial = ::cookieContext) { _, auth ->
            val sent = mutableListOf<List<Cookie>>()
            // Max-Age response expiry can have milliseconds that the persisted cookie text loses.
            var rotation: Cookie? = Cookie.Builder().name("__Host-hermes_session_rt").value("first-rotation")
                .hostOnlyDomain(auth.origin.toHttpUrl().host).path("/").secure().httpOnly().expiresAt(4_000_000_000_123L).build()
            lateinit var executing: BeaconClient
            val source = BeaconClient(auth, app.auth, persistContext = false, configureHttp = { builder ->
                builder.addInterceptor { chain ->
                    val request = chain.request()
                    sent += executing.http.cookieJar.loadForRequest(request.url)
                    rotation?.let { executing.http.cookieJar.saveFromResponse(request.url, listOf(it)); rotation = null }
                    response(request, 200, """{"ok":true}""")
                }
            })
            val first = source.detached()
            var later: BeaconClient? = null
            try {
                executing = first
                first.nativeRequest("/api/files")
                assertEquals("first-rotation", Cookie.parse(auth.origin.toHttpUrl(), app.auth.read(auth.origin).cookies.single())!!.value)
                // Construct while the source still has its old snapshot; both must adopt before sending.
                val copy = source.detached().also { later = it }
                executing = source
                source.nativeRequest("/api/files")
                executing = copy
                copy.nativeRequest("/api/files")
                assertEquals(listOf("fixture-cookie", "first-rotation", "first-rotation"), sent.map { it.single().value })
                // Adopting also advances the exact CAS baseline for the next rotation.
                rotation = requireNotNull(Cookie.parse(auth.origin.toHttpUrl(), "__Host-hermes_session_rt=second-rotation; Path=/; Secure; HttpOnly"))
                executing = source
                source.nativeRequest("/api/files")
                executing = first
                first.nativeRequest("/api/files")
                assertEquals(listOf("fixture-cookie", "first-rotation", "first-rotation", "first-rotation", "second-rotation"), sent.map { it.single().value })
                assertEquals(source.auth.cookies, app.auth.read(auth.origin).cookies)
                assertEquals(source.auth.cookies, first.auth.cookies)
                val pending = requireNotNull(Cookie.parse(auth.origin.toHttpUrl(), "__Host-hermes_session_rt=pending-response; Path=/; Secure; HttpOnly"))
                copy.http.cookieJar.saveFromResponse(auth.origin.toHttpUrl(), listOf(pending))
                // 8a344aec (rejectedCookieRotationCannotBecomeTheNextRequestCredential): a rotation the store rejects, because the copy's baseline moved on, is
                // dropped for the store's latest and never sent as the next credential.
                assertEquals(source.auth.cookies, copy.http.cookieJar.loadForRequest(auth.origin.toHttpUrl()).map { it.toString() })
                assertEquals(source.auth.cookies, app.auth.read(auth.origin).cookies)
            } finally { later?.closeNative(); first.closeNative(); source.closeNative() }
        } }
    }

    @Test fun aLateBearerResponseCannotOverrideADifferentCookieBaseline() = runBlocking {
        for (change in listOf("replacement jar", "newer rotation", "different account")) withTimeout(15_000) { withStore { store ->
            coroutineScope {
                fun cookie(value: String) = "__Host-hermes_session_rt=$value; Path=/; Secure; HttpOnly"
                val original = context(old).copy(cookies = listOf(cookie("original-cookie")))
                val latest = if (change == "different account") context(old.copy(owner = "other"))
                    else original
                val retained = listOf(cookie("current-cookie"))
                store.write(original)
                val entered = CompletableDeferred<Unit>()
                val release = CountDownLatch(1)
                lateinit var source: BeaconClient
                source = BeaconClient(store.read(old.origin), store, persistContext = false) { builder ->
                    builder.addInterceptor { chain ->
                        val request = chain.request()
                        entered.complete(Unit)
                        check(release.await(8, TimeUnit.SECONDS))
                        val late = requireNotNull(Cookie.parse(request.url, cookie("late-cookie")))
                        source.http.cookieJar.saveFromResponse(request.url, listOf(late))
                        response(request, 200, """{"ok":true}""")
                    }
                }
                try {
                    val read = async { runCatching { source.nativeRequest("/api/files") } }
                    entered.await()
                    if (change == "newer rotation") {
                        store.write(latest)
                        assertTrue(store.replaceCookies(store.read(old.origin), retained, store.authorityEpoch.readVersion()))
                    } else store.write(latest.copy(cookies = retained))
                    val saved = store.read(old.origin)
                    release.countDown()
                    val answer = read.await()
                    if (change == "different account") assertTrue(answer.exceptionOrNull() is CachedIdentityMismatch)
                    else assertTrue(answer.getOrThrow().getBoolean("ok"))
                    assertEquals(change, saved, store.read(old.origin))
                    assertSame(saved.signInAdmission, store.read(old.origin).signInAdmission)
                } finally { release.countDown(); source.closeNative() }
            }
        } }
    }

    @Test fun capturedCookieViewsCannotAdoptLogoutOrFreshAccountAdmissions() = runBlocking {
        withTimeout(30_000) {
            for (replacement in listOf<(AuthContext) -> AuthContext?>(
                { null }, { it }, { it.copy(nativeProvider = "oidc") }, { it.copy(owner = "bob") },
            )) withModel(initial = ::cookieContext) { _, auth ->
                val source = BeaconClient(auth, app.auth, persistContext = false)
                val first = source.detached()
                var later: BeaconClient? = null
                var cleanup: BeaconClient? = null
                try {
                    app.auth.remove(auth.origin)
                    val newer = replacement(auth)?.copy(cookies = listOf("__Host-hermes_session_rt=fresh-admission; Path=/; Secure; HttpOnly"))
                    if (newer != null) app.auth.persist(newer)
                    val copy = source.detached().also { later = it }
                    val logout = source.detachedForLogout().also { cleanup = it }
                    // 8a344aec (BeaconClient.retainCookieRotationLocked): a view bound to the store whose account was logged out or replaced no longer
                    // sends its credential at all; it clears its jar and refuses, and nothing it holds can reach the store.
                    for (captured in listOf(source, first, copy)) {
                        assertTrue(runCatching { captured.http.cookieJar.loadForRequest(auth.origin.toHttpUrl()) }.exceptionOrNull() is CachedIdentityMismatch)
                        assertTrue(runCatching { captured.retainCookieRotation() }.exceptionOrNull() is CachedIdentityMismatch)
                        assertTrue(captured.jar.snapshot().isEmpty())
                        assertEquals(newer ?: AuthContext(auth.origin, emptyList()), app.auth.read(auth.origin))
                    }
                    // Cleanup owns its captured credential to sign the old session out. It holds no store, so it can send it and never writes one.
                    assertEquals("fixture-cookie", logout.http.cookieJar.loadForRequest(auth.origin.toHttpUrl()).single().value)
                    logout.retainCookieRotation()
                    assertEquals(newer ?: AuthContext(auth.origin, emptyList()), app.auth.read(auth.origin))
                } finally { cleanup?.closeNative(); later?.closeNative(); first.closeNative(); source.closeNative() }
            }
        }
    }

    @Test fun detachedCookieRotationCannotPersistAcrossLogoutFreshAdmissionOrLogoutCleanup() = runBlocking {
        withTimeout(30_000) {
            for (replacement in listOf<(AuthContext) -> AuthContext?>(
                { null }, { it }, { it.copy(nativeProvider = "oidc") }, { it.copy(owner = "bob") },
                { it.copy(cookies = it.cookies.map { raw -> raw.replace("fixture-cookie", "late-rotation") }) },
            )) withModel(initial = ::cookieContext) { _, auth ->
                val arrived = CompletableDeferred<Unit>()
                val release = CountDownLatch(1)
                val firstResponse = AtomicBoolean(true)
                lateinit var detached: BeaconClient
                val source = BeaconClient(auth, app.auth, persistContext = false, configureHttp = { builder ->
                    builder.addInterceptor { chain ->
                        arrived.complete(Unit)
                        check(release.await(5, TimeUnit.SECONDS))
                        val value = if (firstResponse.compareAndSet(true, false)) "late-rotation" else "later-rotation"
                        detached.http.cookieJar.saveFromResponse(chain.request().url, listOf(requireNotNull(Cookie.parse(chain.request().url,
                            "__Host-hermes_session_rt=$value; Path=/; Secure; HttpOnly"))))
                        response(chain.request(), 200, """{"ok":true}""")
                    }
                })
                detached = source.detached()
                try {
                    val work = async(Dispatchers.IO) { runCatching { detached.nativeRequest("/api/files") } }
                    arrived.await()
                    app.auth.remove(auth.origin)
                    val newer = replacement(auth)
                    if (newer != null) app.auth.persist(newer)
                    release.countDown()
                    // 8a344aec: the late response's rotation is refused, not retained: the call fails with CachedIdentityMismatch and writes nothing.
                    assertTrue(work.await().exceptionOrNull() is CachedIdentityMismatch)
                    assertEquals(newer ?: AuthContext(auth.origin, emptyList()), app.auth.read(auth.origin))
                    // Even a later request from this captured view cannot adopt the replacement's epoch: it stays refused.
                    assertTrue(runCatching { detached.nativeRequest("/api/files") }.exceptionOrNull() is CachedIdentityMismatch)
                    assertEquals(newer ?: AuthContext(auth.origin, emptyList()), app.auth.read(auth.origin))
                    detached.closeNative()
                    detached = source.detachedForLogout()
                    detached.nativeRequest("/api/files")
                    assertEquals(newer ?: AuthContext(auth.origin, emptyList()), app.auth.read(auth.origin))
                } finally { release.countDown(); detached.closeNative(); source.closeNative() }
            }
        }
    }

    @Test fun anOldDefaultPersistingBootstrapCannotReviveLogout() = runBlocking {
        withTimeout(15_000) { withModel(initial = ::cookieContext) { _, auth ->
            val source = BeaconClient(auth, app.auth, configureHttp = { builder ->
                builder.addInterceptor { chain ->
                    val body = when (chain.request().url.encodedPath) {
                        "/api/auth/me" -> """{"user_id":"alice","provider":"basic"}"""
                        "/api/profiles" -> """{"profiles":[{"name":"a"}]}"""
                        else -> error("Unexpected native bootstrap request")
                    }
                    response(chain.request(), 200, body)
                }
            })
            try {
                app.auth.remove(auth.origin)
                // 8a344aec: a bootstrap that finishes after the logout is refused (CachedIdentityMismatch) before it can persist anything.
                assertTrue(runCatching { source.bootstrap() }.exceptionOrNull() is CachedIdentityMismatch)
                assertEquals(AuthContext(auth.origin, emptyList()), app.auth.read(auth.origin))
            } finally { source.closeNative() }
        } }
    }

    @Test fun aSupersededQueuedProfileSwitchCannotReplaceTheCurrentSelection() = runBlocking {
        withTimeout(20_000) { withNativeModel { vm, auth, _ ->
            val queue = HoldOneWrite()
            app.auth.ioDispatcher = queue
            val first = withContext(Dispatchers.Main.immediate) {
                field(vm, "client", requireNotNull(vm.profileSwitchClientFactoryForTest).invoke(auth))
                vm.switchProfile("coder")
            }
            queue.queued.await()
            withContext(Dispatchers.Main.immediate) { vm.switchProfile("default") }.join()
            queue.releaseIfHeld()!!
            first.join()
            assertEquals("default", app.auth.read(auth.origin).profile)
            assertEquals("default", app.auth.read(auth.origin).bearer?.profile)
            assertEquals("default", vm.client?.auth?.profile)
            assertEquals("default", vm.ui.value.profile)
        } }
    }

    @Test fun cookieOnlyNewChatSelectsItsCreatedConversationAfterAHistorySnapshot() = runBlocking {
        withTimeout(20_000) { withNativeModel(initial = ::cookieContext) { vm, auth, fixture ->
            val queue = HoldOneWrite()
            app.auth.ioDispatcher = queue
            val active = requireNotNull(vm.profileSwitchClientFactoryForTest).invoke(auth)
            val opening = withContext(Dispatchers.Main.immediate) {
                field(vm, "client", active)
                vm.newChat()
            }
            queue.queued.await()
            // A harmless cookie change makes the two real snapshots differ without changing native credentials.
            active.jar.saveFromResponse(auth.origin.toHttpUrl(), listOf(Cookie.Builder().name("fixture_preferences")
                .value("history").hostOnlyDomain(auth.origin.toHttpUrl().host).path("/").secure().build()))
            withContext(Dispatchers.Main.immediate) { vm.refreshSessions(allProfiles = false) }.join()
            assertNotNull("History persisted while new-chat persistence was held", app.cache.read(auth.scope(), "conversation-index"))
            assertNotEquals(auth.cookies, app.auth.read(auth.origin).cookies)
            queue.releaseIfHeld()!!
            opening.join()
            withTimeout(5_000) { vm.chat.first { it.sessionId.startsWith("new-") } }
            val selected = vm.chat.value.sessionId
            assertTrue(fixture.sessions.containsKey(selected))
            assertEquals(1, fixture.requests.count { it.optString("method") == "session.create" })
            assertNotEquals("draft-chat", selected)
            assertEquals(auth.owner, app.auth.read(auth.origin).owner)
            assertNull(app.auth.read(auth.origin).bearer)
            assertTrue(vm.ui.value.authenticated)
            assertFalse(vm.ui.value.notice.contains("Reconnect to continue"))
        } }
    }

    @Test fun logoutPushCommitFailureStillRemovesAuthAndTearsDownLocalState() = runBlocking {
        withTimeout(20_000) { withModel { vm, auth ->
            val push = app.push
            val prefsField = push.javaClass.getDeclaredField("privatePrefs").apply { isAccessible = true }
            val previous = prefsField.get(push) as SharedPreferences
            val failed = AtomicBoolean()
            val failing = object : SharedPreferences by previous {
                override fun edit(): SharedPreferences.Editor {
                    val edit = previous.edit()
                    return object : SharedPreferences.Editor by edit {
                        override fun commit(): Boolean {
                            return if (failed.compareAndSet(false, true)) false else edit.commit()
                        }
                    }
                }
            }
            val keep = app.getSharedPreferences(dev.hermes.android.push.KeepConnectedService.PREFS, Context.MODE_PRIVATE)
            val oldOrigin = keep.getString(dev.hermes.android.push.KeepConnectedService.KEY_ORIGIN, null)
            val oldOwner = keep.getString(dev.hermes.android.push.KeepConnectedService.KEY_OWNER, null)
            val oldProvider = keep.getString(dev.hermes.android.push.KeepConnectedService.KEY_NATIVE_PROVIDER, null)
            val oldStatus = keep.getString(dev.hermes.android.push.KeepConnectedService.KEY_STATUS, null)
            val source = "logout-${UUID.randomUUID()}"
            val stream = Job()
            val watch = Job()
            val selection = Job()
            try {
                assertFalse(dev.hermes.android.push.KeepConnectedService.isEnabled(app))
                assertTrue(push.bindKeepConnectedSource(auth.scope(), source))
                // 8a344aec: a sign-out marks Keep connected signed out only for the account it was enabled for (origin, owner and provider), so seed all three.
                check(keep.edit().putString(dev.hermes.android.push.KeepConnectedService.KEY_ORIGIN, auth.origin)
                    .putString(dev.hermes.android.push.KeepConnectedService.KEY_OWNER, auth.owner)
                    .putString(dev.hermes.android.push.KeepConnectedService.KEY_NATIVE_PROVIDER, auth.nativeProvider)
                    .putString(dev.hermes.android.push.KeepConnectedService.KEY_STATUS, dev.hermes.android.push.KeepConnectedService.STATUS_CONNECTED).commit())
                withContext(Dispatchers.Main.immediate) {
                    field(vm, "streams", mutableMapOf("fixture" to stream))
                    field(vm, "sessionWatch", watch)
                    field(vm, "selectionJob", selection)
                    vm.openForm(dev.hermes.android.ui.ActionForm("Synthetic private editor", "/api/fs/write-text", emptyList()))
                    prefsField.set(push, failing)
                    vm.logout()
                }.join()
                assertTrue("The real local push commit failed", failed.get())
                assertEquals(AuthContext(auth.origin, emptyList()), app.auth.read(auth.origin))
                assertEquals(dev.hermes.android.push.KeepConnectedService.STATUS_SIGNED_OUT, dev.hermes.android.push.KeepConnectedService.status(app))
                assertTrue(stream.isCancelled && watch.isCancelled && selection.isCancelled)
                assertNull(vm.client)
                assertFalse(vm.ui.value.authenticated)
                assertFalse(vm.ui.value.connected)
                assertTrue(vm.ui.value.setupWizard)
                assertEquals("", vm.ui.value.owner)
                assertEquals("", vm.chat.value.sessionId)
                assertEquals("", vm.composer.value.text)
                assertNull(vm.form.value)
                assertEquals("Signed out. Notifications may still arrive for a while.", vm.ui.value.notice)
                assertEquals("Private unsent draft", Draft.decode(requireNotNull(app.cache.read(auth.scope().session("draft-chat"), "draft"))).text)
            } finally {
                prefsField.set(push, previous)
                stream.cancel(); watch.cancel(); selection.cancel()
                check(previous.edit().remove("source:" + source.digest()).remove("active:" + auth.scope().key).commit())
                check(keep.edit().apply {
                    if (oldOrigin == null) remove(dev.hermes.android.push.KeepConnectedService.KEY_ORIGIN) else putString(dev.hermes.android.push.KeepConnectedService.KEY_ORIGIN, oldOrigin)
                    if (oldOwner == null) remove(dev.hermes.android.push.KeepConnectedService.KEY_OWNER) else putString(dev.hermes.android.push.KeepConnectedService.KEY_OWNER, oldOwner)
                    if (oldProvider == null) remove(dev.hermes.android.push.KeepConnectedService.KEY_NATIVE_PROVIDER) else putString(dev.hermes.android.push.KeepConnectedService.KEY_NATIVE_PROVIDER, oldProvider)
                    if (oldStatus == null) remove(dev.hermes.android.push.KeepConnectedService.KEY_STATUS) else putString(dev.hermes.android.push.KeepConnectedService.KEY_STATUS, oldStatus)
                }.commit())
            }
        } }
    }

    private suspend fun savedFlowKeepsRefresh(flow: String, backward: Boolean) = withNativeModel(
        failAfterRefresh = flow == "recovery",
        foreground = flow != "notification",
    ) { vm, auth, fixture ->
        val queue = HoldOneWrite()
        val source = "lifetime-${UUID.randomUUID()}"
        val event = "lifetime-event"
        val previousFactory = dev.hermes.android.push.KeepConnectedService.clientFactoryForTest
        try {
            if (flow == "notification") {
                assertTrue(app.push.bindKeepConnectedSource(auth.scope(), source))
                fixture.incomingNotification = json("event_id" to event, "profile" to auth.profile, "source_ref" to source, "kind" to "task_result")
                dev.hermes.android.push.KeepConnectedService.clientFactoryForTest = { current, _ -> requireNotNull(vm.profileSwitchClientFactoryForTest).invoke(current) }
            }
            app.auth.ioDispatcher = queue
            val work = withContext(Dispatchers.Main.immediate) {
                if (flow == "notification") vm.handlePush(source, event) else vm.connect(auth.origin)
            }
            queue.queued.await() // Holds the actual reconnect, recovery-catch or notification disk write.
            val captured = requireNotNull(app.auth.read(auth.origin).bearer)
            if (flow == "recovery") {
                assertEquals(listOf(auth.bearer!!.refreshToken), fixture.refreshTokensUsed.toList())
                assertNotEquals(auth.bearer, captured)
            }
            val version = app.auth.authorityEpoch.readVersion()
            val rotated = captured.copy(accessToken = "winning-access", refreshToken = "winning-refresh", issuedAt = captured.issuedAt - if (backward) 1 else 0)
            assertTrue(app.auth.replaceBearer(captured, rotated, app.auth.read(auth.origin).signInAdmission))
            assertEquals(version, app.auth.authorityEpoch.readVersion())
            queue.releaseIfHeld()!!
            work.join()
            assertEquals(rotated, app.auth.read(auth.origin).bearer)
            if (flow == "recovery") assertEquals(APP_CONNECTION_ERROR, vm.ui.value.error)
            else {
                assertTrue(vm.ui.value.authenticated)
                assertEquals(auth.nativeProvider, vm.client?.auth?.nativeProvider)
                if (flow == "notification") {
                    assertEquals("Tasks", vm.ui.value.tab)
                    assertEquals(rotated, vm.client?.auth?.bearer)
                }
            }
        } finally {
            dev.hermes.android.push.KeepConnectedService.clientFactoryForTest = previousFactory
            check(app.getSharedPreferences("push-binding", Context.MODE_PRIVATE).edit().remove("source:" + source.digest()).commit())
        }
    }

    @Test fun savedReconnectKeepsExactRefreshWhenIssueSecondsTie() = runBlocking { withTimeout(20_000) { savedFlowKeepsRefresh("reconnect", false) } }
    @Test fun savedReconnectKeepsExactRefreshWhenClockMovesBack() = runBlocking { withTimeout(20_000) { savedFlowKeepsRefresh("reconnect", true) } }
    @Test fun savedReconnectRecoveryKeepsExactRefreshWhenIssueSecondsTie() = runBlocking { withTimeout(20_000) { savedFlowKeepsRefresh("recovery", false) } }
    @Test fun savedReconnectRecoveryKeepsExactRefreshWhenClockMovesBack() = runBlocking { withTimeout(20_000) { savedFlowKeepsRefresh("recovery", true) } }
    @Test fun notificationOpeningKeepsExactRefreshWhenIssueSecondsTie() = runBlocking { withTimeout(20_000) { savedFlowKeepsRefresh("notification", false) } }
    @Test fun notificationOpeningKeepsExactRefreshWhenClockMovesBack() = runBlocking { withTimeout(20_000) { savedFlowKeepsRefresh("notification", true) } }

    private fun freshCandidateRefresh(rejected: Boolean, change: String) = runBlocking {
        withTimeout(20_000) {
            withStore { store ->
                val retained = old.copy(issuedAt = 200)
                store.write(context(retained))
                val original = store.read(old.origin)
                val originalVersion = store.authorityEpoch.readVersion()
                val incoming = retained.copy(accessToken = "candidate-access", refreshToken = "candidate-refresh", issuedAt = 100)
                val entered = CompletableDeferred<Unit>()
                val release = CountDownLatch(1)
                val candidate = BeaconClient(context(incoming), store, persistContext = false) { builder ->
                    builder.addInterceptor { chain ->
                        val request = chain.request()
                        val token = request.header("Authorization")?.removePrefix("Bearer ")
                        when (request.url.encodedPath) {
                            "/api/auth/me" -> if (token == retained.accessToken)
                                response(request, 200, """{"user_id":"alice","provider":"basic"}""")
                            else response(request, 401, """{"detail":"Unauthorized"}""")
                            "/api/profiles" -> if (token == "rotated")
                                response(request, 200, """{"profiles":[{"name":"a"}]}""")
                            else response(request, 401, """{"detail":"Unauthorized"}""")
                            "/auth/native/refresh" -> {
                                assertTrue(request.body != null)
                                entered.complete(Unit)
                                check(release.await(8, TimeUnit.SECONDS))
                                if (rejected) response(request, 401, """{"error":"session_expired"}""")
                                else response(request, 200, """{"access_token":"rotated","refresh_token":"rotated-refresh","token_type":"Bearer","provider":"basic","user_id":"alice"}""")
                            }
                            else -> error("Unexpected fixture route " + request.url.encodedPath)
                        }
                    }
                }
                // The sign-in check takes the saved token; the profile list asked after it is what Hermes refuses.
                val bootstrap = async { runCatching { candidate.bootstrap(catalog = listOf("a")); candidate.nativeProfileCatalog() } }
                try {
                    // A sign-in that ends before its refresh says why, instead of waiting out the case.
                    kotlinx.coroutines.selects.select<Unit> {
                        entered.onAwait { }
                        bootstrap.onAwait { throw AssertionError("The sign-in ended before its refresh", it.exceptionOrNull()) }
                    }
                    when (change) {
                        "same bearer" -> {
                            val replacement = incoming.copy(accessToken = "new-admission", refreshToken = "new-admission-refresh")
                            assertNotNull(store.persistWithAdmissionIfUnchanged(context(replacement), store.authorityEpoch.readVersion()))
                            assertEquals("The older issue time preserves the exact saved bearer", retained, store.read(old.origin).bearer)
                            assertNotSame(original.signInAdmission, store.read(old.origin).signInAdmission)
                        }
                        "new bearer" -> store.write(context(incoming.copy(issuedAt = 300)))
                        "sign out" -> store.clear(old.origin)
                    }
                    val beforeReply = store.read(old.origin)
                    release.countDown()
                    val result = bootstrap.await()
                    if (change == "unchanged") {
                        assertTrue(result.toString(), result.isSuccess)
                        assertSame(original.signInAdmission, store.read(old.origin).signInAdmission)
                        assertEquals("rotated", store.read(old.origin).bearer?.accessToken)
                    } else {
                        assertEquals("The late refresh leaves the retained credential intact", beforeReply.bearer, store.read(old.origin).bearer)
                        assertSame(beforeReply.signInAdmission, store.read(old.origin).signInAdmission)
                        val installed = if (result.isSuccess) retainedAuthForInstall(candidate.auth, savedReconnect = false,
                            candidate.capturedSignInAdmission(),
                            persist = { store.persistWithAdmissionIfUnchanged(candidate.auth, originalVersion, snapshot = false, selectProfileIf = null) },
                            read = { store.read(old.origin) }) else null
                        assertNull("An obsolete fresh attempt cannot install a client", installed)
                    }
                    assertNull("Adoption for retry cannot admit a fresh candidate", candidate.capturedSignInAdmission())
                } finally {
                    release.countDown()
                    candidate.closeNative()
                }
            }
        }
    }

    @Test fun freshCandidateRotationCannotCrossAnIdenticalReplacementBearer() = freshCandidateRefresh(false, "same bearer")
    @Test fun freshCandidateRetirementCannotCrossAnIdenticalReplacementBearer() = freshCandidateRefresh(true, "same bearer")
    @Test fun freshCandidateRefreshCannotCrossSignOut() = freshCandidateRefresh(false, "sign out")
    @Test fun freshCandidateRefreshCannotOverwriteADifferentReplacementBearer() = freshCandidateRefresh(false, "new bearer")
    @Test fun freshCandidateCanRotateWithinTheAdoptedAdmission() = freshCandidateRefresh(false, "unchanged")

    @Test fun freshSameSecondSignInInstallsItsIncomingCredentials() = runBlocking {
        withTimeout(20_000) { withNativeModel { vm, auth, _ ->
            val signedIn = auth.copy(bearer = auth.bearer!!.copy(accessToken = "fresh-login", refreshToken = "fresh-login-refresh"))
            withContext(Dispatchers.Main.immediate) { vm.connectAsTestAccount(signedIn) }.join()
            assertEquals(signedIn.bearer, app.auth.read(auth.origin).bearer)
            assertTrue(vm.ui.value.authenticated)
        } }
    }

    /** Row 107: one person's sign-in lapses, the app is closed, and someone else signs in. Nothing in the app remembers the first one then. */
    @Test fun aSignInAfterALapseAndARestartStartsWithoutTheFirstPersonsSearches() = runBlocking {
        withTimeout(40_000) { withNativeModel { vm, auth, fixture ->
            suspend fun step(name: String, block: suspend () -> Unit) { withTimeoutOrNull(10_000) { block(); true } ?: throw AssertionError("stood at $name: " +
                vm.ui.value.run { "authenticated=$authenticated connected=$connected loading=$loading restoring=$restoringSession notice=$notice error=$error" } +
                " searches=${vm.recentSearches.value} asked=${fixture.requests.takeLast(10).map { it.optString("method") + " " + it.optString("path") }}") }
            val key = stringPreferencesKey("history_recent_searches")
            withContext(Dispatchers.Main.immediate) { vm.recordRecentSearch("dentist appointment") }
            step("the saved search") { awaitSaved { it[key].orEmpty().contains("dentist appointment") } }
            step("the sign-in's end") { app.auth.remove(auth.origin) }
            val session = LoopbackSessionRecord("next-loopback", auth.origin, "local", verified = true)
            assertNotEquals("another person", session.owner, auth.owner)
            val opening = withContext(Dispatchers.Main.immediate) {
                // The app as it starts again without a saved sign-in: no client and no owner.
                for (name in listOf("client", "sourceScope", "cachedOwnerScope", "cachedOwnerAdmission", "lapsedAccount")) field(vm, name, null)
                flow<AppState>(vm, "_ui").value = AppState(origin = auth.origin, restoringSession = false)
                assertTrue("still saved until the next sign-in", app.preferences.data.first()[key].orEmpty().contains("dentist appointment"))
                vm.connectAsTestAccount(AuthContext(auth.origin, emptyList(), owner = "local", backend = "hermes-dashboard", loopbackSession = session))
            }
            step("the next sign-in") { opening.join() }
            assertTrue("the next person is signed in", vm.ui.value.authenticated)
            assertEquals("SEARCHES_AFTER_LAPSE_AND_RESTART", null, app.preferences.data.first()[key])
            assertEquals(emptyList<String>(), vm.recentSearches.value)
        } }
    }

    @Test fun freshLoopbackAdmissionInstallsOnlyAfterNativeIdentityVerification() = runBlocking {
        withTimeout(20_000) { withNativeModel { vm, auth, _ ->
            val session = LoopbackSessionRecord("fresh-loopback", auth.origin, "local", verified = true)
            withContext(Dispatchers.Main.immediate) { vm.connectAsTestAccount(AuthContext(auth.origin, emptyList(), owner = "local", backend = "hermes-dashboard", loopbackSession = session)) }.join()
            val stored = app.auth.read(auth.origin)
            assertEquals(session.copy(verified = true, persisted = true), stored.loopbackSession)
            assertEquals("loopback", stored.nativeProvider)
            assertNull(stored.bearer)
            assertTrue(vm.ui.value.authenticated)
        } }
    }

    @Test fun aFreshLoopbackWithoutACommitCannotInstallTheSavedSignIn() = runBlocking {
        withTimeout(20_000) {
            withNativeModel(initial = { loopbackContext("fixture-stored", it.origin) }) { vm, auth, _ ->
                val queue = HoldOneWrite()
                app.auth.ioDispatcher = queue
                val otherOrigin = auth.origin.replace("lifetime-", "unrelated-")
                val incoming = loopbackContext("fixture-incoming", auth.origin)
                try {
                    val opening = withContext(Dispatchers.Main.immediate) { vm.connectAsTestAccount(incoming) }
                    queue.queued.await() // The fresh sign-in's own AuthStore write is ready to run.
                    app.auth.write(context(old.copy(origin = otherOrigin)))
                    checkNotNull(queue.releaseIfHeld())
                    opening.join()
                    assertNull("A fresh sign-in that did not commit cannot install a client", vm.client)
                    assertFalse(vm.ui.value.authenticated)
                    assertTrue(vm.ui.value.error.contains("Reconnect"))
                    assertEquals(auth.loopbackSession, app.auth.read(auth.origin).loopbackSession)
                } finally {
                    app.auth.clear(otherOrigin)
                }
            }
        }
    }

    @Test fun savedReconnectSurvivesAnotherOriginsWriteWithItsCapturedAdmission() = runBlocking {
        withTimeout(20_000) {
            withNativeModel(foreground = true) { vm, auth, _ ->
                val queue = HoldOneWrite()
                app.auth.ioDispatcher = queue
                val otherOrigin = auth.origin.replace("lifetime-", "unrelated-")
                try {
                    val opening = withContext(Dispatchers.Main.immediate) { vm.connect(auth.origin) }
                    queue.queued.await() // The saved reconnect's snapshot write is ready to run.
                    app.auth.write(context(old.copy(origin = otherOrigin)))
                    checkNotNull(queue.releaseIfHeld())
                    opening.join()
                    assertNotNull("An unrelated origin cannot end the saved sign-in", vm.client)
                    assertTrue("The installed client permits the saved sign-in's writes", vm.client?.signInPermit()?.invoke {} == true)
                    assertTrue(vm.ui.value.authenticated)
                    assertEquals(auth.bearer, app.auth.read(auth.origin).bearer)
                } finally {
                    app.auth.clear(otherOrigin)
                }
            }
        }
    }

    @Test fun aSavedReconnectCannotBorrowAReplacementLoopbackAdmission() = runBlocking {
        withTimeout(20_000) {
            withNativeModel(foreground = true, initial = { loopbackContext("fixture-stored", it.origin) }) { vm, auth, _ ->
                val queue = HoldOneWrite()
                app.auth.ioDispatcher = queue
                val opening = withContext(Dispatchers.Main.immediate) { vm.connect(auth.origin) }
                queue.queued.await() // The saved reconnect's snapshot write is ready to run.
                app.auth.write(loopbackContext("fixture-replacement", auth.origin))
                checkNotNull(queue.releaseIfHeld())
                opening.join()
                assertNull("A replacement sign-in's admission cannot be borrowed", vm.client)
                assertFalse(vm.ui.value.authenticated)
                assertTrue(vm.ui.value.error.contains("Reconnect"))
                assertEquals("fixture-replacement", app.auth.read(auth.origin).loopbackSession?.token)
            }
        }
    }

    // REVIEW-DELTA11-129 MUST 2: the install is suspended after its admission was proved. A refresh that retires the saved sign-in, or replaces it with
    // a fresh sign-in of the same account, must leave the screen without that client and say so. The seam is the last suspension before the assignment.
    private fun replaceSameAccount(auth: AuthContext, profile: String = auth.profile) {
        app.auth.write(auth.copy(profile = profile, bearer = auth.bearer!!.copy(profile = profile,
            accessToken = "replacement-access", refreshToken = "replacement-refresh", issuedAt = auth.bearer!!.issuedAt + 1)))
    }

    @Test fun aConnectSuspendedBeforeInstallCannotPublishARetiredSignIn() = runBlocking {
        withTimeout(40_000) {
            for (refused in listOf(true, false)) withNativeModel(foreground = true) { vm, auth, _ ->
                // As a refused read does it: on its own thread, while the main thread goes on to the install without a pause. Or gone without a word.
                vm.beforeClientInstallForTest = { if (!refused) app.auth.clear(auth.origin) else kotlin.concurrent.thread {
                    val saved = app.auth.read(auth.origin)
                    app.auth.retireBearerIfUnchanged(saved.bearer!!, saved.signInAdmission)
                }.join() }
                withContext(Dispatchers.Main.immediate) { vm.connect(auth.origin) }.join()
                // What the main thread was sent before this has run.
                withContext(Dispatchers.Main) { }
                assertNull("A retired sign-in is not published", vm.client)
                assertEquals(AuthContext(auth.origin, emptyList()), app.auth.read(auth.origin))
                assertFalse(vm.ui.value.authenticated)
                assertTrue("The bar with Sign in comes, not '${vm.ui.value.error}' (refused=$refused)", vm.ui.value.run { signInLapsed && !setupWizard && !loading })
                assertEquals("His chat stays", "draft-chat", vm.chat.value.sessionId)
                assertEquals("and his words", "Private unsent draft", vm.composer.value.text)
            }
        }
    }

    @Test fun aConnectSuspendedBeforeInstallCannotPublishASameAccountReplacement() = runBlocking {
        withTimeout(20_000) {
            withNativeModel(foreground = true) { vm, auth, _ ->
                vm.beforeClientInstallForTest = { replaceSameAccount(auth) }
                withContext(Dispatchers.Main.immediate) { vm.connect(auth.origin) }.join()
                assertNull("A replacement sign-in is not published", vm.client)
                assertFalse(vm.ui.value.authenticated)
                assertTrue(vm.ui.value.error.contains("Reconnect"))
                assertEquals("replacement-access", app.auth.read(auth.origin).bearer?.accessToken)
            }
        }
    }

    @Test fun aProfileSwitchSuspendedBeforeInstallCannotPublishARetiredSignIn() = runBlocking {
        withTimeout(20_000) {
            withNativeModel { vm, auth, _ ->
                val active = requireNotNull(vm.profileSwitchClientFactoryForTest).invoke(auth)
                field(vm, "client", active)
                vm.beforeClientInstallForTest = { app.auth.clear(auth.origin) }
                withContext(Dispatchers.Main.immediate) { vm.switchProfile("coder") }.join()
                assertSame("A retired sign-in keeps the client the screen had", active, vm.client)
                assertTrue(vm.ui.value.notice.contains("Sign-in changed"))
                assertEquals(AuthContext(auth.origin, emptyList()), app.auth.read(auth.origin))
            }
        }
    }

    @Test fun aProfileSwitchSuspendedBeforeInstallCannotPublishASameAccountReplacement() = runBlocking {
        withTimeout(20_000) {
            withNativeModel { vm, auth, _ ->
                val active = requireNotNull(vm.profileSwitchClientFactoryForTest).invoke(auth)
                field(vm, "client", active)
                vm.beforeClientInstallForTest = { replaceSameAccount(auth, "coder") }
                withContext(Dispatchers.Main.immediate) { vm.switchProfile("coder") }.join()
                assertSame("A replacement sign-in keeps the client the screen had", active, vm.client)
                assertTrue(vm.ui.value.notice.contains("Sign-in changed"))
                assertEquals("replacement-access", app.auth.read(auth.origin).bearer?.accessToken)
                // REVIEW-DELTA13-129 SHOULD 6: the previous chat keeps its selection and its stream after the refusal.
                val kept = auth.scope().session("draft-chat")
                assertEquals(kept, readField(vm, "sourceScope"))
                assertEquals(kept.session, vm.chat.value.sessionId)
            }
        }
    }

    // REVIEW-DELTA12-129 MUST 3: a fresh same-account sign-in can commit after the switch's write proved its admission and before the
    // read-back, where the earlier seam only reached after the candidate client was already built. The earlier read accepted any
    // non-null admission of the right scope, so the switch published the replacement's client.
    @Test fun aProfileSwitchSuspendedAfterItsWriteCannotPublishAReplacementSignIn() = runBlocking {
        withTimeout(20_000) {
            withNativeModel { vm, auth, _ ->
                val active = requireNotNull(vm.profileSwitchClientFactoryForTest).invoke(auth)
                field(vm, "client", active)
                vm.beforeProfileSwitchReadForTest = { replaceSameAccount(auth, "coder") }
                withContext(Dispatchers.Main.immediate) { vm.switchProfile("coder") }.join()
                assertSame("A replacement sign-in keeps the client the screen had", active, vm.client)
                assertTrue(vm.ui.value.notice.contains("Sign-in changed"))
                assertEquals("replacement-access", app.auth.read(auth.origin).bearer?.accessToken)
            }
        }
    }

    /**
     * H2 (hardening backlog): a switch paints the destination before Hermes confirms it. When Hermes refuses the profile the screen
     * returns to the chat the tap left, so the file being read there and its side question come back with it, and the file settles
     * into the chat it was picked in rather than the profile that was asked for.
     */
    @Test fun aRefusedSwitchKeepsTheUploadChipAndTheSideQuestion() = switchKeepsTheUpload(atAdoption = false)

    @Test fun aPaintBetweenTheLastCheckAndAdoptionKeepsTheFileInItsPickedChat() = switchKeepsTheUpload(atAdoption = true)

    @Test fun aConfirmedPaintKeepsAFileAlreadyEnteringAdoptionInItsPickedDraft() =
        switchKeepsTheUpload(atAdoption = true, confirmSwitch = true)

    /** The camera's own picture goes the moment the pick ends: Beacon closed right then must still know the file. */
    @Test fun aPickThatEndsStandsInTheSavedBox() = runBlocking {
        withTimeout(40_000) {
            withNativeModel { vm, auth, _ ->
                val chat = auth.scope().session("chat-a")
                field(vm, "client", requireNotNull(vm.profileSwitchClientFactoryForTest).invoke(auth))
                field(vm, "sourceScope", chat)
                flow<ChatState>(vm, "_chat").value = ChatState(sessionId = chat.session, projectionReady = true)
                val file = java.io.File.createTempFile("saved-pick-", ".txt", java.io.File(app.cacheDir, "exports").apply { mkdirs() })
                    .apply { writeText("Synthetic picture") }
                try {
                    val saved = CompletableDeferred<String?>()
                    withContext(Dispatchers.Main.immediate) {
                        // Read where the camera's file is deleted, with the main thread held: nothing that comes later can have written it.
                        vm.upload(androidx.core.content.FileProvider.getUriForFile(app, app.packageName + ".files", file))
                            .invokeOnCompletion { saved.complete(runBlocking(Dispatchers.IO) { app.cache.read(chat, "draft") }) }
                    }
                    val box = saved.await()?.let(Draft::decode)?.attachments.orEmpty()
                    assertEquals("the saved box names the file", 1, box.size)
                    assertEquals(file.readText(), ChatAttachmentStore.file(box.single(), chat)?.readText())
                    assertTrue("and no Attach again waits", ChatAttachmentStore.recovering(chat).isEmpty())
                } finally { file.delete(); ChatAttachmentStore.deleteAll(vm.attachments.value) }
            }
        }
    }

    private fun switchKeepsTheUpload(atAdoption: Boolean, confirmSwitch: Boolean = false) = runBlocking {
        withTimeout(40_000) {
            withNativeModel { vm, auth, fixture ->
                val chat = auth.scope().session("chat-a")
                val side = SideQuestion(chat, "Synthetic side question", chat.session, "side-stream-1", "Synthetic answer", "Responding")
                val active = requireNotNull(vm.profileSwitchClientFactoryForTest).invoke(auth)
                field(vm, "client", active)
                field(vm, "sourceScope", chat)
                flow<ChatState>(vm, "_chat").value = ChatState(sessionId = chat.session, projectionReady = true)
                flow<SideQuestion?>(vm, "_side").value = side
                val held = CompletableDeferred<Unit>()
                val release = CompletableDeferred<Unit>()
                val file = java.io.File.createTempFile("switch-upload-", ".txt", java.io.File(app.cacheDir, "exports").apply { mkdirs() })
                    .apply { writeText("Synthetic notes for the refused switch") }
                val gate: suspend () -> Unit = { if (held.complete(Unit)) release.await() }
                if (atAdoption) vm.attachmentAdoptionGateForTest = gate else vm.attachmentReadGateForTest = gate
                try {
                    val upload = withContext(Dispatchers.Main.immediate) {
                        vm.upload(androidx.core.content.FileProvider.getUriForFile(app, app.packageName + ".files", file))
                    }
                    withTimeout(10_000) { held.await() }
                    assertEquals("the picked file shows its chip while it is read", 1, vm.attachmentPreparation.value.size)
                    // Hermes answers the profile list slowly, and no longer lists the profile the tap asks for.
                    fixture.profileReadDelayMs = 1_500
                    if (!confirmSwitch) fixture.notificationProfiles = listOf("default")
                    val switching = withContext(Dispatchers.Main.immediate) { vm.switchProfile("coder") }
                    withTimeout(10_000) { while (vm.ui.value.profile != "coder") delay(10) }
                    val paintedAttachments = mutableListOf<JSONObject>()
                    val observing = launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
                        vm.attachments.collect { files ->
                            if (vm.ui.value.profile == "coder") paintedAttachments += files
                        }
                    }
                    release.complete(Unit)
                    switching.join()
                    observing.cancelAndJoin()
                    assertTrue("no outgoing attachment is ever published on the painted profile", paintedAttachments.isEmpty())
                    withTimeout(10_000) { upload.join() }
                    if (confirmSwitch) {
                        assertEquals("the switch stays on the confirmed profile", "coder", vm.ui.value.profile)
                        assertTrue("the new profile has no outgoing file", vm.attachments.value.isEmpty())
                        assertNull("the new profile has no outgoing side question", vm.side.value)
                    } else {
                        assertEquals("a refused switch returns to the chat it left", chat, readField(vm, "sourceScope"))
                        assertEquals("the kept file settles into the chat it was picked in", 1, vm.attachments.value.size)
                        assertEquals("the file is stamped with the chat it was picked in", chat.key,
                            vm.attachments.value.single().optString("scope_key"))
                        assertEquals("the side question the tap cleared is back", side, vm.side.value)
                        withContext(Dispatchers.Main.immediate) { vm.checkpointNow() }
                    }
                    assertTrue("its chip gives way to the file", vm.attachmentPreparation.value.isEmpty())
                    val saved = app.cache.read(chat, "draft")?.let(Draft::decode)?.attachments.orEmpty()
                    assertEquals("the picked chat still has its single file", 1, saved.size)
                    assertEquals("the persisted file belongs to the picked chat", chat.key, saved.single().optString("scope_key"))
                    assertEquals("the retained record resolves to the original bytes", file.readText(), ChatAttachmentStore.file(saved.single(), chat)?.readText())
                    assertFalse("a refused switch is not a chat change: '${vm.ui.value.notice}'", vm.ui.value.notice.contains("The chat changed"))
                } finally {
                    release.complete(Unit)
                    vm.attachmentAdoptionGateForTest = null
                    vm.attachmentReadGateForTest = null
                    file.delete()
                }
            }
        }
    }

    /** The other side of H2: once Hermes confirms the switch, the file and the side question of the profile just left stop with it. */
    @Test fun aConfirmedSwitchStopsTheUploadAndTheSideQuestionItLeftRunning() = runBlocking {
        withTimeout(40_000) {
            withNativeModel { vm, auth, _ ->
                val chat = auth.scope().session("chat-a")
                val active = requireNotNull(vm.profileSwitchClientFactoryForTest).invoke(auth)
                field(vm, "client", active)
                field(vm, "sourceScope", chat)
                flow<ChatState>(vm, "_chat").value = ChatState(sessionId = chat.session, projectionReady = true)
                flow<SideQuestion?>(vm, "_side").value = SideQuestion(chat, "Synthetic side question", chat.session, "side-stream-1", "", "Responding")
                val held = CompletableDeferred<Unit>()
                val file = java.io.File.createTempFile("switch-upload-", ".txt", java.io.File(app.cacheDir, "exports").apply { mkdirs() })
                    .apply { writeText("Synthetic notes for the confirmed switch") }
                vm.attachmentReadGateForTest = { held.complete(Unit); awaitCancellation() }
                try {
                    val upload = withContext(Dispatchers.Main.immediate) {
                        vm.upload(androidx.core.content.FileProvider.getUriForFile(app, app.packageName + ".files", file))
                    }
                    withTimeout(10_000) { held.await() }
                    // The paint alone must not stop them; the confirmation must. The switch's own finish is Hermes' side here.
                    val switching = withContext(Dispatchers.Main.immediate) { vm.switchProfile("coder") }
                    withTimeout(20_000) { vm.side.first { it == null } }
                    withTimeout(10_000) { upload.join() }
                    assertNull("the side question stayed with the profile it was asked in", vm.side.value)
                    assertTrue("the file of the profile just left stops with it", (readField(vm, "uploadJobs") as Map<*, *>).isEmpty())
                    assertTrue(vm.attachmentPreparation.value.isEmpty())
                    switching.cancel()
                } finally {
                    vm.attachmentReadGateForTest = null
                    file.delete()
                }
            }
        }
    }

    // REVIEW-DELTA13-129 MUST 3: the same-account replacement is already stored when the stale screen's switch starts, and the
    // snapshot write must not copy it into the saved record; the switch fails visibly and retryably instead.
    @Test fun aStaleScreenClientCannotSwitchToAReplacementSignInStoredBeforeTheSwitch() = runBlocking {
        withTimeout(20_000) {
            withNativeModel { vm, auth, _ ->
                val active = requireNotNull(vm.profileSwitchClientFactoryForTest).invoke(auth)
                field(vm, "client", active)
                replaceSameAccount(auth, "coder")
                withContext(Dispatchers.Main.immediate) { vm.switchProfile("coder") }.join()
                assertSame("A stale screen cannot adopt the replacement sign-in's client", active, vm.client)
                assertTrue(vm.ui.value.notice.contains("Sign-in changed"))
                // The store keeps the replacement sign-in's own record; the switch copied and published nothing of it.
                assertEquals("replacement-access", app.auth.read(auth.origin).bearer?.accessToken)
            }
        }
    }

    @Test fun aNotificationSuspendedBeforeInstallCannotPublishARetiredSignIn() = runBlocking {
        withTimeout(20_000) {
            withNativeModel { vm, auth, fixture ->
                val source = "lifetime-${UUID.randomUUID()}"
                val event = "lifetime-event"
                val previousFactory = dev.hermes.android.push.KeepConnectedService.clientFactoryForTest
                try {
                    assertTrue(app.push.bindKeepConnectedSource(auth.scope(), source))
                    fixture.incomingNotification = json("event_id" to event, "profile" to auth.profile, "source_ref" to source, "kind" to "task_result")
                    dev.hermes.android.push.KeepConnectedService.clientFactoryForTest = { current, _ -> requireNotNull(vm.profileSwitchClientFactoryForTest).invoke(current) }
                    val before = vm.client
                    vm.beforeClientInstallForTest = { app.auth.clear(auth.origin) }
                    withContext(Dispatchers.Main.immediate) { vm.handlePush(source, event) }.join()
                    assertSame("A retired sign-in is not published", before, vm.client)
                    assertTrue(vm.ui.value.error.isNotBlank())
                    assertEquals(AuthContext(auth.origin, emptyList()), app.auth.read(auth.origin))
                } finally {
                    dev.hermes.android.push.KeepConnectedService.clientFactoryForTest = previousFactory
                    check(app.getSharedPreferences("push-binding", Context.MODE_PRIVATE).edit().remove("source:" + source.digest()).commit())
                }
            }
        }
    }

    @Test fun aNotificationSuspendedBeforeInstallCannotPublishASameAccountReplacement() = runBlocking {
        withTimeout(20_000) {
            withNativeModel { vm, auth, fixture ->
                val source = "lifetime-${UUID.randomUUID()}"
                val event = "lifetime-event"
                val previousFactory = dev.hermes.android.push.KeepConnectedService.clientFactoryForTest
                try {
                    assertTrue(app.push.bindKeepConnectedSource(auth.scope(), source))
                    fixture.incomingNotification = json("event_id" to event, "profile" to auth.profile, "source_ref" to source, "kind" to "task_result")
                    dev.hermes.android.push.KeepConnectedService.clientFactoryForTest = { current, _ -> requireNotNull(vm.profileSwitchClientFactoryForTest).invoke(current) }
                    val before = vm.client
                    vm.beforeClientInstallForTest = { replaceSameAccount(auth) }
                    withContext(Dispatchers.Main.immediate) { vm.handlePush(source, event) }.join()
                    assertSame("A replacement sign-in is not published", before, vm.client)
                    assertTrue(vm.ui.value.error.isNotBlank())
                    assertEquals("replacement-access", app.auth.read(auth.origin).bearer?.accessToken)
                } finally {
                    dev.hermes.android.push.KeepConnectedService.clientFactoryForTest = previousFactory
                    check(app.getSharedPreferences("push-binding", Context.MODE_PRIVATE).edit().remove("source:" + source.digest()).commit())
                }
            }
        }
    }

    @Test fun savedUnstampedNativeCookiesAndBearersLearnTheirVerifiedIssuer() = runBlocking {
        withTimeout(30_000) {
            for (cookie in listOf(false, true)) withNativeModel(foreground = true, initial = { auth ->
                (if (cookie) cookieContext(auth) else auth.copy(bearer = auth.bearer!!.copy(provider = ""))).copy(nativeProvider = "")
            }) { vm, auth, fixture ->
                withContext(Dispatchers.Main.immediate) { vm.connect(auth.origin) }.join()
                val stored = app.auth.read(auth.origin)
                assertEquals(fixture.scope.nativeProvider, stored.nativeProvider)
                assertEquals(auth.owner, stored.owner)
                assertEquals(auth.profile, stored.profile)
                if (cookie) assertEquals(auth.cookies, stored.cookies)
                else assertEquals(auth.bearer!!.copy(provider = fixture.scope.nativeProvider), stored.bearer)
                assertTrue(vm.ui.value.authenticated)
            }
        }
    }

    private suspend fun withStore(block: suspend (AuthStore) -> Unit) {
        val name = "auth-lifetime-${UUID.randomUUID()}"
        val isolated = object : ContextWrapper(app) {
            override fun getSharedPreferences(ignored: String, mode: Int) = app.getSharedPreferences(name, mode)
        }
        try { block(AuthStore(isolated, AppCipher())) } finally { app.deleteSharedPreferences(name) }
    }

    private suspend fun retainedProfile(alreadyRotated: Boolean = false, switchDuringRefresh: Boolean = false) = withStore { store ->
        val auth = context(old)
        store.write(auth)
        // A real profile switch persists a snapshot that keeps the credential epoch (BeaconClient.bindProfile); store.write is a new admission and
        // advances it, which a view captured before it rightly refuses (8a344aec), so the switch is written the way the app writes it.
        fun selectProfile(profile: String) = kotlinx.coroutines.runBlocking {
            check(store.persistWithAdmissionIfUnchanged(auth.copy(profile = profile, bearer = auth.bearer?.copy(profile = profile)), store.authorityEpoch.readVersion(), snapshot = true, selectProfileIf = { true }) != null)
        }
        val requests = mutableListOf<Request>()
        val source = BeaconClient(auth, store, persistContext = false, configureHttp = { builder ->
            builder.addInterceptor { chain ->
                val request = chain.request(); requests += request
                val refresh = request.url.encodedPath == "/auth/native/refresh"
                if (refresh && switchDuringRefresh) selectProfile("c")
                val status = if (refresh || request.header("Authorization") == "Bearer rotated") 200 else 401
                val body = if (refresh) """{"access_token":"rotated","refresh_token":"rotated-refresh","token_type":"Bearer","provider":"basic","user_id":"alice"}"""
                    else if (status == 200) """{"ok":true}""" else """{"error":"session_expired"}"""
                response(request, status, body)
            }
        })
        val retained = source.detached()
        try {
            // Matches the saved B selection after a real UI switch, without rebinding source/retained A; B's own refresh is the exact bearer CAS.
            if (alreadyRotated) assertTrue(store.replaceBearer(old, old.copy(accessToken = "rotated", refreshToken = "rotated-refresh", issuedAt = 2), store.read(old.origin).signInAdmission))
            selectProfile("b")
            assertTrue(retained.nativeRequest("/api/files", params = mapOf("profile" to "a")).getBoolean("ok"))
            assertEquals(if (alreadyRotated) 0 else 1, requests.count { it.url.encodedPath == "/auth/native/refresh" })
            assertEquals(2, requests.count { it.url.encodedPath == "/api/files" })
            assertTrue(requests.filter { it.url.encodedPath == "/api/files" }.all { it.url.queryParameter("profile") == "a" })
            assertEquals("a", retained.auth.profile)
            assertEquals("a", source.auth.profile)
            assertEquals("a", source.auth.bearer?.profile)
            assertEquals("rotated", source.auth.bearer?.accessToken)
            val selected = store.read(old.origin)
            assertEquals(if (switchDuringRefresh) "c" else "b", selected.profile)
            assertEquals(selected.profile, selected.bearer?.profile)
            assertEquals("rotated", selected.bearer?.accessToken)
            assertEquals("rotated-refresh", selected.bearer?.refreshToken)
        } finally { retained.closeNative(); source.closeNative() }
    }

    @Test fun detachedARefreshesWhileBRemainsSelected() = runBlocking { withTimeout(15_000) { retainedProfile() } }
    @Test fun detachedAAdoptsBRotationWithoutAnotherRefresh() = runBlocking { withTimeout(15_000) { retainedProfile(alreadyRotated = true) } }
    @Test fun detachedARefreshCannotOverwriteBToCSelectionDuringTheRequest() = runBlocking { withTimeout(15_000) { retainedProfile(switchDuringRefresh = true) } }

    @Test fun detachedARejectsLoggedOutForeignProviderOwnerAndOriginBeforeRefresh() = runBlocking {
        withTimeout(15_000) {
            for (replacement in listOf(null, old.copy(profile = "b", provider = "oidc"), old.copy(profile = "b", owner = "bob"), old.copy(origin = "https://other.example"))) withStore { store ->
                store.write(context(old))
                val requests = mutableListOf<Request>()
                val source = BeaconClient(context(old), store, persistContext = false, configureHttp = { builder ->
                    builder.addInterceptor { chain ->
                        requests += chain.request()
                        response(chain.request(), 401, """{"error":"session_expired"}""")
                    }
                })
                val retained = source.detached()
                try {
                    store.clear(old.origin)
                    replacement?.let { store.write(context(it)) }
                    val failure = runCatching { retained.nativeRequest("/api/files", params = mapOf("profile" to "a")) }.exceptionOrNull()
                    // No saved sign-in left on this origin (logged out, or retired by another client): the sign-in ends here, and the client whose interceptor met
                    // the refusal (the source; a detached view shares its HTTP client) drops the token (migrate-129). Another account saved on the same origin:
                    // refused as a changed sign-in, as before.
                    if (replacement?.origin == old.origin) assertTrue("$failure", failure is NativeAuthException)
                    else { assertTrue("$failure", failure is NativeAuthExpiredException); assertNull(source.auth.bearer) }
                    assertEquals(listOf("/api/files"), requests.map { it.url.encodedPath })
                    assertEquals(replacement?.takeIf { it.origin == old.origin }, store.read(old.origin).bearer)
                    if (replacement?.origin != old.origin && replacement != null) assertEquals(replacement, store.read(replacement.origin).bearer)
                } finally { retained.closeNative(); source.closeNative() }
            }
        }
    }

    @Test fun refreshCannotCommitAfterLogoutOrExactTokenOrIssuerReplacement() = runBlocking {
        withTimeout(15_000) {
            for (replacement in listOf(null, old.copy(profile = "b", accessToken = "new-login", refreshToken = "new-login-refresh", issuedAt = 2), old.copy(profile = "b", provider = "oidc"))) withStore { store ->
                store.write(context(old.copy(profile = "b")))
                val requests = mutableListOf<Request>()
                val source = BeaconClient(context(old), store, persistContext = false, configureHttp = { builder ->
                    builder.addInterceptor { chain ->
                        val request = chain.request(); requests += request
                        val refresh = request.url.encodedPath == "/auth/native/refresh"
                        if (refresh) {
                            store.clear(old.origin)
                            replacement?.let { store.write(context(it)) }
                        }
                        response(request, if (refresh) 200 else 401,
                            if (refresh) """{"access_token":"rotated","refresh_token":"rotated-refresh","token_type":"Bearer","provider":"basic","user_id":"alice"}""" else """{"error":"session_expired"}""")
                    }
                })
                val retained = source.detached()
                try {
                    assertTrue(runCatching { retained.nativeRequest("/api/files", params = mapOf("profile" to "a")) }.exceptionOrNull() is NativeAuthException)
                    assertEquals(listOf("/api/files", "/auth/native/refresh"), requests.map { it.url.encodedPath })
                    assertEquals(replacement, store.read(old.origin).bearer)
                    assertEquals("a", retained.auth.profile)
                } finally { retained.closeNative(); source.closeNative() }
            }
        }
    }

    @Test fun rejectedRefreshClearsTheSameAccountAcrossProfilesButKeepsAReplacement() = runBlocking {
        withTimeout(15_000) {
            for (replacement in listOf(old.copy(profile = "b"), old.copy(profile = "b", accessToken = "replacement", refreshToken = "replacement-refresh", issuedAt = 2), old.copy(profile = "b", provider = "oidc"))) withStore { store ->
                store.write(context(old.copy(profile = "b")))
                val source = BeaconClient(context(old), store, persistContext = false, configureHttp = { builder ->
                    builder.addInterceptor { chain ->
                        if (chain.request().url.encodedPath == "/auth/native/refresh" && replacement != old.copy(profile = "b"))
                            store.write(context(replacement))
                        response(chain.request(), 401, """{"error":"session_expired"}""")
                    }
                })
                val retained = source.detached()
                try {
                    assertTrue(runCatching { retained.nativeRequest("/api/files", params = mapOf("profile" to "a")) }.exceptionOrNull() is NativeAuthExpiredException)
                    assertEquals(replacement.takeUnless { it == old.copy(profile = "b") }, store.read(old.origin).bearer)
                } finally { retained.closeNative(); source.closeNative() }
            }
        }
    }

    // ---- F2C: can a valid sign-in be ended by an unrelated store write? ----------------------------------------------------------------------------
    // 8a344aec gates every native request on the credential epoch (BeaconClient.retainCookieRotationLocked). These cases build long-lived clients the way the
    // app does (BeaconClient(auth, store, persistContext = false): BeaconViewModel.connect, KeepConnectedService.createClient) and make the unrelated write
    // through the production call, never store.write: a sibling's token refresh (NativeAuth.refresh -> AuthStore.replaceBearer), a profile selection
    // (BeaconClient.bindProfile), a sign-in or logout on another origin (AuthStore.persistWithAdmissionIfUnchanged and retireIfUnchanged, as BeaconViewModel.kt:1956 and
    // :2242), a loopback renewal (AuthStore.replaceLoopbackSession) and the issuer a sibling learns (replaceBearer with a new provider).

    private val otherOrigin = "https://other.example"
    private fun otherAccount() = context(old.copy(origin = otherOrigin, owner = "bob", profile = "default"))
    private fun loopbackContext(token: String, origin: String = old.origin) = AuthContext(origin, emptyList(), "local", "default", backend = "hermes-dashboard",
        loopbackSession = LoopbackSessionRecord(token, origin, "local", verified = true, persisted = true))

    /** A stand-in Hermes that accepts only the bearer tokens in [valid] and rotates to "rotated" on refresh. */
    private fun bearerServer(valid: Set<String>, provider: String = "basic"): (okhttp3.OkHttpClient.Builder) -> Unit = { builder ->
        builder.addInterceptor { chain ->
            val request = chain.request()
            val token = request.header("Authorization")?.removePrefix("Bearer ")
            if (request.url.encodedPath == "/auth/native/refresh") response(request, 200, """{"access_token":"rotated","refresh_token":"rotated-refresh","token_type":"Bearer","provider":"$provider","user_id":"alice"}""")
            else if (token != null && token in valid) response(request, 200, """{"ok":true}""")
            else response(request, 401, """{"error":"session_expired"}""")
        }
    }

    /** A stand-in loopback dashboard: its root page hands out [renewed], and only the tokens in [accepts] pass. */
    private fun loopbackServer(accepts: Set<String>, renewed: String): (okhttp3.OkHttpClient.Builder) -> Unit = { builder ->
        builder.addInterceptor { chain ->
            val request = chain.request()
            val token = request.header(HERMES_LOOPBACK_SESSION_HEADER)
            if (request.url.encodedPath == "/") Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("Synthetic fixture").header("Content-Type", "text/html")
                .body("<script>window.__HERMES_SESSION_TOKEN__=${org.json.JSONObject.quote(renewed)};</script>".toResponseBody("text/html".toMediaType())).build()
            else if (token != null && token in accepts) response(request, 200, """{"ok":true}""")
            else response(request, 401, """{"detail":"Unauthorized"}""")
        }
    }

    private suspend fun BeaconClient.nextRequest(): Throwable? = runCatching { nativeRequest("/api/files") }.exceptionOrNull()

    @Test fun aCallRetainsItsWordsAndReachAcrossLoopbackRenewal() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<BeaconApplication>()
        val old = loopbackContext("fixture-initial", "https://renewed-call.example")
        val reach = dev.hermes.android.data.HermesReach
        val chat = old.scope().session("fixture-call-chat")
        val words = "Synthetic work held by the call"
        withStore { store ->
            store.write(old)
            val outage = java.util.concurrent.atomic.AtomicBoolean(false)
            val server = loopbackServer(setOf("fixture-renewed"), renewed = "fixture-renewed")
            val source = BeaconClient(store.read(old.origin), store, persistContext = false) { builder ->
                builder.addInterceptor { chain ->
                    if (outage.get()) throw java.net.ConnectException("Synthetic outage")
                    chain.proceed(chain.request())
                }
                server(builder)
            }
            val call = source.forCall()
            try {
                val heldWords = listOf(dev.hermes.android.core.QueuedMessage(words))
                val callAdmission = call.signInPermit()
                assertTrue("the call holds work under a live sign-in", callAdmission {})
                assertTrue(call.nativeRequest("/api/files").getBoolean("ok"))
                assertEquals("fixture-renewed", store.read(old.origin).loopbackSession?.token)
                outage.set(true)
                assertTrue(call.nextRequest() is java.net.ConnectException)
                val reportedOutage = old.origin in reach.origins.value
                val saved = dev.hermes.android.voice.keepUnsentWork(app.cache, chat, heldWords) { callAdmission {} }
                assertEquals("outage reported and held words saved", listOf(true, true), listOf(reportedOutage, saved))
                app.cache.changeBox(chat) { draft ->
                    assertEquals(heldWords.map { it.text }, draft?.queued.orEmpty().map { it.text })
                    null
                }
            } finally {
                app.cache.changeBox(chat) { draft -> draft?.copy(queued = draft.queued.filterNot { it.text == words }) }
                app.cache.forgetEmptyOutbox(chat)
                app.stalls.forget(old.origin)
                reach.answered(old.origin)
                call.closeNative()
                source.closeNative()
            }
        }
    }

    @Test fun anUnrelatedSignInDoesNotRetireAPermitButAReplacementDoes() = runBlocking { withStore { store ->
        val initial = loopbackContext("fixture-initial")
        store.write(initial)
        val early = store.read(initial.origin)
        val source = BeaconClient(early, store)
        val permit = source.signInPermit()
        assertTrue(permit {})
        store.write(otherAccount())
        assertTrue("an unrelated origin did not replace this sign-in", permit {})
        store.write(initial)
        assertFalse("a new sign-in retires the earlier client even with identical credentials", permit { error("retired write") })
        val latest = BeaconClient(store.read(initial.origin), store).signInPermit()
        assertTrue(latest {})
        store.write(context(old))
        assertFalse("changing accounts retires the previous admission", latest { error("retired write") })
    } }

    @Test fun constructionFromAnEarlierReadCannotBorrowTheNewAdmission() = runBlocking { withStore { store ->
        val initial = loopbackContext("fixture-initial")
        store.write(initial)
        val earlierRead = store.read(initial.origin)
        store.write(initial)
        val stale = BeaconClient(earlierRead, store).signInPermit()
        assertFalse("the earlier read cannot inherit the new admission", stale { error("retired write") })
        val latest = BeaconClient(store.read(initial.origin), store).signInPermit()
        assertTrue(latest {})
        store.clear(initial.origin)
        assertFalse(latest { error("retired write") })
    } }

    @Test fun aBearerSignInSurvivesASiblingsTokenRefresh() = runBlocking {
        withTimeout(30_000) { withStore { store ->
            store.write(context(old))
            val server = bearerServer(setOf("rotated"))
            val viewModelClient = BeaconClient(context(old), store, persistContext = false, configureHttp = server)
            val keepConnectedClient = BeaconClient(context(old), store, persistContext = false, configureHttp = server)
            try {
                assertTrue(keepConnectedClient.nativeRequest("/api/files").getBoolean("ok"))
                assertEquals("rotated", store.read(old.origin).bearer?.accessToken)
                val own = keepConnectedClient.nextRequest()
                val other = viewModelClient.nextRequest()
                assertTrue("refreshing client's next request: $own; the other long-lived client: $other", own == null && other == null)
            } finally { viewModelClient.closeNative(); keepConnectedClient.closeNative() }
        } }
    }

    @Test fun aBearerSignInSurvivesAProfileSelectionMadeByAnotherClient() = runBlocking {
        withTimeout(30_000) { withStore { store ->
            store.write(context(old))
            val server = bearerServer(setOf("old-access"))
            val viewModelClient = BeaconClient(context(old), store, persistContext = false, configureHttp = server)
            val selecting = BeaconClient(store.read(old.origin), store, persistContext = false, configureHttp = server)
            try {
                selecting.bindProfile("b")
                assertEquals("b", store.read(old.origin).profile)
                val other = viewModelClient.nextRequest()
                assertNull("The other long-lived client after the profile selection: $other", other)
            } finally { viewModelClient.closeNative(); selecting.closeNative() }
        } }
    }

    @Test fun aBearerSignInSurvivesKeepConnectedsOwnAdmissionReadAndRefresh() = runBlocking {
        withTimeout(30_000) { withStore { store ->
            store.write(context(old))
            val server = bearerServer(setOf("rotated"))
            val viewModelClient = BeaconClient(context(old), store, persistContext = false, configureHttp = server)
            try {
                // KeepConnectedService.startIfEnabled reads the incident admission under the store lock, then createClient builds its poller's client.
                val scope = requireNotNull(store.read(old.origin).cachedScopeFor(old.origin, replacingAccount = false))
                synchronized(store) { assertNotNull(store.incidentAdmission(scope)) }
                val keepConnected = BeaconClient(store.read(old.origin), store, persistContext = false, configureHttp = server)
                try { assertTrue(keepConnected.nativeGet("/api/profiles").getBoolean("ok")) } finally { keepConnected.closeNative() }
                assertEquals("rotated", store.read(old.origin).bearer?.accessToken)
                val other = viewModelClient.nextRequest()
                assertNull("The app's client after Keep connected's admission read and token refresh: $other", other)
            } finally { viewModelClient.closeNative() }
        } }
    }

    @Test fun aBearerSignInSurvivesASignInAndALogoutOnAnotherOrigin() = runBlocking {
        withTimeout(30_000) { withStore { store ->
            store.write(context(old))
            val viewModelClient = BeaconClient(context(old), store, persistContext = false, configureHttp = bearerServer(setOf("old-access")))
            try {
                val second = otherAccount()
                assertNotNull(store.persistWithAdmissionIfUnchanged(second, store.authorityEpoch.readVersion(), snapshot = false))
                val afterSignIn = viewModelClient.nextRequest()
                assertTrue(store.retireIfUnchanged(second.scope(), store.authorityEpoch.readVersion()).removed)
                val afterLogout = viewModelClient.nextRequest()
                assertEquals("The first origin's record is untouched", "old-access", store.read(old.origin).bearer?.accessToken)
                assertTrue("after a sign-in on another origin: $afterSignIn; after a logout on another origin: $afterLogout", afterSignIn == null && afterLogout == null)
            } finally { viewModelClient.closeNative() }
        } }
    }

    @Test fun aSavedBearerSignInSurvivesASiblingLearningItsIssuer() = runBlocking {
        withTimeout(30_000) { withStore { store ->
            val unstamped = old.copy(provider = "")
            store.write(context(unstamped))
            val viewModelClient = BeaconClient(context(unstamped), store, persistContext = false, configureHttp = bearerServer(setOf("old-access", "rotated")))
            val sibling = BeaconClient(context(unstamped), store, persistContext = false, configureHttp = bearerServer(setOf("rotated")))
            try {
                val refreshing = sibling.nextRequest()
                assertEquals("The sibling's refresh learned the issuer", "basic", store.read(old.origin).nativeProvider)
                val other = viewModelClient.nextRequest()
                assertTrue("the refreshing sibling's own request: $refreshing; the app's client: $other", refreshing == null && other == null)
            } finally { viewModelClient.closeNative(); sibling.closeNative() }
        } }
    }

    private fun heldLoopbackRenewal(replace: Boolean) = runBlocking {
        withTimeout(15_000) { withStore { store ->
            val saved = loopbackContext("original-session")
            store.write(saved)
            val original = store.read(old.origin)
            val entered = CompletableDeferred<Unit>()
            val release = CountDownLatch(1)
            val source = BeaconClient(original, store, persistContext = false) { builder ->
                builder.addInterceptor { chain ->
                    when (chain.request().url.encodedPath) {
                        "/" -> { entered.complete(Unit); check(release.await(8, TimeUnit.SECONDS)) }
                        "/api/files" -> Unit
                        else -> error("Unexpected loopback fixture route")
                    }
                    chain.proceed(chain.request())
                }
                loopbackServer(accepts = setOf("renewed-session"), renewed = "renewed-session")(builder)
            }
            val renewing = async { source.nextRequest() }
            try {
                entered.await()
                if (replace) store.write(saved)
                val expected = store.read(old.origin)
                release.countDown()
                val failure = renewing.await()
                val retained = store.read(old.origin)
                assertEquals(if (replace) "original-session" else "renewed-session", retained.loopbackSession?.token)
                assertSame(expected.signInAdmission, retained.signInAdmission)
                if (replace) assertTrue(failure is LoopbackSessionRefreshFailed)
                else assertNull(failure)
            } finally { release.countDown(); source.closeNative() }
        } }
    }

    @Test fun aHeldLoopbackRenewalCannotOverwriteAnIdenticalReplacement() = heldLoopbackRenewal(true)
    @Test fun aHeldLoopbackRenewalKeepsItsUnchangedAdmission() = heldLoopbackRenewal(false)

    @Test fun aRetiredClientCannotSelectAProfileForAReplacementSignIn() = runBlocking {
        withTimeout(15_000) { withStore { store ->
            store.write(context(old))
            val source = BeaconClient(store.read(old.origin), store, persistContext = false, configureHttp = bearerServer(setOf("old-access")))
            try {
                store.write(context(old))
                val before = store.read(old.origin)
                source.bindProfile("b")
                assertEquals(before.profile, store.read(old.origin).profile)
                assertSame(before.signInAdmission, store.read(old.origin).signInAdmission)
            } finally { source.closeNative() }
        } }
    }

    @Test fun aLoopbackSignInSurvivesASiblingsRenewalAndRenewsItself() = runBlocking {
        withTimeout(30_000) { withStore { store ->
            store.write(loopbackContext("loopback-old-session"))
            val server = loopbackServer(accepts = setOf("loopback-new-session"), renewed = "loopback-new-session")
            val viewModelClient = BeaconClient(store.read(old.origin), store, persistContext = false, configureHttp = server)
            val keepConnectedClient = BeaconClient(store.read(old.origin), store, persistContext = false, configureHttp = server)
            try {
                val renewing = keepConnectedClient.nextRequest()
                assertEquals("The renewal is saved", "loopback-new-session", store.read(old.origin).loopbackSession?.token)
                val renewingAgain = keepConnectedClient.nextRequest()
                val other = viewModelClient.nextRequest()
                assertTrue("the request that renewed: $renewing; the renewing client's next request: $renewingAgain; the other long-lived loopback client: $other",
                    renewing == null && renewingAgain == null && other == null)
            } finally { viewModelClient.closeNative(); keepConnectedClient.closeNative() }
        } }
    }

    @Test fun aLoopbackSignInSurvivesAProfileSelectionMadeByAnotherClient() = runBlocking {
        withTimeout(30_000) { withStore { store ->
            store.write(loopbackContext("loopback-old-session"))
            val server = loopbackServer(accepts = setOf("loopback-old-session"), renewed = "loopback-old-session")
            val viewModelClient = BeaconClient(loopbackContext("loopback-old-session"), store, persistContext = false, configureHttp = server)
            val selecting = BeaconClient(store.read(old.origin), store, persistContext = false, configureHttp = server)
            try {
                selecting.bindProfile("b")
                assertEquals("b", store.read(old.origin).profile)
                val other = viewModelClient.nextRequest()
                assertNull("The other long-lived loopback client after the profile selection: $other", other)
            } finally { viewModelClient.closeNative(); selecting.closeNative() }
        } }
    }

    @Test fun aProfileSelectionNeverWritesAnOlderLoopbackSessionOverANewerOne() = runBlocking {
        withTimeout(30_000) { withStore { store ->
            store.write(loopbackContext("loopback-old-session"))
            val server = loopbackServer(accepts = setOf("loopback-new-session"), renewed = "loopback-new-session")
            val viewModelClient = BeaconClient(store.read(old.origin), store, persistContext = false, configureHttp = server)
            try {
                // A sibling (Keep connected's detached copy) renewed the session and saved it; this client still holds the old one.
                val oldSession = LoopbackSessionRecord("loopback-old-session", old.origin, "local", verified = true, persisted = true)
                val newSession = LoopbackSessionRecord("loopback-new-session", old.origin, "local", verified = true, persisted = true)
                assertTrue(store.replaceLoopbackSession(oldSession, newSession, store.read(old.origin).signInAdmission))
                viewModelClient.bindProfile("b")
                assertEquals("The selection is saved", "b", store.read(old.origin).profile)
                assertEquals("The newer session stays in the store", "loopback-new-session", store.read(old.origin).loopbackSession?.token)
                val next = viewModelClient.nextRequest()
                assertNull("The client's next request after the selection: $next", next)
            } finally { viewModelClient.closeNative() }
        } }
    }

    @Test fun aLoopbackSignInSurvivesASignInAndALogoutOnAnotherOrigin() = runBlocking {
        withTimeout(30_000) { withStore { store ->
            store.write(loopbackContext("loopback-old-session"))
            val viewModelClient = BeaconClient(loopbackContext("loopback-old-session"), store, persistContext = false,
                configureHttp = loopbackServer(accepts = setOf("loopback-old-session"), renewed = "loopback-old-session"))
            try {
                val second = otherAccount()
                assertNotNull(store.persistWithAdmissionIfUnchanged(second, store.authorityEpoch.readVersion(), snapshot = false))
                val afterSignIn = viewModelClient.nextRequest()
                assertTrue(store.retireIfUnchanged(second.scope(), store.authorityEpoch.readVersion()).removed)
                val afterLogout = viewModelClient.nextRequest()
                assertTrue("after a sign-in on another origin: $afterSignIn; after a logout on another origin: $afterLogout", afterSignIn == null && afterLogout == null)
            } finally { viewModelClient.closeNative() }
        } }
    }

    @Test fun aProfileSelectionIsStillSavedAfterAnUnrelatedWrite() = runBlocking {
        withTimeout(30_000) { withStore { store ->
            store.write(context(old))
            val viewModelClient = BeaconClient(store.read(old.origin), store, persistContext = false, configureHttp = bearerServer(setOf("old-access")))
            try {
                assertNotNull(store.persistWithAdmissionIfUnchanged(otherAccount(), store.authorityEpoch.readVersion(), snapshot = false))
                // NativeProfiles: /api/profile/switch binds the profile on the client and BeaconViewModel.action skips its own save for that path (BeaconViewModel.kt:5217).
                viewModelClient.bindProfile("b")
                assertEquals("The selection reaches the store", "b", store.read(old.origin).profile)
            } finally { viewModelClient.closeNative() }
        } }
    }

    // The decision the fix makes explicit (F2C): a bearer client goes on while the store holds the same account (origin, owner, issuer). So one built before a logout and a
    // fresh sign-in of that same account is that account's client again; a logout alone, another owner or another issuer still refuse it (the controls below).
    @Test fun aBearerClientBuiltBeforeALogoutAndAFreshSignInOfTheSameAccountIsThatAccountsClientAgain() = runBlocking {
        withTimeout(30_000) { withStore { store ->
            store.write(context(old))
            val viewModelClient = BeaconClient(context(old), store, persistContext = false, configureHttp = bearerServer(setOf("old-access", "new-login")))
            try {
                assertTrue(store.retireIfUnchanged(context(old).scope(), store.authorityEpoch.readVersion()).removed)
                assertNotNull(store.persistWithAdmissionIfUnchanged(context(old.copy(accessToken = "new-login", refreshToken = "new-login-refresh", issuedAt = 2)), store.authorityEpoch.readVersion(), snapshot = false))
                val other = viewModelClient.nextRequest()
                assertNull("A client of the same account after its logout and a fresh sign-in: $other", other)
                assertEquals("The fresh sign-in is what stays saved", "new-login", store.read(old.origin).bearer?.accessToken)
            } finally { viewModelClient.closeNative() }
        } }
    }

    // The fences the cases above must not loosen: a bearer or loopback client is still refused once its account is gone or another account holds the origin.
    @Test fun aBearerClientIsStillRefusedAfterLogoutAndAfterAnotherAccountOrIssuerIsAdmitted() = runBlocking {
        withTimeout(30_000) {
            val admissions = listOf<Pair<String, suspend (AuthStore) -> Unit>>(
                "logout" to { store -> assertTrue(store.retireIfUnchanged(context(old).scope(), store.authorityEpoch.readVersion()).removed) },
                "another owner" to { store -> assertNotNull(store.persistWithAdmissionIfUnchanged(context(old.copy(owner = "bob")), store.authorityEpoch.readVersion(), snapshot = false)) },
                "another issuer" to { store -> assertNotNull(store.persistWithAdmissionIfUnchanged(context(old.copy(provider = "oidc")), store.authorityEpoch.readVersion(), snapshot = false)) },
            )
            for ((name, admit) in admissions) withStore { store ->
                store.write(context(old))
                val viewModelClient = BeaconClient(context(old), store, persistContext = false, configureHttp = bearerServer(setOf("old-access")))
                try {
                    admit(store)
                    val refused = viewModelClient.nextRequest()
                    assertTrue("A bearer client must be refused after $name, not $refused", refused is CachedIdentityMismatch)
                } finally { viewModelClient.closeNative() }
            }
        }
    }

    @Test fun aLoopbackClientIsStillRefusedAfterLogoutAndAfterAnotherAccountIsAdmitted() = runBlocking {
        withTimeout(30_000) {
            val admissions = listOf<Pair<String, suspend (AuthStore) -> Unit>>(
                "logout" to { store -> assertTrue(store.retireIfUnchanged(loopbackContext("loopback-old-session").scope(), store.authorityEpoch.readVersion()).removed) },
                "a bearer account on the same origin" to { store -> assertNotNull(store.persistWithAdmissionIfUnchanged(context(old.copy(profile = "default")), store.authorityEpoch.readVersion(), snapshot = false)) },
            )
            for ((name, admit) in admissions) withStore { store ->
                store.write(loopbackContext("loopback-old-session"))
                val viewModelClient = BeaconClient(loopbackContext("loopback-old-session"), store, persistContext = false,
                    configureHttp = loopbackServer(accepts = setOf("loopback-old-session"), renewed = "loopback-old-session"))
                try {
                    admit(store)
                    val refused = viewModelClient.nextRequest()
                    assertTrue("A loopback client must be refused after $name, not $refused", refused is CachedIdentityMismatch)
                } finally { viewModelClient.closeNative() }
            }
        }
    }

    // End to end through the view model: the sequences a phone really meets. The user is signed out when BeaconViewModel.fail() sees CachedIdentityMismatch (endsSignIn).
    @Test fun aLoopbackAccountStaysSignedInWhenItsDashboardSessionRotates() = runBlocking {
        withTimeout(30_000) {
            val rotated = "loopback-rotated-session"
            withModel(initial = { loopbackContext("loopback-old-session", it.origin) }, server = loopbackServer(accepts = setOf(rotated), renewed = rotated)) { vm, auth ->
                // Hermes restarted its dashboard: the saved session token is refused, the client renews it from the root page and the request goes on.
                withContext(Dispatchers.Main.immediate) { vm.action("/api/fs/write-text", json("path" to "/notes.md", "content" to "Confirmed mutation"), refresh = false, successNotice = "Saved") { _, _ -> } }.join()
                assertTrue("signed out: authenticated=${vm.ui.value.authenticated} error='${vm.ui.value.error}' stored=${app.auth.read(auth.origin).loopbackSession?.token}", vm.ui.value.authenticated && vm.ui.value.error.isBlank())
                assertEquals("The renewed session is saved", rotated, app.auth.read(auth.origin).loopbackSession?.token)
                // The request that renewed ends with the notice "Sign-in changed; reconnect": the action's own saved credential version predates the renewal (observed, not asserted).
                // The next request, on the same client, goes through.
                var next = false
                withContext(Dispatchers.Main.immediate) { vm.action("/api/fs/write-text", json("path" to "/notes.md", "content" to "Second"), refresh = false, successNotice = "Saved") { _, _ -> next = true } }.join()
                assertTrue("the next request: authenticated=${vm.ui.value.authenticated} error='${vm.ui.value.error}' notice='${vm.ui.value.notice}' done=$next", vm.ui.value.authenticated && next)
            }
        }
    }

    @Test fun anAccountStaysSignedInWhenAnotherOriginSignsInAndOut() = runBlocking {
        withTimeout(30_000) {
            withModel { vm, auth ->
                val second = otherAccount()
                try {
                    val version = app.auth.authorityEpoch.readVersion()
                    assertNotNull("the second origin's sign-in was not saved (version=$version)", app.auth.persistWithAdmissionIfUnchanged(second, version, snapshot = false))
                    var afterSignIn = false
                    withContext(Dispatchers.Main.immediate) { vm.action("/api/fs/write-text", json("path" to "/notes.md", "content" to "One"), refresh = false, successNotice = "Saved") { _, _ -> afterSignIn = true } }.join()
                    // The request's success is the signal: a failure signs the user out through BeaconViewModel.fail(), which finishes after this returns.
                    assertTrue("after a sign-in on another origin the first account's request failed: authenticated=${vm.ui.value.authenticated} error='${vm.ui.value.error}'", afterSignIn)
                    val stillSignedIn = vm.ui.value.authenticated
                    val logoutVersion = app.auth.authorityEpoch.readVersion()
                    assertTrue("the second origin's logout was not applied (version=$logoutVersion)", app.auth.retireIfUnchanged(second.scope(), logoutVersion).removed)
                    var afterSignOut = false
                    if (stillSignedIn) withContext(Dispatchers.Main.immediate) { vm.action("/api/fs/write-text", json("path" to "/notes.md", "content" to "Two"), refresh = false, successNotice = "Saved") { _, _ -> afterSignOut = true } }.join()
                    assertTrue("after a sign-in on another origin: authenticated=$stillSignedIn done=$afterSignIn; after its logout: authenticated=${vm.ui.value.authenticated} done=$afterSignOut error='${vm.ui.value.error}'",
                        stillSignedIn && afterSignIn && vm.ui.value.authenticated && afterSignOut)
                    assertEquals("The first account is still saved", auth.owner, app.auth.read(auth.origin).owner)
                } finally { app.auth.remove(second.origin) }
            }
        }
    }
}
