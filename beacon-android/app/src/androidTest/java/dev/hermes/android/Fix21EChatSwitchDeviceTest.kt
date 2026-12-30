package dev.hermes.android

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.text.input.TextFieldValue
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import dev.hermes.android.core.Scope
import dev.hermes.android.core.Draft
import dev.hermes.android.core.PendingSend
import dev.hermes.android.core.QueuedMessage
import dev.hermes.android.core.json
import dev.hermes.android.core.sessionRowId
import dev.hermes.android.core.string
import dev.hermes.android.data.BeaconClient
import dev.hermes.android.data.CacheLease
import dev.hermes.android.data.saveBox
import dev.hermes.android.ui.BACKGROUND_ACTIVITY_KIND
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.Continuation
import kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class Fix21EChatSwitchDeviceTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val app get() = ApplicationProvider.getApplicationContext<BeaconApplication>()
    private val a = "chat-a"
    private val b = "chat-b"
    private val aText = "Compare the two plans."
    private val bText = "The reading list is ready."
    private val draft = "Synthetic A draft"

    private class PreviewTraffic {
        val reads = AtomicLong()
        val bytes = AtomicLong()
    }

    private fun withPhone(case: String, traffic: PreviewTraffic? = null, check: (BeaconViewModel, NativeExperienceFixture) -> Unit) {
        val fixture = NativeExperienceFixture("synthetic-fix21e-$case")
        val scope = fixture.scope
        fixture.sessions.getValue(b).getJSONArray("messages")
            .put(json("role" to "assistant", "text" to bText, "row_id" to 21))
        val previous = runBlocking { app.preferences.data.first() }
        val store = ViewModelStore()
        var testClient = fixture.client
        lateinit var vm: BeaconViewModel
        try {
            runBlocking {
                app.preferences.edit { it[stringPreferencesKey("origin")] = "" }
                app.auth.persist(fixture.client.auth)
            }
            val admission = app.auth.read(scope.origin).signInAdmission
            fixture.client.markAuthPersisted(admission)
            testClient = traffic?.let { stats ->
                val http = fixture.client.http.newBuilder().apply {
                    interceptors().add(0, okhttp3.Interceptor { chain ->
                        val request = chain.request()
                        val preview = request.url.encodedPath.startsWith("/api/sessions/") && request.url.encodedPath.endsWith("/messages") &&
                            request.url.queryParameter("limit") == PREVIEW_READ_WINDOW.toString()
                        if (preview) stats.reads.incrementAndGet()
                        val response = chain.proceed(request)
                        if (preview) stats.bytes.addAndGet(response.body?.contentLength()?.coerceAtLeast(0L) ?: 0L)
                        response
                    })
                }.build()
                BeaconClient(initial = fixture.client.auth, authStore = app.auth, socketFactory = fixture, sharedHttp = http,
                    persistContext = false, configureHttp = {}).also { it.markAuthPersisted(admission) }
            } ?: fixture.client
            compose.runOnUiThread {
                vm = ViewModelProvider(store, viewModelFactory {
                    initializer { BeaconViewModel(app, SavedStateHandle()) }
                })[BeaconViewModel::class.java]
                val type = BeaconViewModel::class.java
                type.getDeclaredField("client").apply { isAccessible = true }.set(vm, testClient)
                type.getDeclaredField("cachedOwnerAdmission").apply { isAccessible = true }.set(vm, admission)
                @Suppress("UNCHECKED_CAST")
                val ui = type.getDeclaredField("_ui").apply { isAccessible = true }.get(vm) as kotlinx.coroutines.flow.MutableStateFlow<AppState>
                ui.value = AppState(origin = scope.origin, owner = scope.owner, profile = scope.profile,
                    authenticated = true, connected = true, restoringSession = false, setupWizard = false, setupComplete = true)
            }
            compose.setContent { BeaconTheme { Box(Modifier.fillMaxSize()) { BeaconRoot(vm) } } }
            open(vm, a, aText)
            check(vm, fixture)
        } finally {
            fixture.releaseMessages.countDown()
            compose.runOnUiThread { store.clear(); testClient.closeNative(); fixture.client.closeNative() }
            runBlocking { app.auth.remove(scope.origin); app.preferences.updateData { previous } }
        }
    }

    private fun open(vm: BeaconViewModel, id: String, text: String) {
        compose.runOnIdle { vm.selectSession(id) }
        compose.waitUntil(15_000) {
            vm.chat.value.let { it.sessionId == id && it.projectionReady && it.messages.any { row -> text in row.text } }
        }
    }

    private fun heldFreshHistory(vm: BeaconViewModel, fixture: NativeExperienceFixture, id: String) {
        fixture.holdMessagesOf = id
        compose.runOnIdle { vm.selectSession(id) }
        assertTrue("Fresh History reached the held response for $id", fixture.messagesHeld.await(6, TimeUnit.SECONDS))
        // perf-h: the read leaves at the tap, so the held response no longer implies the saved paint has finished; wait for that paint too.
        compose.waitUntil(10_000) { vm.chat.value.sessionId == id && vm.chat.value.projectionReady }
    }

    @Test(timeout = 120_000) fun aVisitedChatDrawsItsTranscriptAndComposerTogether() = withPhone("known") { vm, fixture ->
        compose.runOnIdle { vm.composer(TextFieldValue(draft)) }
        open(vm, b, bText)
        val localReadStarted = CompletableDeferred<Unit>()
        val releaseLocalRead = CompletableDeferred<Unit>()
        vm.restoreReadGateForTest = { chat: Scope ->
            if (chat.session == a) {
                localReadStarted.complete(Unit)
                releaseLocalRead.await()
            }
        }
        fixture.holdMessagesOf = a
        try {
            compose.runOnIdle { vm.selectSession(a) }
            compose.waitUntil(5_000) { vm.chat.value.sessionId == a && localReadStarted.isCompleted }
            compose.runOnIdle {
                assertTrue("The saved transcript is on the selected chat", vm.chat.value.messages.any { aText in it.text })
                assertEquals("The saved composer is there with the transcript", draft, vm.composer.value.text)
            }
        } finally {
            releaseLocalRead.complete(Unit)
        }
    }

    private fun <T> BeaconViewModel.part(name: String): T {
        @Suppress("UNCHECKED_CAST")
        return BeaconViewModel::class.java.getDeclaredField(name).apply { isAccessible = true }.get(this) as T
    }
    private suspend fun BeaconViewModel.run(name: String, kind: Class<*>, value: Any?) {
        val step = BeaconViewModel::class.java.getDeclaredMethod(name, kind, Continuation::class.java).apply { isAccessible = true }
        suspendCoroutineUninterceptedOrReturn<Any?> { step.invoke(this, value, it) }
    }
    private fun BeaconViewModel.plain(name: String, kinds: List<Class<*>>, vararg values: Any?) {
        BeaconViewModel::class.java.getDeclaredMethod(name, *kinds.toTypedArray()).apply { isAccessible = true }.invoke(this, *values)
    }
    private fun savedWords(chat: Scope) = runBlocking { app.cache.read(chat, "draft") }?.let { Draft.decode(it).text }
    private fun shows(vm: BeaconViewModel, id: String, text: String) =
        vm.chat.value.let { it.sessionId == id && it.projectionReady && it.messages.any { row -> text in row.text } }

    /** Nothing is left to save in the chat he leaves, so a save of something else that holds the store does not hold the chat he taps. */
    @Test(timeout = 120_000) fun aChatOpensWhileAnotherSaveHoldsTheStore() = withPhone("held-store") { vm, fixture ->
        compose.runOnIdle { vm.composer(TextFieldValue(draft)) }
        open(vm, b, bText)
        open(vm, a, aText)
        val store = app.cache.javaClass.getDeclaredField("lock").apply { isAccessible = true }.get(app.cache) as Mutex
        // The place he stopped at is saved a moment after a chat opens; with that one still in line there is something left to save.
        fun held(): Boolean {
            Thread.sleep(500)
            runBlocking { withTimeout(15_000) { store.lock() } }
            return compose.runOnIdle { vm.part<Job?>("checkpointJob")?.isActive != true && !vm.part<Mutex>("draftWriteLock").isLocked && vm.part<Map<String, Scope>>("unsavedDrafts").isEmpty() }.also { if (!it) store.unlock() }
        }
        assertTrue("the saves of the open chat ended", (1..10).any { held() })
        val earlier = fixture.scope.session("synthetic-earlier").key
        try {
            compose.runOnIdle {
                vm.part<MutableMap<String, Draft>>("drafts")[earlier] = Draft("Synthetic saved words")
                vm.part<MutableMap<String, String>>("persistedDrafts")[earlier] = Draft("Synthetic saved words").encode()
                vm.selectSession(b)
            }
            assertTrue("the tapped chat is drawn", runCatching { compose.waitUntil(5_000) { shows(vm, b, bText) } }.isSuccess)
            assertFalse("a chat left earlier is read from the store again", compose.runOnIdle { earlier in vm.part<Map<String, Draft>>("drafts") })
        } finally { store.unlock() }
        assertEquals(draft, savedWords(fixture.scope.session(a)))
    }

    /** A guard, green without S1 too: the save is skipped only for a box that reads as saved. */
    @Test(timeout = 120_000) fun wordsTypedJustBeforeTheTapAreSavedWhenTheNextChatIsDrawn() = withPhone("typed-tap") { vm, fixture ->
        open(vm, b, bText)
        open(vm, a, aText)
        compose.runOnIdle { vm.composer(TextFieldValue(draft)); vm.selectSession(b) }
        compose.waitUntil(15_000) { vm.chat.value.sessionId == b }
        assertEquals(draft, savedWords(fixture.scope.session(a)))
    }

    /** Coming back to the app reads the saved box again and joins the words given back meanwhile. Those are on the screen only, so leaving the chat still saves them. A guard, green without S1 too. */
    @Test(timeout = 120_000) fun wordsGivenBackOnAReturnAreSavedWhenHeLeaves() = withPhone("given-return") { vm, fixture ->
        val chat = fixture.scope.session(a)
        compose.runOnIdle { vm.composer(TextFieldValue("Synthetic older words")) }
        compose.waitUntil(15_000) { savedWords(chat) == "Synthetic older words" }
        val leaving = compose.runOnIdle { CoroutineScope(Dispatchers.Main.immediate).async {
            dev.hermes.android.push.wordsGivenBack[chat.key] = Draft(draft)
            vm.run("paintSavedBox", Int::class.java, vm.part<Int>("originGeneration"))
            vm.selectSession(b)
        } }
        runBlocking { leaving.await() }
        compose.waitUntil(15_000) { vm.chat.value.sessionId == b }
        assertTrue("on the phone: ${savedWords(chat)}", draft in savedWords(chat).orEmpty())
    }

    /** Words that could not be saved wait in memory. Their save ends while their chat is being read, after the older ones came off the phone. */
    @Test(timeout = 120_000) fun wordsSavedDuringTheReadOfTheirChatAreTheOnesShown() = withPhone("saved-during-read") { vm, fixture ->
        val chat = fixture.scope.session(b)
        runBlocking { app.cache.write(chat, "draft", Draft("Synthetic older words").encode(), protected = true) }
        compose.runOnIdle {
            vm.part<MutableMap<String, Draft>>("drafts")[chat.key] = Draft(draft)
            vm.part<MutableMap<String, Scope>>("unsavedDrafts")[chat.key] = chat
        }
        val read = AtomicInteger()
        app.cache.readKindsForTest = { scope, kinds ->
            if (scope == chat && "session" in kinds && "draft" in kinds) read.compareAndSet(0, 1)
            else if (BACKGROUND_ACTIVITY_KIND in kinds && read.compareAndSet(1, 2))
                runBlocking(Dispatchers.Main) { vm.run("checkpointLeftChats", Scope::class.java, fixture.scope) }
        }
        try { open(vm, b, bText) } finally { app.cache.readKindsForTest = null }
        assertEquals("the save ran during the read", 2, read.get())
        assertEquals("and reached the phone", draft, savedWords(chat))
        assertEquals(draft, vm.composer.value.text)
    }

    /** Words that could not be saved move to a waiting message while their chat is being read: they stand there, and not in the box as well. */
    @Test(timeout = 120_000) fun wordsThatBecomeAWaitingMessageDuringTheReadAreNotInTheBoxToo() = withPhone("moved-during-read") { vm, fixture ->
        val chat = fixture.scope.session(b)
        val moved = Draft(queued = listOf(QueuedMessage(draft, state = "settled", outcome = "not_sent")))
        compose.runOnIdle {
            vm.part<MutableMap<String, Draft>>("drafts")[chat.key] = Draft(draft)
            vm.part<MutableMap<String, Scope>>("unsavedDrafts")[chat.key] = chat
        }
        val read = AtomicInteger()
        app.cache.readKindsForTest = { scope, kinds ->
            if (scope == chat && "session" in kinds && "draft" in kinds) read.compareAndSet(0, 1)
            else if (BACKGROUND_ACTIVITY_KIND in kinds && read.compareAndSet(1, 2)) runBlocking(Dispatchers.Main) {
                app.cache.edit { saveBox(chat, moved) }
                vm.part<MutableMap<String, Draft>>("drafts")[chat.key] = moved
                vm.plain("savedDraft", listOf(Scope::class.java, Draft::class.java, String::class.java), chat, moved, moved.encode())
            }
        }
        try { open(vm, b, bText) } finally { app.cache.readKindsForTest = null }
        assertEquals("the words moved during the read", 2, read.get())
        assertEquals("", vm.composer.value.text)
        assertEquals(listOf(draft), vm.chat.value.queued.map { it.text })
    }

    /** A chat that opens the slow way reads its box last. Hermes gives a message back just then: its words are in the box that is shown. */
    @Test(timeout = 120_000) fun wordsGivenBackWhileTheirChatOpensAreShown() = withPhone("given-opening") { vm, fixture ->
        val chat = fixture.scope.session(b)
        val given = Draft("$draft\n\nSynthetic older words")
        compose.runOnIdle { vm.part<MutableMap<String, Draft>>("drafts")[chat.key] = Draft("Synthetic older words") }
        val read = AtomicInteger()
        app.cache.readKindsForTest = { scope, kinds ->
            if (scope == chat && "session" in kinds && "draft" in kinds && read.compareAndSet(0, 1)) error("Synthetic unreadable copy")
            else if (scope == chat && kinds == listOf("draft", "pending") && read.compareAndSet(1, 2)) runBlocking(Dispatchers.Main) {
                app.cache.edit { saveBox(chat, given) }
                vm.plain("publishBox", listOf(Scope::class.java, Draft::class.java, Draft::class.java, String::class.java), chat, given, null, given.encode())
            }
        }
        try { open(vm, b, bText) } finally { app.cache.readKindsForTest = null }
        assertEquals("the words came back during the last read", 2, read.get())
        assertEquals(given.text, vm.composer.value.text)
    }

    /** [act] saves in chat b while that chat opens and its box is not read yet: his words and his file are still in what [saved] reads. With [page] he comes from a New chat page he typed on. */
    private fun keepsAnUnreadBox(vm: BeaconViewModel, fixture: NativeExperienceFixture, page: Boolean = false, saved: (Scope) -> Draft?, act: (Scope) -> Unit) {
        val chat = fixture.scope.session(b)
        val box = Draft(draft, attachments = listOf(json("id" to "synthetic-file", "name" to "plan.txt")))
        // A box an earlier run handed on outlives the next install, and [saved] would read that one.
        runBlocking { app.cache.delete(chat.copy(session = ""), "beacon-draft-transfer"); app.cache.write(chat, "draft", box.encode(), protected = true) }
        val opening = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val read = AtomicInteger()
        app.cache.readKindsForTest = { scope, kinds ->
            if (scope == chat && "session" in kinds && "draft" in kinds && read.compareAndSet(0, 1)) {
                if (!page) error("Synthetic unreadable copy")
                opening.complete(Unit); runBlocking { release.await() }
            }
        }
        if (!page) vm.restoreReadGateForTest = { scope -> if (scope == chat) { opening.complete(Unit); release.await() } }
        try {
            compose.runOnIdle {
                if (page) {
                    BeaconViewModel::class.java.getDeclaredField("sourceScope").apply { isAccessible = true }.set(vm, null)
                    vm.part<MutableStateFlow<ChatState>>("_chat").value = ChatState()
                    vm.part<MutableStateFlow<TextFieldValue>>("_composer").value = TextFieldValue("Synthetic page words")
                }
                vm.selectSession(b)
            }
            compose.waitUntil(15_000) { opening.isCompleted }
            compose.runOnIdle {
                assertEquals("chat b is the open one", chat, vm.part<Scope?>("sourceScope"))
                assertTrue("and its box is not read yet", chat in vm.part<Set<Scope>>("unreadComposerScopes"))
                act(chat)
            }
            compose.waitUntil(15_000) { saved(chat) != null }
            val kept = requireNotNull(saved(chat))
            assertEquals("his words on the phone", draft, kept.text)
            assertEquals("his file on the phone", listOf("synthetic-file"), kept.attachments.map { it.string("id") })
        } finally { app.cache.readKindsForTest = null; release.complete(Unit) }
    }
    private fun boxWith(chat: Scope, waiting: String) =
        runBlocking { app.cache.read(chat, "draft") }?.let(Draft::decode)?.takeIf { box -> box.queued.any { it.text == waiting } }

    /** A send in a chat fails while he comes back to that chat from a New chat page. */
    @Test(timeout = 120_000) fun aSendThatFailsWhileItsChatOpensLeavesTheBoxAsItWas() = withPhone("failed-opening") { vm, fixture ->
        keepsAnUnreadBox(vm, fixture, page = true, saved = { boxWith(it, "Synthetic failed words") }) { chat ->
            val step = BeaconViewModel::class.java.declaredMethods.single { it.name == "returnUnsentWords" }.apply { isAccessible = true }
            CoroutineScope(Dispatchers.Main.immediate).async {
                suspendCoroutineUninterceptedOrReturn<Any?> {
                    step.invoke(vm, chat, PendingSend.create(chat, Draft("Synthetic failed words")), false, false, false, false, null, null, null, null, "", false, false, it)
                }
            }
        }
        compose.waitUntil(15_000) { shows(vm, b, bText) }
        assertEquals("his words in the box", draft, vm.composer.value.text)
        assertEquals("the message waits beside them", listOf("Synthetic failed words"), vm.chat.value.queued.map { it.text })
    }

    /** Send again in the list of jobs. */
    @Test(timeout = 120_000) fun aJobSentAgainWhileItsChatOpensLeavesTheBoxAsItWas() = withPhone("again-opening") { vm, fixture ->
        keepsAnUnreadBox(vm, fixture, saved = { boxWith(it, "Synthetic job") }) { vm.sendAgain(b, "Synthetic job", "synthetic-attempt") {} }
        compose.waitUntil(15_000) { shows(vm, b, bText) }
        assertEquals("his words in the box", draft, vm.composer.value.text)
    }

    /** A call finds the assistant's chat deleted while that chat opens: his words go along to the next one. */
    @Test(timeout = 120_000) fun aDeletedAssistantChatThatWasOpeningHandsItsBoxOn() = withPhone("transfer-opening") { vm, fixture ->
        keepsAnUnreadBox(vm, fixture, saved = { chat -> runBlocking { app.cache.read(chat.copy(session = ""), "beacon-draft-transfer") }?.let(Draft::decode) }) { chat ->
            val step = BeaconViewModel::class.java.declaredMethods.single { it.name == "keepBeaconTransfer" }.apply { isAccessible = true }
            CoroutineScope(Dispatchers.Main.immediate).async { suspendCoroutineUninterceptedOrReturn<Any?> { step.invoke(vm, chat, { true }, it) } }
        }
        // The deleted chat leaves the screen a moment after its box is handed on.
        compose.waitUntil(15_000) { vm.part<Scope?>("sourceScope") == null }
    }

    /** Until the tapped chat is drawn, the box is still that of the chat he leaves. The next chat's save takes the place of the one his letter waits for. */
    @Test(timeout = 120_000) fun aLetterTypedAfterTheTapStaysInTheChatHeLeft() = withPhone("typed-after-tap") { vm, fixture ->
        open(vm, b, bText)
        open(vm, a, aText)
        val saves = vm.part<Mutex>("draftWriteLock")
        val typed = AtomicInteger()
        app.cache.readKindsForTest = { scope, kinds ->
            if (scope == fixture.scope.session(b) && "session" in kinds && "draft" in kinds && typed.compareAndSet(0, 1)) runBlocking(Dispatchers.Main) {
                saves.lock()
                vm.composer(TextFieldValue(draft))
            }
        }
        try {
            open(vm, b, bText)
            compose.runOnIdle { vm.anchor(0, 0, "") }
        } finally { app.cache.readKindsForTest = null; if (typed.get() == 1) saves.unlock() }
        assertEquals("the letter came before the next chat was drawn", 1, typed.get())
        open(vm, a, aText)
        assertEquals(draft, vm.composer.value.text)
    }

    /** While the saved copies of the account are refused, a save writes nothing. Its words are saved when he leaves the chat after that. */
    @Test(timeout = 120_000) fun wordsTypedWhileSavedCopiesWereRefusedAreSavedWhenHeLeaves() = withPhone("refused-copies") { vm, fixture ->
        open(vm, b, bText)
        open(vm, a, aText)
        fun <T> lease(name: String): T {
            @Suppress("UNCHECKED_CAST")
            return app.cacheLeases.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(app.cacheLeases) as T
        }
        val account = fixture.scope.copy(profile = "", session = "").key
        val leases = lease<MutableMap<String, CacheLease>>("cachedLeases")
        val before = leases[account]
        // No lease in memory and no next try: nothing renews it or wipes the store meanwhile.
        fun refuse(on: Boolean) {
            lease<MutableMap<String, Long>>("nextAttempt")[account] = if (on) Long.MAX_VALUE else System.currentTimeMillis() + 60_000L
            if (on) leases.remove(account) else before?.let { leases[account] = it }
            lease<MutableSet<String>>("rejected").let { if (on) it += account else it -= account }
        }
        try {
            compose.runOnIdle { refuse(true); vm.composer(TextFieldValue(draft)) }
            compose.waitUntil(15_000) { vm.part<Job?>("checkpointJob")?.isActive != true }
            compose.runOnIdle { refuse(false); vm.selectSession(b) }
        } finally { refuse(false) }
        compose.waitUntil(15_000) { vm.chat.value.sessionId == b }
        assertEquals(draft, savedWords(fixture.scope.session(a)))
    }

    @Test(timeout = 120_000) fun aVisibleNeverOpenedChatDrawsThePreviewTranscriptBeforeTheRefresh() = withPhone("unopened") { vm, fixture ->
        compose.runOnIdle { vm.toggleSessions(true); vm.refreshSessions() }
        compose.waitUntil(15_000) {
            vm.ui.value.sessions.any { sessionRowId(it) == b } &&
                vm.glances.value.rows["default:$b"]?.preview?.contains(bText) == true
        }
        assertEquals("The other chat has never been selected", a, vm.chat.value.sessionId)
        heldFreshHistory(vm, fixture, b)
        compose.runOnIdle {
            assertTrue("The visible History chat already has its own transcript", vm.chat.value.messages.any { bText in it.text })
        }
    }

    @Test(timeout = 120_000) fun aRunningChatUsesTheDeltaReceivedWhileAnotherChatWasOpen() = withPhone("running") { vm, fixture ->
        fun stage(label: String) = InstrumentationRegistry.getInstrumentation().sendStatus(2, android.os.Bundle().apply {
            putString("fix21e_fixture_stream", label)
        })
        compose.waitUntil(15_000) { vm.preferences.value.busySendLoaded }
        stage("sending")
        compose.runOnIdle { vm.composer(TextFieldValue("Begin the synthetic turn")); vm.send() }
        compose.waitUntil(15_000) { vm.chat.value.streamId.isNotBlank() && fixture.liveCollectorSubscriptions.get() > 0 }
        stage("attached")
        fixture.emitNativeEvent("message.delta", json("text" to "Before leaving. "))
        compose.waitUntil(10_000) { vm.chat.value.liveText == "Before leaving. " }
        stage("first-delta-drawn")

        val stream = vm.chat.value.streamId
        open(vm, b, bText)
        stage("other-chat-open")
        fixture.emitNativeEvent("message.delta", json("text" to "After leaving."))
        val scope = fixture.scope.session(a)
        // The fixture already delivered the frame to the turn socket. Wait for that frame's asynchronous disk checkpoint.
        val deadline = android.os.SystemClock.elapsedRealtime() + 5_000
        compose.waitUntil(6_000) {
            android.os.SystemClock.elapsedRealtime() >= deadline ||
                runBlocking { app.cache.read(scope, "live:$stream")?.let(::JSONObject)?.string("text") == "Before leaving. After leaving." }
        }
        stage("returning")
        heldFreshHistory(vm, fixture, a)
        compose.runOnIdle {
            assertEquals("The first returning frame still has the live turn", stream, vm.chat.value.streamId)
            assertEquals("The first returning frame includes the off-screen delta once", "Before leaving. After leaving.", vm.chat.value.liveText)
        }
    }

    @Test(timeout = 120_000) fun sendAfterSwitchingUsesTheShownChatOnce() = withPhone("send") { vm, fixture ->
        compose.waitUntil(15_000) { vm.preferences.value.busySendLoaded }
        open(vm, b, bText)
        open(vm, a, aText)
        heldFreshHistory(vm, fixture, b)
        val jobs = compose.runOnIdle {
            vm.composer(TextFieldValue("Synthetic right-chat send"))
            listOf(vm.send(), vm.send())
        }
        fixture.releaseMessages.countDown()
        runBlocking { jobs.forEach { it.join() } }
        val submits = fixture.requests.filter {
            it.string("method") == "prompt.submit" && it.optJSONObject("params")?.string("text") == "Synthetic right-chat send"
        }
        assertEquals("Only one prompt was sent", 1, submits.size)
        assertEquals("The most recently selected chat owns the prompt", "runtime-$b", submits.single().getJSONObject("params").string("session_id"))
    }

    @Test(timeout = 120_000) fun matchingChatIdsInOtherAccountsAndProfilesDoNotSupplyTheCopy() = withPhone("scope") { vm, fixture ->
        val current = fixture.scope.session(b)
        val otherScopes = listOf(current.copy(profile = "coder"), current.copy(owner = "synthetic-fix21e-other"))
        val foreign = "Unrelated scope transcript"
        runBlocking {
            for (scope in otherScopes) {
                app.cache.writeSession(scope, json("session_id" to b, "profile" to scope.profile,
                    "messages" to org.json.JSONArray().put(json("role" to "user", "text" to foreign))).toString())
                app.cache.write(scope, "draft", Draft(foreign).encode(), protected = true)
            }
        }
        try {
            heldFreshHistory(vm, fixture, b)
            assertTrue(vm.chat.value.messages.none { foreign in it.text })
            assertTrue(foreign !in vm.composer.value.text)
        } finally {
            runBlocking {
                for (scope in otherScopes) {
                    app.cache.delete(scope, "session")
                    app.cache.delete(scope, "draft")
                }
            }
        }
    }

    @Test(timeout = 120_000) fun aConfirmedDeleteDiscardsTheWarmedCopy() = withPhone("delete") { vm, fixture ->
        open(vm, b, bText)
        vm.awaitSelectionOffMain()
        open(vm, a, aText)
        val deletion = compose.runOnIdle { vm.conversationAction(b, "/api/session/delete", done = "Deleted") }
        runBlocking { deletion.join() }
        assertTrue("The server fixture confirmed the deletion", !fixture.sessions.containsKey(b))
        assertEquals(null, runBlocking { app.cache.read(fixture.scope.session(b), "session") })
        assertTrue(vm.ui.value.sessions.none { sessionRowId(it) == b })
    }

    @Test(timeout = 120_000) fun aSecondWindowReadsTheCurrentSharedTurnWithoutAnotherSubscription() = withPhone("two-windows") { vm, fixture ->
        compose.waitUntil(15_000) { vm.preferences.value.busySendLoaded }
        compose.runOnIdle { vm.composer(TextFieldValue("Begin a turn for two synthetic windows")); vm.send() }
        // The turn socket has to be the one attached to this turn before a delta is emitted: a fresh socket's session.events.since send
        // can still be on its way, and the fixture's active socket stays on the previous conversation until that send arrives.
        compose.waitUntil(15_000) { vm.chat.value.streamId.isNotBlank() && fixture.liveRoutedToCollector() }
        val stream = vm.chat.value.streamId
        val reads = fixture.liveCollectorSubscriptions.get()
        open(vm, b, bText)
        fixture.emitNativeEvent("message.delta", json("text" to "One shared partial."))
        val scope = fixture.scope.session(a)
        compose.waitUntil(15_000) {
            runBlocking { app.cache.read(scope, "live:$stream")?.let(::JSONObject)?.string("text") == "One shared partial." }
        }
        val store = ViewModelStore()
        val client = requireNotNull(vm.client).detached()
        try {
            val other = compose.runOnIdle {
                val instance = ViewModelProvider(store, viewModelFactory {
                    initializer { BeaconViewModel(app, SavedStateHandle()) }
                })[BeaconViewModel::class.java]
                val type = BeaconViewModel::class.java
                type.getDeclaredField("client").apply { isAccessible = true }.set(instance, client)
                @Suppress("UNCHECKED_CAST")
                val ui = type.getDeclaredField("_ui").apply { isAccessible = true }.get(instance) as kotlinx.coroutines.flow.MutableStateFlow<AppState>
                ui.value = vm.ui.value.copy(showSessions = false)
                instance
            }
            heldFreshHistory(other, fixture, a)
            assertEquals(stream, other.chat.value.streamId)
            assertEquals("One shared partial.", other.chat.value.liveText)
            assertEquals(b, vm.chat.value.sessionId)
            assertEquals(reads, fixture.liveCollectorSubscriptions.get())
        } finally {
            fixture.releaseMessages.countDown()
            compose.runOnUiThread { store.clear(); client.closeNative() }
        }
    }

    @Test(timeout = 120_000) fun aReplyThatEndsAwayIsAlreadySavedWhenTheChatReturns() = withPhone("finished") { vm, fixture ->
        fixture.persistTerminalMessages = true
        compose.waitUntil(15_000) { vm.preferences.value.busySendLoaded }
        compose.runOnIdle { vm.composer(TextFieldValue("Begin a turn to finish off-screen")); vm.send() }
        compose.waitUntil(15_000) { vm.chat.value.streamId.isNotBlank() && fixture.liveCollectorSubscriptions.get() > 0 }
        open(vm, b, bText)
        val reply = "The off-screen reply is complete."
        fixture.emitNativeEvent("message.complete", json("text" to reply, "status" to "completed"))
        val scope = fixture.scope.session(a)
        compose.waitUntil(15_000) {
            runBlocking {
                val raw = app.cache.read(scope, "session")
                raw?.contains(reply) == true && app.cache.read(scope, "live-turn") == null
            }
        }
        heldFreshHistory(vm, fixture, a)
        assertEquals("", vm.chat.value.streamId)
        assertEquals(1, vm.chat.value.messages.count { it.role == "assistant" && it.text == reply })
    }

    private fun BeaconViewModel.awaitSelectionOffMain() = runBlocking { awaitSelection() }

    @Test(timeout = 120_000) fun previewReadsStopWhenHiddenOrOffline() {
        val traffic = PreviewTraffic()
        // A per-run account scope: an earlier run's saved glances under a fixed owner made the visible chat look already read.
        withPhone("eligibility-${System.currentTimeMillis()}", traffic) { vm, fixture ->
            fun refresh() = runBlocking { compose.runOnIdle { vm.refreshSessions() }.join() }
            compose.runOnIdle { vm.foreground(false) }
            fixture.addProfileConversation("default", "hidden-chat", "Hidden fixture")
            val hiddenBefore = traffic.reads.get()
            refresh()
            assertEquals("A list response in the background does not cause previews", hiddenBefore, traffic.reads.get())
            compose.runOnIdle { vm.foreground(true) }
            refresh()
            compose.waitUntil(15_000) { traffic.reads.get() > hiddenBefore }
            // The online refresh may read several previews one after another; all of them land before the offline step is counted.
            var settled = -1L
            while (traffic.reads.get() != settled) { settled = traffic.reads.get(); Thread.sleep(1_500) }
            fixture.refuseConnection = true
            val offlineBefore = traffic.reads.get()
            refresh()
            assertEquals("An offline refresh does not cause previews", offlineBefore, traffic.reads.get())
        }
    }

    @Test(timeout = 210_000) fun countPreviewRequestsAndResponseBytesWhileIdleAndScrolling() {
        val traffic = PreviewTraffic()
        withPhone("traffic", traffic) { vm, fixture ->
            for (n in 1..26) fixture.addProfileConversation("default", "scroll-chat-$n", "Scrolling fixture $n")
            val watch = BeaconViewModel::class.java.getDeclaredMethod("watchSessions", BeaconClient::class.java).apply { isAccessible = true }
            compose.runOnIdle { watch.invoke(vm, requireNotNull(vm.client)) }
            fun measure(label: String, scroll: () -> Unit) {
                val start = android.os.SystemClock.elapsedRealtime()
                val readsBefore = traffic.reads.get()
                val bytesBefore = traffic.bytes.get()
                runBlocking {
                    while (android.os.SystemClock.elapsedRealtime() - start < 60_000) {
                        scroll()
                        delay(5_000)
                    }
                }
                val elapsed = android.os.SystemClock.elapsedRealtime() - start
                InstrumentationRegistry.getInstrumentation().sendStatus(2, android.os.Bundle().apply {
                    putString("fix21e_preview_traffic", "$label ms=$elapsed requests=${traffic.reads.get() - readsBefore} bytes=${traffic.bytes.get() - bytesBefore}")
                })
            }
            fun clearStoredLines() = compose.runOnIdle {
                // A restart also forgets which lines this run read, so every visible chat is read once.
                BeaconViewModel::class.java.getDeclaredField("previewsRead").apply { isAccessible = true }.get(vm).let { (it as MutableMap<*, *>).clear() }
                val field = BeaconViewModel::class.java.getDeclaredField("_glances").apply { isAccessible = true }
                @Suppress("UNCHECKED_CAST")
                val glances = field.get(vm) as kotlinx.coroutines.flow.MutableStateFlow<dev.hermes.android.ui.ChatGlances>
                glances.value = dev.hermes.android.ui.ChatGlances(account = glances.value.account)
            }
            // What the drawer reports as on screen; a restart reads each visible chat's line once.
            fun viewport(vararg ids: String) = compose.runOnIdle { vm.historyViewport(requireNotNull(vm.client).scope.copy(session = ""), ids.toList()) }
            compose.runOnIdle { vm.toggleSessions(true) }
            compose.waitUntil(15_000) { vm.ui.value.showSessions && vm.ui.value.sessions.any { sessionRowId(it) == "scroll-chat-26" } }
            val names = (1..26).map { "scroll-chat-$it" }
            clearStoredLines()
            viewport(*names.take(5).toTypedArray())
            compose.waitUntil(20_000) { traffic.reads.get() > 0 }
            measure("idle") {}
            clearStoredLines()
            var last = true
            measure("scrolling") {
                last = !last
                viewport(*(if (last) names.takeLast(5) else names.take(5)).toTypedArray())
            }
        }
    }
    /**
     * drawer-fresh: Root's demo run (a real Hermes with several hundred chats) lost a just-answered chat from History. With a long history on a slow link,
     * a chat made and answered elsewhere and an older chat that just got a reply are the top two rows the moment History opens, every round, in the
     * same order as the app's own list, and stay there when Hermes' own answer lands.
     */
    @Test(timeout = 600_000) fun aNewAndAJustAnsweredChatTopALongHistoryTheMomentItOpens() = withPhone("drawer-fresh") { vm, fixture ->
        val start = System.currentTimeMillis() / 1000.0
        fixture.sessions.getValue(a).getJSONObject("info").put("last_active", start - 60)
        fixture.sessions.getValue(b).getJSONObject("info").put("last_active", start - 120)
        for (n in 0 until 300) fixture.addListedChat("drawer-old-$n", "Synthetic older chat $n", start - 3_600 - n * 60.0)
        fun stage(label: String) = InstrumentationRegistry.getInstrumentation().sendStatus(2, android.os.Bundle().apply { putString("drawer_fresh", label) })
        fun tags() = compose.onAllNodes(SemanticsMatcher("tagged") { SemanticsProperties.TestTag in it.config }, useUnmergedTree = true)
            .fetchSemanticsNodes().map { it.config[SemanticsProperties.TestTag] }.distinct().take(40)
        fun drawnTop(count: Int): List<String> {
            try { compose.waitUntil(3_000) { compose.onAllNodesWithTag("navigation-menu").fetchSemanticsNodes().isNotEmpty() } }
            catch (e: androidx.compose.ui.test.ComposeTimeoutException) { throw AssertionError("no History drawer: open=${vm.ui.value.showSessions} tags=${tags()}", e) }
            // History's rows start under its header; the destinations above it can fill the list's first screen.
            compose.onNodeWithTag("navigation-menu").performScrollToKey("history-header")
            return compose.onAllNodes(SemanticsMatcher("a History row") { it.config.getOrNull(SemanticsProperties.TestTag)?.startsWith("history-row:") == true })
                .fetchSemanticsNodes().sortedBy { it.boundsInRoot.top }.take(count).map { it.config[SemanticsProperties.TestTag].removePrefix("history-row:") }
        }
        fun listedTop(count: Int) = vm.ui.value.sessions.map(::sessionRowId).take(count)
        fun listState() = vm.ui.value.let { "loading=${it.historyLoading} size=${it.sessions.size} top=${listedTop(4)} reads=${fixture.sessionListQueries.size} wizard=${it.setupWizard} notice=${it.notice} error=${it.error}" }
        fun awaitList(label: String, timeoutMs: Long, condition: () -> Boolean) = try { compose.waitUntil(timeoutMs, condition) }
            catch (e: androidx.compose.ui.test.ComposeTimeoutException) { throw AssertionError("$label: ${listState()}", e) }
        // This harness signs in under the hood, so the setup wizard is still over the app: finish it, as a phone in use has.
        compose.runOnIdle { vm.finishSetupWizard(keepConnected = false) }
        awaitList("wizard closed", 15_000) { !vm.ui.value.setupWizard && compose.onAllNodesWithTag("navigation-menu").fetchSemanticsNodes().isNotEmpty() }
        // History was opened before, so its long list is read and saved, as on any phone in use. The open is the drawer's own
        // (toggle, then its forced list read), as this class's other History cases open it.
        compose.runOnIdle { vm.toggleSessions(true); vm.refreshSessions() }
        awaitList("first read", 60_000) { !vm.ui.value.historyLoading && listedTop(2) == listOf(a, b) && vm.ui.value.sessions.size >= 200 }
        compose.runOnIdle { vm.toggleSessions(false) }
        // The quiet list tick a signed-in app runs; this harness injects its client, so it starts the tick itself.
        val watch = BeaconViewModel::class.java.getDeclaredMethod("watchSessions", BeaconClient::class.java).apply { isAccessible = true }
        compose.runOnIdle { watch.invoke(vm, requireNotNull(vm.client)) }
        repeat(10) { round ->
            val now = System.currentTimeMillis() / 1000.0
            val made = "drawer-new-$round"
            val answered = "drawer-old-${150 + round}"
            fixture.addListedChat(made, "Synthetic new chat $round", now)
            fixture.answerListedChat(answered, "Synthetic reply $round", now + 1)
            awaitList("round $round tick", 45_000) { listedTop(2) == listOf(answered, made) }
            stage("listed-$round")
            // Hermes' answer for the drawer's own read is slow now, as a long history on the demo link is.
            fixture.sessionListDelayMs = 4_000
            try {
                compose.runOnIdle { vm.toggleSessions(true); vm.refreshSessions() }
                compose.waitForIdle()
                assertEquals("round $round: History opens with the newest chats on top, as the app lists them", listOf(answered, made), drawnTop(2))
                assertEquals("round $round: the app's own list agrees", listOf(answered, made), listedTop(2))
            } finally { fixture.sessionListDelayMs = 0 }
            awaitList("round $round read", 30_000) { !vm.ui.value.historyLoading }
            assertEquals("round $round: Hermes' own answer keeps them there", listOf(answered, made), drawnTop(2))
            compose.runOnIdle { vm.toggleSessions(false) }
            stage("drawn-$round")
        }
    }
}
