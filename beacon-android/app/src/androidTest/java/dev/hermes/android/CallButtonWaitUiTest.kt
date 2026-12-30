package dev.hermes.android

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasStateDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.core.app.ActivityOptionsCompat
import androidx.core.content.ContextCompat
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import dev.hermes.android.core.digest
import dev.hermes.android.core.json
import dev.hermes.android.core.rows
import dev.hermes.android.data.AuthContext
import dev.hermes.android.data.AuthStore
import dev.hermes.android.data.BeaconClient
import dev.hermes.android.data.NativeBearerRecord
import dev.hermes.android.data.ProjectionCache
import dev.hermes.android.data.VoiceKeyStore
import dev.hermes.android.ui.ChatScreen
import dev.hermes.android.ui.LocalAssistantName
import dev.hermes.android.ui.LocalBeaconSettings
import dev.hermes.android.ui.LockLeaveStore
import dev.hermes.android.ui.NativeLocalization
import dev.hermes.android.uiux.gaps.appFlow
import dev.hermes.android.uiux.gaps.chatFlow
import dev.hermes.android.voice.BeaconCallService
import dev.hermes.android.voice.CALL_START_FAILED
import dev.hermes.android.voice.CallController
import dev.hermes.android.voice.CallState
import dev.hermes.android.voice.CALL_HERMES_NO_ANSWER
import dev.hermes.android.voice.callText
import dev.hermes.android.voice.providerRejectionMessage
import dev.hermes.android.push.KeepConnectedService
import dev.hermes.android.push.serviceText
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeFalse
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Rows 497 and 500: a press on Call. While the call is on its way the button says so, a second tap starts nothing and says nothing, and a call
 * that starts at once flashes nothing. A screen made new keeps the press; leaving the chat, or Beacon for 10 s, ends it. After End the button is
 * back at once, and the next tap waits for the ended start. Synthetic Hermes; the call's own start is held there, so no service, microphone or
 * voice provider runs. Row 505: Beacon's chat with his words in it stays when Hermes names another phone's.
 * Run with device-test.py --grant-mic, and the two withoutTheMicrophone cases without it: [withoutTheMicrophoneSeveralTapsAskAndroidOnce] grants the
 * microphone at its end, and JUnit's fixed order puts it last of the two.
 */
class CallButtonWaitUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val app get() = ApplicationProvider.getApplicationContext<BeaconApplication>()
    private var dark by mutableStateOf(false)
    private var shown by mutableStateOf(true)

    /**
     * Answers as the fixture does, but the question for a voice key waits for [key] ("hermes": Hermes has one) and a call's start until the case is
     * [over]. With [admitsFirst] the first start is answered, with [admitsAll] each: Hermes has made that call. [released] are the calls the app gave back,
     * each after [takesBackMs].
     * While [silent] it answers nothing at all; [waiting] counts what was asked then.
     * With [shared] another phone's chat is the account's Beacon chat: a phone that names its own is told so, once [tells]. [told] counts the times.
     */
    private class Hermes(private val fixture: NativeExperienceFixture, provider: String) {
        @Volatile var key: String? = null
        @Volatile var over = false
        @Volatile var silent = false
        val waiting = AtomicInteger()
        @Volatile var shared: String? = null
        @Volatile var tells = false
        val told = AtomicInteger()
        /** When the phone last named its chat: it waits 5 s for the answer. */
        @Volatile var named = 0L
        @Volatile var admitsFirst = false
        @Volatile var admitsAll = false
        @Volatile var takesBackMs = 0L
        @Volatile var token = "fixture-token"
        @Volatile private var first = ""
        val released = CopyOnWriteArrayList<String>()
        val questions = AtomicInteger()
        val starts: MutableSet<String> = ConcurrentHashMap.newKeySet()
        private val answers: (OkHttpClient.Builder) -> Unit = { http ->
            http.addInterceptor { chain ->
                val request = chain.request()
                fun hold(done: () -> Boolean) { while (!done()) { if (chain.call().isCanceled()) throw IOException("Canceled"); Thread.sleep(10) } }
                if (silent) { waiting.incrementAndGet(); hold { !silent || over } }
                fun answer(value: JSONObject) = Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("Synthetic")
                    .body(value.toString().toResponseBody("application/json".toMediaType())).build()
                when {
                    request.url.encodedPath == "/api/plugins/beacon/mobile/voice-settings" -> {
                        questions.incrementAndGet()
                        hold { key != null || over }
                        answer(json("providers" to JSONArray().put(json("id" to provider, "key_source" to key.orEmpty()))))
                    }
                    shared != null && request.url.encodedPath == "/api/plugins/beacon/mobile/assistant-conversation" && request.method == "PUT" -> {
                        named = SystemClock.uptimeMillis()
                        hold { tells || over }
                        told.incrementAndGet()
                        answer(json("registered" to true, "conversation_id" to shared))
                    }
                    request.url.encodedPath == "/api/plugins/beacon/mobile/calls" && request.method == "POST" -> {
                        val id = JSONObject(Buffer().also { request.body!!.writeTo(it) }.readUtf8()).getString("client_request_id")
                        if (starts.isEmpty()) first = id
                        starts += id
                        hold { over || admitsAll || admitsFirst && id == first }
                        if (over) throw IOException("The case is over")
                        answer(json("call_id" to "ended-call", "conversation_id" to "chat-a", "profile" to fixture.scope.profile, "provider" to provider,
                            "transport" to "${provider}_live_direct", "voice_token" to token))
                    }
                    request.url.encodedPath.startsWith("/api/plugins/beacon/mobile/calls/") && request.method == "DELETE" -> {
                        Thread.sleep(takesBackMs)
                        released += request.url.encodedPath.substringAfterLast('/')
                        answer(JSONObject())
                    }
                    else -> chain.proceed(request)
                }
            }
            fixture.configureHttp(http)
        }
        val client = BeaconClient(fixture.client.auth, null, fixture, configureHttp = answers)
        /** The client the app makes for its own connection. */
        fun clientFor(auth: AuthContext, store: AuthStore) = BeaconClient(auth, store, fixture, persistContext = false, configureHttp = answers)
    }

    /** Stands in for Android's own microphone question: counts it, and answers when the case says so. */
    private class MicrophoneQuestion : ActivityResultRegistry(), ActivityResultRegistryOwner {
        val asked = CopyOnWriteArrayList<Int>()
        override val activityResultRegistry: ActivityResultRegistry get() = this
        override fun <I, O> onLaunch(requestCode: Int, contract: ActivityResultContract<I, O>, input: I, options: ActivityOptionsCompat?) {
            if (contract is ActivityResultContracts.RequestPermission) asked += requestCode
        }
        fun answer(allowed: Boolean) { check(dispatchResult(asked.last(), allowed)) }
    }

    @Suppress("UNCHECKED_CAST")
    private val calls get() = CallController::class.java.getDeclaredField("_state").apply { isAccessible = true }.get(app.calls) as MutableStateFlow<CallState>
    /** Whether a start still runs; the app of the red run keeps it as an [AtomicBoolean]. */
    private val starting get() = CallController::class.java.getDeclaredField("starting").apply { isAccessible = true }.get(app.calls)
        .let { if (it is AtomicBoolean) it.get() else (it as MutableStateFlow<*>).value == true }
    private val microphoneAllowed get() = ContextCompat.checkSelfPermission(app, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun field(vm: BeaconViewModel, name: String) = BeaconViewModel::class.java.getDeclaredField(name).apply { isAccessible = true }

    private fun show(vm: BeaconViewModel, fixture: NativeExperienceFixture, id: String) {
        field(vm, "sourceScope").set(vm, fixture.scope.session(id))
        val snapshot = fixture.snapshot(id).apply { remove("runtime_session_id") }
        vm.chatFlow.value = ChatState(sessionId = id, title = "Travel planning", raw = snapshot, projectionReady = true,
            messages = snapshot.rows("messages").mapIndexed { index, row -> Message.from(row, index, id) })
    }

    /** A phone without a voice key, signed in to a synthetic Hermes (at [silent]'s address when given); puts everything back at the end. */
    private fun withHermes(silent: ServerSocket? = null, block: (NativeExperienceFixture, Hermes) -> Unit) {
        check(!app.calls.state.value.active && app.calls.service == null) { "Never replace an active real call" }
        val voice = VoiceKeyStore(app)
        val provider = voice.settings("default").provider
        assumeFalse("needs a phone without a voice key", voice.hasKey(provider))
        val flags = app.getSharedPreferences(VoiceKeyStore.PREFS, Context.MODE_PRIVATE)
        val priorFlags = flags.getString("hermes-keys", null)
        val priorPreferences = runBlocking { app.preferences.data.first() }
        val priorCall = app.calls.state.value
        val fixture = if (silent == null) NativeExperienceFixture() else NativeExperienceFixture(origin = "https://127.0.0.1:${silent.localPort}")
        val hermes = Hermes(fixture, provider)
        try {
            // Nothing is known about this Hermes' keys yet; the write also ends a silence that an earlier case left.
            voice.rememberHermesKeySources(fixture.scope.profile, json("providers" to JSONArray()))
            flags.edit().remove("hermes-keys").commit()
            runBlocking {
                app.preferences.edit { it[stringPreferencesKey("origin")] = "" }
                app.auth.persist(fixture.client.auth)
            }
            block(fixture, hermes)
        } finally {
            compose.runOnUiThread { app.calls.hangup() }
            hermes.over = true
            val end = SystemClock.uptimeMillis() + 20_000
            while ((starting || app.calls.service != null) && SystemClock.uptimeMillis() < end) Thread.sleep(50)
            compose.runOnUiThread { calls.value = priorCall; hermes.client.closeNative(); fixture.client.closeNative(); app.calls.ownerScope = null }
            compose.runOnUiThread { anotherStore.clear() }
            forgetOpenBeaconChats()
            runBlocking {
                listOf("pending", "draft").forEach { app.cache.delete(fixture.scope.session("chat-a"), it) }
                app.cache.delete(fixture.scope, "beacon-session"); app.auth.remove(fixture.scope.origin); app.preferences.updateData { priorPreferences }
            }
            flags.edit().putString("hermes-keys", priorFlags).commit()
        }
    }

    /** [vm] signed in to [hermes], with one chat open: in the Chat tab, or as the Beacon tab's own chat while the phone is still [reconnecting]. */
    private fun openChat(vm: BeaconViewModel, fixture: NativeExperienceFixture, hermes: Hermes, reconnecting: Boolean = false) {
        field(vm, "originGeneration").set(vm, 100)
        field(vm, "client").set(vm, if (reconnecting) null else hermes.client)
        field(vm, "cachedOwnerScope").set(vm, fixture.scope)
        app.calls.ownerScope = fixture.scope
        vm.appFlow.value = AppState(origin = if (reconnecting) "" else fixture.scope.origin, owner = fixture.scope.owner, profile = fixture.scope.profile, authenticated = true,
            connected = !reconnecting, loading = reconnecting, restoringSession = false, tab = if (reconnecting) "Beacon" else "Chat",
            bootstrap = json("optional_features" to json("plugin" to "available")))
        show(vm, fixture, "chat-a")
    }

    /**
     * That chat on screen with the Call button ready. Still [reconnecting] it waits up to 15 s; with no address in the app's state it opens no connection
     * by itself. From here on the screen's own clock moves only when the case moves it.
     */
    private fun withChat(reconnecting: Boolean = false, microphone: MicrophoneQuestion? = null, silent: ServerSocket? = null,
        block: (BeaconViewModel, NativeExperienceFixture, Hermes) -> Unit) = withHermes(silent) { fixture, hermes ->
        val store = ViewModelStore()
        val saved = SavedStateHandle()
        try {
            lateinit var vm: BeaconViewModel
            compose.runOnUiThread { vm = ViewModelProvider(store, viewModelFactory { initializer { BeaconViewModel(app, saved) } })[BeaconViewModel::class.java] }
            compose.waitUntil(15_000) { vm.ui.value.origin.isBlank() && !vm.ui.value.restoringSession }
            compose.runOnIdle {
                if (reconnecting) {
                    saved["beacon:${fixture.scope.key}"] = "chat-a"
                    @Suppress("UNCHECKED_CAST")
                    (field(vm, "registeredAssistantChats").get(vm) as MutableSet<String>).add(fixture.scope.session("chat-a").key)
                }
                openChat(vm, fixture, hermes, reconnecting)
            }
            compose.setContent {
                CompositionLocalProvider(LocalActivityResultRegistryOwner provides (microphone ?: compose.activity)) {
                    NativeLocalization("en") { BeaconTheme(dark = dark) {
                        CompositionLocalProvider(LocalAssistantName provides "Beacon", LocalBeaconSettings provides JSONObject()) {
                            Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).safeDrawingPadding()) {
                                val kept = rememberSaveableStateHolder()
                                if (shown) kept.SaveableStateProvider("chat") { ChatScreen(vm, beacon = reconnecting) }
                            }
                        }
                    } }
                }
            }
            compose.waitUntil(15_000) { drawn(isEnabled()) }
            compose.mainClock.autoAdvance = false
            block(vm, fixture, hermes)
        } finally { compose.runOnUiThread { app.calls.hangup(); store.clear() } }
    }

    /** That chat in Beacon's own activity, so its lock, its leaving and its being made new are the real ones. */
    private fun inBeacon(block: (ActivityScenario<BeaconActivity>, BeaconViewModel, Hermes) -> Unit) = withHermes { fixture, hermes ->
        compose.mainClock.autoAdvance = false
        ActivityScenario.launch(BeaconActivity::class.java).use { beacon ->
            lateinit var vm: BeaconViewModel
            beacon.onActivity { vm = ViewModelProvider(it)[BeaconViewModel::class.java] }
            await("Beacon has started", each = { frames(1) }) { vm.ui.value.origin.isBlank() && !vm.ui.value.restoringSession }
            compose.runOnUiThread { openChat(vm, fixture, hermes) }
            await("the Call button is ready", each = { frames(1) }) { drawn(isEnabled()) }
            try { block(beacon, vm, hermes) } finally { compose.runOnUiThread { app.calls.hangup() } }
        }
    }
    /** A tap for TalkBack's sake: Beacon's opening may still lie over the button. */
    private fun tapInBeacon() { compose.onNodeWithTag("chat-call-beacon").performSemanticsAction(SemanticsActions.OnClick) }

    private fun drawn(also: SemanticsMatcher) = compose.onAllNodes(hasTestTag("chat-call-beacon") and also).fetchSemanticsNodes().isNotEmpty()
    private val named = hasContentDescription("Call Beacon in this chat")
    /** The mark as the button's state, or as its name (the app before row 497's second round), so a red run fails for its own reason. */
    private fun connecting() = drawn(hasStateDescription("Connecting") or hasContentDescription("Connecting"))
    private fun plain() = drawn(named and isEnabled()) && !connecting()
    private fun tap() { compose.onNodeWithTag("chat-call-beacon").performClick() }

    /** What unfolding or turning the phone does to the screen: it goes, and a new one comes with what the old one had saved. The app's state stays. */
    private fun makeScreenNew() {
        compose.runOnUiThread { shown = false }
        frames(2)
        assertTrue("the old screen is gone", compose.onAllNodes(hasTestTag("chat-call-beacon")).fetchSemanticsNodes().isEmpty())
        compose.runOnUiThread { shown = true }
        frames(2)
    }

    private fun connected(vm: BeaconViewModel, fixture: NativeExperienceFixture, hermes: Hermes) = compose.runOnUiThread {
        field(vm, "client").set(vm, hermes.client)
        vm.appFlow.value = vm.ui.value.copy(origin = fixture.scope.origin, connected = true, loading = false)
    }

    /** [vm] can make a connection of its own: the sign-in is saved, and what it connects to is [hermes]. */
    private fun canConnect(vm: BeaconViewModel, fixture: NativeExperienceFixture, hermes: Hermes) {
        val scope = fixture.scope
        fixture.currentRefreshToken = "kept-refresh"
        runBlocking {
            app.preferences.edit { it.remove(stringPreferencesKey("assistant_return")) }
            app.auth.persist(fixture.client.auth.copy(bearer = NativeBearerRecord("kept-access", "kept-refresh", 2_000_000_000L, scope.origin, scope.owner,
                scope.profile, scope.nativeProvider, issuedAt = 200)))
        }
        compose.runOnUiThread {
            vm.profileSwitchClientFactoryForTest = { auth -> hermes.clientFor(auth, app.auth) }
            field(vm, "cachedOwnerAdmission").set(vm, app.auth.read(scope.origin).signInAdmission)
        }
    }

    /** For a second no call beyond the [before] ones starts and nothing is said. */
    private fun assertNothingStarts(vm: BeaconViewModel, hermes: Hermes, before: Int = 0) = eachFrame(50) {
        Thread.sleep(20)
        assertTrue("no call starts", hermes.starts.size == before && !app.calls.state.value.active)
        assertEquals("and nothing is said", "", vm.ui.value.notice + vm.ui.value.error)
    }

    /** The owner ends a call whose start Hermes still holds: the button is back at once. */
    private fun endWhileHermesHoldsTheStart(hermes: Hermes) {
        hermes.key = "hermes"
        tap()
        await("Hermes is asked for the call", each = { frames(1) }) { hermes.starts.size == 1 && app.calls.state.value.active }
        compose.runOnUiThread { app.calls.hangup() }
        await("the message box is back", each = { frames(1) }) { drawn(isEnabled()) }
        frames(20)
        assertTrue("after End the button is back at once", plain())
        assertTrue("although Hermes still holds the start", starting)
    }

    /** After End, a second press waits; [end] ends it too. Hermes then admits the ended call: it is given back, and no other one starts. */
    private fun assertTheWaitingPressEnds(end: (BeaconViewModel, NativeExperienceFixture) -> Unit) {
        assumeTrue("needs --grant-mic", microphoneAllowed)
        withChat { vm, fixture, hermes ->
            endWhileHermesHoldsTheStart(hermes)
            tap()
            frames(20)
            assertTrue("the second press waits", connecting())
            compose.runOnUiThread { end(vm, fixture) }
            hermes.admitsFirst = true
            await("the ended call is given back", each = { frames(1) }) { hermes.released.isNotEmpty() }
            assertNothingStarts(vm, hermes, before = 1)
        }
    }

    /** Beacon leaves the screen ([leftAgo] ms ago, when given), [meanwhile] happens, and it comes back when the tap is [tappedAgo] ms old. */
    private fun away(vm: BeaconViewModel, tappedAgo: Long, leftAgo: Long? = null, meanwhile: () -> Unit) {
        // As BeaconActivity does it; the app of the red run is told nothing.
        val inSight = BeaconViewModel::class.java.methods.firstOrNull { it.name == "shown" }
        compose.runOnUiThread { inSight?.invoke(vm, false) }
        compose.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
        meanwhile()
        compose.runOnUiThread {
            if (inSight != null) field(vm, "callTappedAt").setLong(vm, SystemClock.elapsedRealtime() - tappedAgo)
            // The app of the red run keeps no such time.
            if (leftAgo != null) BeaconViewModel::class.java.declaredFields.firstOrNull { it.name == "leftAt" }?.apply { isAccessible = true }?.setLong(vm, SystemClock.elapsedRealtime() - leftAgo)
            inSight?.invoke(vm, true)
        }
        compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
    }

    /** Moves the screen's own clock by [count] frames of 16 ms. */
    private fun frames(count: Int) { compose.mainClock.advanceTimeBy(count * 16L); compose.waitForIdle() }
    private fun eachFrame(count: Int, look: () -> Unit) = repeat(count) { frames(1); look() }

    /** Real time passes until [done]; the screen's own clock moves only in [each]. */
    private fun await(what: String, each: () -> Unit = {}, done: () -> Boolean) {
        val end = SystemClock.uptimeMillis() + 15_000
        while (!done()) { assertTrue("$what, in time", SystemClock.uptimeMillis() < end); each(); Thread.sleep(20) }
    }

    /** The mark comes 200 ms after the tap: not in the first 9 frames (144 ms), surely after 18 (288 ms). */
    private fun assertMarkComesLate() {
        eachFrame(9) { assertFalse("no mark yet", connecting()) }
        frames(9)
        assertTrue("the button says Connecting", connecting())
    }

    /** From the mark until the call is up the button never looks idle, and then it is gone with the call's window. */
    private fun assertMarkHoldsUntilTheCallIsUp() {
        await("the call is up", each = {
            frames(1)
            val marked = connecting()
            assertTrue("the mark stays until the call is up", marked || app.calls.state.value.active)
        }) { app.calls.state.value.active }
        await("the button leaves", each = { frames(1) }) { !drawn(isEnabled()) && !connecting() }
    }

    private fun shot(name: String) {
        compose.waitForIdle()
        SystemClock.sleep(300)
        val dir = File(app.getExternalFilesDir(null), "calls-c3").apply { mkdirs() }
        InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot()?.let { picture ->
            File(dir, "497-$name.png").outputStream().use { picture.compress(Bitmap.CompressFormat.PNG, 100, it) }
        }
    }

    @Test fun aSecondTapStartsNothingAndSaysNothing() {
        assumeTrue("needs --grant-mic", microphoneAllowed)
        withChat { vm, _, hermes ->
            tap()
            await("the first tap asks Hermes for a key") { hermes.questions.get() == 1 }
            Thread.sleep(100)
            tap()
            Thread.sleep(300)
            hermes.key = "hermes"
            await("the call starts", each = { frames(1) }) { hermes.starts.isNotEmpty() }
            eachFrame(50) {
                assertEquals("nothing is said over the starting call", "", vm.ui.value.notice + vm.ui.value.error)
                Thread.sleep(20)
            }
            assertEquals("one call", 1, hermes.starts.size)
            assertEquals("one question for a key", 1, hermes.questions.get())
        }
    }

    @Test fun whileHermesIsSilentTheButtonSaysConnectingAndLeavingTheChatEndsThePress() {
        assumeTrue("needs --grant-mic", microphoneAllowed)
        withChat { vm, fixture, hermes ->
            tap()
            await("the tap asks Hermes for a key") { hermes.questions.get() == 1 }
            // Within the 4 s after which a silent Hermes lets the call start: no pictures here.
            assertMarkComesLate()
            compose.runOnUiThread { show(vm, fixture, "chat-b") }
            frames(5)
            assertTrue("another chat can be called", plain())
            compose.runOnUiThread { show(vm, fixture, "chat-a") }
            frames(20)
            assertTrue("back in the chat, the press is over", plain())
            hermes.key = "hermes"
            assertNothingStarts(vm, hermes)
            tap()
            await("the button works again", each = { frames(1) }) { hermes.starts.size == 1 }
        }
    }

    @Test fun aCallAskedForInAnotherChatIsThatChatsCall() {
        assumeTrue("needs --grant-mic", microphoneAllowed)
        withChat { vm, fixture, hermes ->
            tap()
            await("the first chat's tap asks Hermes for a key") { hermes.questions.get() == 1 }
            compose.runOnUiThread { show(vm, fixture, "chat-b") }
            frames(5)
            tap()
            await("so does the second chat's") { hermes.questions.get() == 2 }
            hermes.key = "hermes"
            await("a call starts", each = { frames(1) }) { hermes.starts.isNotEmpty() }
            eachFrame(50) {
                Thread.sleep(20)
                assertEquals("it is the second chat's", "chat-b", app.calls.state.value.conversationScope?.session)
                assertEquals("nothing is said", "", vm.ui.value.notice + vm.ui.value.error)
            }
            assertEquals("one call", 1, hermes.starts.size)
        }
    }

    @Test fun afterEndTheNextTapWaitsForTheEndedStartAndThenCalls() {
        assumeTrue("needs --grant-mic", microphoneAllowed)
        withChat { vm, _, hermes ->
            endWhileHermesHoldsTheStart(hermes)
            tap()
            frames(20)
            assertTrue("the next press says Connecting", connecting())
            tap()
            eachFrame(25) { Thread.sleep(20) }
            assertEquals("it waits: no second start beside the ended one", 1, hermes.starts.size)
            assertTrue("and still says so", connecting())
            hermes.admitsFirst = true
            fun quiet() {
                assertFalse("the ended call never shows", app.calls.state.value.callId == "ended-call")
                assertEquals("nothing is said", "", vm.ui.value.notice + vm.ui.value.error)
            }
            await("the new call starts and the ended one is given back", each = { frames(1); quiet() }) { hermes.starts.size == 2 && hermes.released.isNotEmpty() }
            eachFrame(50) { Thread.sleep(20); quiet() }
            assertTrue("the new call is on its way", app.calls.state.value.active)
            assertEquals("one new call, whatever the third tap", 2, hermes.starts.size)
            assertEquals(listOf("ended-call"), hermes.released.toList())
        }
    }

    /** Hermes stays silent after End: the next press waits no longer than one answer may take and says why; a tap once Hermes answers again calls. */
    @Test fun afterEndTheNextTapSaysSoWhenHermesStaysSilent() {
        assumeTrue("needs --grant-mic", microphoneAllowed)
        withChat { vm, _, hermes ->
            endWhileHermesHoldsTheStart(hermes)
            tap()
            frames(20)
            assertTrue("the next press says Connecting", connecting())
            val end = SystemClock.uptimeMillis() + 17_000
            while (vm.ui.value.notice.isBlank() && SystemClock.uptimeMillis() < end) { frames(1); Thread.sleep(20) }
            assertEquals("why it does not call", callText(app, CALL_HERMES_NO_ANSWER), vm.ui.value.notice)
            frames(20)
            assertTrue("the button is back", plain())
            assertEquals("no second start beside the ended one", 1, hermes.starts.size)
            compose.runOnUiThread { vm.notice("") }
            hermes.admitsFirst = true
            await("the ended call is given back", each = { frames(1) }) { hermes.released.isNotEmpty() }
            tap()
            await("the third tap calls", each = { frames(1) }) { hermes.starts.size == 2 && app.calls.state.value.active }
            assertEquals("and nothing more is said", "", vm.ui.value.notice + vm.ui.value.error)
        }
    }

    @Test fun afterEndLeavingTheChatEndsThePressThatWaits() = assertTheWaitingPressEnds { vm, fixture -> show(vm, fixture, "chat-b") }

    @Test fun afterEndAnotherEndEndsThePressThatWaits() = assertTheWaitingPressEnds { _, _ -> app.calls.hangup() }

    @Test fun aPressLeftForLessThanTenSecondsCallsOnReturnAndNotBefore() {
        assumeTrue("needs --grant-mic", microphoneAllowed)
        withChat { vm, _, hermes ->
            tap()
            await("the tap asks Hermes for a key") { hermes.questions.get() == 1 }
            away(vm, tappedAgo = 9_900) {
                hermes.key = "hermes"
                Thread.sleep(1_500)
                assertTrue("no call while Beacon is out of sight", hermes.starts.isEmpty() && !app.calls.state.value.active)
            }
            await("back in time, the call starts", each = { frames(1) }) { hermes.starts.size == 1 }
        }
    }

    @Test fun onTheBeaconTabAPressLeftForTenSecondsEndsWithoutAWord() {
        assumeTrue("needs --grant-mic", microphoneAllowed)
        withChat(reconnecting = true) { vm, fixture, hermes ->
            tap()
            assertMarkComesLate()
            away(vm, tappedAgo = 10_000) {
                hermes.key = "hermes"
                connected(vm, fixture, hermes)
                val end = SystemClock.uptimeMillis() + 15_000
                while (vm.voiceCallRequest.value == null) { assertTrue("the call is handed to the chat, in time", SystemClock.uptimeMillis() < end); Thread.sleep(20) }
            }
            assertNothingStarts(vm, hermes)
            assertTrue("the button is back", plain())
        }
    }

    /** A widget or a tile asks while Beacon is out of sight or locked: nobody left that press. */
    @Test fun aCallAskedForWhileBeaconIsOutOfSightStartsOnReturnHoweverLate() {
        assumeTrue("needs --grant-mic", microphoneAllowed)
        withChat(reconnecting = true) { vm, fixture, hermes ->
            away(vm, tappedAgo = 12_000, leftAgo = 13_000) {
                hermes.key = "hermes"
                compose.runOnUiThread { vm.callBeacon() }
                connected(vm, fixture, hermes)
                val end = SystemClock.uptimeMillis() + 15_000
                while (vm.voiceCallRequest.value == null) { assertTrue("the call is handed to the chat, in time", SystemClock.uptimeMillis() < end); Thread.sleep(20) }
                assertTrue("no call while Beacon is out of sight", hermes.starts.isEmpty() && !app.calls.state.value.active)
            }
            await("back in Beacon, the call starts", each = { frames(1) }) { hermes.starts.size == 1 }
        }
    }

    /** Folded, the list stands over the Beacon chat that was open last: its Call button leads to the call, not to a bar over the list. */
    @Test fun callFromTheListOverTheBeaconChatLeavesTheList() = withChat(reconnecting = true) { vm, _, _ ->
        compose.runOnUiThread { vm.toggleSessions(true) }
        assertTrue("the list stands over the Beacon chat", vm.ui.value.showSessions && vm.ui.value.tab == "Beacon")
        compose.runOnUiThread { vm.callBeacon() }
        await("the list goes at the tap", each = { frames(1) }) { !vm.ui.value.showSessions }
    }

    /** Unfolded, the drawer's Call button stays beside the call. With a phone key the start has returned by then, so no press is on its way any more. */
    @Test fun callFromTheDrawerSaysNothingOverTheCallThatIsUp() {
        assumeTrue("needs --grant-mic", microphoneAllowed)
        withChat(reconnecting = true) { vm, fixture, hermes ->
            hermes.key = "hermes"
            connected(vm, fixture, hermes)
            compose.runOnUiThread { calls.value = CallState(true, "connecting", startedAt = System.currentTimeMillis(), conversationScope = hermes.client.scope.session("chat-a")) }
            frames(5)
            compose.runOnUiThread { vm.callBeacon() }
            fun quiet() = assertEquals("nothing is said over the call", "", vm.ui.value.notice + vm.ui.value.error)
            await("the press reaches the chat, which takes it", each = { frames(1); quiet() }) {
                (field(vm, "beaconCallPhase").get(vm) as MutableStateFlow<*>).value.toString() == "Watching" && vm.voiceCallRequest.value == null
            }
            eachFrame(50) { Thread.sleep(20); quiet() }
            assertTrue("the call is still up, and no other one starts", app.calls.state.value.active && hermes.starts.isEmpty())
        }
    }

    /** This phone's Beacon chat is new, and Hermes names another phone's after [call]: the chat and its call stay, and the next opening asks Hermes again. */
    private fun assertBeaconsChatStays(call: (Hermes) -> Unit) {
        assumeTrue("needs --grant-mic", microphoneAllowed)
        withChat(reconnecting = true) { vm, fixture, hermes ->
            hermes.shared = "chat-b"
            @Suppress("UNCHECKED_CAST")
            val known = field(vm, "registeredAssistantChats").get(vm) as MutableSet<String>
            val own = fixture.scope.session("chat-a").key
            compose.runOnUiThread { known.remove(own) }
            connected(vm, fixture, hermes)
            compose.runOnUiThread { vm.openBeacon() }
            await("Beacon opens and names its chat to Hermes", each = { frames(1) }) { own in known && !vm.ui.value.beaconOpening && plain() }
            call(hermes)
            frames(20)
            fun callOn() = connecting() || app.calls.state.value.active
            assertTrue("the call is on its way or up", callOn())
            // Hermes has 5 s for this answer; an answer the app no longer waits for is not counted.
            hermes.tells = true
            await("Hermes names the other chat", each = { frames(1) }) { hermes.told.get() == 1 }
            await("the app has read it", each = { frames(1) }) { own !in known || fixture.scope.session("chat-b").key in known }
            eachFrame(25) {
                Thread.sleep(20)
                assertTrue("Beacon's chat stays", vm.isBeaconConversation())
                assertTrue("and its call with it", callOn())
            }
            // Its press asks Hermes for a voice key for 4 s and then for the call; Beacon's chat is still the one with the call.
            hermes.key = "hermes"
            await("the call is up", each = { frames(1); assertTrue("Beacon's chat stays until the call is up", vm.isBeaconConversation()) }) { app.calls.state.value.active }
            compose.runOnUiThread { app.calls.hangup() }
            await("after End the button is back", each = { frames(1) }) { plain() }
            val told = hermes.told.get()
            compose.runOnUiThread { vm.openBeacon() }
            await("the next opening asks Hermes again", each = { frames(1) }) { hermes.told.get() > told }
        }
    }

    /** The Beacon tab as he finds it when he opens it. */
    private fun opened(vm: BeaconViewModel): ChatState {
        lateinit var opening: Job
        compose.runOnUiThread { opening = vm.openAssistant() }
        await("the Beacon tab opens", each = { frames(1) }) { opening.isCompleted && !vm.ui.value.beaconOpening && vm.chat.value.projectionReady }
        assertEquals("Beacon", vm.ui.value.tab)
        return vm.chat.value
    }

    /** This phone's Beacon chat has his words in it when Hermes names another phone's, and the phone has saved that one. */
    private fun withAnotherPhonesChatSaved(test: (vm: BeaconViewModel, fixture: NativeExperienceFixture, hermes: Hermes, words: List<String>) -> Unit) =
        withChat(reconnecting = true) { vm, fixture, hermes ->
            hermes.shared = "chat-b"
            @Suppress("UNCHECKED_CAST")
            compose.runOnUiThread { (field(vm, "registeredAssistantChats").get(vm) as MutableSet<String>).remove(fixture.scope.session("chat-a").key) }
            connected(vm, fixture, hermes)
            val own = opened(vm)
            assertEquals("chat-a", own.sessionId)
            assertTrue("his words are in it", own.messages.isNotEmpty())
            hermes.tells = true
            await("the phone saves the chat Hermes names", each = { frames(1) }) { runBlocking { app.cache.read(fixture.scope, "beacon-session") } == "chat-b" }
            frames(10)
            test(vm, fixture, hermes, own.messages.map { it.text })
        }

    private fun assertHisWordsAreThere(moment: String, vm: BeaconViewModel, words: List<String>) {
        val beacon = opened(vm)
        assertEquals("$moment the Beacon tab is still in his chat", "chat-a", beacon.sessionId)
        assertTrue("$moment his words are there", beacon.messages.map { it.text }.containsAll(words))
    }

    /** The Beacon tab has just opened this phone's new, empty chat, and Hermes has not answered which chat is the account's. */
    private fun withBeaconsNewChat(test: (vm: BeaconViewModel, fixture: NativeExperienceFixture, hermes: Hermes) -> Unit) = withChat(reconnecting = true) { vm, fixture, hermes ->
        hermes.shared = "chat-b"
        fixture.sessions.getValue("chat-a").put("messages", JSONArray())
        compose.runOnUiThread {
            show(vm, fixture, "chat-a")
            @Suppress("UNCHECKED_CAST")
            (field(vm, "registeredAssistantChats").get(vm) as MutableSet<String>).remove(fixture.scope.session("chat-a").key)
        }
        connected(vm, fixture, hermes)
        val own = opened(vm)
        assertEquals("chat-a", own.sessionId)
        assertTrue("the chat is new", own.messages.isEmpty())
        test(vm, fixture, hermes)
    }

    /** An answer the phone no longer waits for would change nothing and prove nothing. */
    private fun hermesNamesTheOtherChat(hermes: Hermes) {
        hermes.tells = true
        await("Hermes names the other chat", each = { frames(1) }) { hermes.told.get() == 1 }
        assertTrue("while the phone still waits for it", SystemClock.uptimeMillis() - hermes.named < 4_500)
    }

    /** Row 505, his words not sent yet: the chat is new and empty, so Hermes' answer swapped it for another phone's chat while he typed. */
    @Test fun wordsHeHasNotSentKeepBeaconsNewChatOpen() = withBeaconsNewChat { vm, _, hermes ->
        compose.runOnUiThread { vm.composer(TextFieldValue("A table for six")) }
        hermesNamesTheOtherChat(hermes)
        eachFrame(50) {
            Thread.sleep(20)
            assertEquals("Beacon's chat stays", "chat-a", vm.chat.value.sessionId)
            assertEquals("with his words in the box", "A table for six", vm.composer.value.text)
        }
        compose.runOnUiThread { vm.composer(TextFieldValue()) }
        opened(vm)
        await("once they are gone, the next opening takes the chat Hermes names", each = { frames(1) }) { vm.chat.value.sessionId == "chat-b" }
    }

    /** Row 505: he pressed Send in the new chat and the screen jumped to another phone's chat, away from his message. */
    @Test fun aMessageOnItsWayKeepsBeaconsNewChatOpen() = withBeaconsNewChat { vm, fixture, hermes ->
        fixture.holdPromptAcknowledgement = true
        compose.runOnUiThread { vm.composer(TextFieldValue("A table for six")); vm.send() }
        await("his message is on its way", each = { frames(1) }) {
            vm.chat.value.uncertain.isNotBlank() && vm.composer.value.text.isEmpty() && fixture.requests.any { it.optString("method") == "prompt.submit" }
        }
        assertTrue("the chat itself is still empty", vm.chat.value.messages.isEmpty())
        hermesNamesTheOtherChat(hermes)
        eachFrame(50) {
            Thread.sleep(20)
            assertEquals("Beacon's chat stays", "chat-a", vm.chat.value.sessionId)
            assertTrue("with his message on its way", vm.chat.value.uncertain.isNotBlank())
        }
    }

    /** Row 505: he looked at another chat before Hermes answered, and his Beacon chat was swapped for another phone's unseen. */
    @Test fun aChatHeHasLeftIsNotSwappedUnseen() = withChat(reconnecting = true) { vm, fixture, hermes ->
        hermes.shared = "chat-b"
        val own = fixture.scope.session("chat-a").key
        @Suppress("UNCHECKED_CAST")
        val known = field(vm, "registeredAssistantChats").get(vm) as MutableSet<String>
        compose.runOnUiThread { known.remove(own) }
        connected(vm, fixture, hermes)
        val words = opened(vm).messages.map { it.text }
        assertTrue("his words are in it", words.isNotEmpty())
        compose.runOnUiThread { vm.appFlow.value = vm.ui.value.copy(tab = "Chat"); show(vm, fixture, "chat-b") }
        hermesNamesTheOtherChat(hermes)
        await("the app has read it", each = { frames(1) }) { own !in known || fixture.scope.session("chat-b").key in known }
        assertHisWordsAreThere("Back from another chat", vm, words)
        await("this opening asks Hermes again", each = { frames(1) }) { hermes.told.get() == 2 }
        eachFrame(50) {
            Thread.sleep(20)
            assertEquals("his chat stays", "chat-a", vm.chat.value.sessionId)
        }
    }

    private val anotherStore = ViewModelStore()

    /** Another model of the app with no chat open, connected: the side button's, or the one of a new start. */
    private fun anotherModel(fixture: NativeExperienceFixture, hermes: Hermes): BeaconViewModel {
        lateinit var vm: BeaconViewModel
        compose.runOnUiThread { vm = ViewModelProvider(anotherStore, viewModelFactory { initializer { BeaconViewModel(app, SavedStateHandle()) } })[BeaconViewModel::class.java] }
        await("the other model is there", each = { frames(1) }) { vm.ui.value.origin.isBlank() && !vm.ui.value.restoringSession }
        compose.runOnUiThread {
            openChat(vm, fixture, hermes, reconnecting = true)
            field(vm, "sourceScope").set(vm, null)
            vm.chatFlow.value = ChatState()
        }
        connected(vm, fixture, hermes)
        return vm
    }

    /** As a new start finds it: nothing in the app's memory. An app from before row 505 keeps nothing there. */
    private fun forgetOpenBeaconChats() {
        runCatching { (ProjectionCache::class.java.getDeclaredField("openBeaconChats").apply { isAccessible = true }.get(app.cache) as MutableMap<*, *>).clear() }
    }

    /** Row 505: his first words went into a new Beacon chat, Hermes named another phone's, and the next opening of the tab showed that one: his words were gone. */
    @Test fun hisWordsStayOnTheBeaconTabWhenHermesNamesAnotherPhonesChat() = withAnotherPhonesChatSaved { vm, _, _, words ->
        assertHisWordsAreThere("Opened again,", vm, words)
    }

    @Test fun hisWordsStayAfterAReconnect() = withAnotherPhonesChatSaved { vm, fixture, hermes, words ->
        canConnect(vm, fixture, hermes)
        lateinit var connecting: Job
        compose.runOnUiThread {
            field(vm, "client").set(vm, null)
            vm.appFlow.value = vm.ui.value.copy(connected = false)
            connecting = vm.connect(fixture.scope.origin)
        }
        await("Beacon is connected again", each = { frames(1) }) { connecting.isCompleted && vm.ui.value.connected && !vm.ui.value.loading }
        assertHisWordsAreThere("After a reconnect,", vm, words)
    }

    @Test fun theSideButtonOpensTheChatWithHisWordsToo() = withAnotherPhonesChatSaved { _, fixture, hermes, words ->
        val told = hermes.told.get()
        val side = anotherModel(fixture, hermes)
        assertHisWordsAreThere("At the side button,", side, words)
        await("Hermes names the other chat here too", each = { frames(1) }) { hermes.told.get() > told }
        frames(10)
        assertHisWordsAreThere("Opened again at the side button,", side, words)
    }

    /** Guard: the chat Hermes names is only put off. */
    @Test fun theNextStartOpensTheChatHermesNames() = withAnotherPhonesChatSaved { _, fixture, hermes, _ ->
        forgetOpenBeaconChats()
        assertEquals("chat-b", opened(anotherModel(fixture, hermes)).sessionId)
    }

    @Test fun aNoticeOfTheOtherPhonesChatOpensThatChatAndBeaconKeepsHis() = withAnotherPhonesChatSaved { vm, fixture, hermes, words ->
        tapNotice(vm, fixture, hermes, "chat-b") {
            await("the notice opens its own chat", each = { frames(1) }) { vm.chat.value.sessionId == "chat-b" && vm.chat.value.projectionReady }
        }
        assertHisWordsAreThere("After the notice,", vm, words)
    }

    /** Row 147: the chat list is the home page, and Beacon's own notice used to open its chat under it. */
    @Test fun aNoticeOfBeaconsOwnChatTakesTheListAway() = withAnotherPhonesChatSaved { vm, fixture, hermes, _ ->
        compose.runOnUiThread { vm.toggleSessions(true) }
        tapNotice(vm, fixture, hermes, "chat-a") {
            // His chat is open under the list already: only the list's going says that the notice has opened it.
            await("Beacon's chat is open and the list gone", each = { frames(1) }) {
                !vm.ui.value.showSessions && vm.ui.value.tab == "Beacon" && vm.chat.value.sessionId == "chat-a" && vm.chat.value.projectionReady
            }
        }
    }

    private fun tapNotice(vm: BeaconViewModel, fixture: NativeExperienceFixture, hermes: Hermes, session: String, opened: () -> Unit) {
        canConnect(vm, fixture, hermes)
        val scope = fixture.scope
        val source = "beacon-notice-505"
        val before = KeepConnectedService.clientFactoryForTest
        try {
            KeepConnectedService.clientFactoryForTest = { auth, store -> hermes.clientFor(auth, store) }
            assertTrue(app.push.bindKeepConnectedSource(scope, source))
            fixture.incomingNotification = json("seq" to 1, "event_id" to "notice505", "owner_id" to scope.owner, "profile" to scope.profile, "kind" to "completion",
                "state" to "finished", "source_ref" to source, "session_id" to session, "assistant_chat" to true, "reason" to "Done")
            compose.runOnUiThread { vm.handlePush(source, "notice505") }
            opened()
        } finally {
            KeepConnectedService.clientFactoryForTest = before
            app.getSharedPreferences("push-binding", Context.MODE_PRIVATE).edit().remove("source:" + source.digest()).commit()
        }
    }

    @Test fun onTheBeaconTabAnotherPhonesChatWaitsUntilThePressIsOver() = assertBeaconsChatStays { tap() }

    /** With a key on the phone the start returns at once: the call is up, and no press is on its way any more. */
    @Test fun onTheBeaconTabAnotherPhonesChatWaitsUntilTheCallIsOver() = assertBeaconsChatStays { hermes ->
        compose.runOnUiThread { calls.value = CallState(true, "listening", startedAt = System.currentTimeMillis(), conversationScope = hermes.client.scope.session("chat-a")) }
    }

    @Test fun aScreenMadeNewWhileTheCallIsOnItsWayKeepsIt() {
        assumeTrue("needs --grant-mic", microphoneAllowed)
        withChat { vm, _, hermes ->
            tap()
            await("the tap asks Hermes for a key") { hermes.questions.get() == 1 }
            assertMarkComesLate()
            makeScreenNew()
            // On a slow phone the 4 s for a silent Hermes may be over by now: then the call is up already.
            await("the new screen shows the button", each = { frames(1) }) { drawn(isEnabled()) || app.calls.state.value.active }
            assertTrue("it still says Connecting", connecting() || app.calls.state.value.active)
            hermes.key = "hermes"
            assertMarkHoldsUntilTheCallIsUp()
            await("Hermes is asked for the call", each = { frames(1) }) { hermes.starts.isNotEmpty() }
            makeScreenNew()
            eachFrame(50) {
                Thread.sleep(20)
                assertTrue("the call goes on in the next new screen", app.calls.state.value.active)
                assertEquals("nothing is said", "", vm.ui.value.notice + vm.ui.value.error)
            }
            assertEquals("one call", 1, hermes.starts.size)
            assertEquals("one question for a key", 1, hermes.questions.get())
        }
    }

    /**
     * Row 497: Hermes gives the call, but Android starts no service for it or no voice [token] comes with it. One [line] says so, once, however long Hermes
     * takes to take the call back, and the button is back. The next tap that fails says it again.
     */
    private fun assertNotStartedIsSaidOnce(line: String = callText(app, CALL_START_FAILED), token: String = "fixture-token", android: () -> ComponentName?) {
        assumeTrue("needs --grant-mic", microphoneAllowed)
        val base = ContextWrapper::class.java.getDeclaredField("mBase").apply { isAccessible = true }
        val phone = base.get(app) as Context
        withChat { vm, _, hermes ->
            val said = CopyOnWriteArrayList<String>()
            val listener = CoroutineScope(Dispatchers.Unconfined).launch { vm.ui.map { it.notice }.distinctUntilChanged().collect { if (it.isNotBlank()) said += it } }
            // The notice is gone again after every frame, so a line that comes up twice counts twice.
            fun frame() { frames(1); compose.runOnUiThread { vm.clearMessage() } }
            try {
                base.set(app, object : ContextWrapper(phone) { override fun startForegroundService(service: Intent): ComponentName? = android() })
                hermes.key = "hermes"
                hermes.admitsAll = true
                hermes.takesBackMs = 3_000
                hermes.token = token
                for (taps in 1..2) {
                    said.clear()
                    tap()
                    await("the call is given up and Hermes gets it back", each = ::frame) { hermes.released.size == taps }
                    repeat(50) { Thread.sleep(20); frame() }
                    assertEquals("the lines after tap $taps", listOf(line), said.toList())
                    assertTrue("the button is back", plain())
                }
            } finally { base.set(app, phone); listener.cancel() }
        }
    }

    @Test fun aCallAndroidDoesNotTakeIsSaidOnce() = assertNotStartedIsSaidOnce { null }

    @Test fun aCallAndroidRefusesIsSaidOnce() = assertNotStartedIsSaidOnce { throw IllegalStateException("Not allowed to start service") }

    @Test fun aCallHermesGivesWithoutAVoiceTokenIsSaidOnce() =
        assertNotStartedIsSaidOnce(serviceText(app, providerRejectionMessage(VoiceKeyStore(app).settings("default").provider, "")), token = "") { error("No service is asked for") }

    @Test fun aCallThatStartsAtOnceShowsNoMark() {
        assumeTrue("needs --grant-mic", microphoneAllowed)
        withChat { _, _, hermes ->
            hermes.key = "hermes"
            tap()
            // The screen's clock stays under 200 ms until the call is up, however slow this phone is; then the button leaves, still without a mark.
            var shown = 0
            await("the call is up", each = { if (shown++ < 6) frames(1); assertFalse("no mark before the call", connecting()) }) { app.calls.state.value.active }
            eachFrame(30) { assertFalse("no mark while the button leaves", connecting()) }
        }
    }

    @Test fun onTheBeaconTabTheMarkStaysFromTheTapThroughTheConnectionToTheCall() {
        assumeTrue("needs --grant-mic", microphoneAllowed)
        withChat(reconnecting = true) { vm, fixture, hermes ->
            shot("call-button")
            tap()
            assertMarkComesLate()
            assertTrue("the button keeps its name, Connecting is its state", drawn(named and hasStateDescription("Connecting")))
            shot("connecting")
            compose.runOnUiThread { dark = true }
            frames(3)
            shot("connecting-dark")
            assertEquals("it still waits for the connection", 0, hermes.questions.get())
            connected(vm, fixture, hermes)
            await("connected, it asks for a key", each = { frames(1); assertTrue("the mark stays", connecting()) }) { hermes.questions.get() == 1 }
            hermes.key = "hermes"
            assertMarkHoldsUntilTheCallIsUp()
            assertEquals("", vm.ui.value.notice + vm.ui.value.error)
        }
    }

    @Test fun onTheBeaconTabAConnectionThatFailsGivesTheButtonBack() = withChat(reconnecting = true) { vm, _, hermes ->
        tap()
        assertMarkComesLate()
        compose.runOnUiThread { vm.appFlow.value = vm.ui.value.copy(loading = false) }
        await("the failure is said", each = { frames(1) }) { vm.ui.value.notice.isNotBlank() }
        frames(3)
        assertTrue("the button is back", plain())
        assertTrue("no call", hermes.starts.isEmpty() && !app.calls.state.value.active)
    }

    @Test fun onTheBeaconTabLeavingTheTabEndsThePress() = withChat(reconnecting = true) { vm, fixture, hermes ->
        tap()
        assertMarkComesLate()
        compose.runOnUiThread { vm.appFlow.value = vm.ui.value.copy(tab = "More", morePage = "Voice & calls") }
        frames(3)
        compose.runOnUiThread { vm.appFlow.value = vm.ui.value.copy(tab = "Beacon", morePage = "") }
        frames(20)
        assertTrue("back on the tab, the press is over", plain())
        connected(vm, fixture, hermes)
        assertNothingStarts(vm, hermes)
        assertEquals("no question for a key either", 0, hermes.questions.get())
    }

    /** The same with the connection the press makes itself, which ends no call and must not pass for an End. */
    @Test fun onTheBeaconTabLeavingTheTabEndsAPressThatMakesItsOwnConnection() {
        assumeTrue("needs --grant-mic", microphoneAllowed)
        // It takes a connection and never says a word: the press's own look for Hermes neither fails nor succeeds for 3 s.
        ServerSocket(0, 50, InetAddress.getByName("127.0.0.1")).use { silent ->
            withChat(reconnecting = true, silent = silent) { vm, fixture, hermes ->
                canConnect(vm, fixture, hermes)
                hermes.key = "hermes"
                hermes.silent = true
                // A reconnect has failed: no client, and nothing on its way.
                compose.runOnUiThread { vm.appFlow.value = vm.ui.value.copy(origin = fixture.scope.origin, loading = false) }
                frames(3)
                assertTrue("the button is on", plain())
                tap()
                await("the press connects", each = { frames(1) }) { hermes.waiting.get() > 0 }
                compose.runOnUiThread { vm.appFlow.value = vm.ui.value.copy(tab = "More", morePage = "Voice & calls") }
                frames(3)
                assertFalse("Hermes has not answered yet", vm.ui.value.connected)
                hermes.silent = false
                await("Beacon is connected", each = { frames(1) }) { vm.ui.value.connected }
                eachFrame(100) {
                    Thread.sleep(20)
                    assertNotEquals("Beacon does not open again by itself", "Beacon", vm.ui.value.tab)
                    assertTrue("no call starts", hermes.starts.isEmpty() && !app.calls.state.value.active)
                }
            }
        }
    }

    @Test fun inTheChatTabWithoutAConnectionATapSaysSo() = withChat { vm, _, hermes ->
        compose.runOnUiThread {
            field(vm, "client").set(vm, null)
            vm.appFlow.value = vm.ui.value.copy(connected = false)
        }
        frames(3)
        assertTrue("the button is on", plain())
        tap()
        frames(3)
        assertEquals("Reconnect to Hermes", vm.ui.value.notice)
        assertTrue("no call", hermes.starts.isEmpty() && !app.calls.state.value.active)
    }

    @Test fun aPressLeftWhileTheLastCallStillClosesEndsWithoutAWord() {
        assumeTrue("needs --grant-mic", microphoneAllowed)
        withChat { vm, fixture, hermes ->
            hermes.key = "hermes"
            // The last call's service, not gone yet: a new start waits for it.
            compose.runOnUiThread { app.calls.service = BeaconCallService() }
            try {
                tap()
                await("the new start waits", each = { frames(1) }) { starting }
                frames(20)
                assertTrue("the button says Connecting", connecting())
                compose.runOnUiThread { show(vm, fixture, "chat-b") }
                await("the press is over", each = { frames(1) }) { !starting }
                eachFrame(50) {
                    Thread.sleep(20)
                    assertEquals("nothing is said", "", app.calls.state.value.error + vm.ui.value.notice + vm.ui.value.error)
                }
                assertTrue("no call", hermes.starts.isEmpty() && !app.calls.state.value.active)
            } finally { compose.runOnUiThread { app.calls.service = null } }
        }
    }

    @Test fun aPressBehindBeaconsOwnLockCallsOnlyOnceThatIsOpen() {
        assumeTrue("needs --grant-mic", microphoneAllowed)
        val choice = LockLeaveStore.choice(app)
        try {
            inBeacon { beacon, vm, hermes ->
                LockLeaveStore.writeChoice(app, "now")
                tapInBeacon()
                await("the tap asks Hermes for a key") { hermes.questions.get() == 1 }
                beacon.moveToState(Lifecycle.State.CREATED)
                hermes.key = "hermes"
                beacon.moveToState(Lifecycle.State.RESUMED)
                await("the lock covers the chat", each = { frames(1) }) { compose.onAllNodes(hasTestTag("beacon-locked")).fetchSemanticsNodes().isNotEmpty() }
                eachFrame(75) {
                    Thread.sleep(20)
                    assertTrue("no call behind the lock", hermes.starts.isEmpty() && !app.calls.state.value.active)
                }
                compose.runOnUiThread {
                    field(vm, "callTappedAt").setLong(vm, SystemClock.elapsedRealtime())
                    // As a chat bubble or an approval opens it, over this screen.
                    LockLeaveStore.locked = false
                }
                await("then the call starts", each = { frames(1) }) { hermes.starts.size == 1 }
            }
        } finally {
            LockLeaveStore.writeChoice(app, choice)
            compose.runOnUiThread { LockLeaveStore.locked = false }
        }
    }

    /** Android makes a new activity when an unfold changes the density. */
    @Test fun aNewActivityWhileTheCallIsOnItsWayKeepsIt() {
        assumeTrue("needs --grant-mic", microphoneAllowed)
        inBeacon { beacon, _, hermes ->
            tapInBeacon()
            await("the tap asks Hermes for a key") { hermes.questions.get() == 1 }
            beacon.recreate()
            // On a slow phone the 4 s for a silent Hermes may be over by now: then the call is up already.
            await("the new screen says Connecting", each = { frames(1) }) { connecting() || app.calls.state.value.active }
            hermes.key = "hermes"
            await("the call starts", each = { frames(1) }) { hermes.starts.isNotEmpty() }
            eachFrame(50) {
                Thread.sleep(20)
                assertTrue("one call, and it goes on", hermes.starts.size == 1 && app.calls.state.value.active)
            }
        }
    }

    @Test fun withoutTheMicrophoneAnAllowThatComesTooLateIsAnswered() {
        assumeFalse("needs a run without --grant-mic", microphoneAllowed)
        val microphone = MicrophoneQuestion()
        withChat(microphone = microphone) { vm, _, hermes ->
            hermes.key = "hermes"
            tap()
            await("Android is asked", each = { frames(1) }) { microphone.asked.isNotEmpty() }
            away(vm, tappedAgo = 10_000) {}
            frames(20)
            assertTrue("the press is over", plain())
            compose.runOnUiThread { microphone.answer(true) }
            frames(3)
            assertEquals("Open the chat again to call.", vm.ui.value.notice)
            assertTrue("no call", hermes.starts.isEmpty() && !app.calls.state.value.active)
        }
    }

    /**
     * Android's own question is replaced here, so this says nothing about how Android itself answers a second question. A yes needs the real
     * permission, which stays granted until the run is over.
     */
    @Test fun withoutTheMicrophoneSeveralTapsAskAndroidOnce() {
        assumeFalse("needs a run without --grant-mic", microphoneAllowed)
        val microphone = MicrophoneQuestion()
        withChat(microphone = microphone) { vm, _, hermes ->
            tap()
            await("the first tap asks Hermes for a key") { hermes.questions.get() == 1 }
            Thread.sleep(100)
            tap()
            Thread.sleep(300)
            hermes.key = "hermes"
            await("Android is asked", each = { frames(1) }) { microphone.asked.isNotEmpty() }
            Thread.sleep(500)
            assertEquals("Android asks once", 1, microphone.asked.size)
            tap()
            Thread.sleep(500)
            assertEquals("and not again while its question is up", 1, microphone.asked.size)
            compose.runOnUiThread { microphone.answer(false) }
            frames(5)
            compose.onNodeWithTag("microphone-off").assertExists()
            compose.onNodeWithText("Not now").performClick()
            frames(20)
            tap()
            await("the button works again", each = { frames(1) }) { microphone.asked.size == 2 }
            makeScreenNew()
            eachFrame(20) { Thread.sleep(20) }
            assertEquals("a screen made new does not ask again", 2, microphone.asked.size)
            InstrumentationRegistry.getInstrumentation().uiAutomation.grantRuntimePermission(app.packageName, Manifest.permission.RECORD_AUDIO)
            compose.runOnUiThread { microphone.answer(true) }
            await("the call starts", each = { frames(1) }) { hermes.starts.isNotEmpty() }
            eachFrame(50) {
                Thread.sleep(20)
                assertEquals("nothing is said", "", vm.ui.value.notice + vm.ui.value.error)
            }
            assertEquals("one call", 1, hermes.starts.size)
        }
    }
}
